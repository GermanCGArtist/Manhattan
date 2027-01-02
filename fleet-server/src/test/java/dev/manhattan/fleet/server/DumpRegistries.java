package dev.manhattan.fleet.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.InfestedBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Generates {@code rust/engine/data/mc<version>_blocks.tsv}, {@code _states}, {@code _items} and {@code _entities}
 * from the registries of the Minecraft version this is built for and prints exact protocol packet / component IDs.
 */
public final class DumpRegistries {
    private static <T extends Comparable<T>> List<String> valueNames(net.minecraft.world.level.block.state.properties.Property<T> p) {
        List<String> out = new ArrayList<>();
        for (T v : p.getPossibleValues()) out.add(p.getName(v));
        return out;
    }

    private static <T extends Comparable<T>> String valueName(BlockState st, net.minecraft.world.level.block.state.properties.Property<T> p) {
        return p.getName(st.getValue(p));
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Path outDir = args.length > 0 ? Path.of(args[0]) : Path.of("../rust/engine/data");
        Files.createDirectories(outDir);
        // 26.4.1 has the ids of 26.4: one set of tables per game drop
        String[] v = SharedConstants.getCurrentVersion().id().split("\\.");
        String prefix = "mc" + v[0] + "_" + v[1] + "_";

        Map<String, Set<String>> tagCache = new HashMap<>();
        Set<String> pickaxeBlocks = loadBlockTag("minecraft:mineable/pickaxe", tagCache);
        Set<String> shovelBlocks = loadBlockTag("minecraft:mineable/shovel", tagCache);
        Set<String> axeBlocks = loadBlockTag("minecraft:mineable/axe", tagCache);
        Set<String> hoeBlocks = loadBlockTag("minecraft:mineable/hoe", tagCache);
        Set<String> leavesBlocks = loadBlockTag("minecraft:leaves", tagCache);
        Set<String> woolBlocks = loadBlockTag("minecraft:wool", tagCache);

        record BlockRange(
                int startId, int endId, String name, int hardnessX100, int flags, String tool, int sourceStateId) {}

        List<BlockRange> ranges = new ArrayList<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            String key = BuiltInRegistries.BLOCK.getKey(block).getPath();
            String fullKey = BuiltInRegistries.BLOCK.getKey(block).toString();
            List<BlockState> states = block.getStateDefinition().getPossibleStates();
            int minId = Integer.MAX_VALUE;
            int maxId = Integer.MIN_VALUE;
            for (BlockState st : states) {
                int id = Block.BLOCK_STATE_REGISTRY.getId(st);
                if (id < minId) minId = id;
                if (id > maxId) maxId = id;
            }
            BlockState def = block.defaultBlockState();
            float destroy = def.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            int hardnessX100 = destroy < 0 ? -100 : Math.round(destroy * 100.0f);

            int flags = 0;
            if (def.isAir()) flags |= 1;
            boolean isWater = block == Blocks.WATER;
            boolean isLava = block == Blocks.LAVA;
            // (plants that only grow in water, and bubble columns, are water to a swimmer and to a fill)
            boolean inWater = block == Blocks.SEAGRASS || block == Blocks.TALL_SEAGRASS || block == Blocks.KELP
                    || block == Blocks.KELP_PLANT || block == Blocks.BUBBLE_COLUMN;
            if (isWater || inWater) flags |= 4;
            if (isLava) flags |= 8;
            if (!def.isAir() && !isWater && !inWater && !isLava
                    && def.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                flags |= 2;
            }
            if (block instanceof FallingBlock) flags |= 16;
            if (destroy < 0) flags |= 32;
            if (def.requiresCorrectToolForDrops()) flags |= 64;

            String tool = "none";
            if (pickaxeBlocks.contains(fullKey)) tool = "pickaxe";
            else if (shovelBlocks.contains(fullKey)) tool = "shovel";
            else if (axeBlocks.contains(fullKey)) tool = "axe";
            else if (hoeBlocks.contains(fullKey)) tool = "hoe";
            else if (leavesBlocks.contains(fullKey) || woolBlocks.contains(fullKey) || block == Blocks.COBWEB) {
                tool = "shears";
            }

            int sourceStateId = (isWater || isLava) ? Block.BLOCK_STATE_REGISTRY.getId(def) : -1;
            ranges.add(new BlockRange(minId, maxId, key, hardnessX100, flags, tool, sourceStateId));
        }
        ranges.sort(Comparator.comparingInt(BlockRange::startId));
        for (int i = 1; i < ranges.size(); i++) {
            BlockRange prev = ranges.get(i - 1);
            BlockRange cur = ranges.get(i);
            if (cur.startId <= prev.endId) {
                throw new IllegalStateException("Overlapping block IDs: " + prev + " vs " + cur);
            }
        }

        StringBuilder blocksTsv = new StringBuilder();
        for (BlockRange r : ranges) {
            blocksTsv.append(r.startId).append('\t')
                    .append(r.endId).append('\t')
                    .append(r.name).append('\t')
                    .append(r.hardnessX100).append('\t')
                    .append(r.flags).append('\t')
                    .append(r.tool).append('\t')
                    .append(r.sourceStateId).append('\n');
        }
        Files.writeString(outDir.resolve(prefix + "blocks.tsv"), blocksTsv.toString(), StandardCharsets.UTF_8);

        // Block states: the default state's offset from the block's first id, and the properties in the order the ids
        // count them (the last one fastest). Checked here against every state's real id.
        StringBuilder statesTsv = new StringBuilder();
        for (Block block : BuiltInRegistries.BLOCK) {
            var props = new ArrayList<>(block.getStateDefinition().getProperties());
            if (props.isEmpty()) continue;
            int first = Integer.MAX_VALUE;
            for (BlockState st : block.getStateDefinition().getPossibleStates()) {
                first = Math.min(first, Block.BLOCK_STATE_REGISTRY.getId(st));
            }
            for (BlockState st : block.getStateDefinition().getPossibleStates()) {
                int off = 0;
                for (var p : props) off = off * p.getPossibleValues().size() + valueNames(p).indexOf(valueName(st, p));
                if (first + off != Block.BLOCK_STATE_REGISTRY.getId(st)) throw new IllegalStateException("state id order: " + st);
            }
            statesTsv.append(BuiltInRegistries.BLOCK.getKey(block).getPath()).append('\t')
                    .append(Block.BLOCK_STATE_REGISTRY.getId(block.defaultBlockState()) - first);
            for (var p : props) statesTsv.append('\t').append(p.getName()).append('=').append(String.join(",", valueNames(p)));
            statesTsv.append('\n');
        }
        Files.writeString(outDir.resolve(prefix + "states.tsv"), statesTsv.toString(), StandardCharsets.UTF_8);

        Set<String> foods = Set.of(
                "apple", "baked_potato", "beef", "beetroot", "beetroot_soup", "bread", "carrot",
                "chicken", "chorus_fruit", "cod", "cooked_beef", "cooked_chicken", "cooked_cod",
                "cooked_mutton", "cooked_porkchop", "cooked_rabbit", "cooked_salmon", "cookie",
                "dried_kelp", "enchanted_golden_apple", "glow_berries", "golden_apple",
                "golden_carrot", "honey_bottle", "melon_slice", "mushroom_stew", "mutton",
                "porkchop", "potato", "pumpkin_pie", "rabbit", "rabbit_stew", "salmon",
                "suspicious_stew", "sweet_berries"
        );

        StringBuilder itemsTsv = new StringBuilder();
        for (Item item : BuiltInRegistries.ITEM) {
            int rawId = BuiltInRegistries.ITEM.getId(item);
            String key = BuiltInRegistries.ITEM.getKey(item).getPath();

            String toolKind = "none";
            int speedX10 = 10;
            if (key.endsWith("_pickaxe")) toolKind = "pickaxe";
            else if (key.endsWith("_shovel")) toolKind = "shovel";
            else if (key.endsWith("_axe")) toolKind = "axe";
            else if (key.endsWith("_hoe")) toolKind = "hoe";
            else if (key.equals("shears")) toolKind = "shears";
            else if (key.endsWith("_sword")) toolKind = "sword";

            if (!toolKind.equals("none")) {
                if (toolKind.equals("shears")) speedX10 = 50;
                else if (toolKind.equals("sword")) speedX10 = 15;
                else if (key.startsWith("wooden_")) speedX10 = 20;
                else if (key.startsWith("stone_")) speedX10 = 40;
                else if (key.startsWith("copper_")) speedX10 = 50;
                else if (key.startsWith("iron_")) speedX10 = 60;
                else if (key.startsWith("diamond_")) speedX10 = 80;
                else if (key.startsWith("netherite_")) speedX10 = 90;
                else if (key.startsWith("golden_")) speedX10 = 120;
            }

            boolean solidPlaceable = false;
            if (item instanceof BlockItem bi) {
                Block b = bi.getBlock();
                BlockState st = b.defaultBlockState();
                solidPlaceable = !(b instanceof FallingBlock)
                        && !(b instanceof EntityBlock)
                        && !(b instanceof TntBlock)
                        && !(b instanceof InfestedBlock)
                        && !(b instanceof IceBlock)
                        && b != Blocks.WATER
                        && b != Blocks.LAVA
                        && !st.isAir()
                        && Block.isShapeFullBlock(st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
            }
            boolean isFood = foods.contains(key);

            itemsTsv.append(rawId).append('\t')
                    .append(key).append('\t')
                    .append(toolKind).append('\t')
                    .append(speedX10).append('\t')
                    .append(solidPlaceable ? 1 : 0).append('\t')
                    .append(isFood ? 1 : 0).append('\n');
        }
        Files.writeString(outDir.resolve(prefix + "items.tsv"), itemsTsv.toString(), StandardCharsets.UTF_8);

        StringBuilder entitiesTsv = new StringBuilder();
        for (EntityType<?> et : BuiltInRegistries.ENTITY_TYPE) {
            int rawId = BuiltInRegistries.ENTITY_TYPE.getId(et);
            String key = BuiltInRegistries.ENTITY_TYPE.getKey(et).getPath();
            String cat = "other";
            if ("item".equals(key)) {
                cat = "item";
            } else if (et.getCategory() == MobCategory.MONSTER) {
                cat = "hostile";
            }
            entitiesTsv.append(rawId).append('\t')
                    .append(key).append('\t')
                    .append(cat).append('\n');
        }
        Files.writeString(outDir.resolve(prefix + "entities.tsv"), entitiesTsv.toString(), StandardCharsets.UTF_8);

        System.out.println("Wrote " + ranges.size() + " block ranges, " + BuiltInRegistries.ITEM.size()
                + " items, and " + BuiltInRegistries.ENTITY_TYPE.size() + " entities to " + outDir.toAbsolutePath());

        System.out.println("--- CLIENTBOUND PACKETS ---");
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            String path = type.id().getPath();
            if (path.contains("container") || path.contains("inventory") || path.contains("mob_effect")
                    || path.contains("block") || path.contains("chunk") || path.contains("login")
                    || path.contains("position") || path.contains("health") || path.contains("held_slot")
                    || path.contains("custom_payload") || path.contains("disconnect")
                    || path.contains("keep_alive") || path.equals("ping") || path.contains("respawn")
                    || path.contains("entity") || path.contains("entities") || path.contains("open_screen")
                    || path.contains("menu")) {
                System.out.println("CB\t" + id + "\t" + path);
            }
        });
        System.out.println("--- SERVERBOUND PACKETS ---");
        GameProtocols.SERVERBOUND_TEMPLATE.details().listPackets((type, id) -> {
            String path = type.id().getPath();
            if (path.contains("use_item") || path.contains("container") || path.contains("input")
                    || path.contains("player_action") || path.contains("punch") || path.contains("carried")
                    || path.contains("move_player") || path.contains("accept_teleport")
                    || path.contains("player_loaded") || path.contains("client_tick_end")
                    || path.contains("client_command") || path.contains("custom_payload")
                    || path.contains("keep_alive") || path.equals("pong") || path.contains("chunk_batch")
                    || path.contains("interact") || path.contains("swing") || path.contains("attack")) {
                System.out.println("SB\t" + id + "\t" + path);
            }
        });
        System.out.println("--- MENUS ---");
        for (var m : BuiltInRegistries.MENU) {
            System.out.println("MENU\t" + BuiltInRegistries.MENU.getId(m) + "\t" + BuiltInRegistries.MENU.getKey(m).getPath());
        }

        System.out.println("--- MOB EFFECTS ---");
        System.out.println("haste=" + BuiltInRegistries.MOB_EFFECT.getId(MobEffects.HASTE.value()));
        System.out.println("mining_fatigue=" + BuiltInRegistries.MOB_EFFECT.getId(MobEffects.MINING_FATIGUE.value()));

        System.out.println("--- DATA COMPONENTS ---");
        for (DataComponentType<?> dct : BuiltInRegistries.DATA_COMPONENT_TYPE) {
            Identifier id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(dct);
            if (id != null) {
                String p = id.getPath();
                if (p.equals("max_stack_size") || p.equals("max_damage") || p.equals("damage")
                        || p.equals("unbreakable") || p.equals("custom_name") || p.equals("lore")
                        || p.equals("enchantments") || p.equals("repair_cost") || p.equals("tool")
                        || p.equals("food")) {
                    System.out.println("COMP\t" + BuiltInRegistries.DATA_COMPONENT_TYPE.getId(dct) + "\t" + p);
                }
            }
        }
        System.out.println("attribute_mining_efficiency_id=" + BuiltInRegistries.ATTRIBUTE.getId(Attributes.MINING_EFFICIENCY.value()));
    }

    private static Set<String> loadBlockTag(String tagId, Map<String, Set<String>> cache) throws Exception {
        if (cache.containsKey(tagId)) return cache.get(tagId);
        Set<String> out = new HashSet<>();
        cache.put(tagId, out);
        String name = tagId.startsWith("minecraft:") ? tagId.substring("minecraft:".length()) : tagId;
        String res = "data/minecraft/tags/block/" + name + ".json";
        try (InputStream is = DumpRegistries.class.getClassLoader().getResourceAsStream(res)) {
            if (is == null) return out;
            JsonObject obj = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement el : obj.getAsJsonArray("values")) {
                String s = el.isJsonObject() ? el.getAsJsonObject().get("id").getAsString() : el.getAsString();
                if (s.startsWith("#")) {
                    out.addAll(loadBlockTag(s.substring(1), cache));
                } else {
                    out.add(s.contains(":") ? s : "minecraft:" + s);
                }
            }
        }
        return out;
    }
}

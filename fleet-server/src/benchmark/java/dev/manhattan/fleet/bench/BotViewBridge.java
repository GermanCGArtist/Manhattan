package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.manhattan.fleet.mixin.ChunkMapAccessor;
import dev.manhattan.fleet.mixin.TrackedEntityInvoker;
import dev.manhattan.fleet.server.FleetManager;
import dev.manhattan.fleet.server.FleetModels.AssignmentMode;
import dev.manhattan.fleet.server.FleetModels.AssignmentPolicy;
import dev.manhattan.fleet.server.FleetModels.ChunkSpec;
import dev.manhattan.fleet.server.FleetServerMod;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Test only, for tests/suite/bot_view_check.py. {@code /botview} logs which entities the server sends each player.
 * {@code /dupers <tnt|carpet|rail> <from> <rounds>} pushes small slime contraptions with a piston, 256 at a time, and
 * logs those that gave more blocks than they had. A contraption is its seed, so the same ones can be run again.
 */
public final class BotViewBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet-bench");
    private static final int SIDE = 16, SPACING = 10, X0 = 0, Y0 = -58, Z0 = 16, ROUND_TICKS = 8;
    private static final int SILENT = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ON_PLACE;

    private String kind;
    private List<Integer> seeds;
    private int at, tick;
    private final int[] before = new int[SIDE * SIDE];
    private final Map<Integer, Integer> gained = new TreeMap<>();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, env) -> {
            dispatcher.register(Commands.literal("botview").executes(ctx -> {
                LOG.info("BOTVIEW {}", view(ctx.getSource().getServer()));
                return 1;
            }));
            dispatcher.register(Commands.literal("dropcheck").executes(ctx -> {
                LOG.info("DROPCHECK {}", drops(ctx.getSource().getServer()));
                return 1;
            }));
            dispatcher.register(Commands.literal("dupers").then(Commands.argument("kind", StringArgumentType.word())
                    .then(Commands.argument("from", IntegerArgumentType.integer())
                            .then(Commands.argument("rounds", IntegerArgumentType.integer(1)).executes(ctx -> {
                                int from = IntegerArgumentType.getInteger(ctx, "from");
                                List<Integer> s = new ArrayList<>();
                                for (int i = 0; i < IntegerArgumentType.getInteger(ctx, "rounds") * SIDE * SIDE; i++) s.add(from + i);
                                start(StringArgumentType.getString(ctx, "kind"), s);
                                return 1;
                            })))
                    .then(Commands.literal("again").then(Commands.argument("rounds", IntegerArgumentType.integer(1))
                            .then(Commands.argument("seeds", StringArgumentType.greedyString()).executes(ctx -> {
                                String[] given = StringArgumentType.getString(ctx, "seeds").split(",");
                                List<Integer> s = new ArrayList<>();
                                for (int i = 0; i < IntegerArgumentType.getInteger(ctx, "rounds") * SIDE * SIDE; i++) {
                                    s.add(Integer.parseInt(given[i % given.length]));
                                }
                                start(StringArgumentType.getString(ctx, "kind"), s);
                                return 1;
                            }))))));
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private static JsonObject view(MinecraftServer server) {
        Map<String, Map<String, Integer>> seen = new TreeMap<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) seen.put(p.getGameProfile().name(), new TreeMap<>());
        for (ServerLevel level : server.getAllLevels()) {
            for (Object o : ((ChunkMapAccessor) level.getChunkSource().chunkMap).fleet$entityMap().values()) {
                var t = (TrackedEntityInvoker) o;
                String type = BuiltInRegistries.ENTITY_TYPE.getKey(t.fleet$entity().getType()).getPath();
                for (var c : t.fleet$seenBy()) seen.get(c.getPlayer().getGameProfile().name()).merge(type, 1, Integer::sum);
            }
        }
        JsonObject out = new JsonObject();
        seen.forEach((name, types) -> {
            JsonObject n = new JsonObject();
            types.forEach(n::addProperty);
            out.add(name, n);
        });
        return out;
    }

    /** Breaks the same blocks for a bot with a lease, one without, and a client that is no Engine: where the drops went. */
    private static JsonObject drops(MinecraftServer server) {
        FleetManager fm = FleetServerMod.instance().manager();
        ServerPlayer bot = server.getPlayerList().getPlayerByName("View00"), free = server.getPlayerList().getPlayerByName("View01"),
                person = server.getPlayerList().getPlayerByName("Person");
        JsonObject out = new JsonObject();
        BlockPos in = new BlockPos(72, -54, 8), outside = new BlockPos(72, -48, 8);
        BlockState stone = Blocks.STONE.defaultBlockState();
        // one after the other: a job over the same section waits for the first one. Everything happens in this one tick: the Engines never see the leases
        for (ServerPlayer p : List.of(person, bot)) {
            AssignmentPolicy only = new AssignmentPolicy();
            only.mode = AssignmentMode.EXPLICIT;
            only.explicitBots.add(p.getUUID().toString());
            String id = "dropcheck-" + p.getGameProfile().name();
            String job = fm.submitJob(id, id, "{\"id\":\"" + id + "\",\"chunkSize\":16,\"places\":{\"areas\":{\"a\":[[64,-56,0,79,-50,15]]}},"
                            + "\"tasks\":[{\"id\":\"dig\",\"kind\":\"CLEAR_AREA\",\"areaName\":\"a\"}]}", "minecraft:overworld", only,
                    List.of(new ChunkSpec("dig/64,0", 4, 0, 72, 8)), List.of(), "check").jobId;
            var grant = fm.claimWork(p.getUUID().toString(), "minecraft:overworld", 72, -56, 8, null);
            out.addProperty("lease " + p.getGameProfile().name(), !grant.idle);
            if (p == person) out.add("no Engine", broken(person, in, stone, "", 0));
            else withLease(out, bot, free, in, outside);
            fm.cancelJob(job);
        }
        out.add("lease over", broken(bot, in, stone, "", 0));
        return out;
    }

    private static void withLease(JsonObject out, ServerPlayer bot, ServerPlayer free, BlockPos in, BlockPos outside) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        out.add("stone", broken(bot, in, stone, "", 0));
        out.add("stone, no tool", broken(bot, in, stone, null, 0));
        out.add("diamond ore, Fortune III", broken(bot, in, block("diamond_ore").defaultBlockState(), "fortune", 0));
        out.add("diamond ore, Silk Touch", broken(bot, in, block("diamond_ore").defaultBlockState(), "silk_touch", 0));
        out.add("redstone ore, room for 1", broken(bot, in, block("redstone_ore").defaultBlockState(), "fortune", 1));
        out.add("stone, inventory full", broken(bot, in, stone, "", 2));
        out.add("chest with contents", broken(bot, in, block("chest").defaultBlockState(), "", 0));
        out.add("ice", broken(bot, in, block("ice").defaultBlockState(), "", 0));
        out.add("beehive", broken(bot, in, block("beehive").defaultBlockState(), "", 0));
        out.add("tall grass", broken(bot, in, block("tall_grass").defaultBlockState(), "", 0));
        out.add("outside the area", broken(bot, outside, stone, "", 0));
        out.add("no lease", broken(free, in, stone, "", 0));
    }

    /** fill 0: an empty inventory, 1: full but for one redstone, 2: full. A null enchantment is an empty hand. */
    private static JsonObject broken(ServerPlayer p, BlockPos at, BlockState state, String enchantment, int fill) {
        ServerLevel level = p.level();
        var inv = p.getInventory();
        List<ItemStack> kept = new ArrayList<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            kept.add(inv.getItem(i).copy());
            inv.setItem(i, i < 36 && fill > 0 ? new ItemStack(block("dirt"), 64) : ItemStack.EMPTY);
        }
        if (fill == 1) inv.setItem(20, new ItemStack(net.minecraft.world.item.Items.REDSTONE, 63));
        ItemStack tool = enchantment == null ? ItemStack.EMPTY : new ItemStack(net.minecraft.world.item.Items.DIAMOND_PICKAXE);
        if (enchantment != null && !enchantment.isEmpty()) {
            var id = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.ENCHANTMENT,
                    net.minecraft.resources.Identifier.withDefaultNamespace(enchantment));
            tool.enchant(level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT).getOrThrow(id),
                    enchantment.equals("fortune") ? 3 : 1);
        }
        inv.setItem(inv.getSelectedSlot(), tool);
        Map<String, Integer> had = items(inv);
        AABB box = new AABB(at).inflate(3);
        level.getEntities((Entity) null, box, e -> !(e instanceof ServerPlayer)).forEach(Entity::discard);
        level.setBlock(at.below(), Blocks.GRASS_BLOCK.defaultBlockState(), SILENT);
        level.setBlock(at, state, SILENT);
        if (level.getBlockEntity(at) instanceof net.minecraft.world.Container c) c.setItem(0, new ItemStack(net.minecraft.world.item.Items.GOLD_INGOT, 7));
        var mined = net.minecraft.stats.Stats.BLOCK_MINED.get(state.getBlock());
        int minedBefore = p.getStats().getValue(mined), pickedBefore = pickedUp(p);
        double hungerBefore = exhaustion(p);
        level.getServer().getRandomSequences().clear();   // the same loot every time
        boolean ok = p.gameMode.destroyBlock(at);
        JsonObject o = new JsonObject();
        o.addProperty("broken", ok);
        JsonObject got = new JsonObject(), ground = new JsonObject();
        items(inv).forEach((k, n) -> {
            if (n > had.getOrDefault(k, 0)) got.addProperty(k, n - had.getOrDefault(k, 0));
        });
        Map<String, Integer> lying = new TreeMap<>();
        boolean xp = false;
        for (Entity e : level.getEntities((Entity) null, box, x -> !(x instanceof ServerPlayer))) {
            if (e instanceof ItemEntity i) lying.merge(name(i.getItem()), i.getItem().getCount(), Integer::sum);
            if (e instanceof net.minecraft.world.entity.ExperienceOrb) xp = true;
            e.discard();
        }
        lying.forEach(ground::addProperty);
        o.add("inventory", got);
        o.add("ground", ground);
        o.addProperty("experience", xp);
        o.addProperty("wear", inv.getItem(inv.getSelectedSlot()).getDamageValue());
        o.addProperty("mined", p.getStats().getValue(mined) - minedBefore);
        o.addProperty("hunger", Math.round((exhaustion(p) - hungerBefore) * 1000));
        o.addProperty("picked up", pickedUp(p) - pickedBefore);
        o.addProperty("left", BuiltInRegistries.BLOCK.getKey(level.getBlockState(at).getBlock()).getPath());
        level.setBlock(at, Blocks.AIR.defaultBlockState(), SILENT);
        level.setBlock(at.below(), Blocks.AIR.defaultBlockState(), SILENT);
        for (int i = 0; i < kept.size(); i++) inv.setItem(i, kept.get(i));
        return o;
    }

    private static int pickedUp(ServerPlayer p) {
        int n = 0;
        for (var item : BuiltInRegistries.ITEM) n += p.getStats().getValue(net.minecraft.stats.Stats.ITEM_PICKED_UP.get(item));
        return n;
    }

    private static double exhaustion(ServerPlayer p) {
        try {
            var f = net.minecraft.world.food.FoodData.class.getDeclaredField("exhaustionLevel");
            f.setAccessible(true);
            return f.getFloat(p.getFoodData());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String name(ItemStack s) {
        return BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
    }

    private static Map<String, Integer> items(net.minecraft.world.entity.player.Inventory inv) {
        Map<String, Integer> out = new TreeMap<>();
        for (int i = 0; i < inv.getContainerSize(); i++) if (!inv.getItem(i).isEmpty()) out.merge(name(inv.getItem(i)), inv.getItem(i).getCount(), Integer::sum);
        return out;
    }

    private void start(String what, List<Integer> list) {
        kind = what;
        seeds = list;
        at = tick = 0;
        gained.clear();
    }

    private static BlockPos corner(int cell) {
        return new BlockPos(X0 + cell % SIDE * SPACING, Y0, Z0 + cell / SIDE * SPACING);
    }

    private boolean isKind(BlockState s) {
        return s.is(kind.equals("tnt") ? Blocks.TNT : kind.equals("rail") ? Blocks.RAIL : carpet());
    }

    private static Block carpet() {
        return block("white_carpet");
    }

    private static Block block(String name) {
        return BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(name));
    }

    /** A piston that faces a slime block, and random parts around that. TNT may lie beside power it has not noticed. */
    private void build(ServerLevel level, BlockPos c, int seed) {
        Random r = new Random(seed * 7919L + 13);
        BlockState fan = block("dead_tube_coral_wall_fan").defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, false);
        List<BlockPos> power = new ArrayList<>();
        for (int x = 1; x < 4; x++) for (int y = 0; y < 3; y++) for (int z = 0; z < 3; z++) {
            BlockPos p = c.offset(x, y, z);
            int d = r.nextInt(100);
            BlockState s = null;
            if (x == 1 && y == 1 && z == 1) s = Blocks.SLIME_BLOCK.defaultBlockState();
            else if (d < 18) s = Blocks.SLIME_BLOCK.defaultBlockState();
            else if (d < 32) s = (kind.equals("tnt") ? Blocks.TNT : kind.equals("rail") ? Blocks.RAIL : carpet()).defaultBlockState();
            else if (d < 50) s = fan.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.Plane.HORIZONTAL.getRandomDirection(
                    net.minecraft.util.RandomSource.create(r.nextLong())));
            else if (d < 55) s = Blocks.STONE.defaultBlockState();
            else if (d < 62 && kind.equals("tnt")) power.add(p);
            if (s != null) level.setBlock(p, s, SILENT);
        }
        level.setBlock(c.offset(0, 1, 1), Blocks.PISTON.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.EAST), SILENT);
        // what could not stand there anyway does not count
        for (BlockPos p : BlockPos.betweenClosed(c, c.offset(3, 2, 2))) {
            BlockState s = level.getBlockState(p);
            if (!s.isAir() && !s.canSurvive(level, p)) level.setBlock(p, Blocks.AIR.defaultBlockState(), SILENT);
        }
        for (BlockPos p : power) level.setBlock(p, Blocks.REDSTONE_BLOCK.defaultBlockState(), SILENT);
    }

    private static AABB around(BlockPos c) {
        return new AABB(c.getX() - 2, c.getY() - 3, c.getZ() - 3, c.getX() + 7, c.getY() + 6, c.getZ() + 6);
    }

    private int count(ServerLevel level, BlockPos c) {
        int n = 0;
        for (BlockPos p : BlockPos.betweenClosed(c.offset(-1, 0, 0), c.offset(5, 3, 3))) if (isKind(level.getBlockState(p))) n++;
        for (Entity e : level.getEntities((Entity) null, around(c), x -> true)) {
            if (e instanceof PrimedTnt) n++;
            else if (e instanceof ItemEntity i && isKind(Block.byItem(i.getItem().getItem()).defaultBlockState())) n += i.getItem().getCount();
        }
        return n;
    }

    private void tick(MinecraftServer server) {
        if (seeds == null) return;
        ServerLevel level = server.overworld();
        int cells = SIDE * SIDE;
        if (tick == 0) {
            for (int i = 0; i < cells; i++) {
                BlockPos c = corner(i);
                build(level, c, seeds.get(at + i));
                before[i] = count(level, c);
            }
            for (int i = 0; i < cells; i++) level.setBlock(corner(i).offset(-1, 1, 1), Blocks.REDSTONE_BLOCK.defaultBlockState(), Block.UPDATE_ALL);
        }
        if (++tick < ROUND_TICKS) return;
        for (int i = 0; i < cells; i++) {
            BlockPos c = corner(i);
            int more = count(level, c) - before[i];
            if (more > 0) gained.merge(seeds.get(at + i), more, Integer::sum);
            for (BlockPos p : BlockPos.betweenClosed(c.offset(-1, 0, 0), c.offset(5, 3, 3))) level.setBlock(p, Blocks.AIR.defaultBlockState(), SILENT);
            for (Entity e : level.getEntities((Entity) null, around(c), x -> !(x instanceof ServerPlayer))) e.discard();
        }
        tick = 0;
        at += cells;
        if (at < seeds.size()) return;
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("tried", seeds.size());
        o.addProperty("ticks", seeds.size() / cells * ROUND_TICKS);
        JsonArray a = new JsonArray();
        int total = 0;
        for (var e : gained.entrySet()) {
            total += e.getValue();
            JsonArray one = new JsonArray();
            one.add(e.getKey());
            one.add(e.getValue());
            a.add(one);
        }
        o.addProperty("gained", total);
        o.add("seeds", a);
        seeds = null;
        LOG.info("DUPERS {}", o);
    }
}

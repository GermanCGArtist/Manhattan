package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.brigadier.StringReader;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What a strip mine run is judged by: every break seen or not from where the bot stood, and where the haul is. */
final class MineReport {
    private static final Logger LOG = LoggerFactory.getLogger("RealJob");
    private static final Map<String, Integer> broken = new TreeMap<>();
    private static int breaks, blind, ores, blindOres, told;

    private MineReport() {}

    static void register() {
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, entity) -> {
            if (!(player instanceof ServerPlayer p)) return true;
            String id = id(state);
            boolean ore = id.endsWith("_ore"), seen = sees(level, p, pos);
            breaks++;
            broken.merge(id, 1, Integer::sum);
            if (ore) ores++;
            if (!seen) {
                blind++;
                if (ore) blindOres++;
                if (told++ < 40 || ore) LOG.info("[Real] REAL_BLIND bot={} at={} block={} pos={} behind={}", p.getGameProfile().name(), p.position(), id, pos.toShortString(),
                        behind(level, p, pos));
            }
            return true;
        });
    }

    private static String id(BlockState st) {
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
    }

    /** What the middle of the block is hidden by. */
    private static String behind(net.minecraft.world.level.Level level, ServerPlayer p, BlockPos pos) {
        var hit = level.clip(new ClipContext(p.getEyePosition(), Vec3.atCenterOf(pos), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return hit.getBlockPos().toShortString() + " " + id(level.getBlockState(hit.getBlockPos()));
    }

    /** Whether the player could aim at a face of the block from where it stands. */
    private static boolean sees(net.minecraft.world.level.Level level, ServerPlayer p, BlockPos pos) {
        Vec3 eye = p.getEyePosition();
        for (Direction d : Direction.values()) {
            double[][] spots = {{0, 0}, {0.4, 0.4}, {-0.4, 0.4}, {0.4, -0.4}, {-0.4, -0.4}};
            for (double[] s : spots) {
                double x = 0.5 + d.getStepX() * 0.49, y = 0.5 + d.getStepY() * 0.49, z = 0.5 + d.getStepZ() * 0.49;
                switch (d.getAxis()) {
                    case X -> { y += s[0]; z += s[1]; }
                    case Y -> { x += s[0]; z += s[1]; }
                    default -> { x += s[0]; y += s[1]; }
                }
                BlockHitResult hit = level.clip(new ClipContext(eye, new Vec3(pos.getX() + x, pos.getY() + y, pos.getZ() + z),
                        ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
                if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos)) return true;
            }
        }
        return false;
    }

    /** Puts a building into the world: {"clear": boxes, "fill": [[box..., block]], "blocks": [[x, y, z, state]]}. */
    static void paste(ServerLevel level, Path file) throws Exception {
        var o = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (JsonElement e : o.getAsJsonArray("clear")) box(level, e.getAsJsonArray(), net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), false, q);
        for (JsonElement e : o.getAsJsonArray("fill")) box(level, e.getAsJsonArray(), parse(e.getAsJsonArray().get(6).getAsString()), true, q);
        int n = 0, bad = 0;
        for (JsonElement e : o.getAsJsonArray("blocks")) {
            JsonArray a = e.getAsJsonArray();
            try {
                level.setBlock(q.set(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()), parse(a.get(3).getAsString()), 2 | 16);
                n++;
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException x) {
                if (bad++ < 5) LOG.warn("[Real] paste: {}", x.getMessage());
            }
        }
        LOG.info("[Real] REAL_PASTE blocks={} unknown={}", n, bad);
    }

    private static BlockState parse(String s) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, new StringReader(s), false).blockState();
    }

    private static void box(ServerLevel level, JsonArray a, BlockState st, boolean onlyAir, BlockPos.MutableBlockPos q) {
        for (int x = a.get(0).getAsInt(); x <= a.get(3).getAsInt(); x++) for (int z = a.get(2).getAsInt(); z <= a.get(5).getAsInt(); z++) {
            for (int y = a.get(1).getAsInt(); y <= a.get(4).getAsInt(); y++) {
                BlockState now = level.getBlockState(q.set(x, y, z));
                if (now == st || onlyAir && !now.canBeReplaced() && !now.isAir()) continue;
                level.setBlock(q, st, 2 | 16);
            }
        }
    }

    private static void add(Map<String, Long> to, ItemStack st) {
        if (!st.isEmpty()) to.merge(BuiltInRegistries.ITEM.getKey(st.getItem()).getPath(), (long) st.getCount(), Long::sum);
    }

    /** Raw ore and the like the bots still carry. */
    static long carried(MinecraftServer server) {
        long n = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                ItemStack st = p.getInventory().getItem(i);
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                if (id.startsWith("raw_") || id.endsWith("_ore")) n += st.getCount();
            }
        }
        return n;
    }

    static void report(MinecraftServer server, List<BlockPos> chests, long sec) {
        Map<String, Long> stored = new TreeMap<>(), held = new TreeMap<>(), ground = new TreeMap<>();
        ServerLevel level = server.overworld();
        for (BlockPos q : chests) if (level.getBlockEntity(q) instanceof Container c) for (int i = 0; i < c.getContainerSize(); i++) add(stored, c.getItem(i));
        int players = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            players++;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) add(held, p.getInventory().getItem(i));
        }
        for (var e : level.getAllEntities()) if (e instanceof ItemEntity it) add(ground, it.getItem());
        LOG.info("[Real] REAL_MINE sec={} breaks={} ores={} blind={} blind_ores={} per_bot_min={} broken={}", sec, breaks, ores, blind, blindOres,
                String.format(java.util.Locale.ROOT, "%.1f", breaks * 60.0 / Math.max(1, sec) / Math.max(1, players)), broken);
        LOG.info("[Real] REAL_STORE chests={} stored={} held={} ground={}", chests.size(), stored, held, ground);
    }
}

package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.manhattan.fleet.mixin.ChunkMapAccessor;
import dev.manhattan.fleet.mixin.TrackedEntityInvoker;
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

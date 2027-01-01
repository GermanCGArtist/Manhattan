package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.server.FleetManager;
import dev.manhattan.fleet.server.FleetModels.*;
import dev.manhattan.fleet.server.FleetServerMod;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * Test-only: runs Fleet jobs and measures them (docs/EXPERIMENTS.md). Inert unless {@code server.properties} names the
 * case file in {@code manhattan-experiment} (written by {@code tests/suite/experiments.py}).
 *
 * <p>A case has {@code setup} commands (one that begins with "?" may fail), a {@code project} with its {@code sections},
 * the {@code work} boxes the job must empty, a {@code watch} box in which nothing outside the work may change,
 * {@code actions} ({@code after} seconds, or {@code left}: the share of the work still standing) that run commands,
 * {@code kick} every bot or tell the runner to {@code do} something, and {@code mobs}: the case also waits for the mobs
 * tagged "exp" to die. With {@code tunnel} the result also says who dug what outside the work, which work cells were dug
 * from above, how long a bot with a lease stood still, and which floor cells are dark (torches are no leftovers there).
 * With {@code fill} (its {@code block}, {@code fluids} and {@code all}) the work is every such fluid cell of the boxes that
 * is open to the sky, or with {@code all} every one: each must become a full block. The result then counts the wrong
 * blocks, the ground that was dug and the blocks put outside the work. {@code stock} chests are kept full.
 * The result is one EXP_RESULT line. Where the server restarts in the middle of a case, the case
 * goes on from {@code experiment-state.json}.
 */
public final class ExperimentBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-experiment");
    private static final Path STATE = Path.of("experiment-state.json");

    private JsonArray cases;
    private int bots, index = -1, ticks, waitUntil;
    private boolean finished;
    /** The case under way; what a restart must not lose is written to {@link #STATE}. */
    private JsonObject c, saved;
    private String jobId;
    private long startMs;
    /** When every section was over (0: not yet), and when a mob and a bot last hurt each other. */
    private int jobTicks, lastContact;
    private long jobMs;
    private int caseTicks, startLeft;
    private final Set<Integer> acted = new HashSet<>();
    private final Map<String, Integer> reached = new TreeMap<>();
    private final Map<String, Double> healthLost = new TreeMap<>();
    private final Map<String, Integer> mobDeaths = new TreeMap<>();
    private final List<JsonObject> deaths = new ArrayList<>();
    private final List<Double> mspt = new ArrayList<>();
    /** Each tick by itself; mspt is the server's own average over 100 ticks, which hides the slow ones. */
    private final List<Double> tickMs = new ArrayList<>();
    private long itemsSeen, itemLooks;
    private final List<String> failedCommands = new ArrayList<>();
    private int brokenInside, brokenOutside, friendlyHits;
    private int[] watch;
    private short[] before;
    private final List<BlockState> palette = new ArrayList<>();
    private final Map<BlockState, Short> paletteIndex = new java.util.HashMap<>();
    /** Tunnel cases: the work cells, the highest one of each column, and what went wrong. */
    private final Set<Long> workCells = new HashSet<>();
    private final Map<Long, Integer> workTop = new java.util.HashMap<>();
    private final List<String> dugOutside = new ArrayList<>(), dugFromAbove = new ArrayList<>();
    private int dugOutsideCount, dugFromAboveCount;
    /** Per bot: where it last was (x, y, z), the tick it moved or dug, and its longest stand with a lease. */
    private final Map<String, int[]> still = new TreeMap<>();
    private final Map<String, Integer> stuck = new TreeMap<>();
    private final Map<String, String> stuckAt = new TreeMap<>();

    @Override
    public void onInitialize() {
        Path props = Path.of("server.properties");
        if (!Files.exists(props)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(props, StandardCharsets.UTF_8)) {
            p.load(r);
            String file = p.getProperty("manhattan-experiment", "");
            if (file.isBlank()) return;
            JsonObject o = JsonParser.parseString(Files.readString(Path.of(file), StandardCharsets.UTF_8)).getAsJsonObject();
            cases = o.getAsJsonArray("cases");
            bots = o.get("bots").getAsInt();
            if (Files.exists(STATE)) saved = JsonParser.parseString(Files.readString(STATE, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            LOG.error("cannot read the case file: {}", e.toString());
            return;
        }
        Metrics.register();
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, entity) -> {
            if (jobId == null) return;
            if (tunnel()) dug(player, pos, state);
            if (fill() || build()) busy(player);
            if (inWork(pos.getX(), pos.getY(), pos.getZ())) brokenInside++;
            else brokenOutside++;
        });
        // cells a bot fills itself (a creeper's crater, a step up): it may dig those blocks again
        net.fabricmc.fabric.api.event.player.UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (jobId != null && (fill() || build())) busy(player);
            if (jobId != null && tunnel() && player.getItemInHand(hand).getItem() instanceof net.minecraft.world.item.BlockItem) {
                BlockPos at = level.getBlockState(hit.getBlockPos()).canBeReplaced() ? hit.getBlockPos() : hit.getBlockPos().relative(hit.getDirection());
                if (level.getBlockState(at).canBeReplaced()) filled.add(at.asLong());
            }
            return net.minecraft.world.InteractionResult.PASS;
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
            if (jobId == null) return;
            Entity by = source.getEntity();
            if (entity.entityTags().contains("exp") || by != null && by.entityTags().contains("exp")) lastContact = caseTicks;
            if (!(entity instanceof ServerPlayer)) return;
            healthLost.merge(by == null ? source.getMsgId() : Metrics.kind(by), (double) taken, Double::sum);
            if (by instanceof ServerPlayer && by != entity) friendlyHits++;
        });
        // (the blow that kills raises no AFTER_DAMAGE)
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (jobId != null && entity instanceof ServerPlayer) {
                healthLost.merge(source.getEntity() == null ? source.getMsgId() : Metrics.kind(source.getEntity()), (double) amount, Double::sum);
            }
            return true;
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (jobId == null) return;
            if (entity instanceof ServerPlayer sp) {
                JsonObject d = new JsonObject();
                d.addProperty("worker", sp.getGameProfile().name());
                d.addProperty("cause", source.getMsgId());
                d.addProperty("killer", Metrics.kind(source.getEntity()));
                d.addProperty("tick", caseTicks);
                deaths.add(d);
            } else if (entity.entityTags().contains("exp")) {
                mobDeaths.merge(source.getEntity() instanceof ServerPlayer ? "by_bots" : "other", 1, Integer::sum);
            }
        });
    }

    private void command(MinecraftServer server, String cmd) {
        boolean mayFail = cmd.startsWith("?");
        String text = mayFail ? cmd.substring(1) : cmd;
        try {
            server.getCommands().getDispatcher().execute(text, server.createCommandSourceStack().withSuppressedOutput());
        } catch (Exception e) {
            String why = String.valueOf(e.getMessage());
            // it is as the case wants it
            if (why.contains("already set") || why.contains("did not change") || why.contains("is already at")) return;
            if (!mayFail) failedCommands.add(text + ": " + e.getMessage());
        }
    }

    private static boolean holds(MinecraftServer server, String cmd) {
        try {
            return server.getCommands().getDispatcher().execute(cmd, server.createCommandSourceStack().withSuppressedOutput()) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static int[] box(JsonElement e) {
        JsonArray a = e.getAsJsonArray();
        int[] b = new int[6];
        for (int i = 0; i < 6; i++) b[i] = a.get(i).getAsInt();
        return b;
    }

    private boolean fill() {
        return c != null && c.has("fill");
    }

    /** The bot dug or placed: it does not stand still. */
    private void busy(net.minecraft.world.entity.player.Player player) {
        int[] s = still.get(player.getGameProfile().name());
        if (s != null) s[3] = caseTicks;
    }

    // ---- fill cases: the cells to fill, and those still open as of the last look at each

    private long[] fillCells = {};
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet fillSet = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private java.util.BitSet fillOpen = new java.util.BitSet();
    private int fillOpenCount, fillNext;
    /** Cells looked at each time: a sea has a million of them. */
    private static final int LOOK = 60_000;

    private static String fluid(BlockState s) {
        var f = s.getFluidState();
        return f.isEmpty() ? "" : BuiltInRegistries.FLUID.getKey(f.getType()).getPath().replace("flowing_", "");
    }

    private static boolean solid(ServerLevel level, BlockPos p, BlockState s) {
        return s.getFluidState().isEmpty() && !s.getCollisionShape(level, p).isEmpty();
    }

    private void fillCells(ServerLevel level) {
        fillSet.clear();
        JsonObject f = c.getAsJsonObject("fill");
        Set<String> fluids = new HashSet<>();
        for (JsonElement e : f.getAsJsonArray("fluids")) fluids.add(e.getAsString());
        boolean all = f.has("all") && f.get("all").getAsBoolean();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            for (int x = b[0]; x <= b[3]; x++) for (int z = b[2]; z <= b[5]; z++) {
                boolean wet = false;
                for (int y = b[4]; y >= b[1]; y--) {
                    BlockState s = level.getBlockState(q.set(x, y, z));
                    // (ice is the sea's surface: it is filled like the water, or it melts and opens it again)
                    if (fluids.contains(fluid(s)) || fluids.contains("water") && name(s).equals("ice")) {
                        wet = true;
                        fillSet.add(q.asLong());
                    } else if (!all && (wet || solid(level, q, s) && !name(s).endsWith("ice"))) {
                        break;
                    }
                }
            }
        }
        setFillCells();
    }

    private void setFillCells() {
        fillCells = fillSet.toLongArray();
        java.util.Arrays.sort(fillCells);
        fillOpen = new java.util.BitSet(fillCells.length);
        fillOpen.set(0, fillCells.length);
        fillOpenCount = fillCells.length;
        fillNext = 0;
    }

    private void look(ServerLevel level, int n) {
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int i = 0; i < Math.min(n, fillCells.length); i++) {
            int k = fillNext;
            fillNext = (fillNext + 1) % fillCells.length;
            q.set(fillCells[k]);
            BlockState s = level.getBlockState(q);
            boolean open = !solid(level, q, s) || name(s).equals("ice");
            if (open != fillOpen.get(k)) {
                fillOpen.set(k, open);
                fillOpenCount += open ? 1 : -1;
            }
        }
    }

    /** What the fill did beside its work, and which cells it left or filled with something else. */
    private void fillResult(MinecraftServer server, JsonObject r) {
        ServerLevel level = server.overworld();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        JsonObject f = c.getAsJsonObject("fill");
        String want = f.has("block") && !f.get("block").isJsonNull() ? f.get("block").getAsString() : null;
        JsonArray left = new JsonArray(), wrong = new JsonArray();
        Map<String, Integer> leftKinds = new TreeMap<>(), wrongKinds = new TreeMap<>();
        for (int k = 0; k < fillCells.length; k++) {
            q.set(fillCells[k]);
            BlockState s = level.getBlockState(q);
            if (fillOpen.get(k)) {
                leftKinds.merge(name(s), 1, Integer::sum);
                if (left.size() < 40) left.add(name(s) + " @ " + q.toShortString());
            } else if (want != null && !name(s).equals(want) && !(want.equals("dirt") && name(s).equals("grass_block")) && !(name(s) + "_powder").equals(want)) {
                wrongKinds.merge(name(s), 1, Integer::sum);
                if (wrong.size() < 20) wrong.add(name(s) + " @ " + q.toShortString());
            }
        }
        r.add("left_kinds", counts(leftKinds));
        r.add("left_places", left);
        r.add("wrong_kinds", counts(wrongKinds));
        r.add("wrong_places", wrong);
        r.addProperty("stuck_s", stuck.values().stream().mapToInt(v -> v).max().orElse(0) / 20);
        r.add("stuck_bots", strings(stuckAt.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList()));
        r.addProperty("job_reason", job(server) == null ? null : job(server).statusReason);
        if (before == null) return;
        // per column the gravel and sand that is new there
        Map<Long, List<String>> fallen = new HashMap<>();
        int i = 0, damaged = 0, placed = 0, fell = 0;
        JsonArray damagedAt = new JsonArray(), placedAt = new JsonArray();
        for (int x = watch[0]; x <= watch[3]; x++) for (int z = watch[2]; z <= watch[5]; z++) fallen.put(column(x, z), new ArrayList<>());
        for (int x = watch[0]; x <= watch[3]; x++) for (int y = watch[1]; y <= watch[4]; y++) for (int z = watch[2]; z <= watch[5]; z++) {
            BlockState was = palette.get(before[i++]), is = level.getBlockState(q.set(x, y, z));
            if (was == is || fillSet.contains(q.asLong())) continue;
            boolean solidWas = solid(level, q, was), solidIs = solid(level, q, is);
            // (a lily pad goes with the water under it)
            if (solidWas && !solidIs && !name(was).equals("lily_pad")) {
                // (gravel that hung in the water comes down when a block beside it changes: from here to lower in the column)
                List<String> down = fallen.get(column(x, z));
                if (was.getBlock() instanceof net.minecraft.world.level.block.FallingBlock && down.remove(name(was))) {
                    continue;
                }
                damaged++;
                if (damagedAt.size() < 20) damagedAt.add(name(was) + " -> " + name(is) + " @ " + q.toShortString());
            } else if (!solidWas && solidIs) {
                // (a bank may be higher than what is watched. The bots have none of it: what they lay is the job's own block)
                if (is.getBlock() instanceof net.minecraft.world.level.block.FallingBlock && !name(is).equals(want)) {
                    fell++;
                    fallen.get(column(x, z)).add(name(is));
                    continue;
                }
                // (gravel came down and a cave lay open: filled like the rest)
                if (name(is).equals(want) && fluid(was).equals("water") && inArea(x, y, z)) continue;
                placed++;
                if (placedAt.size() < 20) placedAt.add(name(was) + " -> " + name(is) + " @ " + q.toShortString());
            }
        }
        r.addProperty("fell", fell);
        r.addProperty("damaged", damaged);
        r.add("damaged_places", damagedAt);
        r.addProperty("placed_outside", placed);
        r.add("placed_outside_places", placedAt);
    }

    private FleetJob job(MinecraftServer server) {
        FleetServerMod mod = FleetServerMod.instance();
        return mod == null || mod.manager() == null ? null : mod.manager().jobsView().get(jobId);
    }

    /** The chests of the case are full again: {@code stock} is a list of {at: [x, y, z], item} or {at, items: [...]}, whose items share the slots. */
    private void stock(MinecraftServer server) {
        if (!c.has("stock")) return;
        for (JsonElement e : c.getAsJsonArray("stock")) {
            JsonObject o = e.getAsJsonObject();
            JsonArray a = o.getAsJsonArray("at");
            BlockPos at = new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
            if (!(server.overworld().getBlockEntity(at) instanceof net.minecraft.world.Container box)) continue;
            List<net.minecraft.world.item.Item> items = new ArrayList<>();
            if (o.has("items")) for (JsonElement i : o.getAsJsonArray("items")) items.add(item(i.getAsString()));
            else items.add(item(o.get("item").getAsString()));
            for (int i = 0; i < box.getContainerSize(); i++) {
                var item = items.get(i % items.size());
                var in = box.getItem(i);
                // (a builder changes its empty buckets and left-over blocks for what it takes: those slots never filled up again)
                if (in.isEmpty() || in.is(item) && in.getCount() < in.getMaxStackSize() || build() && !in.is(item)) {
                    box.setItem(i, new net.minecraft.world.item.ItemStack(item, item.getDefaultMaxStackSize()));
                }
            }
        }
    }

    private static net.minecraft.world.item.Item item(String id) {
        return BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(id));
    }

    /** A schematic build: {@code build} makes {@code left} count empty cells. */
    private boolean build() {
        return c != null && c.has("build");
    }

    private boolean tunnel() {
        return c != null && c.has("tunnel");
    }

    /** A block a bot dug in a tunnel case: outside the work (not one it placed, no plant), or in it but from over its roof. */
    private void dug(net.minecraft.world.entity.player.Player player, BlockPos pos, BlockState state) {
        String who = player.getGameProfile().name();
        int[] s = still.get(who);
        if (s != null) s[3] = caseTicks;
        BlockPos feet = player.blockPosition();
        if (inWork(pos.getX(), pos.getY(), pos.getZ())) {
            Integer top = workTop.get(column(feet.getX(), feet.getZ()));
            if (!c.has("open") && top != null && feet.getY() > top) {
                dugFromAboveCount++;
                if (dugFromAbove.size() < 10) dugFromAbove.add(who + " @ " + pos.toShortString() + " from " + feet.toShortString());
            }
        } else if (!filled.contains(pos.asLong()) && stoodBefore(pos) && !state.canBeReplaced() && !state.getCollisionShape(player.level(), pos).isEmpty()) {
            dugOutsideCount++;
            if (dugOutside.size() < 20) dugOutside.add(who + " " + name(state) + " @ " + pos.toShortString() + " from " + feet.toShortString() + " t" + caseTicks);
        }
    }

    private final java.util.Set<Long> filled = new java.util.HashSet<>();

    /** Something stood there when the job began (else it is a block a bot placed, or one that fell there). */
    private boolean stoodBefore(BlockPos p) {
        if (before == null || p.getX() < watch[0] || p.getX() > watch[3] || p.getY() < watch[1] || p.getY() > watch[4]
                || p.getZ() < watch[2] || p.getZ() > watch[5]) return true;
        int h = watch[4] - watch[1] + 1, d = watch[5] - watch[2] + 1;
        BlockState s = palette.get(before[((p.getX() - watch[0]) * h + p.getY() - watch[1]) * d + p.getZ() - watch[2]]);
        return !s.isAir() && !s.canBeReplaced();
    }

    private static long column(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private void workCells(net.minecraft.server.level.ServerLevel level) {
        workCells.clear();
        workTop.clear();
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            for (int x = b[0]; x <= b[3]; x++) for (int z = b[2]; z <= b[5]; z++) {
                workTop.merge(column(x, z), b[4], Math::max);
                for (int y = b[1]; y <= b[4]; y++) workCells.add(BlockPos.asLong(x, y, z));
            }
        }
        // (no roof over it, as where a tunnel comes out of a slope: digging down there breaks through nothing)
        workTop.entrySet().removeIf(t -> level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                (int) (t.getKey() >> 32), t.getKey().intValue()) <= t.getValue() + 1);
    }

    /** How long each bot with a lease has neither moved two blocks nor dug one. */
    private void watchBots(MinecraftServer server, FleetManager fm) {
        for (BotRecord b : fm.botsView()) {
            ServerPlayer p = server.getPlayerList().getPlayerByName(b.name);
            if (p == null) continue;
            BlockPos at = p.blockPosition();
            int[] s = still.get(b.name);
            if (s == null || !b.online || b.activeChunkKey == null || at.distManhattan(new BlockPos(s[0], s[1], s[2])) >= 2) {
                still.put(b.name, new int[]{at.getX(), at.getY(), at.getZ(), caseTicks});
                continue;
            }
            int t = caseTicks - s[3];
            if (t > stuck.getOrDefault(b.name, 0)) {
                stuck.put(b.name, t);
                if (t >= 600) stuckAt.put(b.name, t / 20 + " s @ " + at.toShortString() + " " + b.activeChunkKey);
            }
        }
    }

    /** Floor cells of the work where a monster could spawn: room for one, no block light, and no open sky over it. */
    private void dark(MinecraftServer server, JsonObject r) {
        ServerLevel level = server.overworld();
        int n = 0, floor = 0;
        JsonArray places = new JsonArray();
        for (long k : workCells) {
            BlockPos q = BlockPos.of(k);
            if (!level.getBlockState(q.below()).isFaceSturdy(level, q.below(), net.minecraft.core.Direction.UP)) continue;
            if (!level.getBlockState(q).getCollisionShape(level, q).isEmpty() || !level.getBlockState(q.above()).getCollisionShape(level, q.above()).isEmpty()) continue;
            if (level.canSeeSky(q)) continue;
            floor++;
            if (level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, q) > 0) continue;
            n++;
            if (places.size() < 10) places.add(q.toShortString());
        }
        r.addProperty("dark", n);
        r.addProperty("floor", floor);
        r.add("dark_places", places);
    }

    /** In the boxes of the task, whatever is there. */
    private boolean inArea(int x, int y, int z) {
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            if (x >= b[0] && x <= b[3] && y >= b[1] && y <= b[4] && z >= b[2] && z <= b[5]) return true;
        }
        return false;
    }

    private boolean inWork(int x, int y, int z) {
        if (tunnel()) return workCells.contains(BlockPos.asLong(x, y, z));
        if (fill()) return fillSet.contains(BlockPos.asLong(x, y, z));
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            if (x >= b[0] && x <= b[3] && y >= b[1] && y <= b[4] && z >= b[2] && z <= b[5]) return true;
        }
        return false;
    }

    /** Blocks of the work boxes still standing (with {@code build}: cells still empty). */
    private int left(MinecraftServer server) {
        ServerLevel level = server.overworld();
        if (fill()) {
            look(level, LOOK);
            return fillOpenCount;
        }
        boolean build = c.has("build");
        int n = 0;
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        if (tunnel()) {
            for (long k : workCells) {
                BlockState s = level.getBlockState(q.set(k));
                if (!s.isAir() && !name(s).endsWith("torch")) n++;
            }
            return n;
        }
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                if (level.getBlockState(q.set(x, y, z)).isAir() == build) n++;
            }
        }
        return n;
    }

    private int mobsLeft(MinecraftServer server) {
        int n = 0;
        for (Entity e : server.overworld().getAllEntities()) if (e.isAlive() && e.entityTags().contains("exp")) n++;
        return n;
    }

    private int workers(FleetManager fm) {
        int n = 0;
        for (BotRecord b : fm.botsView()) if (b.online && b.mode != ClientMode.EDITOR) n++;
        return n;
    }

    private void tick(MinecraftServer server) {
        FleetServerMod mod = FleetServerMod.instance();
        FleetManager fm = mod != null ? mod.manager() : null;
        ticks++;
        if (finished || fm == null) return;
        if (index < 0) {
            if (ticks % 10 != 0) return;
            if (saved != null) {
                resume(server, fm);
                return;
            }
            if (workers(fm) < bots) return;
            // a paused job keeps the Engine's bots waiting between the cases (with none they leave)
            JsonObject idle = new JsonObject();
            idle.addProperty("id", "idle");
            fm.submitJob("idle", "idle", idle.toString(), "minecraft:overworld", new AssignmentPolicy(),
                    List.of(new ChunkSpec("idle/0,0", 0, 0, 0, 0)), List.of(), "Experiment").status = JobStatus.PAUSED;
            next(server);
            return;
        }
        if (jobId == null) {
            // the setup has settled, the bots have their items, and those who left the last case are back
            if (ticks < waitUntil || workers(fm) < bots && ticks < waitUntil + 1200) return;
            submit(server, fm);
            return;
        }
        caseTicks++;
        mspt.add(server.getAverageTickTimeNanos() / 1e6);
        long[] times = server.getTickTimesNanos();
        tickMs.add(times[Math.floorMod(server.getTickCount() - 1, times.length)] / 1e6);
        if (caseTicks % 100 == 0) {
            itemLooks++;
            for (var e : server.overworld().getAllEntities()) if (e instanceof net.minecraft.world.entity.item.ItemEntity) itemsSeen++;
        }
        if (caseTicks % 10 != 0) return;
        if (tunnel() || fill() || build()) watchBots(server, fm);
        if (caseTicks % 20 == 0) stock(server);
        int left = left(server);
        for (int pct : new int[]{50, 90, 99, 100}) {
            if (startLeft > 0 && left * 100L <= startLeft * (100L - pct)) reached.putIfAbsent("t" + pct + "_ms", (int) (System.currentTimeMillis() - startMs));
        }
        actions(server, left);
        FleetJob job = fm.jobsView().get(jobId);
        int over = 0;
        for (ChunkEntry ce : job.chunks.values()) if (ce.state == ChunkState.DONE || ce.state == ChunkState.FAILED) over++;
        // (a tunnel job checks its sections before it closes, and may open some again)
        if (over == job.chunks.size() && jobTicks == 0 && (!tunnel() && !fill() || job.status != JobStatus.ACTIVE)) {
            jobTicks = caseTicks;
            jobMs = System.currentTimeMillis() - startMs;
        }
        // mobs that keep away from the bots for 30 s are left alone ("mobs_left")
        boolean done = jobTicks > 0 && (!c.has("mobs") || acted.size() == actionCount()
                && (mobsLeft(server) == 0 || caseTicks > Math.max(jobTicks, lastContact) + 600));
        // (the light of the last torch spreads some ticks after it: read at once, lit cells counted as dark)
        if (tunnel() && done && caseTicks < jobTicks + 40) done = false;
        boolean timeout = caseTicks > 20 * c.get("seconds").getAsInt();
        if (done || timeout) finish(server, fm, job, left, done);
    }

    private int actionCount() {
        return c.has("actions") ? c.getAsJsonArray("actions").size() : 0;
    }

    private void actions(MinecraftServer server, int left) {
        for (int i = 0; i < actionCount(); i++) {
            JsonObject a = c.getAsJsonArray("actions").get(i).getAsJsonObject();
            if (acted.contains(i)) continue;
            boolean due = a.has("after") ? caseTicks >= 20 * a.get("after").getAsDouble()
                    : left <= startLeft * a.get("left").getAsDouble();
            if (!due) continue;
            acted.add(i);
            if (a.has("run")) for (JsonElement e : a.getAsJsonArray("run")) command(server, e.getAsString());
            if (a.has("kick")) {
                for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) p.connection.disconnect(Component.literal("experiment"));
            }
            if (a.has("do")) {
                save();
                LOG.info("EXP_DO {}", a.get("do").getAsString());
            }
        }
    }

    private void submit(MinecraftServer server, FleetManager fm) {
        List<ChunkSpec> sections = new ArrayList<>();
        for (JsonElement e : c.getAsJsonArray("sections")) {
            String[] at = e.getAsString().substring(e.getAsString().indexOf('/') + 1).split(",");
            int x = Integer.parseInt(at[0]), z = Integer.parseInt(at[1]);
            sections.add(new ChunkSpec(e.getAsString(), Math.floorDiv(x, 16), Math.floorDiv(z, 16), x + 8, z + 8));
        }
        var policy = new AssignmentPolicy();
        policy.maxBots = bots;
        stock(server);
        if (fill()) fillCells(server.overworld());
        else workCells(server.overworld());
        startLeft = left(server);
        snapshot(server);
        JsonObject project = c.getAsJsonObject("project");
        jobId = fm.submitJob(project.get("id").getAsString(), project.get("id").getAsString(), project.toString(),
                "minecraft:overworld", policy, sections, List.of(), "Experiment").jobId;
        startMs = System.currentTimeMillis();
        LOG.info("EXP_START {}", c.get("name").getAsString());
    }

    private short state(MinecraftServer server, BlockPos q) {
        BlockState s = server.overworld().getBlockState(q);
        Short i = paletteIndex.get(s);
        if (i == null) {
            i = (short) palette.size();
            palette.add(s);
            paletteIndex.put(s, i);
        }
        return i;
    }

    private void snapshot(MinecraftServer server) {
        watch = c.has("watch") ? box(c.get("watch")) : null;
        before = null;
        filled.clear();
        if (watch == null) return;
        before = new short[(watch[3] - watch[0] + 1) * (watch[4] - watch[1] + 1) * (watch[5] - watch[2] + 1)];
        int i = 0;
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int x = watch[0]; x <= watch[3]; x++) for (int y = watch[1]; y <= watch[4]; y++) for (int z = watch[2]; z <= watch[5]; z++) {
            before[i++] = state(server, q.set(x, y, z));
        }
    }

    private static String name(BlockState s) {
        Block b = s.getBlock();
        return BuiltInRegistries.BLOCK.getKey(b).getPath();
    }

    /** Blocks outside the work that are another block now: "old -> new" and how many, with a few places. */
    private void outside(MinecraftServer server, JsonObject r) {
        if (before == null) {
            r.add("outside_changed", JsonNull.INSTANCE);
            return;
        }
        Map<String, Integer> kinds = new TreeMap<>();
        JsonArray places = new JsonArray();
        int i = 0, n = 0;
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int x = watch[0]; x <= watch[3]; x++) for (int y = watch[1]; y <= watch[4]; y++) for (int z = watch[2]; z <= watch[5]; z++) {
            BlockState was = palette.get(before[i++]), is = server.overworld().getBlockState(q.set(x, y, z));
            if (was.getBlock() == is.getBlock() || inWork(x, y, z)) continue;
            n++;
            String what = name(was) + " -> " + name(is);
            kinds.merge(what, 1, Integer::sum);
            if (places.size() < 10) places.add(what + " @ " + x + " " + y + " " + z);
        }
        r.addProperty("outside_changed", n);
        r.add("outside_kinds", counts(kinds));
        r.add("outside_places", places);
    }

    private static JsonArray strings(List<String> l) {
        JsonArray a = new JsonArray();
        l.forEach(a::add);
        return a;
    }

    private static JsonObject counts(Map<String, ? extends Number> m) {
        JsonObject o = new JsonObject();
        m.forEach(o::addProperty);
        return o;
    }

    private void finish(MinecraftServer server, FleetManager fm, FleetJob job, int left, boolean done) {
        if (fill()) {
            look(server.overworld(), Integer.MAX_VALUE);
            left = fillOpenCount;
        }
        JsonObject r = new JsonObject();
        r.addProperty("case", c.get("name").getAsString());
        r.addProperty("rep", c.get("rep").getAsInt());
        r.addProperty("bots", bots);
        r.addProperty("ended", done ? "done" : "timeout");
        r.addProperty("start_ms", startMs);
        r.addProperty("end_ms", System.currentTimeMillis());
        r.addProperty("ticks", caseTicks);
        // the clock, not ticks: an overloaded server has fewer of those (64 bots in "54 s" took four minutes)
        r.addProperty("job_ms", jobTicks == 0 ? null : jobMs);
        r.addProperty("work", startLeft);
        r.addProperty("left", left);
        for (String k : List.of("t50_ms", "t90_ms", "t99_ms", "t100_ms")) r.addProperty(k, reached.get(k));
        int leases = 0;
        JsonArray bad = new JsonArray();
        for (ChunkEntry ce : job.chunks.values()) {
            leases += ce.leaseEpoch;
            if (ce.state != ChunkState.DONE) bad.add(ce.chunkKey + "=" + ce.state + " (" + ce.reason + ")");
        }
        r.addProperty("sections", job.chunks.size());
        r.addProperty("leases", leases);
        r.add("sections_not_done", bad);
        JsonArray checks = new JsonArray();
        if (c.has("checks")) for (JsonElement e : c.getAsJsonArray("checks")) if (!holds(server, e.getAsString())) checks.add(e.getAsString());
        r.add("failed_checks", checks);
        JsonArray d = new JsonArray();
        deaths.forEach(d::add);
        r.add("deaths", d);
        r.add("health_lost", counts(healthLost));
        r.add("mob_deaths", counts(mobDeaths));
        r.addProperty("mobs_left", mobsLeft(server));
        r.addProperty("friendly_hits", friendlyHits);
        r.addProperty("broken_inside", brokenInside);
        r.addProperty("broken_outside", brokenOutside);
        if (fill()) fillResult(server, r);
        else outside(server, r);
        if (build()) {
            r.addProperty("stuck_s", stuck.values().stream().mapToInt(v -> v).max().orElse(0) / 20);
            r.add("stuck_bots", strings(stuckAt.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList()));
            r.addProperty("job_reason", job.statusReason);
            // what each section said at its end, also a finished one: "built, 3 cell(s) no bot can place"
            JsonArray said = new JsonArray();
            for (ChunkEntry ce : job.chunks.values()) if (ce.reason != null && !ce.reason.isBlank()) said.add(ce.chunkKey + "=" + ce.state + " (" + ce.reason + ")");
            r.add("sections_said", said);
        }
        if (tunnel()) {
            r.addProperty("dug_outside", dugOutsideCount);
            r.add("dug_outside_places", strings(dugOutside));
            r.addProperty("dug_from_above", dugFromAboveCount);
            r.add("dug_from_above_places", strings(dugFromAbove));
            r.addProperty("stuck_s", stuck.values().stream().mapToInt(v -> v).max().orElse(0) / 20);
            r.add("stuck_bots", strings(stuckAt.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList()));
            r.addProperty("job_reason", job.statusReason);
            r.addProperty("tunnel_note", job.tunnelNote);
            r.addProperty("job_status", String.valueOf(job.status));
            JsonArray keys = new JsonArray();
            job.chunks.keySet().stream().limit(6).forEach(keys::add);
            r.add("first_sections", keys);
            dark(server, r);
        }
        List<Double> sorted = mspt.stream().sorted().toList();
        r.addProperty("mspt_mean", round(mspt.stream().mapToDouble(v -> v).average().orElse(0)));
        r.addProperty("mspt_p95", sorted.isEmpty() ? null : round(sorted.get((int) (sorted.size() * 0.95))));
        List<Double> single = tickMs.stream().sorted().toList();
        r.addProperty("tick_mean", round(tickMs.stream().mapToDouble(v -> v).average().orElse(0)));
        r.addProperty("tick_p95", single.isEmpty() ? null : round(single.get((int) (single.size() * 0.95))));
        r.addProperty("items_mean", itemLooks == 0 ? 0 : itemsSeen / itemLooks);
        JsonArray f = new JsonArray();
        failedCommands.forEach(f::add);
        r.add("failed_commands", f);
        LOG.info("EXP_RESULT {}", r);
        if (!job.status.ended()) fm.cancelJob(jobId);
        next(server);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private void clear() {
        jobId = null;
        caseTicks = jobTicks = lastContact = brokenInside = brokenOutside = friendlyHits = 0;
        dugOutsideCount = dugFromAboveCount = 0;
        dugOutside.clear();
        dugFromAbove.clear();
        still.clear();
        stuck.clear();
        stuckAt.clear();
        acted.clear();
        reached.clear();
        healthLost.clear();
        mobDeaths.clear();
        deaths.clear();
        mspt.clear();
        tickMs.clear();
        itemsSeen = itemLooks = 0;
        failedCommands.clear();
    }

    private void next(MinecraftServer server) {
        clear();
        try {
            Files.deleteIfExists(STATE);
        } catch (Exception e) {
            LOG.warn("{}", e.toString());
        }
        if (++index >= cases.size()) {
            finished = true;
            LOG.info("EXP_END");
            return;
        }
        c = cases.get(index).getAsJsonObject();
        for (JsonElement e : c.getAsJsonArray("setup")) command(server, e.getAsString());
        for (ServerPlayer p : server.getPlayerList().getPlayers()) p.getFoodData().setFoodLevel(20);
        waitUntil = ticks + 80;
    }

    /** What a restart of this server must not lose. The world compare starts again at the restart. */
    private void save() {
        JsonObject o = new JsonObject();
        o.addProperty("index", index);
        o.addProperty("job", jobId);
        o.addProperty("start_ms", startMs);
        o.addProperty("ticks", caseTicks);
        o.addProperty("start_left", startLeft);
        if (fill()) {
            JsonArray cells = new JsonArray();
            for (long k : fillCells) cells.add(k);
            o.add("fill_cells", cells);
        }
        o.addProperty("inside", brokenInside);
        o.addProperty("outside", brokenOutside);
        JsonArray a = new JsonArray();
        acted.forEach(a::add);
        o.add("acted", a);
        o.add("reached", counts(reached));
        try {
            Files.writeString(STATE, o.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.error("cannot save the state: {}", e.toString());
        }
    }

    private void resume(MinecraftServer server, FleetManager fm) {
        JsonObject o = saved;
        saved = null;
        index = o.get("index").getAsInt();
        c = cases.get(index).getAsJsonObject();
        clear();
        jobId = o.get("job").getAsString();
        startMs = o.get("start_ms").getAsLong();
        caseTicks = o.get("ticks").getAsInt();
        if (fill()) {
            fillSet.clear();
            for (JsonElement e : o.getAsJsonArray("fill_cells")) fillSet.add(e.getAsLong());
            setFillCells();
        } else {
            workCells(server.overworld());
        }
        startLeft = o.get("start_left").getAsInt();
        brokenInside = o.get("inside").getAsInt();
        brokenOutside = o.get("outside").getAsInt();
        for (JsonElement e : o.getAsJsonArray("acted")) acted.add(e.getAsInt());
        for (var e : o.getAsJsonObject("reached").entrySet()) reached.put(e.getKey(), e.getValue().getAsInt());
        if (!fm.jobsView().containsKey(jobId)) {
            LOG.error("EXP_LOST the job {} did not survive the restart", jobId);
            next(server);
            return;
        }
        snapshot(server);
        LOG.info("EXP_RESUME {}", c.get("name").getAsString());
    }
}

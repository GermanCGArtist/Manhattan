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
 * tagged "exp" to die. The result is one EXP_RESULT line. Where the server restarts in the middle of a case, the case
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
            if (inWork(pos.getX(), pos.getY(), pos.getZ())) brokenInside++;
            else brokenOutside++;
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

    private boolean inWork(int x, int y, int z) {
        for (JsonElement e : c.getAsJsonArray("work")) {
            int[] b = box(e);
            if (x >= b[0] && x <= b[3] && y >= b[1] && y <= b[4] && z >= b[2] && z <= b[5]) return true;
        }
        return false;
    }

    /** Blocks of the work boxes still standing (with {@code build}: cells still empty). */
    private int left(MinecraftServer server) {
        ServerLevel level = server.overworld();
        boolean build = c.has("build");
        int n = 0;
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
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
        int left = left(server);
        for (int pct : new int[]{50, 90, 99, 100}) {
            if (startLeft > 0 && left * 100L <= startLeft * (100L - pct)) reached.putIfAbsent("t" + pct + "_ms", (int) (System.currentTimeMillis() - startMs));
        }
        actions(server, left);
        FleetJob job = fm.jobsView().get(jobId);
        int over = 0;
        for (ChunkEntry ce : job.chunks.values()) if (ce.state == ChunkState.DONE || ce.state == ChunkState.FAILED) over++;
        if (over == job.chunks.size() && jobTicks == 0) {
            jobTicks = caseTicks;
            jobMs = System.currentTimeMillis() - startMs;
        }
        // mobs that keep away from the bots for 30 s are left alone ("mobs_left")
        boolean done = jobTicks > 0 && (!c.has("mobs") || acted.size() == actionCount()
                && (mobsLeft(server) == 0 || caseTicks > Math.max(jobTicks, lastContact) + 600));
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

    private static JsonObject counts(Map<String, ? extends Number> m) {
        JsonObject o = new JsonObject();
        m.forEach(o::addProperty);
        return o;
    }

    private void finish(MinecraftServer server, FleetManager fm, FleetJob job, int left, boolean done) {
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
        outside(server, r);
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

package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.server.FleetManager;
import dev.manhattan.fleet.server.FleetModels.*;
import dev.manhattan.fleet.server.FleetServerMod;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Test-only server half of the server-side test suite (tests/suite/server_run.py). Inert unless
 * {@code server.properties} names a batch file in {@code manhattan-suite-batch}.
 *
 * <p>The batch splits one flat world into slots (tests/suite/server_cases.py shifts every case into its slot). Each
 * slot has one bot (a Manhattan Engine worker) and a queue of cases. Per case: run its setup with the slot's bot as
 * {@code @p}, submit its box as a Fleet CLEAR_AREA job pinned to that bot, wait until the job ends or the case's
 * limit passes, check the world on the server (the same checks as the client suite's SuiteCase) and log one
 * {@code SUITE_RESULT} line (also appended to {@code suite-results.jsonl}). A paused job keeps the workers from
 * deciding the fleet is done between cases; it is cancelled when every slot is through.
 */
public final class SuiteServerBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-suite");
    /** Ticks between the setup and the job (lets falling blocks land and the bot see the new blocks). */
    private static final int SETTLE_TICKS = 40;
    /** Ticks between the job's end and the checks (the last break packets reach the world). */
    private static final int CHECK_DELAY_TICKS = 30;
    /** Ticks to wait for every bot to join and register before starting anyway. */
    private static final int JOIN_WAIT_TICKS = 20 * 180;
    /** Ticks a case waits for its bot to come back (the runner restarts a dead Engine) before it fails. */
    private static final int OFFLINE_WAIT_TICKS = 20 * 120;

    private enum Phase { WAIT_BOT, SETTLE, RUNNING, CHECK_WAIT, IDLE }

    private static final class Slot {
        final String bot;
        final ArrayDeque<JsonObject> queue = new ArrayDeque<>();
        Phase phase = Phase.WAIT_BOT;
        JsonObject current;
        int phaseTick;
        String jobId;
        long startMs;
        long endMs;
        String scriptEnd = "";
        int deaths;
        int offlineSince = -1;
        boolean droppedMidCase;

        Slot(String bot) {
            this.bot = bot;
        }
    }

    private Path batchPath;
    private final List<Slot> slots = new ArrayList<>();
    private final Map<String, Slot> byBot = new HashMap<>();
    private int ticks;
    private boolean started;
    private boolean finished;
    private String keepaliveJob;
    private int total;
    private int doneCount;
    private boolean night;

    @Override
    public void onInitialize() {
        String p = readProperty("manhattan-suite-batch");
        if (p == null || p.isBlank()) return;
        batchPath = Path.of(p.trim());
        try (Reader r = Files.newBufferedReader(batchPath, StandardCharsets.UTF_8)) {
            JsonObject b = JsonParser.parseReader(r).getAsJsonObject();
            night = b.has("night") && b.get("night").getAsBoolean();
            for (JsonElement se : b.getAsJsonArray("slots")) {
                JsonObject so = se.getAsJsonObject();
                Slot s = new Slot(so.get("bot").getAsString());
                for (JsonElement ce : so.getAsJsonArray("cases")) s.queue.add(ce.getAsJsonObject());
                total += s.queue.size();
                slots.add(s);
                byBot.put(s.bot.toLowerCase(Locale.ROOT), s);
            }
        } catch (Exception e) {
            LOG.error("[Suite] cannot read batch {}: {}", batchPath, e.toString());
            slots.clear();
            return;
        }
        LOG.info("[Suite] batch {}: {} slots, {} cases", batchPath, slots.size(), total);
        ServerLifecycleEvents.SERVER_STARTED.register(this::setUpWorld);
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer sp) {
                Slot s = byBot.get(sp.getGameProfile().name().toLowerCase(Locale.ROOT));
                if (s != null && s.current != null) s.deaths++;
            }
        });
    }

    private static String readProperty(String key) {
        Path props = Path.of("server.properties");
        if (!Files.exists(props)) return null;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(props, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            return null;
        }
        return p.getProperty(key);
    }

    private static void run(MinecraftServer server, String cmd) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    private void setUpWorld(MinecraftServer server) {
        GameRules gr = server.getGameRules();
        gr.set(GameRules.SPAWN_MOBS, false, server);
        gr.set(GameRules.ADVANCE_TIME, false, server);
        gr.set(GameRules.ADVANCE_WEATHER, false, server);
        run(server, "difficulty easy");
        run(server, "tick rate 20");
        run(server, "weather clear");
        run(server, night ? "time set midnight" : "time set noon");
        Set<String> areas = new HashSet<>();
        for (Slot s : slots) {
            for (JsonObject c : s.queue) {
                JsonArray a = c.getAsJsonArray("area");
                String key = a.toString();
                if (areas.add(key)) {
                    run(server, String.format(Locale.ROOT, "forceload add %d %d %d %d",
                            a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt(), a.get(3).getAsInt()));
                }
            }
        }
        LOG.info("[Suite] world set up, {} slot areas force-loaded", areas.size());
    }

    private void onTick(MinecraftServer server) {
        if (slots.isEmpty() || finished) return;
        ++ticks;
        FleetServerMod mod = FleetServerMod.instance();
        FleetManager fm = mod != null ? mod.manager() : null;
        if (fm == null) return;
        if (!started) {
            if (ticks % 20 != 0) return;
            int ready = 0;
            for (Slot s : slots) if (registered(fm, s.bot) && server.getPlayerList().getPlayerByName(s.bot) != null) ready++;
            if (ready < slots.size() && ticks < JOIN_WAIT_TICKS) return;
            LOG.info("[Suite] {} of {} bots ready after {} s, starting", ready, slots.size(), ticks / 20);
            keepaliveJob = submitKeepalive(fm);
            started = true;
        }
        int idle = 0;
        for (Slot s : slots) {
            step(server, fm, s);
            if (s.phase == Phase.IDLE) idle++;
        }
        if (idle == slots.size()) {
            if (keepaliveJob != null) fm.cancelJob(keepaliveJob);
            finished = true;
            LOG.info("[Suite] batch done: {} cases", doneCount);
            System.out.println("SUITE_BATCH_DONE cases=" + doneCount);
        }
    }

    private static boolean registered(FleetManager fm, String name) {
        for (BotRecord b : fm.botsView()) {
            if (b.online && name.equalsIgnoreCase(b.name) && (b.mode == ClientMode.WORKER || b.mode == ClientMode.BOTH)) return true;
        }
        return false;
    }

    private void step(MinecraftServer server, FleetManager fm, Slot s) {
        switch (s.phase) {
            case WAIT_BOT -> {
                if (s.queue.isEmpty()) {
                    s.phase = Phase.IDLE;
                    return;
                }
                if (server.getPlayerList().getPlayerByName(s.bot) == null || !registered(fm, s.bot)) {
                    if (s.offlineSince < 0) s.offlineSince = ticks;
                    if (ticks - s.offlineSince < OFFLINE_WAIT_TICKS) return;
                    s.current = s.queue.poll();
                    s.deaths = 0;
                    s.jobId = null;
                    s.offlineSince = -1;
                    result(server, s, "setup failed: bot " + s.bot + " is not online", false);
                    return;
                }
                s.offlineSince = -1;
                s.droppedMidCase = false;
                s.current = s.queue.poll();
                s.deaths = 0;
                s.jobId = null;
                s.scriptEnd = "";
                for (JsonElement e : s.current.getAsJsonArray("setup")) run(server, e.getAsString());
                s.phase = Phase.SETTLE;
                s.phaseTick = ticks;
            }
            case SETTLE -> {
                if (ticks - s.phaseTick < SETTLE_TICKS) return;
                s.jobId = submitCase(fm, s);
                s.startMs = System.currentTimeMillis();
                s.phase = Phase.RUNNING;
                s.phaseTick = ticks;
                LOG.info("[Suite] {} -> {} on {}", s.current.get("id").getAsString(), s.jobId, s.bot);
            }
            case RUNNING -> {
                if (server.getPlayerList().getPlayerByName(s.bot) == null) s.droppedMidCase = true;
                FleetJob j = fm.jobsView().get(s.jobId);
                int limit = 20 * s.current.get("limit_s").getAsInt();
                if (j != null && j.status.ended()) {
                    s.scriptEnd = j.status.name();
                } else if (ticks - s.phaseTick >= limit) {
                    s.scriptEnd = "timeout";
                    run(server, "fleet remove " + s.jobId + " " + s.bot);
                    fm.cancelJob(s.jobId);
                } else if (j == null) {
                    s.scriptEnd = "job vanished";
                } else {
                    return;
                }
                s.endMs = System.currentTimeMillis();
                if (j != null && !"DONE".equals(s.scriptEnd)) s.scriptEnd += " (" + chunkSummary(j) + ")";
                s.phase = Phase.CHECK_WAIT;
                s.phaseTick = ticks;
            }
            case CHECK_WAIT -> {
                if (ticks - s.phaseTick < CHECK_DELAY_TICKS) return;
                boolean scriptPass = "DONE".equals(s.scriptEnd);
                String reason = check(server, s);
                int maxDeaths = s.current.has("max_deaths") ? s.current.get("max_deaths").getAsInt() : 0;
                if (reason == null && s.deaths > maxDeaths) reason = "died " + s.deaths + " time(s)";
                if (!scriptPass) reason = "job " + s.scriptEnd + (reason == null ? "" : "; " + reason);
                // the Engine process died (or was killed) under the case: says nothing about the bot's skill
                if (s.droppedMidCase && !(reason == null && scriptPass)) reason = "setup failed: bot " + s.bot + " went offline mid-case; " + reason;
                result(server, s, reason, scriptPass);
            }
            case IDLE -> { }
        }
    }

    private String submitKeepalive(FleetManager fm) {
        var policy = new AssignmentPolicy();
        policy.mode = AssignmentMode.EXPLICIT;
        policy.maxBots = 1;
        String project = """
            {"version":1,"id":"suite_keepalive","name":"Suite keepalive","chunkSize":16,"chunkSizeY":0,
             "places":{"areas":{"none":[[0,-60,0,0,-60,0]]}},
             "tasks":[{"id":"clear","kind":"CLEAR_AREA","enabled":true,"label":"none","areaName":"none"}]}
            """;
        FleetJob j = fm.submitJob("suite_keepalive", "Suite keepalive", project, "minecraft:overworld",
                policy, List.of(new ChunkSpec("clear/0,0", 0, 0, 8, 8)), List.of(), "Suite");
        j.status = JobStatus.PAUSED;
        return j.jobId;
    }

    private String submitCase(FleetManager fm, Slot s) {
        JsonArray b = s.current.getAsJsonArray("box");
        int x0 = b.get(0).getAsInt(), y0 = b.get(1).getAsInt(), z0 = b.get(2).getAsInt();
        int x1 = b.get(3).getAsInt(), y1 = b.get(4).getAsInt(), z1 = b.get(5).getAsInt();
        var policy = new AssignmentPolicy();
        policy.mode = AssignmentMode.EXPLICIT;
        policy.explicitBots = new ArrayList<>(List.of(s.bot));
        policy.maxBots = 1;
        var sections = new ArrayList<ChunkSpec>();
        int cx = 0;
        for (int ax = x0; ax <= x1; ax += 16, cx++) {
            int cz = 0;
            for (int az = z0; az <= z1; az += 16, cz++) {
                sections.add(new ChunkSpec("clear/" + ax + "," + az, cx, cz, ax + 7, az + 7));
            }
        }
        String pid = "suite_" + s.bot;
        String project = String.format(Locale.ROOT, """
            {"version":1,"id":"%s","name":"%s","chunkSize":16,"chunkSizeY":0,
             "places":{"areas":{"box":[[%d,%d,%d,%d,%d,%d]]}},
             "tasks":[{"id":"clear","kind":"CLEAR_AREA","enabled":true,"label":"Case","areaName":"box"}]}
            """, pid, s.current.get("id").getAsString(), x0, y0, z0, x1, y1, z1);
        return fm.submitJob(pid, s.current.get("id").getAsString(), project, "minecraft:overworld",
                policy, sections, List.of(), "Suite").jobId;
    }

    private static String chunkSummary(FleetJob job) {
        int[] n = new int[ChunkState.values().length];
        for (ChunkEntry ce : job.chunks.values()) n[ce.state.ordinal()]++;
        StringBuilder sb = new StringBuilder();
        for (ChunkState st : ChunkState.values()) if (n[st.ordinal()] > 0) sb.append(st).append('=').append(n[st.ordinal()]).append(' ');
        return sb.toString().trim();
    }

    private void result(MinecraftServer server, Slot s, String reason, boolean scriptPass) {
        boolean pass = reason == null && scriptPass;
        long elapsed = s.jobId == null ? -1 : s.endMs - s.startMs;
        String id = s.current.get("id").getAsString();
        String line = "SUITE_RESULT id=" + id + " pass=" + pass + " script_pass=" + scriptPass
                + " checks=" + (reason == null ? "ok" : "failed") + " elapsed_ms=" + elapsed
                + " blocks_moved=-1 stuck_count=-1 interrupts_handled=-1 deaths=" + s.deaths
                + " reason=" + (reason == null ? "-" : reason.replace('\n', ' '));
        System.out.println(line);
        LOG.info("[Suite] {}", line);
        JsonObject r = new JsonObject();
        r.addProperty("id", id);
        r.addProperty("pass", pass);
        r.addProperty("script_pass", scriptPass);
        r.addProperty("checks", reason == null ? "ok" : "failed");
        r.addProperty("elapsed_ms", elapsed);
        r.addProperty("deaths", s.deaths);
        r.addProperty("reason", reason == null ? "-" : reason);
        r.addProperty("bot", s.bot);
        r.addProperty("job_end", s.scriptEnd);
        try (Writer w = Files.newBufferedWriter(Path.of("suite-results.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(r + "\n");
        } catch (IOException e) {
            LOG.error("[Suite] cannot write result: {}", e.toString());
        }
        doneCount++;
        if (doneCount % 10 == 0 || doneCount == total) LOG.info("[Suite] {}/{} cases done", doneCount, total);
        s.current = null;
        s.phase = Phase.WAIT_BOT;
    }

    // ---- checks (same meaning as src/ingame/.../SuiteCase.java, but on the slot's bot) ----

    private String check(MinecraftServer server, Slot s) {
        ServerLevel level = server.overworld();
        ServerPlayer p = server.getPlayerList().getPlayerByName(s.bot);
        for (JsonElement el : s.current.getAsJsonArray("checks")) {
            JsonObject c = el.getAsJsonObject();
            String type = c.get("type").getAsString();
            if (c.has("rel") && c.get("rel").getAsBoolean()) return "relative checks are not supported on the server";
            String r = switch (type) {
                case "blocks" -> blocks(level, c);
                case "dry" -> dry(level, c);
                case "block_list" -> blockList(level, c);
                case "player_near" -> playerNear(p, c);
                case "alive" -> p == null || !p.isAlive() ? "player is dead" : null;
                case "item_count" -> itemCount(p, c);
                case "container" -> container(level, c);
                default -> "unknown check " + type;
            };
            if (r != null) return (c.has("label") ? c.get("label").getAsString() + ": " : "") + r;
        }
        return null;
    }

    private static BlockPos pos(JsonObject c, String key) {
        JsonArray a = c.getAsJsonArray(key);
        return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    private static Set<String> ids(JsonObject c, String key) {
        Set<String> out = new HashSet<>();
        JsonElement e = c.get(key);
        if (e == null) return out;
        if (e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) out.add(norm(x.getAsString()));
        else out.add(norm(e.getAsString()));
        return out;
    }

    private static String norm(String id) {
        return id.contains(":") ? id : "minecraft:" + id;
    }

    private static String id(net.minecraft.world.level.block.state.BlockState st) {
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
    }

    private static String blocks(ServerLevel level, JsonObject c) {
        BlockPos a = pos(c, "from"), b = pos(c, "to");
        Set<String> is = ids(c, "is"), not = ids(c, "not");
        boolean skipWet = c.has("allow_wet_adjacent") && c.get("allow_wet_adjacent").getAsBoolean();
        int bad = 0, total = 0;
        String first = null;
        for (BlockPos q : BlockPos.betweenClosed(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))) {
            total++;
            String id = id(level.getBlockState(q));
            boolean ok = (is.isEmpty() || is.contains(id)) && !not.contains(id);
            if (!ok && skipWet && (touchesFluid(level, q) || !level.getFluidState(q).isEmpty())) ok = true;
            if (!ok) {
                bad++;
                if (first == null) first = q.getX() + "," + q.getY() + "," + q.getZ() + " " + id;
            }
        }
        int allowed = c.has("tolerance") ? c.get("tolerance").getAsInt() : 0;
        return bad > allowed ? bad + "/" + total + " cells wrong (first " + first + ")" : null;
    }

    private static boolean touchesFluid(ServerLevel level, BlockPos q) {
        for (Direction d : Direction.values()) if (!level.getFluidState(q.relative(d)).isEmpty()) return true;
        return false;
    }

    private static String dry(ServerLevel level, JsonObject c) {
        int wet = 0;
        String first = null;
        for (BlockPos q : BlockPos.betweenClosed(pos(c, "from"), pos(c, "to"))) {
            if (!level.getFluidState(q).isEmpty()) {
                wet++;
                if (first == null) first = q.getX() + "," + q.getY() + "," + q.getZ();
            }
        }
        return wet > 0 ? wet + " wet cells (first " + first + ")" : null;
    }

    private static String blockList(ServerLevel level, JsonObject c) {
        int bad = 0, total = 0;
        String first = null;
        for (JsonElement e : c.getAsJsonArray("cells")) {
            JsonArray a = e.getAsJsonArray();
            total++;
            String want = norm(a.get(3).getAsString());
            String got = id(level.getBlockState(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt())));
            if (!want.equals(got)) {
                bad++;
                if (first == null) first = a.get(0) + "," + a.get(1) + "," + a.get(2) + " want " + want + " got " + got;
            }
        }
        int allowed = c.has("tolerance") ? c.get("tolerance").getAsInt() : 0;
        return bad > allowed ? bad + "/" + total + " cells wrong (first " + first + ")" : null;
    }

    private static String playerNear(ServerPlayer p, JsonObject c) {
        if (p == null) return "no player";
        BlockPos a = pos(c, "pos");
        double r = c.has("radius") ? c.get("radius").getAsDouble() : 1.5;
        double dx = p.getX() - (a.getX() + 0.5), dz = p.getZ() - (a.getZ() + 0.5), dy = p.getY() - a.getY();
        boolean ignoreY = c.has("ignore_y") && c.get("ignore_y").getAsBoolean();
        double d = Math.sqrt(dx * dx + dz * dz + (ignoreY ? 0 : dy * dy));
        return d > r ? String.format(Locale.ROOT, "player %.1f blocks from target", d) : null;
    }

    private static String itemCount(ServerPlayer p, JsonObject c) {
        if (p == null) return "no player";
        String item = norm(c.get("item").getAsString());
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) n += count(inv.getItem(i), item);
        return countCheck(item + " in inventory", n, c);
    }

    private static String container(ServerLevel level, JsonObject c) {
        BlockEntity be = level.getBlockEntity(pos(c, "pos"));
        if (!(be instanceof Container box)) return "no container at " + c.get("pos");
        String item = norm(c.get("item").getAsString());
        int n = 0;
        for (int i = 0; i < box.getContainerSize(); i++) n += count(box.getItem(i), item);
        return countCheck(item + " in container", n, c);
    }

    private static int count(ItemStack st, String item) {
        return !st.isEmpty() && BuiltInRegistries.ITEM.getKey(st.getItem()).toString().equals(item) ? st.getCount() : 0;
    }

    private static String countCheck(String what, int n, JsonObject c) {
        if (c.has("min") && n < c.get("min").getAsInt()) return what + " " + n + " < " + c.get("min").getAsInt();
        if (c.has("max") && n > c.get("max").getAsInt()) return what + " " + n + " > " + c.get("max").getAsInt();
        return null;
    }
}

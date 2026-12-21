package dev.manhattan.fleet.bench;

import com.google.gson.Gson;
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
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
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
 * <p>The batch splits one world into slots (tests/suite/server_cases.py shifts every case into its slot). Each slot
 * has one bot (a Manhattan Engine worker) and a queue of cases. Per case: reset the bot, run the case's setup with the
 * bot as {@code @p}, turn its script into Engine suite steps ({@link SuiteServerBridge#translateScript}) and send them
 * on {@code manhattan:suite}, wait for the bot's {@code suite_done} or the case's limit, check the world on the server
 * (the same checks as the client suite's SuiteCase) and log one {@code SUITE_RESULT} line (also appended to
 * {@code suite-results.jsonl}). Every slot runs at the same time; when all are through the bots get
 * {@code suite_exit}.
 */
public final class SlotSuiteBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-suite");
    private static final Gson GSON = new Gson();
    /** Ticks between the setup and the script (lets falling blocks land and the bot see the new blocks). */
    private static final int SETTLE_TICKS = 40;
    /** Ticks between the script's end and the checks (the last block packets reach the world). */
    private static final int CHECK_DELAY_TICKS = 20;
    /** Ticks to wait for every bot to join and register before starting anyway. */
    private static final int JOIN_WAIT_TICKS = 20 * 180;
    /** Ticks between two terrain setups: suite:surface generates chunks on the server thread. */
    private static final int TERRAIN_SETUP_GAP_TICKS = 20;
    /** Ticks a case waits for its bot to come back (the Engine reconnects it) before it fails. */
    private static final int OFFLINE_WAIT_TICKS = 20 * 120;

    private enum Phase { WAIT_BOT, SETTLE, RUNNING, CHECK_WAIT, IDLE }

    private static final class Slot {
        final String bot;
        final ArrayDeque<JsonObject> queue = new ArrayDeque<>();
        Phase phase = Phase.WAIT_BOT;
        JsonObject current;
        String caseId = "";
        int phaseTick;
        long startMs;
        long endMs;
        BlockPos start = BlockPos.ZERO;
        String setupError;
        boolean started;
        /** The bot's suite_done for the current case, or null while it works. */
        JsonObject done;
        String scriptEnd = "";
        int deaths;
        int offlineSince = -1;
        boolean droppedMidCase;
        ServerPlayer player;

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
    private int total;
    private int doneCount;
    private boolean night;
    private int lastTerrainSetup = -TERRAIN_SETUP_GAP_TICKS;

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
        PayloadTypeRegistry.serverboundPlay().register(SuitePayload.TYPE, SuitePayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SuitePayload.TYPE, SuitePayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(SuitePayload.TYPE, (payload, context) -> {
            String name = context.player().getGameProfile().name();
            String raw = payload.json();
            context.server().execute(() -> onSuiteMessage(name, raw));
        });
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
        // The client suite runs on an integrated server, whose owner skips the "moved too quickly" check. Here a
        // server that falls behind would snap every walking bot back to where its tick started.
        gr.set(GameRules.PLAYER_MOVEMENT_CHECK, false, server);
        run(server, "difficulty easy");
        run(server, "tick rate 20");
        run(server, "weather clear");
        run(server, night ? "time set midnight" : "time set noon");
        Set<String> areas = new HashSet<>();
        for (Slot s : slots) {
            for (JsonObject c : s.queue) {
                if (c.has("terrain") && c.get("terrain").getAsBoolean()) continue;  // suite:surface loads its own
                JsonArray a = c.getAsJsonArray("area");
                if (areas.add(a.toString())) {
                    run(server, String.format(Locale.ROOT, "forceload add %d %d %d %d",
                            a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt(), a.get(3).getAsInt()));
                }
            }
        }
        // Find every terrain case's ground now, before the bots join: the search generates chunks on the server
        // thread, and done between running cases it froze them for up to 7 minutes.
        int found = 0;
        for (Slot s : slots) {
            for (JsonObject c : s.queue) {
                for (JsonElement e : c.getAsJsonArray("setup")) {
                    if (!e.getAsString().startsWith("suite:surface ")) continue;
                    try {
                        SuiteServerBridge.findSurface(server, e.getAsString().substring(14).trim().split("\\s+"));
                        found++;
                    } catch (IllegalStateException x) {
                        LOG.warn("[Suite] {}: {}", c.get("id").getAsString(), x.getMessage());   // the case reports it
                    }
                }
            }
        }
        LOG.info("[Suite] world set up, {} slot areas force-loaded, {} terrain spots found", areas.size(), found);
    }

    private void onSuiteMessage(String bot, String raw) {
        Slot s = byBot.get(bot.toLowerCase(Locale.ROOT));
        if (s == null || s.phase != Phase.RUNNING) return;
        try {
            JsonObject msg = JsonParser.parseString(raw).getAsJsonObject();
            if (!"suite_done".equals(msg.has("type") ? msg.get("type").getAsString() : "")) return;
            if (!s.caseId.equals(msg.has("caseId") ? msg.get("caseId").getAsString() : "")) return;
            s.done = msg;
        } catch (Exception e) {
            LOG.warn("[Suite] bad suite message from {}: {}", bot, e.toString());
        }
    }

    private static void send(ServerPlayer p, JsonObject msg) {
        if (p != null) ServerPlayNetworking.send(p, new SuitePayload(GSON.toJson(msg)));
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
            for (Slot s : slots) if (online(server, fm, s.bot)) ready++;
            if (ready < slots.size() && ticks < JOIN_WAIT_TICKS) return;
            LOG.info("[Suite] {} of {} bots ready after {} s, starting", ready, slots.size(), ticks / 20);
            started = true;
        }
        int idle = 0;
        for (Slot s : slots) {
            step(server, fm, s);
            if (s.phase == Phase.IDLE) idle++;
        }
        if (idle == slots.size()) {
            JsonObject exit = new JsonObject();
            exit.addProperty("type", "suite_exit");
            for (Slot s : slots) send(server.getPlayerList().getPlayerByName(s.bot), exit);
            finished = true;
            LOG.info("[Suite] batch done: {} cases", doneCount);
            System.out.println("SUITE_BATCH_DONE cases=" + doneCount);
        }
    }

    /** In the world and welcomed by Fleet (the Engine only ticks its steps after Fleet's welcome). */
    private static boolean online(MinecraftServer server, FleetManager fm, String name) {
        if (server.getPlayerList().getPlayerByName(name) == null) return false;
        for (BotRecord b : fm.botsView()) {
            if (b.online && name.equalsIgnoreCase(b.name) && (b.mode == ClientMode.WORKER || b.mode == ClientMode.BOTH)) return true;
        }
        return false;
    }

    private void step(MinecraftServer server, FleetManager fm, Slot s) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(s.bot);
        s.player = p;
        switch (s.phase) {
            case WAIT_BOT -> {
                if (s.queue.isEmpty()) {
                    s.phase = Phase.IDLE;
                    return;
                }
                if (!online(server, fm, s.bot)) {
                    if (s.offlineSince < 0) s.offlineSince = ticks;
                    if (ticks - s.offlineSince < OFFLINE_WAIT_TICKS) return;
                    begin(s);
                    s.offlineSince = -1;
                    result(s, "setup failed: bot " + s.bot + " is not online", false);
                    return;
                }
                s.offlineSince = -1;
                JsonObject next = s.queue.peek();
                if (next.has("terrain") && next.get("terrain").getAsBoolean()) {
                    // one terrain setup at a time: many at once stall the tick until the watchdog stops the server
                    if (ticks - lastTerrainSetup < TERRAIN_SETUP_GAP_TICKS) return;
                    lastTerrainSetup = ticks;
                }
                begin(s);
                try {
                    p.setHealth(p.getMaxHealth());
                    p.getFoodData().setFoodLevel(20);
                    p.getFoodData().setSaturation(5f);
                    p.setAirSupply(p.getMaxAirSupply());
                    p.clearFire();
                    for (JsonElement e : s.current.getAsJsonArray("setup")) {
                        String cmd = e.getAsString();
                        if (cmd.startsWith("suite:surface ")) {
                            SuiteServerBridge.surface(server, p, cmd.substring(14).trim().split("\\s+"));
                        } else {
                            run(server, cmd);
                        }
                    }
                    // the slot's mobs wait for the script (as in SuiteServerBridge)
                    run(server, "execute as @e[type=!player,type=!item," + areaSelector(s.current) + "] run data merge entity @s {NoAI:1b}");
                } catch (Exception e) {
                    s.setupError = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                s.phase = Phase.SETTLE;
                s.phaseTick = ticks;
            }
            case SETTLE -> {
                if (ticks - s.phaseTick < SETTLE_TICKS) return;
                if (p == null) s.setupError = "bot " + s.bot + " went offline in setup";
                if (s.setupError == null && p != null) {
                    s.start = p.blockPosition();
                    JsonElement minY = s.current.get("min_start_y");
                    if (minY != null && !minY.isJsonNull() && s.start.getY() < minY.getAsInt()) {
                        s.setupError = "player started at " + s.start.toShortString() + " below y=" + minY.getAsInt();
                    }
                }
                if (s.setupError != null) {
                    result(s, "setup failed: " + s.setupError, false);
                    return;
                }
                JsonObject monitors = new JsonObject();
                JsonObject run = new JsonObject();
                run.addProperty("type", "suite_run");
                run.addProperty("caseId", s.caseId);
                run.add("steps", SuiteServerBridge.translateScript(s.current, s.start, monitors));
                run.add("monitors", monitors);
                run(server, "execute as @e[type=!player,type=!item," + areaSelector(s.current) + "] run data merge entity @s {NoAI:0b}");
                send(p, run);
                s.started = true;
                s.startMs = System.currentTimeMillis();
                s.phase = Phase.RUNNING;
                s.phaseTick = ticks;
            }
            case RUNNING -> {
                if (p == null) s.droppedMidCase = true;
                int limit = 20 * s.current.get("limit_s").getAsInt();
                if (s.done != null) {
                    boolean ok = s.done.has("ok") && s.done.get("ok").getAsBoolean();
                    String why = s.done.has("reason") && !s.done.get("reason").isJsonNull() ? s.done.get("reason").getAsString() : "-";
                    s.scriptEnd = ok ? "ok" : "failed: " + why;
                } else if (ticks - s.phaseTick >= limit) {
                    s.scriptEnd = "timeout";
                    JsonObject abort = new JsonObject();
                    abort.addProperty("type", "suite_abort");
                    send(p, abort);
                } else {
                    return;
                }
                s.endMs = System.currentTimeMillis();
                s.phase = Phase.CHECK_WAIT;
                s.phaseTick = ticks;
            }
            case CHECK_WAIT -> {
                if (ticks - s.phaseTick < CHECK_DELAY_TICKS) return;
                boolean scriptPass = "ok".equals(s.scriptEnd);
                String reason = check(server, s);
                int maxDeaths = s.current.has("max_deaths") ? s.current.get("max_deaths").getAsInt() : 0;
                if (reason == null && s.deaths > maxDeaths) reason = "died " + s.deaths + " time(s)";
                if (!scriptPass) reason = "script " + s.scriptEnd + (reason == null ? "" : "; " + reason);
                // the Engine dropped the bot under the case: says nothing about the bot's skill
                if (s.droppedMidCase && !(reason == null && scriptPass)) reason = "setup failed: bot " + s.bot + " went offline mid-case; " + reason;
                result(s, reason, scriptPass);
            }
            case IDLE -> { }
        }
    }

    /** Selector arguments for every entity in the case's slot area. */
    private static String areaSelector(JsonObject c) {
        JsonArray a = c.getAsJsonArray("area");
        int x0 = a.get(0).getAsInt(), z0 = a.get(1).getAsInt(), x1 = a.get(2).getAsInt(), z1 = a.get(3).getAsInt();
        return String.format(Locale.ROOT, "x=%d,y=-64,z=%d,dx=%d,dy=384,dz=%d", x0, z0, x1 - x0, z1 - z0);
    }

    private static void begin(Slot s) {
        s.current = s.queue.poll();
        s.caseId = s.current.get("id").getAsString();
        s.deaths = 0;
        s.done = null;
        s.scriptEnd = "";
        s.setupError = null;
        s.started = false;
        s.droppedMidCase = false;
        s.start = BlockPos.ZERO;
    }

    /** What the server knows of a failed case's bot: a bot whose moves it ignores looks fine from the Engine's side. */
    private static String serverView(ServerPlayer p) {
        String awaiting;
        try {
            var f = net.minecraft.server.network.ServerGamePacketListenerImpl.class.getDeclaredField("awaitingPositionFromClient");
            f.setAccessible(true);
            awaiting = String.valueOf(f.get(p.connection));
        } catch (ReflectiveOperationException e) {
            awaiting = "?";
        }
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            var st = p.getInventory().getItem(i);
            if (!st.isEmpty()) items.append(i).append(':').append(st).append(' ');
        }
        return "bot=" + p.getGameProfile().name() + " pos=" + p.position() + " onGround=" + p.onGround()
                + " clientLoaded=" + p.connection.hasClientLoaded() + " awaitingTeleport=" + awaiting
                + " vehicle=" + p.getVehicle() + " sleeping=" + p.isSleeping() + " mode=" + p.gameMode()
                + " removed=" + p.isRemoved() + " alive=" + p.isAlive() + " slot=" + p.getInventory().getSelectedSlot() + " inventory=" + items;
    }

    private void result(Slot s, String reason, boolean scriptPass) {
        boolean pass = reason == null && scriptPass;
        long elapsed = s.started ? s.endMs - s.startMs : -1;
        String line = "SUITE_RESULT id=" + s.caseId + " pass=" + pass + " script_pass=" + scriptPass
                + " checks=" + (reason == null ? "ok" : "failed") + " elapsed_ms=" + elapsed
                + " deaths=" + s.deaths + " reason=" + (reason == null ? "-" : reason.replace('\n', ' '));
        LOG.info("[Suite] {}", line);
        if (!pass && s.player != null) LOG.info("[Suite] SUITE_SERVER_VIEW id={} {}", s.caseId, serverView(s.player));
        JsonObject r = new JsonObject();
        r.addProperty("id", s.caseId);
        r.addProperty("pass", pass);
        r.addProperty("script_pass", scriptPass);
        r.addProperty("checks", reason == null ? "ok" : "failed");
        r.addProperty("elapsed_ms", elapsed);
        r.addProperty("deaths", s.deaths);
        r.addProperty("reason", reason == null ? "-" : reason);
        r.addProperty("bot", s.bot);
        r.addProperty("script_end", s.scriptEnd);
        if (s.done != null && s.done.has("blocksMoved")) r.addProperty("blocks_moved", s.done.get("blocksMoved").getAsLong());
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
            if (c.has("rel") && c.get("rel").getAsBoolean()) c = relative(c, s.start);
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

    /** A check whose positions count from where the bot started the script, in world positions. */
    private static JsonObject relative(JsonObject c, BlockPos start) {
        JsonObject out = c.deepCopy();
        for (String k : new String[]{"from", "to", "pos"}) {
            if (!out.has(k)) continue;
            JsonArray a = out.getAsJsonArray(k), w = new JsonArray();
            w.add(a.get(0).getAsInt() + start.getX());
            w.add(a.get(1).getAsInt() + start.getY());
            w.add(a.get(2).getAsInt() + start.getZ());
            out.add(k, w);
        }
        return out;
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

package dev.manhattan.fleet.bench;

import dev.manhattan.fleet.mc.Mc;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Server-side coordinator for running generated Manhattan suite cases sequentially against a
 * standalone Rust worker over the {@code manhattan:suite} custom payload channel.
 */
public final class SuiteServerBridge {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-suite-bridge");
    private static final Gson GSON = new Gson();
    private static final Pattern POS_PATTERN = Pattern.compile("pos\\(([^,]+),([^,]+),([^)]+)\\)");
    private static final Pattern QUOTED_STRING = Pattern.compile("\"([^\"]*)\"");
    private static final Pattern PLAYER_SELECTOR = Pattern.compile("(?<![\\w])@p\\b");

    private enum State {
        WAIT_PLAYER,
        SETUP,
        WAIT_SETTLE,
        RUNNING,
        POST_WAIT,
        DONE
    }

    private record Box3(int x, int y, int z, int east, int top, int south) {
        static Box3 normalized(int[] a, int[] b) {
            return new Box3(
                    Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.min(a[2], b[2]),
                    Math.max(a[0], b[0]), Math.max(a[1], b[1]), Math.max(a[2], b[2])
            );
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("x", x);
            o.addProperty("y", y);
            o.addProperty("z", z);
            o.addProperty("east", east);
            o.addProperty("top", top);
            o.addProperty("south", south);
            return o;
        }
    }

    private final List<Path> casePaths = new ArrayList<>();
    private State state = State.WAIT_PLAYER;
    private int ticks;
    private String workerName;
    private int joinTick = -1;
    private int caseIndex;
    private JsonObject currentSpec;
    private String currentCaseId = "";
    private String currentFamily = "";
    private BlockPos startPos = BlockPos.ZERO;
    private int settleUntilTick;
    private int postWaitUntilTick;
    private long caseStartMs;
    private long caseLimitMs;
    private boolean suiteDoneReceived;
    private boolean scriptPass;
    private String scriptReason = "-";
    private long blocksMoved;
    private int caseDeaths;
    private boolean setupFailed;
    private String setupError = "";
    private int passedCount;
    private int failedCount;

    public void initialize() {
        String manifest = readServerProperty("manhattan-suite-manifest");
        if (manifest == null || manifest.isBlank()) {
            LOG.error("[SuiteBridge] Missing manhattan-suite-manifest in server.properties");
            state = State.DONE;
            return;
        }
        try {
            JsonArray arr = JsonParser.parseString(Files.readString(Path.of(manifest.trim()), StandardCharsets.UTF_8))
                    .getAsJsonArray();
            for (JsonElement el : arr) {
                casePaths.add(Path.of(el.getAsString()));
            }
        } catch (Exception e) {
            LOG.error("[SuiteBridge] Failed to load manifest {}: {}", manifest, e.toString(), e);
            state = State.DONE;
            return;
        }

        LOG.info("[SuiteBridge] Initialized with {} suite case(s) from {}", casePaths.size(), manifest);

        PayloadTypeRegistry.serverboundPlay().register(SuitePayload.TYPE, SuitePayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SuitePayload.TYPE, SuitePayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(SuitePayload.TYPE, (payload, context) -> {
            MinecraftServer server = context.server();
            String raw = payload.json();
            Runnable task = () -> onSuiteMessage(raw);
            if (server.isSameThread()) task.run();
            else server.execute(task);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer sp && workerName != null
                    && workerName.equals(sp.getGameProfile().name())) {
                caseDeaths++;
            }
        });

        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> server.execute(() -> {
            if (workerName == null) {
                workerName = handler.getPlayer().getGameProfile().name();
                joinTick = ticks;
                LOG.info("[SuiteBridge] Bound suite worker {}", workerName);
            }
        }));
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
    }

    private static String readServerProperty(String key) {
        Path props = Path.of("server.properties");
        if (!Files.exists(props)) return null;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(props, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            LOG.error("[SuiteBridge] Cannot read server.properties: {}", e.toString());
            return null;
        }
        return p.getProperty(key);
    }

    private void onServerStarted(MinecraftServer server) {
        GameRules gr = server.getGameRules();
        gr.set(GameRules.SPAWN_MOBS, false, server);
        gr.set(GameRules.ADVANCE_TIME, false, server);
        runQuiet(server, "difficulty peaceful");
        runQuiet(server, "time set noon");
        runQuiet(server, "weather clear 1000000");
        runQuiet(server, "setworldspawn 100 -60 100");
        LOG.info("[SuiteBridge] World rules initialized");
    }

    private void onSuiteMessage(String raw) {
        if (state != State.RUNNING || raw == null || raw.isBlank()) return;
        try {
            JsonObject msg = JsonParser.parseString(raw).getAsJsonObject();
            String type = msg.has("type") ? msg.get("type").getAsString() : "";
            if (!"suite_done".equals(type)) return;
            String caseId = msg.has("caseId") ? msg.get("caseId").getAsString() : "";
            if (!currentCaseId.equals(caseId)) {
                LOG.warn("[SuiteBridge] Ignoring stale suite_done for {} (active {})", caseId, currentCaseId);
                return;
            }
            suiteDoneReceived = true;
            scriptPass = msg.has("ok") && msg.get("ok").getAsBoolean();
            scriptReason = msg.has("reason") && !msg.get("reason").isJsonNull()
                    ? msg.get("reason").getAsString() : "-";
            blocksMoved = msg.has("blocksMoved") ? msg.get("blocksMoved").getAsLong() : 0L;
            if (msg.has("deaths")) {
                caseDeaths = Math.max(caseDeaths, msg.get("deaths").getAsInt());
            }
        } catch (Exception e) {
            LOG.warn("[SuiteBridge] Malformed suite payload: {}", e.toString());
        }
    }

    private void onTick(MinecraftServer server) {
        ticks++;
        if (state == State.DONE) return;

        ServerPlayer player = workerName == null ? null : server.getPlayerList().getPlayerByName(workerName);
        if (player == null) return;

        switch (state) {
            case WAIT_PLAYER -> {
                if (joinTick >= 0 && ticks - joinTick >= 70) {
                    if (casePaths.isEmpty()) {
                        finishBatch(server, player);
                    } else {
                        state = State.SETUP;
                    }
                }
            }
            case SETUP -> startCaseSetup(server, player);
            case WAIT_SETTLE -> {
                if (ticks >= settleUntilTick) {
                    dispatchCase(server, player);
                }
            }
            case RUNNING -> {
                if (suiteDoneReceived) {
                    postWaitUntilTick = ticks + 20;
                    state = State.POST_WAIT;
                } else if (System.currentTimeMillis() - caseStartMs >= caseLimitMs) {
                    JsonObject abort = new JsonObject();
                    abort.addProperty("type", "suite_abort");
                    sendPayload(player, abort);
                    scriptPass = false;
                    scriptReason = "timeout";
                    postWaitUntilTick = ticks + 20;
                    state = State.POST_WAIT;
                }
            }
            case POST_WAIT -> {
                if (ticks >= postWaitUntilTick) {
                    evaluateCase(server, player);
                }
            }
            case DONE -> {}
        }
    }

    private void startCaseSetup(MinecraftServer server, ServerPlayer player) {
        Path p = casePaths.get(caseIndex);
        suiteDoneReceived = false;
        scriptPass = false;
        scriptReason = "-";
        blocksMoved = 0;
        caseDeaths = 0;
        setupFailed = false;
        setupError = "";
        startPos = BlockPos.ZERO;

        try {
            currentSpec = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
            currentCaseId = currentSpec.has("id") ? currentSpec.get("id").getAsString() : p.getFileName().toString();
            currentFamily = currentSpec.has("family") ? currentSpec.get("family").getAsString()
                    : (currentCaseId.contains("/") ? currentCaseId.substring(0, currentCaseId.indexOf('/')) : "unknown");

            runQuiet(server, "clear " + workerName);
            runQuiet(server, "effect clear " + workerName);
            player.setHealth(player.getMaxHealth());
            player.getFoodData().setFoodLevel(20);
            player.setAirSupply(player.getMaxAirSupply());

            if (!currentSpec.has("world_seed") || currentSpec.get("world_seed").isJsonNull()) {
                runQuiet(server, "forceload add 80 80 200 200");
                ServerLevel ow = server.overworld();
                for (int cx = 5; cx <= 12; cx++) {
                    for (int cz = 5; cz <= 12; cz++) ow.getChunk(cx, cz);
                }
                runQuiet(server, "tp " + workerName + " 100 -60 100 0 0");
            }

            if (currentSpec.has("setup") && currentSpec.get("setup").isJsonArray()) {
                for (JsonElement el : currentSpec.getAsJsonArray("setup")) {
                    String cmd = el.getAsString();
                    if (cmd.startsWith("suite:surface ")) {
                        surface(server, player, cmd.substring(14).trim().split("\\s+"));
                        continue;
                    }
                    String trimmed = cmd.startsWith("/") ? cmd.substring(1) : cmd;
                    String resolved = PLAYER_SELECTOR.matcher(trimmed).replaceAll(Matcher.quoteReplacement(workerName));
                    runQuiet(server, resolved);
                }
                runQuiet(server, "execute as @e[type=!player,type=!item] run data merge entity @s {NoAI:1b}");
            }
            startPos = player.blockPosition();
            if (currentSpec.has("min_start_y") && !currentSpec.get("min_start_y").isJsonNull()) {
                int msy = currentSpec.get("min_start_y").getAsInt();
                if (startPos.getY() < msy) {
                    setupFailed = true;
                    setupError = "player started at " + startPos.toShortString() + " below y=" + msy;
                }
            }
            player.setAirSupply(player.getMaxAirSupply());
        } catch (Exception e) {
            setupFailed = true;
            setupError = e.toString();
            LOG.warn("[SuiteBridge] Case {} setup failed: {}", currentCaseId, setupError, e);
        }

        int waitTicks = 30;
        if (currentSpec != null && currentSpec.has("script")) {
            for (JsonElement el : currentSpec.getAsJsonArray("script")) {
                if (el.getAsString().trim().startsWith("wait ")) {
                    waitTicks = Math.max(waitTicks, 35);
                    break;
                }
            }
        }
        settleUntilTick = ticks + waitTicks;
        state = State.WAIT_SETTLE;
    }

    private void dispatchCase(MinecraftServer server, ServerPlayer player) {
        if (setupFailed) {
            postWaitUntilTick = ticks + 1;
            state = State.POST_WAIT;
            return;
        }
        startPos = player.blockPosition();
        JsonObject monitors = new JsonObject();
        JsonArray steps = translateScript(currentSpec, startPos, monitors);

        long limitSec = 180L;
        if (currentSpec.has("limit_s") && !currentSpec.get("limit_s").isJsonNull()) {
            limitSec = Math.max(30L, currentSpec.get("limit_s").getAsLong());
        } else if (currentSpec.has("est") && !currentSpec.get("est").isJsonNull()) {
            limitSec = Math.max(60L, (long) Math.ceil(currentSpec.get("est").getAsDouble() * 2.0));
        }
        String maxSecsStr = readServerProperty("manhattan-suite-max-secs");
        if (maxSecsStr != null && !maxSecsStr.isBlank()) {
            try {
                long cap = Long.parseLong(maxSecsStr.trim());
                if (cap > 0) {
                    limitSec = Math.min(limitSec, cap);
                }
            } catch (NumberFormatException ignored) {}
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("type", "suite_run");
        payload.addProperty("caseId", currentCaseId);
        payload.add("steps", steps);
        payload.add("monitors", monitors);

        runQuiet(server, "execute as @e[type=!player,type=!item] run data merge entity @s {NoAI:0b}");
        caseStartMs = System.currentTimeMillis();
        caseLimitMs = limitSec * 1000L;
        sendPayload(player, payload);
        LOG.info("[SuiteBridge] Started case {} ({} steps, limit={}s)", currentCaseId, steps.size(), limitSec);
        state = State.RUNNING;
    }

    private void evaluateCase(MinecraftServer server, ServerPlayer player) {
        long elapsedMs = caseStartMs > 0 ? (System.currentTimeMillis() - caseStartMs) : 0L;
        int totalChecks = 0;
        int passedChecks = 0;
        String failReason = null;

        if (setupFailed) {
            failReason = "setup failed: " + setupError;
        } else {
            ServerLevel level = server.overworld();
            JsonElement ce = currentSpec.get("checks");
            if (ce != null && ce.isJsonArray()) {
                for (JsonElement el : ce.getAsJsonArray()) {
                    totalChecks++;
                    JsonObject c = el.getAsJsonObject();
                    String type = c.get("type").getAsString();
                    String r = switch (type) {
                        case "blocks" -> checkBlocks(level, c, startPos);
                        case "dry" -> checkDry(level, c, startPos);
                        case "block_list" -> checkBlockList(level, c);
                        case "player_near" -> checkPlayerNear(player, c, startPos);
                        case "alive" -> !player.isAlive() || caseDeaths > 0 ? "player is dead" : null;
                        case "item_count" -> checkItemCount(player, c);
                        case "container" -> checkContainer(level, c, startPos);
                        default -> "unknown check " + type;
                    };
                    if (r == null) {
                        passedChecks++;
                    } else if (failReason == null) {
                        String label = c.has("label") ? c.get("label").getAsString() + ": " : "";
                        failReason = label + r;
                    }
                }
            }
        }

        int maxDeaths = currentSpec != null && currentSpec.has("max_deaths")
                ? currentSpec.get("max_deaths").getAsInt() : 0;
        if (failReason == null && caseDeaths > maxDeaths) {
            failReason = "died " + caseDeaths + " time(s)";
        }
        if (failReason == null && !scriptPass) {
            failReason = !"-".equals(scriptReason) ? scriptReason : "script did not pass";
        }
        boolean pass = failReason == null && scriptPass;
        if (pass) passedCount++;
        else failedCount++;

        String reasonOut = failReason == null ? "-" : failReason.replace('\n', ' ').replace('\r', ' ');
        String line = String.format(Locale.ROOT,
                "SUITE_RESULT id=%s family=%s pass=%s script_pass=%s checks=%d/%d elapsed_ms=%d blocks_moved=%d stuck_count=0 interrupts_handled=0 deaths=%d reason=%s",
                currentCaseId, currentFamily, pass, scriptPass, passedChecks, totalChecks,
                elapsedMs, blocksMoved, caseDeaths, reasonOut);
        LOG.info("{}", line);
        System.out.println(line);

        caseIndex++;
        if (caseIndex < casePaths.size()) {
            state = State.SETUP;
        } else {
            finishBatch(server, player);
        }
    }

    private void finishBatch(MinecraftServer server, ServerPlayer player) {
        JsonObject exit = new JsonObject();
        exit.addProperty("type", "suite_exit");
        sendPayload(player, exit);
        String summary = String.format(Locale.ROOT, "SUITE_BATCH_DONE total=%d passed=%d failed=%d",
                casePaths.size(), passedCount, failedCount);
        LOG.info("{}", summary);
        System.out.println(summary);
        state = State.DONE;
    }

    private static void sendPayload(ServerPlayer player, JsonObject json) {
        ServerPlayNetworking.send(player, new SuitePayload(GSON.toJson(json)));
    }

    private static void runQuiet(MinecraftServer server, String cmd) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    // ---- script translation ----

    static JsonArray translateScript(JsonObject spec, BlockPos start, JsonObject monitorsOut) {
        JsonArray out = new JsonArray();
        if (spec == null || !spec.has("script") || !spec.get("script").isJsonArray()) return out;

        List<Box3> curBoxes = new ArrayList<>();
        List<Box3> excluded = new ArrayList<>();
        List<Box3> kept = new ArrayList<>();
        Deque<String> blockStack = new ArrayDeque<>();

        for (JsonElement el : spec.getAsJsonArray("script")) {
            String line = el.getAsString().trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("timeout(")
                    || line.equals("disable()") || line.startsWith("let ")) {
                continue;
            }
            if (line.startsWith("on ")) {
                if (line.contains("food <")) {
                    Matcher m = Pattern.compile("food\\s*<\\s*(\\d+)").matcher(line);
                    if (m.find()) monitorsOut.addProperty("eat_below", Integer.parseInt(m.group(1)));
                } else if (line.contains("mobs_near(")) {
                    Matcher m = Pattern.compile("mobs_near\\(([\\d.]+)\\)").matcher(line);
                    if (m.find()) monitorsOut.addProperty("defend_radius", Double.parseDouble(m.group(1)));
                } else if (line.contains("mobs >")) {
                    if (!monitorsOut.has("defend_radius")) {
                        monitorsOut.addProperty("defend_radius", 16.0);
                    }
                }
                blockStack.push("on");
                continue;
            }
            if (line.equals("try")) {
                blockStack.push("try");
                continue;
            }
            if (line.startsWith("catch")) {
                if (!blockStack.isEmpty() && "try".equals(blockStack.peek())) {
                    blockStack.pop();
                    blockStack.push("catch");
                }
                continue;
            }
            if (line.equals("end")) {
                if (!blockStack.isEmpty()) blockStack.pop();
                continue;
            }
            if (blockStack.contains("on") || blockStack.contains("catch")) {
                continue;
            }
            if (line.startsWith("enable(")) {
                if (line.contains("\"escape\"")) {
                    monitorsOut.addProperty("escape", true);
                }
                continue;
            }
            if (line.equals("eat()")) {
                JsonObject step = new JsonObject();
                step.addProperty("kind", "eat");
                out.add(step);
                continue;
            }
            if (line.startsWith("defend(")) {
                JsonObject step = new JsonObject();
                step.addProperty("kind", "defend");
                double r = monitorsOut.has("defend_radius")
                        ? monitorsOut.get("defend_radius").getAsDouble() : 24.0;
                step.addProperty("radius", r);
                out.add(step);
                continue;
            }
            if (line.equals("pickup()")) {
                JsonObject step = new JsonObject();
                step.addProperty("kind", "pickup");
                out.add(step);
                continue;
            }
            if (line.startsWith("dump(")) {
                List<int[]> pts = parseAllPos(line, start);
                if (!pts.isEmpty()) {
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "dump");
                    step.add("chests", pointsToJson(pts));
                    step.addProperty("ignore_full", blockStack.contains("try"));
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("take(") || line.startsWith("take_upto(")) {
                boolean upto = line.startsWith("take_upto(");
                List<int[]> pts = parseAllPos(line, start);
                List<String> strs = extractStrings(line);
                if (!pts.isEmpty() && !strs.isEmpty()) {
                    int amt = parseTrailingInt(line, 64);
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "take");
                    step.add("chests", pointsToJson(pts));
                    step.addProperty("item", strs.get(0));
                    step.addProperty("amount", amt);
                    step.addProperty("upto", upto);
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("wait ")) {
                String arg = line.substring(5).trim();
                try {
                    long secs = Math.max(1L, Math.round(Double.parseDouble(arg)));
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "wait");
                    step.addProperty("ticks", secs * 20L);
                    out.add(step);
                } catch (NumberFormatException ignored) {}
                continue;
            }
            if (line.startsWith("select(")) {
                List<int[]> pts = parseAllPos(line, start);
                if (pts.size() >= 2) {
                    curBoxes.clear();
                    curBoxes.add(Box3.normalized(pts.get(0), pts.get(1)));
                }
                continue;
            }
            if (line.startsWith("add_box(")) {
                List<int[]> pts = parseAllPos(line, start);
                if (pts.size() >= 2) {
                    curBoxes.add(Box3.normalized(pts.get(0), pts.get(1)));
                }
                continue;
            }
            if (line.startsWith("protect(") || line.startsWith("stairs(")) {
                List<int[]> pts = parseAllPos(line, start);
                if (pts.size() >= 2) {
                    Box3 box = Box3.normalized(pts.get(0), pts.get(1));
                    excluded.add(box);
                    if (line.startsWith("protect(")) kept.add(box);
                }
                continue;
            }
            if (line.startsWith("clear_area(")) {
                if (!curBoxes.isEmpty()) {
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "clear_area");
                    step.add("boxes", boxesToJson(curBoxes));
                    step.add("excluded", boxesToJson(excluded));
                    step.add("kept", boxesToJson(kept));
                    // as the client's clear_area(): seal fluid beside the area whenever there is a block to do it
                    step.addProperty("seal", true);
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("clear_trees(")) {
                if (!curBoxes.isEmpty()) {
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "clear_trees");
                    step.add("boxes", boxesToJson(curBoxes));
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("fill_water(")) {
                if (!curBoxes.isEmpty()) {
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "fill_water");
                    step.add("boxes", boxesToJson(curBoxes));
                    List<String> strs = extractStrings(line);
                    if (!strs.isEmpty() && !"block".equals(strs.get(0))) {
                        step.addProperty("block", strs.get(0));
                    }
                    List<int[]> pts = parseAllPos(line, start);
                    if (!pts.isEmpty()) {
                        int[] c = pts.get(0);
                        JsonArray ca = new JsonArray();
                        ca.add(c[0]);
                        ca.add(c[1]);
                        ca.add(c[2]);
                        step.add("supply_chest", ca);
                    }
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("schem_build(")) {
                JsonArray cells = new JsonArray();
                if (spec.has("schematics") && spec.get("schematics").isJsonArray()) {
                    for (JsonElement schEl : spec.getAsJsonArray("schematics")) {
                        JsonObject sch = schEl.getAsJsonObject();
                        JsonArray origin = sch.getAsJsonArray("origin");
                        int ox = origin.get(0).getAsInt();
                        int oy = origin.get(1).getAsInt();
                        int oz = origin.get(2).getAsInt();
                        for (JsonElement bEl : sch.getAsJsonArray("blocks")) {
                            JsonArray cell = bEl.getAsJsonArray();
                            String rawBlock = cell.get(3).getAsString();
                            int bracket = rawBlock.indexOf('[');
                            if (bracket >= 0) rawBlock = rawBlock.substring(0, bracket);
                            if (rawBlock.startsWith("minecraft:")) rawBlock = rawBlock.substring(10);
                            JsonObject obj = new JsonObject();
                            obj.addProperty("x", ox + cell.get(0).getAsInt());
                            obj.addProperty("y", oy + cell.get(1).getAsInt());
                            obj.addProperty("z", oz + cell.get(2).getAsInt());
                            obj.addProperty("block", rawBlock);
                            cells.add(obj);
                        }
                    }
                }
                JsonObject step = new JsonObject();
                step.addProperty("kind", "schem_build");
                step.add("blocks", cells);
                step.addProperty("fix_mode", line.contains("\"fix\""));
                out.add(step);
                continue;
            }
            if (line.startsWith("mine(")) {
                // mine() without a selection searches around the player, as the client's Midtown mine does
                List<Box3> mineBoxes = curBoxes.isEmpty() ? List.of(searchBox(spec, start)) : curBoxes;
                if (!mineBoxes.isEmpty()) {
                    List<String> names = extractStrings(line);
                    if (!names.isEmpty()) {
                        JsonObject step = new JsonObject();
                        step.addProperty("kind", "mine_blocks");
                        step.add("boxes", boxesToJson(mineBoxes));
                        JsonArray arr = new JsonArray();
                        for (String n : names) arr.add(n);
                        step.add("names", arr);
                        out.add(step);
                    }
                }
                continue;
            }
            if (line.startsWith("pillar_to(")) {
                List<int[]> pts = parseAllPos(line, start);
                if (!pts.isEmpty()) {
                    int[] p = pts.get(0);
                    JsonObject step = new JsonObject();
                    step.addProperty("kind", "climb_column");
                    step.addProperty("x", p[0]);
                    step.addProperty("z", p[2]);
                    step.addProperty("target_y", p[1]);
                    out.add(step);
                }
                continue;
            }
            if (line.startsWith("goto(")) {
                List<int[]> pts = parseAllPos(line, start);
                JsonObject step = new JsonObject();
                step.addProperty("kind", "goto");
                JsonArray target = new JsonArray();
                if (!pts.isEmpty()) {
                    int[] p = pts.get(0);
                    target.add(p[0]);
                    target.add(p[1]);
                    target.add(p[2]);
                    step.add("target", target);
                    step.addProperty("radius", 1.5);
                    step.addProperty("ignore_y", false);
                } else {
                    String inner = line.substring(5, line.length() - 1);
                    String[] parts = inner.split(",");
                    if (parts.length >= 2) {
                        target.add(evalCoord(parts[0], start));
                        target.add(start.getY());
                        target.add(evalCoord(parts[1], start));
                        step.add("target", target);
                        step.addProperty("radius", 2.0);
                        step.addProperty("ignore_y", true);
                    } else {
                        continue;
                    }
                }
                out.add(step);
            }
        }
        return out;
    }

    /** Where an unselected search (mine) looks: the case's slot area when the spec has one, else 32 around the start. */
    private static Box3 searchBox(JsonObject spec, BlockPos start) {
        // inside the overworld's build height: the Engine waits for a box to be loaded, and cells outside it never are
        int y0 = Math.max(-64, start.getY() - 8), y1 = Math.min(319, start.getY() + 16);
        // 32 blocks around the start, inside the case's slot: the slot's neighbours have their own ores
        int x0 = start.getX() - 32, z0 = start.getZ() - 32, x1 = start.getX() + 32, z1 = start.getZ() + 32;
        JsonElement a = spec.get("area");
        if (a != null && a.isJsonArray() && a.getAsJsonArray().size() == 4) {
            JsonArray ar = a.getAsJsonArray();
            x0 = Math.max(x0, Math.min(ar.get(0).getAsInt(), ar.get(2).getAsInt()));
            z0 = Math.max(z0, Math.min(ar.get(1).getAsInt(), ar.get(3).getAsInt()));
            x1 = Math.min(x1, Math.max(ar.get(0).getAsInt(), ar.get(2).getAsInt()));
            z1 = Math.min(z1, Math.max(ar.get(1).getAsInt(), ar.get(3).getAsInt()));
        }
        return Box3.normalized(new int[]{x0, y0, z0}, new int[]{x1, y1, z1});
    }

    private static JsonArray boxesToJson(List<Box3> boxes) {
        JsonArray arr = new JsonArray();
        for (Box3 b : boxes) arr.add(b.toJson());
        return arr;
    }

    private static JsonArray pointsToJson(List<int[]> pts) {
        JsonArray arr = new JsonArray();
        for (int[] p : pts) {
            JsonArray pa = new JsonArray();
            pa.add(p[0]);
            pa.add(p[1]);
            pa.add(p[2]);
            arr.add(pa);
        }
        return arr;
    }

    private static int parseTrailingInt(String line, int fallback) {
        Matcher m = Pattern.compile(",\\s*(\\d+)\\s*\\)$").matcher(line);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static List<String> extractStrings(String line) {
        List<String> out = new ArrayList<>();
        Matcher m = QUOTED_STRING.matcher(line);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    private static List<int[]> parseAllPos(String line, BlockPos start) {
        List<int[]> out = new ArrayList<>();
        Matcher m = POS_PATTERN.matcher(line);
        while (m.find()) {
            out.add(new int[]{
                    evalCoord(m.group(1), start),
                    evalCoord(m.group(2), start),
                    evalCoord(m.group(3), start)
            });
        }
        return out;
    }

    private static int evalCoord(String expr, BlockPos start) {
        String s = expr.replace(" ", "");
        s = s.replace("p.x", Integer.toString(start.getX()))
                .replace("p.y", Integer.toString(start.getY()))
                .replace("p.z", Integer.toString(start.getZ()));
        int sum = 0;
        int idx = 0;
        int sign = 1;
        while (idx < s.length()) {
            char c = s.charAt(idx);
            if (c == '+') {
                sign = 1;
                idx++;
            } else if (c == '-') {
                sign = -1;
                idx++;
            } else {
                int j = idx;
                while (j < s.length() && Character.isDigit(s.charAt(j))) j++;
                if (j == idx) break;
                sum += sign * Integer.parseInt(s.substring(idx, j));
                idx = j;
                sign = 1;
            }
        }
        return sum;
    }

    // ---- suite:surface setup helper (matches SuiteCase.java) ----

    static void surface(MinecraftServer s, ServerPlayer p, String[] a) {
        BlockPos best = findSurface(s, a);
        p.teleportTo(s.overworld(), best.getX() + 0.5, best.getY(), best.getZ() + 0.5, Set.of(), p.getYRot(), p.getXRot(), true);
    }

    /** Spots found so far, by the command's arguments: SlotSuiteBridge looks them all up before the bots join. */
    private static final Map<String, BlockPos> SURFACES = new HashMap<>();

    /** The dry spot nearest to x z; its surroundings (the third argument's radius) are force-loaded. */
    static BlockPos findSurface(MinecraftServer s, String[] a) {
        BlockPos known = SURFACES.get(String.join(" ", a));
        if (known != null) return known;
        int x0 = Integer.parseInt(a[0]), z0 = Integer.parseInt(a[1]);
        ServerLevel level = s.overworld();
        int dry = a.length > 3 ? Integer.parseInt(a[3]) : 0;
        var gen = level.getChunkSource().getGenerator();
        var random = level.getChunkSource().randomState();
        BlockPos best = null;
        // out to 512 (every 16 blocks past 256): on an ocean seed no dry patch lay within 256 and the case
        // failed in setup
        for (int r = 0; r <= 512 && best == null; r += r < 256 ? 8 : 16) {
            for (int dx = -r; dx <= r && best == null; dx += r <= 256 ? 8 : 16) {
                for (int dz = -r; dz <= r && best == null; dz += r <= 256 ? 8 : 16) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int x = x0 + dx, z = z0 + dz;
                    // a floor under sea level is under water: known from the noise, without generating the chunk
                    // (an ocean search generated thousands and held the server for minutes)
                    // (not in a frozen ocean, whose ice counts as ground)
                    if (gen.getFirstFreeHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, random) < gen.getSeaLevel()
                            && !Mc.uncachedBiome(level, x, gen.getSeaLevel(), z)
                                    .getRegisteredName().contains("frozen")) continue;
                    level.getChunk(x >> 4, z >> 4);
                    int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                    if (y <= level.getMinY() + 1) continue;
                    BlockPos ground = new BlockPos(x, y - 1, z);
                    if (!level.getBlockState(ground.above()).getCollisionShape(level, ground.above()).isEmpty()
                            || !level.getBlockState(ground.above(2)).getCollisionShape(level, ground.above(2)).isEmpty()) continue;
                    if (!level.getBlockState(ground).isCollisionShapeFullBlock(level, ground)
                            || !level.canSeeSky(ground.above())) continue;
                    if (level.getFluidState(ground).isEmpty() && level.getFluidState(ground.above()).isEmpty()
                            && (dry <= 0 || dryAround(level, ground, dry))) best = ground.above();
                }
            }
        }
        if (best == null) throw new IllegalStateException("suite:surface: no dry ground within 512 blocks of " + x0 + " " + z0);
        if (a.length > 2) {
            int r = Integer.parseInt(a[2]);
            runQuiet(s, String.format(Locale.ROOT, "forceload add %d %d %d %d",
                    best.getX() - r, best.getZ() - r, best.getX() + r, best.getZ() + r));
        }
        SURFACES.put(String.join(" ", a), best);
        return best;
    }

    private static boolean dryAround(ServerLevel level, BlockPos at, int d) {
        for (int dx = -d; dx <= d; dx++) {
            for (int dz = -d; dz <= d; dz++) {
                for (int dy = -6; dy <= 2; dy++) {
                    if (!level.getFluidState(at.offset(dx, dy, dz)).isEmpty()) return false;
                }
            }
        }
        return true;
    }

    // ---- checks (matches SuiteCase.java) ----

    private static BlockPos pos(JsonArray a) {
        return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    private static BlockPos pos(JsonObject c, String key, BlockPos start) {
        BlockPos p = pos(c.getAsJsonArray(key));
        return c.has("rel") && c.get("rel").getAsBoolean() ? p.offset(start) : p;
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

    private static String blockId(BlockState st) {
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
    }

    private static String checkBlocks(ServerLevel level, JsonObject c, BlockPos start) {
        BlockPos a = pos(c, "from", start), b = pos(c, "to", start);
        Set<String> is = ids(c, "is"), not = ids(c, "not");
        boolean skipWet = c.has("allow_wet_adjacent") && c.get("allow_wet_adjacent").getAsBoolean();
        int bad = 0, total = 0;
        String first = null;
        for (BlockPos q : BlockPos.betweenClosed(
                Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))) {
            total++;
            BlockState st = level.getBlockState(q);
            String id = blockId(st);
            boolean ok = (is.isEmpty() || is.contains(id)) && !not.contains(id);
            if (!ok && skipWet && (touchesFluid(level, q) || !level.getFluidState(q).isEmpty())) ok = true;
            if (!ok) {
                bad++;
                if (first == null) first = q.getX() + "," + q.getY() + "," + q.getZ() + " " + id;
            }
        }
        JsonElement tol = c.get("tolerance");
        int allowed = tol == null ? 0 : tol.getAsInt();
        return bad > allowed ? bad + "/" + total + " cells wrong (first " + first + ")" : null;
    }

    private static boolean touchesFluid(ServerLevel level, BlockPos q) {
        for (Direction d : Direction.values()) {
            if (!level.getFluidState(q.relative(d)).isEmpty()) return true;
        }
        return false;
    }

    private static String checkDry(ServerLevel level, JsonObject c, BlockPos start) {
        BlockPos a = pos(c, "from", start), b = pos(c, "to", start);
        int wet = 0;
        String first = null;
        for (BlockPos q : BlockPos.betweenClosed(
                Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))) {
            if (!level.getFluidState(q).isEmpty()) {
                wet++;
                if (first == null) first = q.getX() + "," + q.getY() + "," + q.getZ();
            }
        }
        return wet > 0 ? wet + " wet cells (first " + first + ")" : null;
    }

    private static String checkBlockList(ServerLevel level, JsonObject c) {
        int bad = 0, total = 0;
        String first = null;
        for (JsonElement e : c.getAsJsonArray("cells")) {
            JsonArray a = e.getAsJsonArray();
            total++;
            String want = norm(a.get(3).getAsString());
            String got = blockId(level.getBlockState(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt())));
            if (!want.equals(got)) {
                bad++;
                if (first == null) first = a.get(0) + "," + a.get(1) + "," + a.get(2) + " want " + want + " got " + got;
            }
        }
        JsonElement tol = c.get("tolerance");
        int allowed = tol == null ? 0 : tol.getAsInt();
        return bad > allowed ? bad + "/" + total + " cells wrong (first " + first + ")" : null;
    }

    private static String checkPlayerNear(ServerPlayer p, JsonObject c, BlockPos start) {
        if (p == null) return "no player";
        BlockPos a = pos(c, "pos", start);
        double r = c.has("radius") ? c.get("radius").getAsDouble() : 1.5;
        double dx = p.getX() - (a.getX() + 0.5), dz = p.getZ() - (a.getZ() + 0.5);
        double dy = p.getY() - a.getY();
        boolean ignoreY = c.has("ignore_y") && c.get("ignore_y").getAsBoolean();
        double d = Math.sqrt(dx * dx + dz * dz + (ignoreY ? 0 : dy * dy));
        return d > r ? String.format(Locale.ROOT, "player %.1f blocks from target (at %.1f %.1f %.1f)",
                d, p.getX(), p.getY(), p.getZ()) : null;
    }

    private static String checkItemCount(ServerPlayer p, JsonObject c) {
        if (p == null) return "no player";
        String item = norm(c.get("item").getAsString());
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && BuiltInRegistries.ITEM.getKey(st.getItem()).toString().equals(item)) n += st.getCount();
        }
        return countCheck(item + " in inventory", n, c);
    }

    private static String checkContainer(ServerLevel level, JsonObject c, BlockPos start) {
        BlockEntity be = level.getBlockEntity(pos(c, "pos", start));
        if (!(be instanceof Container box)) return "no container at " + c.get("pos");
        String item = norm(c.get("item").getAsString());
        int n = 0;
        for (int i = 0; i < box.getContainerSize(); i++) {
            ItemStack st = box.getItem(i);
            if (!st.isEmpty() && BuiltInRegistries.ITEM.getKey(st.getItem()).toString().equals(item)) n += st.getCount();
        }
        return countCheck(item + " in container", n, c);
    }

    private static String countCheck(String what, int n, JsonObject c) {
        if (c.has("min") && n < c.get("min").getAsInt()) return what + " " + n + " < " + c.get("min").getAsInt();
        if (c.has("max") && n > c.get("max").getAsInt()) return what + " " + n + " > " + c.get("max").getAsInt();
        return null;
    }
}

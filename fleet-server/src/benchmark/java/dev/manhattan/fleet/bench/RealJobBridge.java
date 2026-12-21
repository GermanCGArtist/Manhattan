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
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * Test-only: runs a real project (for example the autobahn trench) with Manhattan Engine workers on a copy of a real
 * world, with no client editor. Inert unless {@code server.properties} names the project in
 * {@code manhattan-real-project}.
 *
 * <p>Every bot that joins is moved to {@code manhattan-real-start} and equipped (unbreakable diamond tools and
 * armour, a sword, food, dirt for pillars). When {@code manhattan-real-bots} workers are registered the bridge plans
 * the project's enabled CLEAR_AREA, CLEAR_TREES and FILL_WATER tasks (the kinds the Rust Engine works; others log
 * REAL_SKIP) into Fleet sections the way the client's Submit does (16x16 columns, Y bands
 * of the project's {@code chunkSizeY}) and submits them to every worker. Every minute it logs {@code REAL_PROGRESS}
 * (sections done/failed, solid blocks left in the boxes, deaths) and appends it to {@code real-progress.jsonl}; when
 * the job ends, or {@code manhattan-real-timeout} seconds pass, it logs {@code REAL_RESULT}. FAILED sections are
 * retried up to {@code manhattan-real-retries} times before the job counts as ended.
 */
public final class RealJobBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-real");

    private Path projectPath;
    private int bots;
    private double[] start;
    private long timeoutMs;
    private int retriesLeft;
    private String projectJson;
    private JsonObject project;
    /** Task kinds the Rust Engine works; the rest of a project is skipped and logged as REAL_SKIP. */
    static final Set<String> SIMULATED = Set.of("CLEAR_AREA", "CLEAR_TREES", "FILL_WATER");
    /** The enabled boxes of the simulated tasks, for counting what is left: x0 y0 z0 x1 y1 z1 and the kind
     * ({@link #KIND_CLEAR}, {@link #KIND_TREES}, {@link #KIND_FILL}) at [6]. */
    private final List<int[]> boxes = new ArrayList<>();
    static final int KIND_CLEAR = 0, KIND_TREES = 1, KIND_FILL = 2;
    private final Set<String> equipped = new HashSet<>();
    private final Map<String, Integer> pending = new LinkedHashMap<>();
    private final Map<String, Integer> deaths = new HashMap<>();
    private int ticks;
    private String jobId;
    private long jobStartMs;
    private long lastProgressMs;
    private int startSolid = -1;
    private boolean finished;
    /** Test of the bots' defence: every this many seconds a skeleton or pillager appears near a working bot
     * (0 = off), see {@link #raid}. */
    private int raidEvery;
    /** manhattan-real-kit=bare: armour only; the bots fetch tools, food and dirt from the project's chests.
     * manhattan-real-kit=none: the bots start with nothing at all, as on a real server (dry runs). */
    private boolean bareKit, noKit;
    /** manhattan-real-kit=want: the project's want-list in ordinary breakable tools (efficiency 2, unbreaking 2),
     * its food as bread and its keep blocks, no armour: for bot counts the base's chests cannot equip. */
    private boolean wantKit;
    /** Jobs still to run after this one, on the same world with the same bots (manhattan-real-project lists the
     * project files separated by ';'). Between two jobs the bridge saves the world, logs REAL_HOLD and waits for a
     * file named continue-N, so the harness can read the region files. */
    private final java.util.ArrayDeque<Path> queue = new java.util.ArrayDeque<>();
    private int jobNo = 1;
    private int holdStage, holdTicks, holdLast = -1, holdSame;
    private int deathsBefore;
    /** manhattan-real-supply=true: every chest in the project's supply areas gets the whole want-list and is refilled
     * every second, scaffold chests are kept full of dirt, dump chests are emptied when nearly full. What went in and
     * out is counted (REAL_SUPPLY lines): the stock the job needs. */
    private boolean supply;
    private final java.util.TreeMap<String, Long> supplied = new java.util.TreeMap<>(), dumped = new java.util.TreeMap<>();
    private final Set<BlockPos> supplyCleared = new HashSet<>();
    /** Dry-run audit (chests, items, stalls) as JSON lines in real-audit.jsonl. */
    private final Map<String, double[]> lastMove = new HashMap<>();
    private final Map<String, Set<String>> stalled = new HashMap<>();
    private final Map<String, Map<String, Integer>> streaks = new HashMap<>();
    private int raidSpawned, raidKilledByBots, raidDiedOther;
    private final java.util.Random rnd = new java.util.Random(7);

    @Override
    public void onInitialize() {
        String p = readProperty("manhattan-real-project");
        if (p == null || p.isBlank()) return;
        for (String part : p.trim().split(";")) if (!part.isBlank()) queue.add(Path.of(part.trim()));
        projectPath = queue.poll();
        bots = Integer.parseInt(readProperty("manhattan-real-bots", "4").trim());
        String[] s = readProperty("manhattan-real-start", "0 80 0").trim().split("\\s+");
        start = new double[]{Double.parseDouble(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2])};
        timeoutMs = 1000L * Long.parseLong(readProperty("manhattan-real-timeout", "3600").trim());
        retriesLeft = Integer.parseInt(readProperty("manhattan-real-retries", "3").trim());
        raidEvery = Integer.parseInt(readProperty("manhattan-real-raid", "0").trim());
        String kit = readProperty("manhattan-real-kit", "full").trim();
        noKit = "none".equalsIgnoreCase(kit);
        supply = Boolean.parseBoolean(readProperty("manhattan-real-supply", "false").trim());
        wantKit = "want".equalsIgnoreCase(kit);
        bareKit = noKit || "bare".equalsIgnoreCase(kit);
        try {
            projectJson = Files.readString(projectPath, StandardCharsets.UTF_8);
            project = JsonParser.parseString(projectJson).getAsJsonObject();
        } catch (Exception e) {
            LOG.error("[Real] cannot read project {}: {}", projectPath, e.toString());
            projectPath = null;
            return;
        }
        LOG.info("[Real] project {} for {} bots, start {} {} {}", projectPath, bots, start[0], start[1], start[2]);
        ServerLifecycleEvents.SERVER_STARTED.register(this::setUpWorld);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                server.execute(() -> pending.put(handler.getPlayer().getGameProfile().name(), ticks)));
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer sp) {
                String name = sp.getGameProfile().name();
                deaths.merge(name, 1, Integer::sum);
                String by = source.getEntity() == null ? "-" : source.getEntity().getType().toShortString();
                LOG.info("[Real] {} died: {} by {}", name, source.getMsgId(), by);
            } else if (entity.entityTags().contains("raid")) {
                if (source.getEntity() instanceof ServerPlayer killer) {
                    raidKilledByBots++;
                    LOG.info("[Real] raid {} killed by {}", entity.getType().toShortString(), killer.getGameProfile().name());
                } else {
                    raidDiedOther++;
                    LOG.info("[Real] raid {} died: {}", entity.getType().toShortString(), source.getMsgId());
                }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
    }

    private static String readProperty(String key) {
        return readProperty(key, null);
    }

    private static String readProperty(String key, String def) {
        Path props = Path.of("server.properties");
        if (!Files.exists(props)) return def;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(props, StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            return def;
        }
        return p.getProperty(key, def);
    }

    private static void run(MinecraftServer server, String cmd) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    private void setUpWorld(MinecraftServer server) {
        GameRules gr = server.getGameRules();
        gr.set(GameRules.KEEP_INVENTORY, true, server);
        // every dug block drops an item entity the server checks against each player on every move
        // (ChunkMap.move loops over all tracked entities): with 64 bots and ~5000 drops lying around that
        // loop took the main thread. Off, the trench measures digging, not item tracking.
        drops = Boolean.parseBoolean(readProperty("manhattan-real-drops", "true").trim());
        gr.set(GameRules.BLOCK_DROPS, drops, server);
        LOG.info("[Real] block drops {}", drops ? "on" : "off");
        // a dead bot came back without armour, tools or food (equip() runs once per bot) and died again:
        // keep the inventory, as a server running a bot fleet would
        boolean keep = Boolean.parseBoolean(readProperty("manhattan-real-keep-inventory", "true").trim());
        gr.set(GameRules.KEEP_INVENTORY, keep, server);
        loadBoxes(server);
    }

    /** The current project's boxes, for counting what is left, kept loaded. */
    private void loadBoxes(MinecraftServer server) {
        boxes.clear();
        JsonObject areas = project.getAsJsonObject("places").getAsJsonObject("areas");
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            if (enabled(t) && !simulated(t)) {
                String line = String.format(Locale.ROOT, "REAL_SKIP kind=%s task=%s area=%s",
                        t.has("kind") ? t.get("kind").getAsString() : "-", t.has("id") ? t.get("id").getAsString() : "-",
                        t.has("areaName") ? t.get("areaName").getAsString() : "-");
                LOG.info("[Real] {}", line);
                System.out.println(line);
                continue;
            }
            if (!enabledSimulated(t)) continue;
            int kind = kindCode(t);
            for (JsonElement be : areas.getAsJsonArray(t.get("areaName").getAsString())) {
                JsonArray a = be.getAsJsonArray();
                int[] b = new int[6];
                for (int k = 0; k < 6; k++) b[k] = a.get(k).getAsInt();
                boxes.add(new int[]{Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                        Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5]), kind});
            }
        }
        // keep the job loaded, so the counts see every box (forceload takes at most 256 chunks per call)
        for (int[] bx : boxes) {
            run(server, String.format(Locale.ROOT, "forceload add %d %d %d %d", bx[0], bx[2], bx[3], bx[5]));
        }
        LOG.info("[Real] {} boxes in {} enabled simulated tasks", boxes.size(), countEnabled());
        auditChests(server, "start");
    }

    private int countEnabled() {
        int n = 0;
        for (JsonElement te : project.getAsJsonArray("tasks")) if (enabledSimulated(te.getAsJsonObject())) n++;
        return n;
    }

    private static boolean enabled(JsonObject t) {
        return !t.has("enabled") || t.get("enabled").getAsBoolean();
    }

    private static boolean simulated(JsonObject t) {
        return t.has("kind") && SIMULATED.contains(t.get("kind").getAsString().toUpperCase(Locale.ROOT));
    }

    private static boolean enabledSimulated(JsonObject t) {
        return enabled(t) && simulated(t) && t.has("areaName");
    }

    private static int kindCode(JsonObject t) {
        return switch (t.get("kind").getAsString().toUpperCase(Locale.ROOT)) {
            case "CLEAR_TREES" -> KIND_TREES;
            case "FILL_WATER" -> KIND_FILL;
            default -> KIND_CLEAR;
        };
    }

    private void equip(MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        if (p == null) return;
        run(server, String.format(Locale.ROOT, "tp %s %.1f %.1f %.1f", name, start[0], start[1], start[2]));
        // many bots on one block die of entity cramming: spread them on the ground around the start
        if (bots > 8) {
            run(server, String.format(Locale.ROOT, "spreadplayers %.1f %.1f 1 %d false %s", start[0], start[2],
                    Math.max(4, (int) Math.ceil(Math.sqrt(bots)) + 2), name));
        }
        if (equipped.add(name)) {
            run(server, "clear " + name);
            if (noKit) {
                LOG.info("[Real] equipped {} (no kit)", name);
                return;
            }
            if (wantKit) {
                giveWant(server, name);
                LOG.info("[Real] equipped {} (want-list)", name);
                return;
            }
            String ub = "[unbreakable={}]";
            String prot = "[unbreakable={},enchantments={protection:4}]";
            if (bareKit) {
                run(server, "item replace entity " + name + " armor.head with diamond_helmet" + prot);
                run(server, "item replace entity " + name + " armor.chest with diamond_chestplate" + prot);
                run(server, "item replace entity " + name + " armor.legs with diamond_leggings" + prot);
                run(server, "item replace entity " + name + " armor.feet with diamond_boots" + prot);
                LOG.info("[Real] equipped {} (bare kit)", name);
                return;
            }
            run(server, "give " + name + " diamond_pickaxe" + "[unbreakable={},enchantments={efficiency:5}] 1");
            run(server, "give " + name + " diamond_shovel" + "[unbreakable={},enchantments={efficiency:5}] 1");
            run(server, "give " + name + " diamond_axe" + "[unbreakable={},enchantments={efficiency:5}] 1");
            run(server, "give " + name + " diamond_sword" + "[unbreakable={},enchantments={sharpness:5}] 1");
            run(server, "give " + name + " cooked_beef 64");
            run(server, "give " + name + " dirt 128");
            run(server, "give " + name + " water_bucket 1");
            // to shoot back at archers it cannot reach (skeletons on the trench rim shot the bots in the pit)
            run(server, "give " + name + " bow[unbreakable={},enchantments={infinity:1,power:5}] 1");
            run(server, "give " + name + " arrow 1");
            run(server, "item replace entity " + name + " armor.head with diamond_helmet" + prot);
            run(server, "item replace entity " + name + " armor.chest with diamond_chestplate" + prot);
            run(server, "item replace entity " + name + " armor.legs with diamond_leggings" + prot);
            run(server, "item replace entity " + name + " armor.feet with diamond_boots" + prot);
            run(server, "item replace entity " + name + " weapon.offhand with shield" + ub);
        }
        LOG.info("[Real] equipped {}", name);
    }

    private List<BlockPos> containers(ServerLevel level, String... keys) {
        List<BlockPos> out = new ArrayList<>();
        JsonObject places = project.getAsJsonObject("places");
        for (String key : keys) {
            if (!places.has(key)) continue;
            for (JsonElement el : places.getAsJsonArray(key)) {
                JsonArray a = el.getAsJsonArray();
                int o = a.size() >= 6 ? 3 : 0;
                for (BlockPos q : BlockPos.betweenClosed(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt(),
                        a.get(o).getAsInt(), a.get(o + 1).getAsInt(), a.get(o + 2).getAsInt())) {
                    if (level.getBlockEntity(q) instanceof net.minecraft.world.Container) out.add(q.immutable());
                }
            }
        }
        return out;
    }

    private void fill(MinecraftServer server, BlockPos q, net.minecraft.world.Container c, int slot, String item, String spec, int count) {
        var st = c.getItem(slot);
        int have = st.isEmpty() ? 0 : st.getCount();
        if (have * 2 > count) return;
        run(server, String.format(Locale.ROOT, "item replace block %d %d %d container.%d with %s %d", q.getX(), q.getY(), q.getZ(), slot, spec, count));
        supplied.merge(item, (long) (count - have), Long::sum);
    }

    private void supplyTick(MinecraftServer server) {
        ServerLevel level = server.overworld();
        List<String> slots = new ArrayList<>();
        for (var e : project.getAsJsonObject("survival").getAsJsonObject("want").entrySet()) {
            for (int i = 0; i < 4; i++) slots.add(e.getKey().equals("food") ? "bread" : e.getKey());
        }
        for (BlockPos q : containers(level, "supplyAreas")) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            if (supplyCleared.add(q)) c.clearContent();
            for (int i = 0; i < Math.min(slots.size(), c.getContainerSize()); i++) {
                String item = slots.get(i);
                boolean digs = item.endsWith("_pickaxe") || item.endsWith("_shovel") || item.endsWith("_axe");
                fill(server, q, c, i, item, "minecraft:" + item + (digs ? "[enchantments={efficiency:2,unbreaking:2}]" : ""),
                        item.equals("bread") ? 64 : 1);
            }
        }
        for (BlockPos q : containers(level, "scaffoldAreas")) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            for (int i = 0; i < Math.min(12, c.getContainerSize()); i++) fill(server, q, c, i, "dirt", "minecraft:dirt", 64);
        }
        for (BlockPos q : containers(level, "dumpAreas")) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            int used = 0;
            for (int i = 0; i < c.getContainerSize(); i++) if (!c.getItem(i).isEmpty()) used++;
            if (used < c.getContainerSize() * 2 / 3) continue;
            for (int i = 0; i < c.getContainerSize(); i++) {
                var st = c.getItem(i);
                if (!st.isEmpty()) dumped.merge(id(st.getItem()), (long) st.getCount(), Long::sum);
            }
            c.clearContent();
        }
    }

    private void giveWant(MinecraftServer server, String name) {
        if (!project.has("survival")) return;
        JsonObject sv = project.getAsJsonObject("survival");
        for (String list : new String[]{"want", "keep"}) {
            if (!sv.has(list)) continue;
            for (var e : sv.getAsJsonObject(list).entrySet()) {
                String item = e.getKey().equals("food") ? "bread" : e.getKey();
                boolean digs = item.endsWith("_pickaxe") || item.endsWith("_shovel") || item.endsWith("_axe");
                run(server, "give " + name + " " + item + (digs ? "[enchantments={efficiency:2,unbreaking:2}]" : "")
                        + " " + e.getValue().getAsInt());
            }
        }
    }

    /** After a job with another queued: wait until the count stands still for 3 minutes (leaves decay; at most 20),
     * save the world, log REAL_HOLD and wait for the harness's continue-N file. */
    private void hold(MinecraftServer server) {
        holdTicks++;
        if (holdStage == 1) {
            if (holdTicks % 1200 != 0) return;
            int left = solidLeft(server);
            LOG.info("[Real] REAL_SETTLE job={} min={} left={} {}", jobNo, holdTicks / 1200, left, treeSplit(server));
            holdSame = left == holdLast ? holdSame + 1 : 0;
            holdLast = left;
            if (left > 0 && holdSame < 3 && holdTicks < 24_000) return;
            run(server, "save-all flush");
            LOG.info("[Real] REAL_HOLD job={} left={}", jobNo, left);
            holdStage = 2;
            return;
        }
        if (holdTicks % 20 != 0 || !Files.exists(Path.of("continue-" + jobNo))) return;
        projectPath = queue.poll();
        try {
            projectJson = Files.readString(projectPath, StandardCharsets.UTF_8);
            project = JsonParser.parseString(projectJson).getAsJsonObject();
        } catch (Exception e) {
            LOG.error("[Real] cannot read project {}: {}", projectPath, e.toString());
            projectPath = null;
            return;
        }
        jobNo++;
        jobId = null;
        startSolid = -1;
        holdStage = 0;
        deathsBefore = deaths.values().stream().mapToInt(Integer::intValue).sum();
        retriesLeft = Integer.parseInt(readProperty("manhattan-real-retries", "3").trim());
        stalled.clear();
        streaks.clear();
        LOG.info("[Real] next project {}", projectPath);
        loadBoxes(server);
    }

    /** "logs=N leaves=N" left in the boxes of a tree job, else "". */
    private String treeSplit(MinecraftServer server) {
        if (boxes.isEmpty() || boxes.get(0)[6] != KIND_TREES) return "";
        int[] n = new int[2];
        scan(server, (x, y, z, st, kind) -> n[st.is(net.minecraft.tags.BlockTags.LOGS) ? 0 : 1]++);
        return "logs=" + n[0] + " leaves=" + n[1];
    }

    /** block drops gamerule; off, the bots get no blocks from digging and are topped up instead */
    private boolean drops = true;

    /** Without drops a bot's dirt runs out and it cannot pillar to the trench's upper rows any more: top
     * every bot up to the 128 it started with, as digging would have. */
    private void topUpScaffold(MinecraftServer server) {
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String name = p.getGameProfile().name();
            if (!equipped.contains(name)) continue;
            int have = 0;
            var inv = p.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                var st = inv.getItem(i);
                if (st.is(net.minecraft.world.item.Items.DIRT)) have += st.getCount();
            }
            if (have < 96) run(server, "give " + name + " dirt " + (128 - have));
        }
    }

    private void onTick(MinecraftServer server) {
        if (projectPath == null || finished) return;
        ++ticks;
        if (!drops && !bareKit && ticks % 600 == 0) topUpScaffold(server);
        for (var it = pending.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (ticks - e.getValue() >= 40) {
                equip(server, e.getKey());
                it.remove();
            }
        }
        if (supply && ticks % 20 == 0) supplyTick(server);
        if (holdStage > 0) {
            hold(server);
            return;
        }
        if (ticks % 20 != 0) return;
        if (raidEvery > 0 && jobId != null && ticks % (20 * raidEvery) == 0) raid(server);
        FleetServerMod mod = FleetServerMod.instance();
        FleetManager fm = mod != null ? mod.manager() : null;
        if (fm == null) return;
        long now = System.currentTimeMillis();
        if (jobId == null) {
            int workers = 0;
            for (BotRecord b : fm.botsView()) {
                if (b.online && (b.mode == ClientMode.WORKER || b.mode == ClientMode.BOTH) && equipped.contains(b.name)) workers++;
            }
            if (workers < bots) {
                if (ticks % 400 == 0) LOG.info("[Real] {} of {} workers ready", workers, bots);
                return;
            }
            List<ChunkSpec> sections = plan();
            var policy = new AssignmentPolicy();
            policy.maxBots = bots;
            String id = project.get("id").getAsString();
            System.out.println("REAL_JOB " + jobNo + " " + id);
            String name = project.has("name") ? project.get("name").getAsString() : id;
            jobId = fm.submitJob(id, name, projectJson, "minecraft:overworld", policy, sections, List.of(), "RealJob").jobId;
            jobStartMs = now;
            lastProgressMs = now;
            startSolid = solidLeft(server);
            logLeft(server, "REAL_CENSUS");
            LOG.info("[Real] submitted {} ({} sections, {} solid blocks) to {} workers", jobId, sections.size(), startSolid, bots);
            System.out.println("REAL_START job=" + jobId + " sections=" + sections.size() + " solid=" + startSolid + " bots=" + bots);
            return;
        }
        FleetJob job = fm.jobsView().get(jobId);
        if (job == null) {
            end(server, null, "job vanished");
            return;
        }
        boolean ended = job.status.ended();
        if (!ended && countState(job, ChunkState.DONE) + countState(job, ChunkState.FAILED) == job.chunks.size()
                && countState(job, ChunkState.FAILED) > 0 && retriesLeft > 0) {
            retriesLeft--;
            int n = fm.retryFailedChunks(jobId);
            LOG.info("[Real] retried {} FAILED sections ({} retries left)", n, retriesLeft);
        }
        if (now - lastProgressMs >= 60_000L || ended) {
            lastProgressMs = now;
            progress(server, job, now);
        }
        if (ended) {
            if (countState(job, ChunkState.FAILED) > 0 && retriesLeft > 0) {
                retriesLeft--;
                int n = fm.retryFailedChunks(jobId);
                LOG.info("[Real] job ended {}: retried {} FAILED sections ({} retries left)", job.status, n, retriesLeft);
                if (n > 0) return;
            }
            end(server, job, job.status.name());
        } else if (now - jobStartMs >= timeoutMs) {
            end(server, job, "timeout");
            if (holdStage > 0) fm.cancelJob(jobId);
        }
    }

    private static boolean free(ServerLevel level, BlockPos q) {
        return level.getBlockState(q).getCollisionShape(level, q).isEmpty() && level.getFluidState(q).isEmpty();
    }

    /** A skeleton or pillager (bow or crossbow, fire resistant, persistent, tagged "raid") on free ground 8-14
     * blocks from a random bot, up to 8 above it, where it can see the bot: the archers that shot the trench bots
     * stood on the rim above them. At most a quarter of the bots' count (3 or more) are alive at once. */
    private void raid(MinecraftServer server) {
        ServerLevel level = server.overworld();
        int alive = 0;
        for (var e : level.getAllEntities()) if (e.entityTags().contains("raid") && e.isAlive()) alive++;
        if (alive >= Math.max(3, bots / 4)) return;
        List<ServerPlayer> ps = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.isAlive() && equipped.contains(p.getGameProfile().name())) ps.add(p);
        }
        if (ps.isEmpty()) return;
        ServerPlayer p = ps.get(rnd.nextInt(ps.size()));
        for (int tries = 0; tries < 300; tries++) {
            double ang = rnd.nextDouble() * Math.PI * 2;
            int r = 8 + rnd.nextInt(7);
            int x = (int) Math.floor(p.getX() + r * Math.cos(ang));
            int z = (int) Math.floor(p.getZ() + r * Math.sin(ang));
            for (int dy = 8; dy >= -3; dy--) {
                BlockPos feet = new BlockPos(x, (int) Math.floor(p.getY()) + dy, z);
                if (!level.isLoaded(feet)) break;
                if (!level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), net.minecraft.core.Direction.UP)) continue;
                if (!free(level, feet) || !free(level, feet.above())) continue;
                var eye = new net.minecraft.world.phys.Vec3(x + 0.5, feet.getY() + 1.6, z + 0.5);
                var hit = level.clip(new net.minecraft.world.level.ClipContext(eye, p.getEyePosition(),
                        net.minecraft.world.level.ClipContext.Block.COLLIDER, net.minecraft.world.level.ClipContext.Fluid.NONE, p));
                if (hit.getType() != net.minecraft.world.phys.HitResult.Type.MISS) continue;
                String type = rnd.nextBoolean() ? "skeleton" : "pillager";
                run(server, String.format(Locale.ROOT, "summon minecraft:%s %d.5 %d %d.5", type, x, feet.getY(), z));
                var box = new net.minecraft.world.phys.AABB(feet).inflate(1.0);
                for (var m : level.getEntitiesOfClass(net.minecraft.world.entity.Mob.class, box, e -> !e.entityTags().contains("raid"))) {
                    m.addTag("raid");
                    m.setPersistenceRequired();
                    m.addEffect(new net.minecraft.world.effect.MobEffectInstance(net.minecraft.world.effect.MobEffects.FIRE_RESISTANCE,
                            net.minecraft.world.effect.MobEffectInstance.INFINITE_DURATION));
                    raidSpawned++;
                    LOG.info("[Real] raid {} at {} {} {} near {} ({} up, {} away)", type, x, feet.getY(), z,
                            p.getGameProfile().name(), dy, r);
                }
                return;
            }
        }
    }

    /** Sections as the client's Submit makes them: 16x16 columns per task, Y bands of chunkSizeY from the task's bottom. */
    private List<ChunkSpec> plan() {
        int size = project.has("chunkSize") ? Math.max(1, project.get("chunkSize").getAsInt()) : 16;
        int sizeY = project.has("chunkSizeY") ? project.get("chunkSizeY").getAsInt() : 0;
        JsonObject areas = project.getAsJsonObject("places").getAsJsonObject("areas");
        List<ChunkSpec> out = new ArrayList<>();
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            if (!enabledSimulated(t)) continue;
            String taskId = t.get("id").getAsString();
            int expand = t.has("expand") ? t.get("expand").getAsInt() : 0;
            List<int[]> tb = new ArrayList<>();
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (JsonElement be : areas.getAsJsonArray(t.get("areaName").getAsString())) {
                JsonArray a = be.getAsJsonArray();
                int[] b = {Math.min(a.get(0).getAsInt(), a.get(3).getAsInt()) - expand, Math.min(a.get(1).getAsInt(), a.get(4).getAsInt()),
                        Math.min(a.get(2).getAsInt(), a.get(5).getAsInt()) - expand, Math.max(a.get(0).getAsInt(), a.get(3).getAsInt()) + expand,
                        Math.max(a.get(1).getAsInt(), a.get(4).getAsInt()), Math.max(a.get(2).getAsInt(), a.get(5).getAsInt()) + expand};
                tb.add(b);
                minY = Math.min(minY, b[1]);
                maxY = Math.max(maxY, b[4]);
            }
            boolean bands = sizeY > 0 && maxY - minY + 1 > sizeY;
            TreeSet<String> seen = new TreeSet<>();
            for (int[] b : tb) {
                for (int ax = Math.floorDiv(b[0], size) * size; ax <= b[3]; ax += size) {
                    for (int az = Math.floorDiv(b[2], size) * size; az <= b[5]; az += size) {
                        if (!bands) {
                            String key = taskId + "/" + ax + "," + az;
                            if (seen.add(key)) out.add(spec(key, ax, az, size));
                            continue;
                        }
                        for (int ay = minY; ay <= maxY; ay += sizeY) {
                            if (ay + sizeY - 1 < b[1] || ay > b[4]) continue;
                            String key = taskId + "/" + ax + "," + az + "," + ay;
                            if (seen.add(key)) out.add(spec(key, ax, az, size));
                        }
                    }
                }
            }
        }
        return out;
    }

    private static ChunkSpec spec(String key, int ax, int az, int size) {
        return new ChunkSpec(key, Math.floorDiv(ax, size), Math.floorDiv(az, size), ax + size / 2, az + size / 2);
    }

    private static int countState(FleetJob job, ChunkState st) {
        int n = 0;
        for (ChunkEntry ce : job.chunks.values()) if (ce.state == st) n++;
        return n;
    }

    /** The job is done when no block but air and bedrock is left in the boxes: fluids and plants count too. */
    private static boolean counts(BlockState st) {
        return !st.isAir() && !st.is(net.minecraft.world.level.block.Blocks.BEDROCK);
    }

    /** What is left for a box's kind: clear counts {@link #counts}, trees count logs and leaves, a water fill
     * counts fluid cells. */
    private static boolean counts(ServerLevel level, BlockPos q, BlockState st, int kind) {
        return switch (kind) {
            case KIND_TREES -> st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES);
            case KIND_FILL -> !level.getFluidState(q).isEmpty();
            default -> counts(st);
        };
    }

    private interface Cell {
        void at(int x, int y, int z, BlockState st, int kind);
    }

    /** Every cell of the job's boxes that still {@link #counts}, once, read section by section: sections whose
     * palette holds nothing that counts are skipped, so 100 boxes of 64x64x64 take a fraction of a second (cell by
     * cell with a set of seen positions it was 29 million lookups on the server thread every minute). */
    private void scan(MinecraftServer server, Cell cell) {
        ServerLevel level = server.overworld();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int i = 0; i < boxes.size(); i++) {
            int[] b = boxes.get(i);
            List<int[]> earlier = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                int[] o = boxes.get(j);
                if (o[0] <= b[3] && b[0] <= o[3] && o[1] <= b[4] && b[1] <= o[4] && o[2] <= b[5] && b[2] <= o[5]) earlier.add(o);
            }
            for (int cx = b[0] >> 4; cx <= b[3] >> 4; cx++) for (int cz = b[2] >> 4; cz <= b[5] >> 4; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (int sy = b[1] >> 4; sy <= b[4] >> 4; sy++) {
                    int si = level.getSectionIndexFromSectionY(sy);
                    if (si < 0 || si >= chunk.getSectionsCount()) continue;
                    var sec = chunk.getSection(si);
                    if (sec.hasOnlyAir() || !sec.maybeHas(st -> mayCount(st, b[6]))) continue;
                    int x0 = Math.max(b[0], cx << 4), x1 = Math.min(b[3], (cx << 4) + 15);
                    int y0 = Math.max(b[1], sy << 4), y1 = Math.min(b[4], (sy << 4) + 15);
                    int z0 = Math.max(b[2], cz << 4), z1 = Math.min(b[5], (cz << 4) + 15);
                    for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                        BlockState st = sec.getBlockState(x & 15, y & 15, z & 15);
                        if (!mayCount(st, b[6]) || !counts(level, q.set(x, y, z), st, b[6])) continue;
                        boolean dup = false;
                        for (int[] o : earlier) {
                            dup |= o[0] <= x && x <= o[3] && o[1] <= y && y <= o[4] && o[2] <= z && z <= o[5];
                        }
                        if (!dup) cell.at(x, y, z, st, b[6]);
                    }
                }
            }
        }
    }

    private static boolean mayCount(BlockState st, int kind) {
        return switch (kind) {
            case KIND_TREES -> st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES);
            case KIND_FILL -> !st.getFluidState().isEmpty();
            default -> counts(st);
        };
    }

    /** Blocks left in the job's boxes, by {@link #counts}. */
    private int solidLeft(MinecraftServer server) {
        int[] n = new int[1];
        scan(server, (x, y, z, st, kind) -> n[0]++);
        return n[0];
    }

    private void progress(MinecraftServer server, FleetJob job, long now) {
        long c0 = System.nanoTime();
        int left = solidLeft(server);
        long countMs = (System.nanoTime() - c0) / 1_000_000L;
        int dead = deaths.values().stream().mapToInt(Integer::intValue).sum() - deathsBefore;
        long min = (now - jobStartMs) / 60_000L;
        String line = String.format(Locale.ROOT,
                "REAL_PROGRESS min=%d done=%d failed=%d total=%d solid_left=%d cleared=%d deaths=%d status=%s%s%s mspt=%.1f count_ms=%d players=%d",
                min, countState(job, ChunkState.DONE), countState(job, ChunkState.FAILED), job.chunks.size(),
                left, startSolid - left, dead, job.status, raidStats(),
                boxes.isEmpty() || boxes.get(0)[6] != KIND_TREES ? "" : " " + treeSplit(server),
                server.getAverageTickTimeNanos() / 1e6, countMs, server.getPlayerList().getPlayerCount());
        LOG.info("[Real] {}", line);
        StringBuilder where = new StringBuilder();
        for (var p : server.getPlayerList().getPlayers()) {
            var below = p.blockPosition().below();
            where.append(String.format(Locale.ROOT, " %s@%.2f,%.2f,%.2f[%s %s]", p.getGameProfile().name(), p.getX(), p.getY(),
                    p.getZ(), p.onGround() ? "ground" : "air",
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(p.level().getBlockState(below).getBlock()).getPath()));
        }
        int items = 0, others = 0;
        for (var e : server.overworld().getAllEntities()) {
            if (e instanceof net.minecraft.world.entity.item.ItemEntity) items++;
            else if (!(e instanceof ServerPlayer)) others++;
        }
        if (supply) LOG.info("[Real] REAL_SUPPLY job={} in={} out={}", jobNo, supplied, dumped);
        LOG.info("[Real] REAL_ENTITIES items={} others={}", items, others);
        LOG.info("[Real] REAL_BOTS{}", where);
        JsonObject r = new JsonObject();
        r.addProperty("min", min);
        r.addProperty("done", countState(job, ChunkState.DONE));
        r.addProperty("failed", countState(job, ChunkState.FAILED));
        r.addProperty("total", job.chunks.size());
        r.addProperty("solid_left", left);
        r.addProperty("deaths", dead);
        try (Writer w = Files.newBufferedWriter(Path.of("real-progress.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(r + "\n");
        } catch (IOException ignored) {
        }
        auditBots(server, min);
    }

    // ---- dry-run audit: real-audit.jsonl ------------------------------------------------------------------

    private static void audit(JsonObject o) {
        try (Writer w = Files.newBufferedWriter(Path.of("real-audit.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(o + "\n");
        } catch (IOException ignored) {
        }
    }

    private static String id(net.minecraft.world.item.Item item) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    /** Every container in the project's chest places (the *Chest / *Chests points and the *Areas boxes but the
     * job's own areas and protected areas), with what it holds: "chests" lines at the start and the end. */
    private void auditChests(MinecraftServer server, String when) {
        ServerLevel level = server.overworld();
        JsonObject places = project.getAsJsonObject("places");
        JsonArray chests = new JsonArray();
        Set<Long> seen = new HashSet<>();
        for (var e : places.entrySet()) {
            String key = e.getKey();
            if (key.equals("areas") || key.equals("areaRoles") || key.equals("protectedAreas") || key.startsWith("bed")
                    || key.equals("extraBeds")) continue;
            String role = key.replaceAll("^extra", "").replaceAll("(Chests?|Areas)$", "").toLowerCase(Locale.ROOT);
            List<int[]> spots = new ArrayList<>();
            JsonElement v = e.getValue();
            if (!v.isJsonArray()) continue;
            JsonArray arr = v.getAsJsonArray();
            if (arr.size() == 3 && arr.get(0).isJsonPrimitive()) {
                spots.add(new int[]{arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt(),
                        arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt()});
            } else {
                for (JsonElement el : arr) {
                    if (!el.isJsonArray()) continue;
                    JsonArray a = el.getAsJsonArray();
                    if (a.size() == 3) spots.add(new int[]{a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt(),
                            a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()});
                    else if (a.size() >= 6) spots.add(new int[]{Math.min(a.get(0).getAsInt(), a.get(3).getAsInt()),
                            Math.min(a.get(1).getAsInt(), a.get(4).getAsInt()), Math.min(a.get(2).getAsInt(), a.get(5).getAsInt()),
                            Math.max(a.get(0).getAsInt(), a.get(3).getAsInt()), Math.max(a.get(1).getAsInt(), a.get(4).getAsInt()),
                            Math.max(a.get(2).getAsInt(), a.get(5).getAsInt())});
                }
            }
            for (int[] b : spots) {
                for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                    BlockPos q = new BlockPos(x, y, z);
                    if (!seen.add(q.asLong())) continue;
                    level.getChunk(q); // loads the chunk if needed
                    if (!(level.getBlockEntity(q) instanceof net.minecraft.world.Container c)) continue;
                    JsonObject items = new JsonObject();
                    for (int i = 0; i < c.getContainerSize(); i++) {
                        var st = c.getItem(i);
                        if (st.isEmpty()) continue;
                        String n = id(st.getItem());
                        items.addProperty(n, (items.has(n) ? items.get(n).getAsInt() : 0) + st.getCount());
                    }
                    JsonObject ch = new JsonObject();
                    ch.addProperty("pos", x + "," + y + "," + z);
                    ch.addProperty("role", role);
                    ch.addProperty("block", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(level.getBlockState(q).getBlock()).getPath());
                    ch.addProperty("slots", c.getContainerSize());
                    ch.add("items", items);
                    chests.add(ch);
                }
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", "chests");
        o.addProperty("when", when);
        o.add("chests", chests);
        audit(o);
        LOG.info("[Real] REAL_CHESTS when={} containers={}", when, chests.size());
    }

    /** Per bot, every minute: the item stats (broken, used, picked up, crafted), what it carries, food and
     * health; and a "stall" line when it has gone without a pickaxe or shovel, without food while hungry, without
     * blocks, or without moving, for 3 minutes. */
    private void auditBots(MinecraftServer server, long min) {
        long now = System.currentTimeMillis();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String name = p.getGameProfile().name();
            if (!equipped.contains(name)) continue;
            var stats = p.getStats();
            JsonObject broken = new JsonObject(), used = new JsonObject(), picked = new JsonObject(), crafted = new JsonObject();
            for (var item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
                int b = stats.getValue(net.minecraft.stats.Stats.ITEM_BROKEN.get(item));
                int u = stats.getValue(net.minecraft.stats.Stats.ITEM_USED.get(item));
                int k = stats.getValue(net.minecraft.stats.Stats.ITEM_PICKED_UP.get(item));
                int c = stats.getValue(net.minecraft.stats.Stats.ITEM_CRAFTED.get(item));
                if (b > 0) broken.addProperty(id(item), b);
                if (u > 0) used.addProperty(id(item), u);
                if (k > 0) picked.addProperty(id(item), k);
                if (c > 0) crafted.addProperty(id(item), c);
            }
            JsonObject inv = new JsonObject();
            boolean tool = false, food = false, blocks = false;
            var in = p.getInventory();
            for (int i = 0; i < in.getContainerSize(); i++) {
                var st = in.getItem(i);
                if (st.isEmpty()) continue;
                String n = id(st.getItem());
                inv.addProperty(n, (inv.has(n) ? inv.get(n).getAsInt() : 0) + st.getCount());
                if (n.endsWith("_pickaxe") || n.endsWith("_shovel")) tool = true;
                if (st.has(net.minecraft.core.component.DataComponents.FOOD)) food = true;
                if (st.getItem() instanceof net.minecraft.world.item.BlockItem) blocks = true;
            }
            int foodLevel = p.getFoodData().getFoodLevel();
            JsonObject o = new JsonObject();
            o.addProperty("type", "bot");
            o.addProperty("min", min);
            o.addProperty("bot", name);
            o.addProperty("pos", String.format(Locale.ROOT, "%.1f,%.1f,%.1f", p.getX(), p.getY(), p.getZ()));
            o.addProperty("health", p.getHealth());
            o.addProperty("food", foodLevel);
            o.addProperty("deaths", deaths.getOrDefault(name, 0));
            o.add("broken", broken);
            o.add("used", used);
            o.add("picked", picked);
            o.add("crafted", crafted);
            o.add("inv", inv);
            audit(o);
            // stalls
            double[] lm = lastMove.get(name);
            if (lm == null || Math.abs(p.getX() - lm[0]) + Math.abs(p.getY() - lm[1]) + Math.abs(p.getZ() - lm[2]) > 2) {
                lm = new double[]{p.getX(), p.getY(), p.getZ(), now};
                lastMove.put(name, lm);
            }
            Set<String> now3 = new HashSet<>();
            if (!tool) now3.add("no_tool");
            if (!food && foodLevel <= 6) now3.add("no_food");
            if (!blocks) now3.add("no_blocks");
            if (now - (long) lm[3] >= 180_000L) now3.add("stuck");
            Set<String> before = stalled.computeIfAbsent(name, k -> new HashSet<>());
            Map<String, Integer> streak = streaks.computeIfAbsent(name, k -> new HashMap<>());
            streak.keySet().retainAll(now3);
            for (String reason : now3) {
                // a missing item counts once it was missing at 4 checks in a row (3 minutes): a bot with no kit
                // first walks to the chests; "stuck" already waited 3 minutes
                int n = streak.merge(reason, 1, Integer::sum);
                if (!reason.equals("stuck") && n < 4) continue;
                if (before.add(reason)) {
                    JsonObject s = new JsonObject();
                    s.addProperty("type", "stall");
                    s.addProperty("min", min);
                    s.addProperty("bot", name);
                    s.addProperty("reason", reason);
                    s.addProperty("pos", String.format(Locale.ROOT, "%d,%d,%d", p.getBlockX(), p.getBlockY(), p.getBlockZ()));
                    audit(s);
                    String line = String.format(Locale.ROOT, "REAL_STALL bot=%s reason=%s pos=%d,%d,%d min=%d", name, reason,
                            p.getBlockX(), p.getBlockY(), p.getBlockZ(), min);
                    LOG.info("[Real] {}", line);
                }
            }
            // a reason that cleared may come back later as a new stall
            before.retainAll(now3);
        }
    }

    private void end(MinecraftServer server, FleetJob job, String why) {
        if (queue.isEmpty()) finished = true;
        else {
            holdStage = 1;
            holdTicks = 0;
            holdLast = -1;
            holdSame = 0;
        }
        int left = solidLeft(server);
        int dead = deaths.values().stream().mapToInt(Integer::intValue).sum() - deathsBefore;
        long sec = (System.currentTimeMillis() - jobStartMs) / 1000L;
        String line = String.format(Locale.ROOT,
                "REAL_RESULT pass=%s end=%s seconds=%d bots=%d done=%d failed=%d total=%d solid_start=%d solid_left=%d deaths=%d%s",
                left == 0, why, sec, bots, job == null ? 0 : countState(job, ChunkState.DONE),
                job == null ? 0 : countState(job, ChunkState.FAILED), job == null ? 0 : job.chunks.size(),
                startSolid, left, dead, raidStats() + " " + treeSplit(server) + " job=" + jobNo);
        LOG.info("[Real] {}", line);
        System.out.println(line);
        if (left > 0) logLeft(server, "REAL_LEFT");
        auditBots(server, (System.currentTimeMillis() - jobStartMs) / 60_000L);
        auditChests(server, "end");
    }

    private String raidStats() {
        return raidEvery <= 0 ? "" : String.format(Locale.ROOT, " raid=%d killed=%d raid_other=%d", raidSpawned,
                raidKilledByBots, raidDiedOther);
    }

    /** What is left in the boxes: counts by block and by whether it touches fluid, and the first positions. */
    private void logLeft(MinecraftServer server, String tag) {
        ServerLevel level = server.overworld();
        java.util.Map<String, Integer> byBlock = new java.util.TreeMap<>();
        int[] n = new int[2];
        StringBuilder first = new StringBuilder();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        scan(server, (x, y, z, st, kind) -> {
            String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
            boolean touches = false;
            for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
                q.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
                if (!level.getFluidState(q).isEmpty()) touches = true;
            }
            if (touches) n[0]++;
            byBlock.merge(name + (touches ? "(wet)" : ""), 1, Integer::sum);
            if (n[1]++ < 40) first.append(String.format(Locale.ROOT, " %d,%d,%d:%s%s", x, y, z, name, touches ? "(wet)" : ""));
        });
        int wet = n[0];
        String msg = tag + " wet=" + wet + " by_block=" + byBlock + " first=" + first;
        LOG.info("[Real] {}", msg);
        System.out.println(msg);
    }
}

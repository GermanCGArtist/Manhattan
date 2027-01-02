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
 * the project's enabled tasks of the {@link #SIMULATED} kinds into Fleet sections the way the client's Submit does
 * (16x16 columns; digging in Y bands of the project's {@code chunkSizeY}) and submits them to every worker; a task
 * that cannot run here is logged as REAL_SKIP with the reason. Every minute it logs {@code REAL_PROGRESS}
 * (sections done/failed, cells left, deaths) and appends it to {@code real-progress.jsonl}; when
 * the job ends, or {@code manhattan-real-timeout} seconds pass, it logs {@code REAL_TASK} per task and
 * {@code REAL_RESULT}. FAILED sections are retried up to {@code manhattan-real-retries} times before the job counts
 * as ended. What "left" means for each kind: {@link #judge}.
 */
public final class RealJobBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-real");

    private Path projectPath;
    private int bots;
    private double[] start;
    private List<BlockPos> startSpots;
    private int placed;
    private long timeoutMs;
    private int retriesLeft;
    private String projectJson;
    private JsonObject project;
    /** Task kinds a dry run gives to the bots; the rest of a project is skipped and logged as REAL_SKIP. */
    static final Set<String> SIMULATED = Set.of("CLEAR_AREA", "CLEAR_TREES", "FILL_WATER", "MINE", "DRAIN", "FLOOD", "SCHEM_BUILD", "STRIP_MINE");

    enum Kind { CLEAR_AREA, CLEAR_TREES, FILL_WATER, MINE, DRAIN, FLOOD, SCHEM_BUILD, STRIP_MINE }

    /** What one box of a task (or a whole schematic) has to look like at the end. */
    private static final class Check {
        String task;
        Kind kind;
        /** x0 y0 z0 x1 y1 z1; for a schematic its bounds. */
        int[] box;
        /** MINE: the named blocks. */
        final Set<net.minecraft.world.level.block.Block> ores = new HashSet<>();
        /** SCHEM_BUILD: the wanted blocks, also by chunk. */
        SchemPlan plan;
        final Map<Long, List<BlockPos>> byChunk = new LinkedHashMap<>();
        String mode = "add";
        /** SCHEM_BUILD in "add" mode: cells that held another block when the job began. That mode leaves them. */
        final Set<Long> foreign = new HashSet<>();

        boolean covers(int x, int y, int z) {
            if (x < box[0] || x > box[3] || y < box[1] || y > box[4] || z < box[2] || z > box[5]) return false;
            return plan == null || plan.cells.containsKey(BlockPos.asLong(x, y, z));
        }
    }

    /** The checks of the enabled simulated tasks, in the tasks' order. */
    private final List<Check> checks = new ArrayList<>();
    /** Ids of the tasks that run, and of those no worker can finish as they are written (the run cannot pass). */
    private final Set<String> running = new HashSet<>();
    private final Set<String> invalid = new TreeSet<>();
    private final Map<String, Integer> startByTask = new LinkedHashMap<>();
    private final Set<String> equipped = new HashSet<>();
    private final Map<String, Integer> pending = new LinkedHashMap<>();
    private final Map<String, Integer> deaths = new HashMap<>();
    private int ticks;
    private String jobId;
    private long jobStartMs;
    private long lastProgressMs;
    private int startSolid = -1;
    /** When the last job ended (0: it runs) and since when its leaves' count stands still. */
    private long jobEndMs, settleSince;
    private int settleLast;
    private boolean finished;
    /** Test of the bots' defence: every this many seconds a skeleton or pillager appears near a working bot
     * (0 = off), see {@link #raid}. */
    private int raidEvery;
    /** manhattan-real-kit=bare: armour only; the bots fetch tools, food and dirt from the project's chests.
     * manhattan-real-kit=none: the bots start with nothing at all, as on a real server (dry runs). */
    private boolean bareKit, noKit;
    /** manhattan-real-kit=own: the bots keep what their player files hold. */
    private boolean ownKit;
    /** manhattan-real-start=spawn: the bots stay where the server put them and walk from there. */
    private boolean walkFromSpawn;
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
    /** manhattan-real-restock=true: the chests stay as they are in the world. Only a wanted item (or dirt in the scaffold
     * chests) that has nearly run out is added, into free slots. What was added is counted (REAL_RESTOCK lines): what the
     * real chests are short of. */
    private boolean restock;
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
        String from = readProperty("manhattan-real-start", "0 80 0").trim();
        walkFromSpawn = from.equals("spawn");
        String[] s = (walkFromSpawn ? "0 0 0" : from).split("\\s+");
        start = new double[]{Double.parseDouble(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2])};
        timeoutMs = 1000L * Long.parseLong(readProperty("manhattan-real-timeout", "3600").trim());
        retriesLeft = Integer.parseInt(readProperty("manhattan-real-retries", "3").trim());
        raidEvery = Integer.parseInt(readProperty("manhattan-real-raid", "0").trim());
        String kit = readProperty("manhattan-real-kit", "full").trim();
        noKit = "none".equalsIgnoreCase(kit);
        ownKit = "own".equalsIgnoreCase(kit);
        supply = Boolean.parseBoolean(readProperty("manhattan-real-supply", "false").trim());
        restock = Boolean.parseBoolean(readProperty("manhattan-real-restock", "false").trim());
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
        Metrics.register();
        if (projectJson.contains("STRIP_MINE")) MineReport.register();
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
        String paste = readProperty("manhattan-real-paste", "").trim();
        if (!paste.isEmpty()) {
            try {
                MineReport.paste(server.overworld(), Path.of(paste));
                // (in place of the beds a base has: from the old spawn it was 400 blocks through the night, and the bots died again)
                String[] at = readProperty("manhattan-real-start", "0 80 0").trim().split("\\s+");
                if (at.length == 3) run(server, "setworldspawn " + (int) Math.floor(Double.parseDouble(at[0])) + " " + (int) Math.floor(Double.parseDouble(at[1])) + " " + (int) Math.floor(Double.parseDouble(at[2])));
            } catch (Exception e) {
                LOG.error("[Real] cannot paste {}: {}", paste, e.toString());
            }
        }
        loadBoxes(server);
    }

    private boolean strip() {
        return checks.stream().anyMatch(c -> c.kind == Kind.STRIP_MINE);
    }

    /** The current project's checks, for counting what is left, with their land kept loaded. */
    private void loadBoxes(MinecraftServer server) {
        checks.clear();
        running.clear();
        invalid.clear();
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            if (!enabled(t)) continue;
            String why = addChecks(t);
            if (why == null) {
                running.add(text(t, "id"));
                continue;
            }
            say(String.format(Locale.ROOT, "REAL_SKIP kind=%s task=%s area=%s why=%s", text(t, "kind"), text(t, "id"), text(t, "areaName"), why));
        }
        // keep the job loaded, so the counts see every box (forceload takes at most 256 chunks per call)
        for (Check c : checks) {
            for (int x = c.box[0] >> 8 << 8; x <= c.box[3]; x += 256) for (int z = c.box[2] >> 8 << 8; z <= c.box[5]; z += 256) {
                run(server, String.format(Locale.ROOT, "forceload add %d %d %d %d", Math.max(x, c.box[0]), Math.max(z, c.box[2]),
                        Math.min(x + 255, c.box[3]), Math.min(z + 255, c.box[5])));
            }
        }
        LOG.info("[Real] {} boxes in {} enabled simulated tasks", checks.size(), running.size());
        placeBeds(server);
        auditChests(server, "start");
    }

    /** Adds the task's checks; returns why it cannot run here, or null. */
    private String addChecks(JsonObject t) {
        String kindName = text(t, "kind").toUpperCase(Locale.ROOT);
        if (!SIMULATED.contains(kindName)) return "bots do not run this kind in a dry run";
        Kind kind = Kind.valueOf(kindName);
        String id = text(t, "id");
        if (kind == Kind.SCHEM_BUILD) {
            Check c = new Check();
            try {
                c.plan = SchemPlan.of(project, text(t, "placement"));
            } catch (Exception e) {
                return e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (!c.plan.unknown.isEmpty()) LOG.warn("[Real] task {}: blocks this Minecraft version does not have: {}", id, c.plan.unknown);
            c.task = id;
            c.kind = kind;
            if (!text(t, "schemMode").isBlank()) c.mode = text(t, "schemMode").toLowerCase(Locale.ROOT);
            c.box = new int[]{Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
            for (long at : c.plan.cells.keySet()) {
                BlockPos q = BlockPos.of(at);
                int[] v = {q.getX(), q.getY(), q.getZ()};
                for (int k = 0; k < 3; k++) {
                    c.box[k] = Math.min(c.box[k], v[k]);
                    c.box[k + 3] = Math.max(c.box[k + 3], v[k]);
                }
                c.byChunk.computeIfAbsent(net.minecraft.world.level.ChunkPos.pack(v[0] >> 4, v[2] >> 4), k -> new ArrayList<>()).add(q);
            }
            checks.add(c);
            return null;
        }
        List<int[]> boxes = areaBoxes(t);
        if (boxes.isEmpty()) return "area '" + text(t, "areaName") + "' has no boxes";
        Set<net.minecraft.world.level.block.Block> ores = new HashSet<>();
        if (kind == Kind.MINE) {
            boolean named = false;
            if (t.has("mineBlocks") && t.get("mineBlocks").isJsonArray()) for (JsonElement e : t.getAsJsonArray("mineBlocks")) {
                named = true;
                var key = net.minecraft.resources.Identifier.tryParse(e.getAsString().trim());
                var block = key == null ? null : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(key).orElse(null);
                if (block != null) ores.add(block);
                else {
                    invalid.add(id);
                    say("REAL_INVALID task=" + id + " why=no block '" + e.getAsString() + "'");
                }
            }
            if (!named) {
                invalid.add(id);
                say("REAL_INVALID task=" + id + " why=MINE needs block names (mineBlocks)");
            }
        }
        for (int[] b : boxes) {
            Check c = new Check();
            c.task = id;
            c.kind = kind;
            c.box = b;
            c.ores.addAll(ores);
            checks.add(c);
        }
        return null;
    }

    /** The boxes of a task's area as drawn (its {@code expand} only widens the sections), corners sorted. */
    private List<int[]> areaBoxes(JsonObject t) {
        List<int[]> out = new ArrayList<>();
        JsonObject areas = project.getAsJsonObject("places").getAsJsonObject("areas");
        String name = text(t, "areaName");
        if (areas == null || !areas.has(name)) return out;
        for (JsonElement be : areas.getAsJsonArray(name)) {
            JsonArray a = be.getAsJsonArray();
            int[] b = new int[6];
            for (int k = 0; k < 3; k++) {
                b[k] = Math.min(a.get(k).getAsInt(), a.get(k + 3).getAsInt());
                b[k + 3] = Math.max(a.get(k).getAsInt(), a.get(k + 3).getAsInt());
            }
            out.add(b);
        }
        return out;
    }

    private static void say(String line) {
        LOG.info("[Real] {}", line);
        System.out.println(line);
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static boolean enabled(JsonObject t) {
        return !t.has("enabled") || t.get("enabled").getAsBoolean();
    }

    /** The floor around a start under a roof, nearest first; empty with open sky over it. (spreadplayers takes the highest
     * block of a column: it put 16 bots on top of the tower they were to start in.) */
    private List<BlockPos> startSpots(ServerLevel level) {
        if (startSpots != null) return startSpots;
        startSpots = new ArrayList<>();
        BlockPos from = BlockPos.containing(start[0], start[1], start[2]);
        level.getChunk(from); // (of a chunk not loaded the height is the world's floor)
        if (level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, from.getX(), from.getZ()) <= from.getY() + 1) return startSpots;
        Set<BlockPos> seen = new HashSet<>(Set.of(from));
        java.util.ArrayDeque<BlockPos> open = new java.util.ArrayDeque<>(seen);
        while (!open.isEmpty() && startSpots.size() < bots) {
            BlockPos q = open.poll();
            boolean stands = passable(level, q) && passable(level, q.above()) && !passable(level, q.below());
            // (the start can be the bed itself: on past what stands right beside it)
            if (!stands && q.distManhattan(from) > 2) continue;
            if (stands) startSpots.add(q);
            for (BlockPos n : List.of(q.east(), q.south(), q.west(), q.north())) if (seen.add(n)) open.add(n);
        }
        LOG.info("[Real] the start is under a roof: {} spots on its floor", startSpots.size());
        return startSpots;
    }

    private static boolean passable(ServerLevel level, BlockPos q) {
        return level.getBlockState(q).getCollisionShape(level, q).isEmpty();
    }

    /** manhattan-real-beds=true: a bed at each of the project's bed spots that has none (the base as the project describes it). */
    private void placeBeds(MinecraftServer server) {
        if (!Boolean.parseBoolean(readProperty("manhattan-real-beds", "false").trim())) return;
        JsonObject places = project.getAsJsonObject("places");
        if (!places.has("bedPool")) return;
        ServerLevel level = server.overworld();
        for (JsonElement e : places.getAsJsonArray("bedPool")) {
            JsonArray a = e.getAsJsonArray();
            BlockPos q = new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
            if (id(level.getBlockState(q).getBlock().asItem()).endsWith("_bed")) continue;
            net.minecraft.core.Direction to = null;
            for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                if (to == null && level.getBlockState(q.relative(d)).isAir() && !passable(level, q.relative(d).below())) to = d;
            }
            if (to == null || !level.getBlockState(q).isAir()) {
                LOG.info("[Real] REAL_BED at {} no room", q.toShortString());
                continue;
            }
            BlockPos head = q.relative(to);
            String how = "setblock %d %d %d minecraft:red_bed[facing=%s,part=%s] strict";
            run(server, String.format(Locale.ROOT, how, q.getX(), q.getY(), q.getZ(), to.getName(), "foot"));
            run(server, String.format(Locale.ROOT, how, head.getX(), head.getY(), head.getZ(), to.getName(), "head"));
            LOG.info("[Real] REAL_BED at {} placed: {}", q.toShortString(), level.getBlockState(q));
        }
    }

    private void equip(MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        if (p == null) return;
        if (!walkFromSpawn) run(server, String.format(Locale.ROOT, "tp %s %.1f %.1f %.1f", name, start[0], start[1], start[2]));
        // many bots on one block die of entity cramming: spread them on the ground around the start
        if (!walkFromSpawn && bots > 8 && startSpots(server.overworld()).size() > 1) {
            BlockPos at = startSpots.get(placed++ % startSpots.size());
            run(server, String.format(Locale.ROOT, "tp %s %d.5 %d %d.5", name, at.getX(), at.getY(), at.getZ()));
        } else if (!walkFromSpawn && bots > 8) {
            run(server, String.format(Locale.ROOT, "spreadplayers %.1f %.1f 1 %d false %s", start[0], start[2],
                    Math.max(4, (int) Math.ceil(Math.sqrt(bots)) + 2), name));
        }
        if (equipped.add(name)) {
            if (ownKit) {
                LOG.info("[Real] equipped {} (its own things) at {}", name, p.blockPosition().toShortString());
                return;
            }
            run(server, "clear " + name);
            if (noKit) {
                LOG.info("[Real] equipped {} (no kit) at {}", name, p.blockPosition().toShortString());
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
                fill(server, q, c, i, item, "minecraft:" + item + (digs ? tools(item) : ""),
                        item.equals("bread") || item.equals("torch") ? 64 : 1);
            }
        }
        var kept = project.getAsJsonObject("survival").getAsJsonObject("keep");
        String keep = kept == null || kept.isEmpty() ? "dirt" : kept.keySet().iterator().next();
        for (BlockPos q : containers(level, "scaffoldAreas")) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            for (int i = 0; i < Math.min(12, c.getContainerSize()); i++) fill(server, q, c, i, keep, "minecraft:" + keep, 64);
        }
        // (a strip mine tries out the storage: what is in it stays in it)
        if (!strip()) for (BlockPos q : containers(level, "dumpAreas")) {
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

    /** Adds a wanted item when the chests of its areas hold fewer than `low`: `add` slots of it, only into free ones. */
    private void topUp(MinecraftServer server, String key, String item, String spec, int per, int low, int add,
                       java.util.function.Predicate<net.minecraft.world.item.ItemStack> same) {
        ServerLevel level = server.overworld();
        List<BlockPos> at = containers(level, key);
        int have = 0;
        for (BlockPos q : at) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            for (int i = 0; i < c.getContainerSize(); i++) if (!c.getItem(i).isEmpty() && same.test(c.getItem(i))) have += c.getItem(i).getCount();
        }
        if (have >= low) return;
        for (BlockPos q : at) {
            var c = (net.minecraft.world.Container) level.getBlockEntity(q);
            for (int i = 0; i < c.getContainerSize() && add > 0; i++) {
                if (!c.getItem(i).isEmpty()) continue;
                run(server, String.format(Locale.ROOT, "item replace block %d %d %d container.%d with %s %d", q.getX(), q.getY(), q.getZ(), i, spec, per));
                if (c.getItem(i).isEmpty()) continue;
                supplied.merge(item, (long) per, Long::sum);
                add--;
            }
        }
    }

    private void restockTick(MinecraftServer server) {
        if (!project.has("survival") || !project.getAsJsonObject("survival").has("want")) return;
        // (never less than all bots take on one trip: 16 bots at once found a chest of 4 pickaxes, and went off to work with none)
        for (var e : project.getAsJsonObject("survival").getAsJsonObject("want").entrySet()) {
            String item = e.getKey();
            int all = bots * Math.max(1, e.getValue().getAsInt());
            if (item.equals("food")) {
                topUp(server, "supplyAreas", "bread", "minecraft:bread", 64, Math.max(256, all), Math.max(8, all / 64 + 1),
                        st -> st.has(net.minecraft.core.component.DataComponents.FOOD));
                continue;
            }
            // (any pickaxe, shovel or sword will do for a bot)
            String kind = item.substring(item.lastIndexOf('_') + 1);
            boolean digs = kind.equals("pickaxe") || kind.equals("shovel") || kind.equals("axe");
            topUp(server, "supplyAreas", item, "minecraft:" + item + (digs ? "[enchantments={efficiency:2,unbreaking:2}]" : ""), 1, Math.max(4, all), Math.max(16, all),
                    st -> digs || kind.equals("sword") ? id(st.getItem()).endsWith("_" + kind) : id(st.getItem()).endsWith(item));
        }
        topUp(server, "scaffoldAreas", "dirt", "minecraft:dirt", 64, Math.max(1024, bots * 512), Math.max(32, bots * 8), st -> id(st.getItem()).endsWith("dirt"));
    }

    /** The enchantments of the tools handed out: manhattan-real-tools, e.g. efficiency:5,unbreaking:3. Fortune on pickaxes only. */
    private static String tools(String item) {
        String e = readProperty("manhattan-real-tools", "efficiency:2,unbreaking:2").trim();
        if (!item.endsWith("_pickaxe")) e = e.replaceAll(",?fortune:\\d", "");
        return "[enchantments={" + e + "}]";
    }

    private void giveWant(MinecraftServer server, String name) {
        if (!project.has("survival")) return;
        JsonObject sv = project.getAsJsonObject("survival");
        for (String list : new String[]{"want", "keep"}) {
            if (!sv.has(list)) continue;
            for (var e : sv.getAsJsonObject(list).entrySet()) {
                String item = e.getKey().equals("food") ? "bread" : e.getKey();
                boolean digs = item.endsWith("_pickaxe") || item.endsWith("_shovel") || item.endsWith("_axe");
                run(server, "give " + name + " " + item + (digs ? tools(item) : "")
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
        if (checks.isEmpty() || checks.get(0).kind != Kind.CLEAR_TREES) return "";
        int[] n = new int[2];
        scan(server, (x, y, z, st, c) -> {
            if (c.kind == Kind.CLEAR_TREES) n[st.is(net.minecraft.tags.BlockTags.LOGS) ? 0 : 1]++;
        });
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
        if (restock && ticks % 100 == 0) restockTick(server);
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
            noteForeign(server);
            startByTask.clear();
            startByTask.putAll(leftByTask(server));
            startSolid = solidLeft(server);
            logLeft(server, "REAL_CENSUS");
            LOG.info("[Real] submitted {} ({} sections, {} cells to do) to {} workers", jobId, sections.size(), startSolid, bots);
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
        if (now - lastProgressMs >= 60_000L || ended && jobEndMs == 0) {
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
            if (settling(server, now)) return;
            end(server, job, job.status.name());
        } else if (now - jobStartMs >= timeoutMs) {
            end(server, job, "timeout");
            if (holdStage > 0) fm.cancelJob(jobId);
        }
    }

    /** After the last job's end, while nothing is left but leaves that decay on their own: until their count has stood
     * still for 3 minutes, at most 10 minutes past the job's time limit. (Between two jobs {@link #hold} waits.) */
    private boolean settling(MinecraftServer server, long now) {
        if (!queue.isEmpty()) return false;
        if (jobEndMs == 0) {
            jobEndMs = settleSince = now;
            settleLast = -1;
        }
        if (now - jobStartMs > timeoutMs + 600_000L) return false;
        if (settleLast >= 0 && ticks % 200 != 0) return true;
        // (the bots of a mine bring in what they carry)
        if (strip()) return MineReport.carried(server) > 0 && now - jobEndMs < 480_000L;
        int[] n = new int[2];
        scan(server, (x, y, z, st, c) -> n[c.kind == Kind.CLEAR_TREES && st.getOptionalValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.PERSISTENT).map(p -> !p).orElse(false) ? 0 : 1]++);
        if (n[0] == 0 || n[1] > 0) return false;
        if (n[0] != settleLast) {
            settleSince = now;
            LOG.info("[Real] REAL_SETTLE job={} leaves={}", jobNo, n[0]);
        }
        settleLast = n[0];
        return now - settleSince < 180_000L;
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

    /** Sections as the client's Submit makes them: 16x16 columns per task, Y bands of chunkSizeY from the task's bottom.
     * Drains, floods and builds are whole columns: they work bottom up, and an upper band must not start first. */
    private List<ChunkSpec> plan() {
        int size = project.has("chunkSize") ? project.get("chunkSize").getAsInt() : 0;
        if (size <= 0) size = 16;
        int sizeY = project.has("chunkSizeY") ? project.get("chunkSizeY").getAsInt() : 0;
        List<ChunkSpec> out = new ArrayList<>();
        // manhattan-real-keys: the sections by name, as a client submitted them (a list of its own hid for weeks that
        // the client cut jobs in another way than plan() does)
        String named = readProperty("manhattan-real-keys", "").trim();
        if (!named.isEmpty()) {
            try {
                for (JsonElement e : JsonParser.parseString(Files.readString(Path.of(named))).getAsJsonArray()) {
                    String key = e.getAsString();
                    if (!running.contains(key.substring(0, key.indexOf('/')))) continue;
                    String[] at = key.substring(key.indexOf('/') + 1).split(",");
                    out.add(spec(key, Integer.parseInt(at[0]), Integer.parseInt(at[1]), size));
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return out;
        }
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            String taskId = text(t, "id");
            if (!enabled(t) || !running.contains(taskId)) continue;
            Kind kind = Kind.valueOf(text(t, "kind").toUpperCase(Locale.ROOT));
            if (kind == Kind.SCHEM_BUILD) {
                Set<Long> columns = new java.util.LinkedHashSet<>();
                for (Check c : checks) {
                    if (!c.task.equals(taskId) || c.plan == null) continue;
                    for (var e : c.plan.cells.entrySet()) {
                        if (e.getValue().isAir() && !c.mode.equals("exact")) continue;
                        columns.add(net.minecraft.world.level.ChunkPos.pack(Math.floorDiv(BlockPos.getX(e.getKey()), size), Math.floorDiv(BlockPos.getZ(e.getKey()), size)));
                    }
                }
                int width = size;
                columns.stream().map(net.minecraft.world.level.ChunkPos::unpack)
                        .sorted(java.util.Comparator.<net.minecraft.world.level.ChunkPos>comparingInt(q -> q.x()).thenComparingInt(q -> q.z()))
                        .forEach(q -> out.add(spec(taskId + "/" + q.x() * width + "," + q.z() * width, q.x() * width, q.z() * width, width)));
                continue;
            }
            int expand = t.has("expand") ? t.get("expand").getAsInt() : 0;
            List<int[]> tb = new ArrayList<>();
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (int[] a : areaBoxes(t)) {
                int[] b = {a[0] - expand, a[1], a[2] - expand, a[3] + expand, a[4], a[5] + expand};
                tb.add(b);
                minY = Math.min(minY, b[1]);
                maxY = Math.max(maxY, b[4]);
            }
            boolean bands = kind != Kind.DRAIN && kind != Kind.FLOOD && sizeY > 0 && maxY - minY + 1 > sizeY;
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

    enum Verdict {
        /** Not as the task wants it. */
        LEFT,
        /** As the task wants it, whatever earlier tasks wanted there. */
        SETTLED,
        /** Nothing for this task to say: an earlier task's check decides. */
        PASS
    }

    /**
     * What a task says about one of its cells:
     * <ul>
     *   <li>CLEAR_AREA: nothing but air and bedrock (fluids and plants count as left);</li>
     *   <li>CLEAR_TREES: no logs or leaves; MINE: none of the named blocks;</li>
     *   <li>FILL_WATER, DRAIN: no fluid (a waterlogged block is not dry either);</li>
     *   <li>FLOOD: source water wherever no solid block stands;</li>
     *   <li>SCHEM_BUILD: the schematic's block. Not counted, but told in REAL_TASK: cells of an "add" build that
     *       another block already held ("foreign") and cells no bot can place, such as fluids ("unbuildable").</li>
     * </ul>
     */
    private static Verdict judge(ServerLevel level, Check c, BlockPos q, BlockState st) {
        return switch (c.kind) {
            case CLEAR_AREA -> st.isAir() || st.is(net.minecraft.world.level.block.Blocks.BEDROCK) ? Verdict.SETTLED : Verdict.LEFT;
            case CLEAR_TREES -> st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES) ? Verdict.LEFT : Verdict.PASS;
            case MINE -> c.ores.contains(st.getBlock()) ? Verdict.LEFT : Verdict.PASS;
            case STRIP_MINE -> Verdict.PASS;   // (its sections are audited; see MineReport)
            case FILL_WATER -> st.getFluidState().isEmpty() ? Verdict.SETTLED : Verdict.LEFT;
            case DRAIN -> st.getFluidState().isEmpty() ? Verdict.PASS : Verdict.LEFT;
            case FLOOD -> solid(st) ? Verdict.PASS
                    : st.getFluidState().is(net.minecraft.world.level.material.Fluids.WATER) ? Verdict.SETTLED : Verdict.LEFT;
            case SCHEM_BUILD -> {
                BlockState want = c.plan.cells.get(q.asLong());
                if (want.isAir()) yield c.mode.equals("exact") && !st.isAir() && !liquid(st) ? Verdict.LEFT : Verdict.PASS;
                if (SchemPlan.same(st, want)) yield Verdict.SETTLED;
                if (unbuildable(want)) yield Verdict.PASS;
                yield c.foreign.contains(q.asLong()) && inTheWay(st, want) ? Verdict.PASS : Verdict.LEFT;
            }
        };
    }

    private static boolean liquid(BlockState st) {
        return st.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock;
    }

    /** A block with a body, as the Engine sees it: by the block's default state. */
    private static boolean solid(BlockState st) {
        return !st.isAir() && !liquid(st) && !st.getBlock().defaultBlockState()
                .getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    private static boolean unbuildable(BlockState want) {
        return want.getBlock().asItem() == net.minecraft.world.item.Items.AIR;
    }

    /** Another block stands where the schematic wants one, and an "add" build leaves it (more slabs, snow layers or
     * candles can still be added to the same block). */
    private static boolean inTheWay(BlockState st, BlockState want) {
        if (!solid(st)) return false;
        if (st.getBlock() != want.getBlock()) return true;
        for (var p : want.getProperties()) {
            if (p == net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE
                    && want.getValue(p) == net.minecraft.world.level.block.state.properties.SlabType.DOUBLE) return false;
            if (Set.of("layers", "candles", "pickles", "eggs", "flower_amount", "segment_amount").contains(p.getName())
                    && (Integer) st.getValue(p) < (Integer) want.getValue(p)) return false;
        }
        return true;
    }

    private interface Cell {
        void at(int x, int y, int z, BlockState st, Check c);
    }

    /** Every cell of the job that is still {@link Verdict#LEFT}, once: the last task that has a say about a cell
     * decides (a cleared pit that a later task floods or builds in is not "left" for being full). Read section by
     * section: sections whose palette holds nothing that counts are skipped, so 100 boxes of 64x64x64 take a fraction
     * of a second (cell by cell it was 29 million lookups on the server thread every minute). */
    private void scan(MinecraftServer server, Cell cell) {
        ServerLevel level = server.overworld();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        // the boxes by the columns they touch (each against all the others, a canal of 20,000 stopped the server for 11 s a minute)
        Map<Long, List<Integer>> byColumn = new HashMap<>();
        for (int i = 0; i < checks.size(); i++) {
            int[] b = checks.get(i).box;
            for (int cx = b[0] >> 4; cx <= b[3] >> 4; cx++) for (int cz = b[2] >> 4; cz <= b[5] >> 4; cz++) {
                byColumn.computeIfAbsent(net.minecraft.world.level.ChunkPos.pack(cx, cz), k -> new ArrayList<>()).add(i);
            }
        }
        for (int i = 0; i < checks.size(); i++) {
            Check c = checks.get(i);
            int[] b = c.box;
            TreeSet<Integer> after = new TreeSet<>();
            for (int cx = b[0] >> 4; cx <= b[3] >> 4; cx++) for (int cz = b[2] >> 4; cz <= b[5] >> 4; cz++) {
                for (int k : byColumn.getOrDefault(net.minecraft.world.level.ChunkPos.pack(cx, cz), List.of())) if (k > i) after.add(k);
            }
            List<Check> later = new ArrayList<>();
            for (int k : after) {
                Check o = checks.get(k);
                if (o.box[0] <= b[3] && b[0] <= o.box[3] && o.box[1] <= b[4] && b[1] <= o.box[4] && o.box[2] <= b[5] && b[2] <= o.box[5]) later.add(o);
            }
            if (c.plan != null) {
                for (var e : c.byChunk.entrySet()) {
                    var chunk = level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(e.getKey()), net.minecraft.world.level.ChunkPos.getZ(e.getKey()));
                    if (chunk == null) continue;
                    for (BlockPos p : e.getValue()) visit(level, c, later, q.set(p), chunk.getBlockState(p), cell);
                }
                continue;
            }
            for (int cx = b[0] >> 4; cx <= b[3] >> 4; cx++) for (int cz = b[2] >> 4; cz <= b[5] >> 4; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (int sy = b[1] >> 4; sy <= b[4] >> 4; sy++) {
                    int si = level.getSectionIndexFromSectionY(sy);
                    if (si < 0 || si >= chunk.getSectionsCount()) continue;
                    var sec = chunk.getSection(si);
                    // (what a box's task says depends on the block state alone)
                    if (sec.hasOnlyAir() && c.kind != Kind.FLOOD) continue;
                    if (!sec.maybeHas(st -> judge(level, c, BlockPos.ZERO, st) == Verdict.LEFT)) continue;
                    int x0 = Math.max(b[0], cx << 4), x1 = Math.min(b[3], (cx << 4) + 15);
                    int y0 = Math.max(b[1], sy << 4), y1 = Math.min(b[4], (sy << 4) + 15);
                    int z0 = Math.max(b[2], cz << 4), z1 = Math.min(b[5], (cz << 4) + 15);
                    for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                        visit(level, c, later, q.set(x, y, z), sec.getBlockState(x & 15, y & 15, z & 15), cell);
                    }
                }
            }
        }
    }

    private static void visit(ServerLevel level, Check c, List<Check> later, BlockPos q, BlockState st, Cell cell) {
        if (judge(level, c, q, st) != Verdict.LEFT) return;
        for (Check o : later) {
            if (o.covers(q.getX(), q.getY(), q.getZ()) && judge(level, o, q, st) != Verdict.PASS) return;
        }
        cell.at(q.getX(), q.getY(), q.getZ(), st, c);
    }

    /** Cells left in the job, by {@link #judge}. */
    private int solidLeft(MinecraftServer server) {
        int[] n = new int[1];
        scan(server, (x, y, z, st, c) -> n[0]++);
        return n[0];
    }

    private Map<String, Integer> leftByTask(MinecraftServer server) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (Check c : checks) n.put(c.task, 0);
        scan(server, (x, y, z, st, c) -> n.merge(c.task, 1, Integer::sum));
        return n;
    }

    /** Remembers the cells of "add" builds that hold another block before the job begins, unless an earlier task
     * clears them. */
    private void noteForeign(MinecraftServer server) {
        ServerLevel level = server.overworld();
        for (int i = 0; i < checks.size(); i++) {
            Check c = checks.get(i);
            c.foreign.clear();
            if (c.plan == null || c.mode.equals("fix") || c.mode.equals("exact")) continue;
            List<Check> clears = checks.subList(0, i).stream().filter(o -> o.kind == Kind.CLEAR_AREA).toList();
            for (var e : c.plan.cells.entrySet()) {
                BlockPos q = BlockPos.of(e.getKey());
                BlockState st = level.getBlockState(q), want = e.getValue();
                if (want.isAir() || SchemPlan.same(st, want) || !inTheWay(st, want)) continue;
                if (clears.stream().noneMatch(o -> o.covers(q.getX(), q.getY(), q.getZ()))) c.foreign.add(e.getKey());
            }
        }
    }

    /** {foreign, unbuildable} cells of the builds (of one task, or of all with null) that do not match. */
    private int[] unlike(MinecraftServer server, String task) {
        ServerLevel level = server.overworld();
        int[] n = new int[2];
        for (Check c : checks) {
            if (c.plan == null || task != null && !task.equals(c.task)) continue;
            for (var e : c.plan.cells.entrySet()) {
                BlockState st = level.getBlockState(BlockPos.of(e.getKey())), want = e.getValue();
                if (want.isAir() || SchemPlan.same(st, want)) continue;
                if (unbuildable(want)) n[1]++;
                else if (c.foreign.contains(e.getKey()) && inTheWay(st, want)) n[0]++;
            }
        }
        return n;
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
                checks.isEmpty() || checks.get(0).kind != Kind.CLEAR_TREES ? "" : " " + treeSplit(server),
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
        if (restock) LOG.info("[Real] REAL_RESTOCK job={} added={}", jobNo, supplied);
        if (supply) LOG.info("[Real] REAL_SUPPLY job={} in={} out={}", jobNo, supplied, dumped);
        if (strip()) MineReport.report(server, containers(server.overworld(), "dumpAreas"), (now - jobStartMs) / 1000L);
        LOG.info("[Real] REAL_ENTITIES items={} others={}", items, others);
        LOG.info("[Real] REAL_BOTS{}", where);
        JsonObject r = new JsonObject();
        r.addProperty("min", min);
        r.addProperty("done", countState(job, ChunkState.DONE));
        r.addProperty("failed", countState(job, ChunkState.FAILED));
        r.addProperty("total", job.chunks.size());
        r.addProperty("solid_left", left);
        r.addProperty("deaths", dead);
        r.addProperty("mspt", Math.round(server.getAverageTickTimeNanos() / 1e5) / 10.0);
        r.addProperty("items", items);
        r.addProperty("ts_ms", now);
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
        long sec = ((jobEndMs > 0 ? jobEndMs : System.currentTimeMillis()) - jobStartMs) / 1000L;
        Map<String, Integer> byTask = leftByTask(server);
        for (var e : byTask.entrySet()) {
            Kind kind = checks.stream().filter(c -> c.task.equals(e.getKey())).findFirst().orElseThrow().kind;
            int[] un = unlike(server, e.getKey());
            say(String.format(Locale.ROOT, "REAL_TASK task=%s kind=%s start=%d left=%d foreign=%d unbuildable=%d pass=%s", e.getKey(), kind,
                    startByTask.getOrDefault(e.getKey(), 0), e.getValue(), un[0], un[1], e.getValue() == 0 && !invalid.contains(e.getKey())));
        }
        int[] unlike = unlike(server, null);
        String line = String.format(Locale.ROOT,
                "REAL_RESULT pass=%s end=%s seconds=%d bots=%d done=%d failed=%d total=%d solid_start=%d solid_left=%d deaths=%d foreign=%d unbuildable=%d invalid=%d%s",
                left == 0 && invalid.isEmpty(), why, sec, bots, job == null ? 0 : countState(job, ChunkState.DONE),
                job == null ? 0 : countState(job, ChunkState.FAILED), job == null ? 0 : job.chunks.size(),
                startSolid, left, dead, unlike[0], unlike[1], invalid.size(), raidStats() + " " + treeSplit(server) + " job=" + jobNo);
        LOG.info("[Real] {}", line);
        System.out.println(line);
        if (strip()) MineReport.report(server, containers(server.overworld(), "dumpAreas"), sec);
        if (left > 0) logLeft(server, "REAL_LEFT");
        auditBots(server, (System.currentTimeMillis() - jobStartMs) / 60_000L);
        auditChests(server, "end");
    }

    private String raidStats() {
        return raidEvery <= 0 ? "" : String.format(Locale.ROOT, " raid=%d killed=%d raid_other=%d", raidSpawned,
                raidKilledByBots, raidDiedOther);
    }

    /** What is left of the job: counts by block (for a build "there->wanted") and by whether it touches fluid, and the first positions. */
    private void logLeft(MinecraftServer server, String tag) {
        ServerLevel level = server.overworld();
        java.util.Map<String, Integer> byBlock = new java.util.TreeMap<>();
        int[] n = new int[2];
        StringBuilder first = new StringBuilder();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        scan(server, (x, y, z, st, c) -> {
            String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
            if (c.plan != null) {
                name += "->" + net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(c.plan.cells.get(BlockPos.asLong(x, y, z)).getBlock()).getPath();
            }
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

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
 * the project's enabled CLEAR_AREA tasks into Fleet sections the way the client's Submit does (16x16 columns, Y bands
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
    /** The enabled CLEAR_AREA boxes, for counting what is left. */
    private final List<int[]> boxes = new ArrayList<>();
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
    /** manhattan-real-kit=bare: armour only; the bots fetch tools, food and dirt from the project's chests. */
    private boolean bareKit;
    /** manhattan-real-kit=none: the bots get nothing at all. */
    private boolean noKit;
    /** manhattan-real-start=spawn: the bots stay where the server put them and walk from there. */
    private boolean walkFromSpawn;
    private int raidSpawned, raidKilledByBots, raidDiedOther;
    private final java.util.Random rnd = new java.util.Random(7);

    @Override
    public void onInitialize() {
        String p = readProperty("manhattan-real-project");
        if (p == null || p.isBlank()) return;
        projectPath = Path.of(p.trim());
        bots = Integer.parseInt(readProperty("manhattan-real-bots", "4").trim());
        String from = readProperty("manhattan-real-start", "0 80 0").trim();
        walkFromSpawn = from.equals("spawn");
        String[] s = (walkFromSpawn ? "0 0 0" : from).split("\\s+");
        start = new double[]{Double.parseDouble(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2])};
        timeoutMs = 1000L * Long.parseLong(readProperty("manhattan-real-timeout", "3600").trim());
        retriesLeft = Integer.parseInt(readProperty("manhattan-real-retries", "3").trim());
        raidEvery = Integer.parseInt(readProperty("manhattan-real-raid", "0").trim());
        noKit = "none".equalsIgnoreCase(readProperty("manhattan-real-kit", "full").trim());
        bareKit = noKit || "bare".equalsIgnoreCase(readProperty("manhattan-real-kit", "full").trim());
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
        // the job's boxes, for counting the solid blocks left
        JsonObject areas = project.getAsJsonObject("places").getAsJsonObject("areas");
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            if (!enabledClear(t)) continue;
            for (JsonElement be : areas.getAsJsonArray(t.get("areaName").getAsString())) {
                JsonArray a = be.getAsJsonArray();
                int[] b = new int[6];
                for (int k = 0; k < 6; k++) b[k] = a.get(k).getAsInt();
                boxes.add(new int[]{Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                        Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])});
            }
        }
        // keep the job loaded, so the counts see every box (forceload takes at most 256 chunks per call)
        for (int[] bx : boxes) {
            run(server, String.format(Locale.ROOT, "forceload add %d %d %d %d", bx[0], bx[2], bx[3], bx[5]));
        }
        LOG.info("[Real] {} boxes in {} enabled CLEAR_AREA tasks", boxes.size(), countEnabled());
    }

    private int countEnabled() {
        int n = 0;
        for (JsonElement te : project.getAsJsonArray("tasks")) if (enabledClear(te.getAsJsonObject())) n++;
        return n;
    }

    private static boolean enabledClear(JsonObject t) {
        return (!t.has("enabled") || t.get("enabled").getAsBoolean())
                && "CLEAR_AREA".equalsIgnoreCase(t.get("kind").getAsString())
                && t.has("areaName");
    }

    private void equip(MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        if (p == null) return;
        if (!walkFromSpawn) run(server, String.format(Locale.ROOT, "tp %s %.1f %.1f %.1f", name, start[0], start[1], start[2]));
        // many bots on one block die of entity cramming: spread them on the ground around the start
        if (!walkFromSpawn && bots > 8) {
            run(server, String.format(Locale.ROOT, "spreadplayers %.1f %.1f 1 %d false %s", start[0], start[2],
                    Math.max(4, (int) Math.ceil(Math.sqrt(bots)) + 2), name));
        }
        if (equipped.add(name)) {
            if (noKit) {
                LOG.info("[Real] {} starts with nothing at {}", name, p.blockPosition().toShortString());
                return;
            }
            run(server, "clear " + name);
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
            if (!enabledClear(t)) continue;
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

    /** Blocks left in the job's boxes, by {@link #counts}. */
    private int solidLeft(MinecraftServer server) {
        ServerLevel level = server.overworld();
        Set<Long> seen = new HashSet<>();
        int n = 0;
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                q.set(x, y, z);
                if (!seen.add(q.asLong())) continue;
                if (!level.isLoaded(q)) continue;
                BlockState st = level.getBlockState(q);
                if (counts(st)) n++;
            }
        }
        return n;
    }

    private void progress(MinecraftServer server, FleetJob job, long now) {
        int left = solidLeft(server);
        int dead = deaths.values().stream().mapToInt(Integer::intValue).sum();
        long min = (now - jobStartMs) / 60_000L;
        String line = String.format(Locale.ROOT,
                "REAL_PROGRESS min=%d done=%d failed=%d total=%d solid_left=%d cleared=%d deaths=%d status=%s%s",
                min, countState(job, ChunkState.DONE), countState(job, ChunkState.FAILED), job.chunks.size(),
                left, startSolid - left, dead, job.status, raidStats());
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
    }

    private void end(MinecraftServer server, FleetJob job, String why) {
        finished = true;
        int left = solidLeft(server);
        int dead = deaths.values().stream().mapToInt(Integer::intValue).sum();
        long sec = (System.currentTimeMillis() - jobStartMs) / 1000L;
        String line = String.format(Locale.ROOT,
                "REAL_RESULT pass=%s end=%s seconds=%d bots=%d done=%d failed=%d total=%d solid_start=%d solid_left=%d deaths=%d%s",
                left == 0, why, sec, bots, job == null ? 0 : countState(job, ChunkState.DONE),
                job == null ? 0 : countState(job, ChunkState.FAILED), job == null ? 0 : job.chunks.size(),
                startSolid, left, dead, raidStats());
        LOG.info("[Real] {}", line);
        System.out.println(line);
        if (left > 0) logLeft(server, "REAL_LEFT");
    }

    private String raidStats() {
        return raidEvery <= 0 ? "" : String.format(Locale.ROOT, " raid=%d killed=%d raid_other=%d", raidSpawned,
                raidKilledByBots, raidDiedOther);
    }

    /** What is left in the boxes: counts by block and by whether it touches fluid, and the first positions. */
    private void logLeft(MinecraftServer server, String tag) {
        ServerLevel level = server.overworld();
        java.util.Map<String, Integer> byBlock = new java.util.TreeMap<>();
        int wet = 0;
        StringBuilder first = new StringBuilder();
        int shown = 0;
        Set<Long> seen = new HashSet<>();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                q.set(x, y, z);
                if (!seen.add(q.asLong()) || !level.isLoaded(q)) continue;
                BlockState st = level.getBlockState(q);
                if (!counts(st)) continue;
                String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                boolean touches = false;
                for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
                    if (!level.getFluidState(q.relative(d)).isEmpty()) touches = true;
                }
                if (touches) wet++;
                byBlock.merge(name + (touches ? "(wet)" : ""), 1, Integer::sum);
                if (shown < 40) {
                    first.append(String.format(Locale.ROOT, " %d,%d,%d:%s%s", x, y, z, name, touches ? "(wet)" : ""));
                    shown++;
                }
            }
        }
        String msg = tag + " wet=" + wet + " by_block=" + byBlock + " first=" + first;
        LOG.info("[Real] {}", msg);
        System.out.println(msg);
    }
}

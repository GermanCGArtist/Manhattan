package dev.manhattan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the base (beds, chests, supply/return/dump/material areas) force-loaded while a job or script runs, so
 * hoppers, furnaces and farms at the base keep working while the bot is far away.
 *
 * <p>Singleplayer / LAN host: the chunks are forced directly on the integrated server (no cheats needed).
 * On a server: {@code /execute in <dim> run forceload add} is sent, one chunk at a time, and only when the server
 * lets this player use those commands (operator). The server's answer tells which chunks this bot forced; only those
 * are released again, so chunks forced by hand stay forced. The released set is written to disk, so chunks left
 * forced by a crash or a closed game are released the next time the bot joins that world without a running task.
 */
final class BaseChunkLoader {
    private BaseChunkLoader() {}

    /** One forced chunk: dimension id and chunk coordinates. */
    record Chunk(String dim, int x, int z) {
        String key() { return dim + "|" + x + "|" + z; }
    }

    private record Pending(Chunk chunk, boolean add, long sentTick) {}

    private static final int REFRESH_TICKS = 100;          // re-collect the base every 5 s
    private static final int RECHECK_TICKS = 1200;         // re-assert chunks someone else had forced, every 60 s
    private static final int SEND_GAP_TICKS = 10;          // one command per half second (stay clear of the spam kick)
    private static final int REPLY_TIMEOUT_TICKS = 100;    // no answer (sendCommandFeedback off): assume it worked
    private static final int RELEASE_GRACE_TICKS = 600;    // short gaps between tasks keep the base loaded

    /** Chunks this client forced and has to release: key -> chunk. */
    private static final Map<String, Chunk> owned = new ConcurrentHashMap<>();
    /** Chunks we want forced that were already forced by someone else when we asked. */
    private static final Set<String> foreign = ConcurrentHashMap.newKeySet();
    private static final Deque<Pending> awaiting = new ArrayDeque<>();
    private static final Deque<Pending> toSend = new ArrayDeque<>();

    private static Set<Chunk> wanted = new LinkedHashSet<>();
    private static String baseDim;             // dimension the base was taken to be in (where the task started)
    private static String worldKey;            // the world/server the owned chunks belong to
    private static long tick, lastRefresh = -REFRESH_TICKS, lastRecheck, lastSend = -SEND_GAP_TICKS, idleSince = -1;
    private static boolean active, warnedNoPermission, warnedCap;

    // ------------------------------------------------------------------ tick

    static void tick(Minecraft mc) {
        tick++;
        if (mc.player == null || mc.level == null) {
            if (worldKey != null) leaveWorld();
            return;
        }
        String wk = worldKeyOf(mc);
        if (!wk.equals(worldKey)) {
            if (worldKey != null) leaveWorld();
            worldKey = wk;
            loadOwned();
        }

        boolean want = Config.cfg.keepBaseLoaded && RunnerView.running();
        if (want) {
            idleSince = -1;
            if (!active) {
                active = true;
                baseDim = mc.level.dimension().identifier().toString();
                lastRefresh = -REFRESH_TICKS;
            }
            if (tick - lastRefresh >= REFRESH_TICKS) {
                lastRefresh = tick;
                refresh(mc);
            }
            if (!isLocal(mc) && tick - lastRecheck >= RECHECK_TICKS) {
                lastRecheck = tick;
                for (Chunk c : wanted) if (foreign.remove(c.key())) queue(c, true);
            }
        } else if (active || !owned.isEmpty()) {
            if (idleSince < 0) idleSince = tick;
            // a stopped task, the setting switched off, or chunks left over from last time: let them go
            if (!active || !Config.cfg.keepBaseLoaded || tick - idleSince >= RELEASE_GRACE_TICKS) releaseAll(mc);
        }
        pump(mc);
    }

    /** Collects the base chunks and queues what is missing (and what is no longer part of the base). */
    private static void refresh(Minecraft mc) {
        Set<Chunk> next = collect(baseDim);
        int cap = Math.max(1, Config.cfg.baseLoadMaxChunks);
        if (next.size() > cap) {
            if (!warnedCap) {
                warnedCap = true;
                Util.msg("Base chunk loading: the base covers " + next.size() + " chunks, only the first " + cap
                        + " are kept loaded (/queue baseload max <n>).");
            }
            Set<Chunk> trimmed = new LinkedHashSet<>();
            for (Chunk c : next) { if (trimmed.size() >= cap) break; trimmed.add(c); }
            next = trimmed;
        }
        if (!isLocal(mc) && !canForceload(mc)) {
            if (!warnedNoPermission && !next.isEmpty()) {
                warnedNoPermission = true;
                Util.msg("Base chunk loading: this server does not let you use /forceload (operator only),"
                        + " so the base unloads while the bot is away.");
            }
            wanted = next;
            return;
        }
        for (Chunk c : next) {
            if (owned.containsKey(c.key()) || foreign.contains(c.key()) || isQueued(c, true)) continue;
            queue(c, true);
        }
        for (Chunk c : new ArrayList<>(owned.values())) {
            if (!next.contains(c) && !isQueued(c, false)) queue(c, false);
        }
        Set<String> nextKeys = new java.util.HashSet<>();
        for (Chunk c : next) nextKeys.add(c.key());
        foreign.retainAll(nextKeys);
        if (wanted.isEmpty() && !next.isEmpty()) {
            Util.msg("Base chunk loading: keeping " + next.size() + " chunk(s) around the base loaded while the task runs.");
        }
        wanted = next;
    }

    private static void releaseAll(Minecraft mc) {
        if (active && !owned.isEmpty()) Util.msg("Base chunk loading: releasing " + owned.size() + " chunk(s).");
        active = false;
        idleSince = -1;
        wanted = new LinkedHashSet<>();
        foreign.clear();
        toSend.removeIf(Pending::add);
        if (!isLocal(mc) && !canForceload(mc)) return;   // cannot release here; kept on disk for another try
        for (Chunk c : new ArrayList<>(owned.values())) if (!isQueued(c, false)) queue(c, false);
    }

    private static void leaveWorld() {
        // Integrated server: the world is closing. Force flags are saved with it, so they stay on disk in owned and
        // are released the next time this world is opened without a running task.
        toSend.clear();
        awaiting.clear();
        saveOwned();
        owned.clear();
        foreign.clear();
        wanted = new LinkedHashSet<>();
        worldKey = null;
        active = false;
        idleSince = -1;
        warnedNoPermission = false;
        warnedCap = false;
    }

    // ------------------------------------------------------------------ what the base is

    /** Chunks covering every bed, chest and base area, padded by {@code baseLoadRadius} chunks. */
    static Set<Chunk> collect(String dim) {
        Set<Chunk> out = new LinkedHashSet<>();
        int r = Math.max(0, Math.min(8, Config.cfg.baseLoadRadius));
        WorldOverlay.Sources src;
        try {
            src = WorldOverlay.gatherLiveSources();
        } catch (Throwable t) {
            return out;
        }
        for (WorldOverlay.PointMarker p : WorldOverlay.collectPoints(src)) {
            if (p.category() == WorldOverlay.Category.SPOT) continue;
            addBox(out, dim, p.x(), p.z(), p.x(), p.z(), r);
        }
        for (Project pr : new Project[]{src.runningProject(), src.activeProject(), src.fleetProject()}) {
            if (pr == null || pr.places == null) continue;
            Project.BasePlaces bp = pr.places;
            bp.ensureInitialized();
            for (List<int[]> boxes : List.of(bp.supplyAreas, bp.returnAreas, bp.dumpAreas, bp.scaffoldAreas, bp.materialAreas)) {
                for (int[] b : boxes) {
                    if (b != null && b.length >= 6) addBox(out, dim, b[0], b[2], b[3], b[5], r);
                }
            }
        }
        return out;
    }

    private static void addBox(Set<Chunk> out, String dim, int x1, int z1, int x2, int z2, int r) {
        int cx1 = (Math.min(x1, x2) >> 4) - r, cx2 = (Math.max(x1, x2) >> 4) + r;
        int cz1 = (Math.min(z1, z2) >> 4) - r, cz2 = (Math.max(z1, z2) >> 4) + r;
        if ((long) (cx2 - cx1 + 1) * (cz2 - cz1 + 1) > 4096) return;   // a broken box, not a base
        for (int cx = cx1; cx <= cx2; cx++) for (int cz = cz1; cz <= cz2; cz++) out.add(new Chunk(dim, cx, cz));
    }

    // ------------------------------------------------------------------ forcing

    private static void queue(Chunk c, boolean add) {
        toSend.removeIf(p -> p.chunk().equals(c));
        toSend.add(new Pending(c, add, 0));
    }

    private static boolean isQueued(Chunk c, boolean add) {
        for (Pending p : toSend) if (p.chunk().equals(c) && p.add() == add) return true;
        for (Pending p : awaiting) if (p.chunk().equals(c) && p.add() == add) return true;
        return false;
    }

    private static void pump(Minecraft mc) {
        if (isLocal(mc)) {
            IntegratedServer server = mc.getSingleplayerServer();
            if (server == null) return;
            while (!toSend.isEmpty()) {
                Pending p = toSend.poll();
                Chunk c = p.chunk();
                ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(c.dim()));
                server.execute(() -> {
                    ServerLevel level = server.getLevel(key);
                    if (level == null) { if (!p.add()) owned.remove(c.key()); return; }
                    boolean did = level.setChunkForced(c.x(), c.z(), p.add());
                    if (p.add()) {
                        if (did) owned.put(c.key(), c);
                        else foreign.add(c.key());
                    } else {
                        owned.remove(c.key());
                    }
                    saveOwnedLater();
                });
            }
            return;
        }
        // remote server: replies arrive in order; a missing reply (feedback off) counts as done
        while (!awaiting.isEmpty() && tick - awaiting.peek().sentTick() > REPLY_TIMEOUT_TICKS) settle(awaiting.poll(), true);
        if (toSend.isEmpty() || tick - lastSend < SEND_GAP_TICKS || mc.getConnection() == null) return;
        if (!canForceload(mc)) { toSend.clear(); return; }
        Pending p = toSend.poll();
        Chunk c = p.chunk();
        mc.getConnection().sendCommand("execute in " + c.dim() + " run forceload " + (p.add() ? "add " : "remove ")
                + (c.x() * 16) + " " + (c.z() * 16));
        awaiting.add(new Pending(c, p.add(), tick));
        lastSend = tick;
    }

    private static void settle(Pending p, boolean worked) {
        Chunk c = p.chunk();
        if (p.add()) {
            if (worked) owned.put(c.key(), c);
            else foreign.add(c.key());
        } else {
            owned.remove(c.key());   // removed, or it was not forced any more
        }
        saveOwned();
    }

    /**
     * Fabric ALLOW_GAME hook: matches the server's forceload answers to the commands sent (and hides them from the
     * chat). Returns false to hide the message.
     */
    static boolean onGameMessage(Component message) {
        if (awaiting.isEmpty() || message == null) return true;
        String key = forceloadKey(message);
        if (key == null) return true;
        Pending p = awaiting.poll();
        switch (key) {
            case "commands.forceload.added.single", "commands.forceload.added.multiple",
                 "commands.forceload.removed.single", "commands.forceload.removed.multiple" -> settle(p, true);
            default -> settle(p, false);   // added.failure: already forced; removed.failure: not forced any more
        }
        return false;
    }

    private static String forceloadKey(Component c) {
        if (c.getContents() instanceof TranslatableContents t && t.getKey().startsWith("commands.forceload.")) return t.getKey();
        for (Component s : c.getSiblings()) {
            String k = forceloadKey(s);
            if (k != null) return k;
        }
        if (c.getContents() instanceof TranslatableContents t) {
            for (Object a : t.getArgs()) {
                if (a instanceof Component ac) {
                    String k = forceloadKey(ac);
                    if (k != null) return k;
                }
            }
        }
        return null;
    }

    private static boolean isLocal(Minecraft mc) {
        return mc.hasSingleplayerServer() && mc.getSingleplayerServer() != null;
    }

    /** The server sends a player only the commands it may use. */
    private static boolean canForceload(Minecraft mc) {
        try {
            var root = mc.getConnection().getCommands().getRoot();
            return root.getChild("forceload") != null && root.getChild("execute") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ status

    static List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("Base chunk loading is " + (Config.cfg.keepBaseLoaded ? "on" : "off") + " (radius "
                + Config.cfg.baseLoadRadius + " chunk(s), at most " + Config.cfg.baseLoadMaxChunks + " chunks).");
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            if (!isLocal(mc) && !canForceload(mc)) out.add("  This server does not let you use /forceload, so it cannot work here.");
            String dim = baseDim != null ? baseDim : mc.level.dimension().identifier().toString();
            Set<Chunk> base = active ? wanted : collect(dim);
            out.add("  The base covers " + base.size() + " chunk(s) in " + dim + "; " + owned.size() + " forced by this bot now"
                    + (foreign.isEmpty() ? "" : ", " + foreign.size() + " forced by someone else") + ".");
        }
        return out;
    }

    // ------------------------------------------------------------------ persistence (release after a crash)

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static boolean saveQueued;

    private static String worldKeyOf(Minecraft mc) {
        if (mc.getSingleplayerServer() != null) return "sp:" + mc.getSingleplayerServer().getWorldData().getLevelName();
        var sd = mc.getCurrentServer();
        return "mp:" + (sd != null ? sd.ip : "unknown");
    }

    private static Path file() {
        try {
            if (dev.liskov.core.LiskovFs.isInitialized()) {
                Path p = dev.liskov.core.LiskovFs.get().manhattanDir().resolve("config").resolve("forced-chunks.json");
                Files.createDirectories(p.getParent());
                return p;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Map<String, List<Chunk>> readAll() {
        Path p = file();
        if (p == null || !Files.exists(p)) return new LinkedHashMap<>();
        try (Reader r = Files.newBufferedReader(p)) {
            Map<String, List<Chunk>> m = GSON.fromJson(r, new TypeToken<LinkedHashMap<String, List<Chunk>>>() {}.getType());
            return m != null ? m : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static void loadOwned() {
        owned.clear();
        List<Chunk> list = readAll().get(worldKey);
        if (list != null) for (Chunk c : list) if (c != null && c.dim() != null) owned.put(c.key(), c);
    }

    /** From the server thread: write on the next client tick. */
    private static void saveOwnedLater() {
        if (saveQueued) return;
        saveQueued = true;
        Minecraft.getInstance().execute(() -> { saveQueued = false; saveOwned(); });
    }

    private static synchronized void saveOwned() {
        if (worldKey == null) return;
        Path p = file();
        if (p == null) return;
        Map<String, List<Chunk>> all = readAll();
        if (owned.isEmpty()) all.remove(worldKey);
        else all.put(worldKey, new ArrayList<>(owned.values()));
        try (Writer w = Files.newBufferedWriter(p)) {
            GSON.toJson(all, w);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}

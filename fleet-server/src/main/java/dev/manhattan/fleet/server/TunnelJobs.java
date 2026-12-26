package dev.manhattan.fleet.server;

import dev.manhattan.fleet.server.FleetModels.*;
import dev.manhattan.jobs.Tunnels;
import dev.manhattan.jobs.Work;

import java.util.*;
import java.util.function.Function;

/**
 * The tunnel sections of Fleet jobs (docs/FLEET.md, "Tunnels"). When a job is submitted, the chunks of its tunnel tasks
 * are replaced by the sections of {@link Tunnels}; {@link FleetManager} asks here which of them a bot may start.
 */
final class TunnelJobs {
    private TunnelJobs() {}

    static final String NO_OPENING = "no opening: dig an entrance to the tunnel, then retry the failed chunks";
    static final String BLOCKED = "the way there is blocked by a failed section of the tunnel";
    /** Slabs left unfinished behind the faces before a bot finishes one instead of digging on. */
    private static final int BACKLOG = 2;

    /** Replaces the chunks of every task that is a tunnel. Returns what was found, for the log ("" for none). */
    static String prepare(FleetJob job, List<Tunnels.Task> tasks, Function<String, Tunnels.Cells> worlds) {
        if (worlds == null || tasks.isEmpty()) return "";
        Tunnels.Cells w = worlds.apply(job.dimension);
        if (w == null) return "";
        List<String> notes = new ArrayList<>();
        List<Tunnels.Part> parts = Tunnels.plan(tasks, w, notes::add);
        if (!parts.isEmpty()) {
            Map<String, List<Tunnels.Part>> byTask = new HashMap<>();
            for (Tunnels.Part p : parts) byTask.computeIfAbsent(p.task, k -> new ArrayList<>()).add(p);
            Map<String, ChunkEntry> out = new LinkedHashMap<>();
            int n = 0;
            for (var e : job.chunks.entrySet()) {
                int slash = e.getKey().indexOf('/');
                String task = slash < 0 ? "" : e.getKey().substring(0, slash);
                if (tasks.stream().noneMatch(t -> t.id().equals(task) && parts.stream().anyMatch(p -> p.task.equals(task)))) {
                    if (!isCovered(task, tasks, parts)) out.put(e.getKey(), e.getValue());
                    continue;
                }
                for (Tunnels.Part p : byTask.getOrDefault(task, List.of())) out.computeIfAbsent(key(p, n++), k -> entry(k, p));
                byTask.remove(task);
            }
            job.chunks.clear();
            job.chunks.putAll(out);
            job.chunksReplaced();
        }
        return String.join("; ", notes);
    }

    /** A tunnel task whose cells all belong to other tasks of the tunnel as well. */
    private static boolean isCovered(String task, List<Tunnels.Task> tasks, List<Tunnels.Part> parts) {
        for (Tunnels.Task t : tasks) {
            if (!t.id().equals(task)) continue;
            for (Work.Box b : t.boxes()) {
                boolean in = false;
                for (Tunnels.Part p : parts) if (p.finish && Tunnels.covers(p.boxes, b.x(), b.y(), b.z())) { in = true; break; }
                if (!in) return false;
            }
            return true;
        }
        return false;
    }

    /** {@code task/x,z,number}: every reader of chunk keys takes three numbers, and the first two still say where it is. */
    private static String key(Tunnels.Part p, int n) {
        int[] b = p.boxes.get(0);
        return p.task + "/" + b[0] + "," + b[2] + "," + (100_000 + n);
    }

    private static ChunkEntry entry(String key, Tunnels.Part p) {
        int x0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z0 = Integer.MAX_VALUE, z1 = Integer.MIN_VALUE;
        for (int[] b : p.boxes) {
            x0 = Math.min(x0, b[0]); x1 = Math.max(x1, b[3]); z0 = Math.min(z0, b[2]); z1 = Math.max(z1, b[5]);
        }
        int x = Math.floorDiv(x0 + x1, 2), z = Math.floorDiv(z0 + z1, 2);
        ChunkEntry ce = new ChunkEntry(new ChunkSpec(key, x >> 4, z >> 4, x, z));
        ce.tunnel = p;
        if (!p.finish && p.empty) {
            ce.state = ChunkState.DONE;
            ce.reason = "already empty";
        }
        return ce;
    }

    /** A bot's reason to hand a dug and closed section back: it has no torch and the base has none for it. */
    static final String NO_TORCHES = "no torches";
    /** The same for holes and blocks to close them with. */
    static final String NO_BLOCKS = "no blocks to close holes with";
    /** After this many hand-backs for want of one the section is done in the dark. */
    static final int DARK_LIMIT = 4;
    /** The same while another bot does have torches (it may be on another job, or never come). */
    static final int DARK_LIMIT_HELD = 40;

    /** "" or what the finished job says about sections nobody had torches for. */
    static String dark(FleetJob job) {
        int n = 0;
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel != null && ce.reason != null && ce.reason.startsWith(NO_TORCHES)) n++;
        int holes = 0;
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel != null && ce.reason != null && ce.reason.startsWith(NO_BLOCKS)) holes++;
        String dark = n == 0 ? "" : n + " tunnel section(s) without light: the bots had no torches";
        if (holes == 0) return dark;
        return (dark.isEmpty() ? "" : dark + "; ") + holes + " tunnel section(s) with open holes: the bots had no blocks";
    }

    /** A section is done after all: those given up on because it was in the way may be tried again. */
    static void unblock(FleetJob job) {
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null || ce.state != ChunkState.FAILED || !BLOCKED.equals(ce.reason)) continue;
            ce.state = ChunkState.PENDING;
            ce.reason = null;
        }
    }

    /** More holes than this in walls and roof wait until the tunnel is dug. */
    private static final int WALLS_LATER = 24;

    /**
     * The walls and roof of tunnels that are dug through, over big caves: the floor went first. (Closed all round, the
     * first slabs of a cave took every block there was, and no floor led on to the other side.)
     */
    static int walls(FleetJob job) {
        Set<Integer> digging = new HashSet<>();
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel != null && !ce.tunnel.finish && ce.state != ChunkState.DONE && ce.state != ChunkState.FAILED) digging.add(ce.tunnel.piece);
        }
        int n = 0;
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null || !ce.wallsLater || ce.state != ChunkState.DONE || digging.contains(ce.tunnel.piece)) continue;
            ce.wallsLater = false;
            ce.tunnel.gap = false; // (nobody has to wait for it again)
            ce.state = ChunkState.PENDING;
            ce.reason = null;
            ce.supplyShort = 0;
            n++;
        }
        return n;
    }

    static boolean has(FleetJob job) {
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel != null) return true;
        return false;
    }

    /** The tunnel sections of a job that may be worked on now, those in work or waiting for a retry left out. */
    private static List<ChunkEntry> open(FleetJob job, boolean waitingToo) {
        List<ChunkEntry> all = new ArrayList<>();
        List<Tunnels.Part> parts = new ArrayList<>();
        List<Tunnels.State> states = new ArrayList<>();
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null) continue;
            all.add(ce);
            parts.add(ce.tunnel);
            states.add(switch (ce.state) {
                case DONE -> Tunnels.State.DONE;
                case FAILED -> Tunnels.State.FAILED;
                case PENDING, DEFERRED -> Tunnels.State.TODO;
                default -> waitingToo ? Tunnels.State.TODO : Tunnels.State.WORK;
            });
        }
        List<ChunkEntry> out = new ArrayList<>();
        Tunnels.open(parts, states).stream().forEach(i -> out.add(all.get(i)));
        return out;
    }

    /**
     * The next section for a bot at x, z in the tunnels {@code task} is part of (over all their tasks: the nearest face
     * may be another copy's); {@code noTorch}: it has none, others may; {@code free} says whether a waiting one may be tried now.
     */
    static ChunkEntry pick(FleetJob job, String task, int x, int z, boolean noTorch, int noBlocks,
                           java.util.function.Predicate<ChunkEntry> free) {
        Set<Integer> mine = new HashSet<>();
        for (ChunkEntry ce : job.chunksByTask().getOrDefault(task, List.of())) if (ce.tunnel != null) mine.add(ce.tunnel.piece);
        ChunkEntry dig = null, finish = null;
        int backlog = 0;
        double digD = Double.MAX_VALUE, finishD = Double.MAX_VALUE;
        for (ChunkEntry ce : open(job, false)) {
            if (noTorch && ce.tunnel.finish && !ce.tunnel.torches.isEmpty()) continue;
            if (!mine.contains(ce.tunnel.piece) || !free.test(ce)) continue;
            if (ce.tunnel.finish) backlog++;
            double d = Math.hypot(ce.centerX - x, ce.centerZ - z);
            if (ce.tunnel.finish) {
                if (d < finishD) { finish = ce; finishD = d; }
            } else if (d < digD) { dig = ce; digD = d; }
        }
        // (digging gets it blocks)
        if (noBlocks > 0 && dig != null || noBlocks == 1) return dig;
        return dig == null || finish != null && backlog >= BACKLOG ? finish : dig;
    }

    /** Gives up on sections nobody will ever get to: no way in, or a failed section in the way. Returns how many. */
    static int settle(FleetJob job) {
        boolean todo = false;
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null) continue;
            if (ce.state == ChunkState.CLAIMED || ce.state == ChunkState.DISCONNECTED_GRACE) return 0;
            todo |= ce.state == ChunkState.PENDING || ce.state == ChunkState.DEFERRED;
        }
        if (!todo || !open(job, true).isEmpty()) return 0;
        Set<Integer> entered = new HashSet<>();
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel != null && ce.tunnel.opening != Tunnels.CLOSED) entered.add(ce.tunnel.piece);
        int n = 0;
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null || ce.state != ChunkState.PENDING && ce.state != ChunkState.DEFERRED) continue;
            ce.state = ChunkState.FAILED;
            ce.reason = entered.contains(ce.tunnel.piece) ? BLOCKED : NO_OPENING;
            n++;
        }
        return n;
    }

    /** Looks for openings again (someone may have dug an entrance since). */
    static void reopen(FleetJob job, List<Tunnels.Task> tasks, Function<String, Tunnels.Cells> worlds) {
        if (!has(job) || worlds == null) return;
        Tunnels.Cells w = worlds.apply(job.dimension);
        if (w == null) return;
        Map<String, Tunnels.Part> now = new HashMap<>();
        for (Tunnels.Part p : Tunnels.plan(tasks, w, null)) now.put(p.piece + " " + p.slab, p);
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null || ce.tunnel.opening != Tunnels.CLOSED) continue;
            Tunnels.Part p = now.get(ce.tunnel.piece + " " + ce.tunnel.slab);
            if (p == null || p.opening == Tunnels.CLOSED) continue;
            ce.tunnel.opening = p.opening;
            ce.tunnel.stand = p.stand;
        }
    }

    /** What a bot needs to know with the lease of a tunnel section. */
    static TunnelGrant grant(FleetJob job, ChunkEntry ce, Function<String, Tunnels.Cells> worlds) {
        Tunnels.Part p = ce.tunnel;
        TunnelGrant g = new TunnelGrant();
        g.finish = p.finish;
        g.boxes = p.boxes;
        Map<Integer, Boolean> dug = new HashMap<>();
        Map<Integer, Tunnels.Part> slabs = new HashMap<>();
        List<int[]> all = new ArrayList<>(), open = new ArrayList<>();
        for (ChunkEntry o : job.chunks.values()) {
            if (o.tunnel == null || o.tunnel.piece != p.piece) continue;
            if (o.tunnel.finish) { all.addAll(o.tunnel.boxes); continue; }
            dug.merge(o.tunnel.slab, o.state == ChunkState.DONE, Boolean::logicalAnd);
            slabs.put(o.tunnel.slab, o.tunnel);
            if (o.state == ChunkState.DONE) open.addAll(o.tunnel.boxes);
        }
        g.open = Tunnels.merge(open);
        // in by its own opening, or through the dug part from any opening that part has
        if (p.opening != Tunnels.CLOSED) g.ways.add(way(p, p));
        for (int n : p.next) {
            if (!dug.getOrDefault(n, false)) continue;
            Set<Integer> seen = new HashSet<>(Set.of(p.slab, n));
            ArrayDeque<Integer> q = new ArrayDeque<>(List.of(n));
            while (!q.isEmpty()) {
                Tunnels.Part at = slabs.get(q.poll());
                if (at.opening != Tunnels.CLOSED) g.ways.add(way(at, p.finish ? p : slabs.get(n)));
                for (int m : at.next) if (dug.getOrDefault(m, false) && seen.add(m)) q.add(m);
            }
        }
        for (Tunnels.Part o : slabs.values()) if (o.opening == Tunnels.OPEN || o.opening == Tunnels.DARK) g.exits.add(o.stand);
        // (dug at from above in a valley, the ground a way in stood on may be gone)
        Tunnels.Cells now = worlds == null ? null : worlds.apply(job.dimension);
        if (now != null) {
            List<int[]> there = g.ways.stream().filter(v -> now.solid(v[0], v[1] - 1, v[2]) && !now.solid(v[0], v[1], v[2])).toList();
            if (!there.isEmpty()) g.ways = new ArrayList<>(there);
        }
        // through a cave only when there is no other way, by a pocket nobody walks to last of all
        int best = g.ways.stream().mapToInt(w -> w[6]).min().orElse(0);
        g.ways.removeIf(w -> w[6] != best);
        g.ways.replaceAll(w -> Arrays.copyOf(w, 6));
        if (p.finish) {
            g.torches = p.torches;
            // (a cave that is the only way in is the bots' way out too)
            boolean wayOut = p.opening != Tunnels.DARK || slabs.values().stream().anyMatch(o -> o.opening == Tunnels.OPEN);
            if (now != null && wayOut) g.seal = Tunnels.holes(p.boxes, all, now);
            ce.wallsLater = false;
            if (p.gap && slabs.keySet().stream().anyMatch(s -> !dug.getOrDefault(s, false))) {
                int under = p.boxes.stream().mapToInt(b -> b[1]).min().orElse(0);
                List<int[]> floor = g.seal.stream().filter(c -> c[1] < under).toList();
                if (g.seal.size() - floor.size() > WALLS_LATER) {
                    g.seal = new ArrayList<>(floor);
                    ce.wallsLater = true;
                }
            }
        }
        return g;
    }

    private static int[] way(Tunnels.Part from, Tunnels.Part to) {
        return new int[]{from.stand[0], from.stand[1], from.stand[2], to.stand[0], to.stand[1], to.stand[2], from.opening};
    }
}

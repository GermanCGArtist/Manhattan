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

    /** How far from its section a bot in a strip mine follows a vein. */
    static final int VEIN = 4;

    record StripTask(String id, List<Work.Box> boxes, dev.manhattan.jobs.StripMine.Options options) {}

    /** Replaces the chunks of every strip mine by its sections. Returns what was planned, for the log ("" for none). */
    static String prepareMines(FleetJob job, List<StripTask> tasks, Function<String, Tunnels.Cells> worlds) {
        List<String> notes = new ArrayList<>();
        int piece = 1_000_000;
        for (StripTask t : tasks) {
            Tunnels.Cells w = worlds == null ? null : worlds.apply(job.dimension);
            var plan = w == null ? new dev.manhattan.jobs.StripMine.Plan(List.of(), "the world is not there")
                    : dev.manhattan.jobs.StripMine.plan(t.id(), t.boxes(), t.options(), w, piece);
            if (plan.parts().isEmpty()) {
                for (ChunkEntry ce : job.chunksByTask().getOrDefault(t.id(), List.of())) {
                    ce.state = ChunkState.FAILED;
                    ce.reason = "no strip mine: " + plan.problem();
                }
                notes.add(t.id() + ": no strip mine, " + plan.problem());
                continue;
            }
            job.chunks.keySet().removeIf(k -> k.startsWith(t.id() + "/"));
            int n = 0;
            Set<Integer> shafts = new HashSet<>();
            for (Tunnels.Part p : plan.parts()) {
                job.chunks.put(key(p, n), entry(key(p, n), p));
                n++;
                shafts.add(p.piece);
            }
            piece += shafts.size();
            job.chunksReplaced();
            notes.add(t.id() + ": a strip mine with " + shafts.size() + " shaft(s), " + n / 2 + " sections");
        }
        return String.join("; ", notes);
    }

    /** A bot's reason to leave a branch of a strip mine where it stands: a lake or a cave it does not get over. */
    static final String LEFT = "branch left";

    static boolean isBranch(ChunkEntry ce) {
        return ce.tunnel != null && ce.tunnel.strip && ce.tunnel.branch != 0;
    }

    /**
     * Leaves the rest of a branch, from this section on: a player turns back there too, and the next branch looks at the
     * rock from 4 blocks away. What is dug of it still gets its light.
     */
    static void leave(FleetJob job, ChunkEntry at, String why) {
        at.reason = why;
        if (at.tunnel.finish) return;
        Set<Integer> left = new HashSet<>();
        for (ChunkEntry ce : job.chunks.values()) {
            if (isBranch(ce) && ce.tunnel.piece == at.tunnel.piece && ce.tunnel.branch == at.tunnel.branch && !ce.tunnel.finish
                    && (ce == at || ce.state != ChunkState.DONE)) left.add(ce.tunnel.slab);
        }
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.tunnel == null || ce.tunnel.piece != at.tunnel.piece || !left.contains(ce.tunnel.slab)) continue;
            ce.state = ChunkState.DONE;
            ce.reason = ce == at ? why : LEFT;
        }
    }

    static boolean hasMine(FleetJob job) {
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel != null && ce.tunnel.strip) return true;
        return false;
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
        Set<List<Integer>> left = new HashSet<>();
        for (ChunkEntry ce : job.chunks.values()) if (isBranch(ce) && ce.reason != null && ce.reason.startsWith(LEFT)) left.add(List.of(ce.tunnel.piece, ce.tunnel.branch));
        if (!left.isEmpty()) dark = (dark.isEmpty() ? "" : dark + "; ") + left.size() + " branch(es) of the strip mine end early, at water or a cave";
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
    static ChunkEntry pick(FleetJob job, String task, int x, int y, int z, boolean noTorch, int noBlocks,
                           java.util.function.Predicate<ChunkEntry> free) {
        Set<Integer> mine = new HashSet<>();
        for (ChunkEntry ce : job.chunksByTask().getOrDefault(task, List.of())) if (ce.tunnel != null) mine.add(ce.tunnel.piece);
        ChunkEntry dig = null, finish = null;
        int backlog = 0;
        Map<Integer, int[]> doors = new HashMap<>();
        Integer in = mineAt(job, x, y, z, doors);
        double digD = Double.MAX_VALUE, finishD = Double.MAX_VALUE;
        for (ChunkEntry ce : open(job, false)) {
            if (noTorch && ce.tunnel.finish && !ce.tunnel.torches.isEmpty()) continue;
            if (!mine.contains(ce.tunnel.piece) || !free.test(ce)) continue;
            if (ce.tunnel.finish) backlog++;
            // (in a mine by the way a bot walks: another level is a long way round)
            int[] at = ce.tunnel.stand;
            double d = ce.tunnel.strip ? walk(x, y, z, at, in == null || in == ce.tunnel.piece ? null : doors.get(in), in != null && in == ce.tunnel.piece ? null : doors.get(ce.tunnel.piece)) : Math.hypot(ce.centerX - x, ce.centerZ - z);
            if (ce.tunnel.finish) {
                if (d < finishD) { finish = ce; finishD = d; }
            } else if (d < digD) { dig = ce; digD = d; }
        }
        // (digging gets it blocks)
        if (noBlocks > 0 && dig != null || noBlocks == 1) return dig;
        // (a mine has many faces: each bot lights and closes what it has just dug)
        if (dig != null && finish != null && finish.tunnel.strip) return finishD <= digD + 2 * Tunnels.LANE ? finish : dig;
        return dig == null || finish != null && backlog >= BACKLOG ? finish : dig;
    }

    /** The strip mine a bot is in, or null; {@code doors} gets the entrance of each. */
    private static Integer mineAt(FleetJob job, int x, int y, int z, Map<Integer, int[]> doors) {
        Integer in = null;
        for (ChunkEntry ce : job.chunks.values()) {
            Tunnels.Part p = ce.tunnel;
            if (p == null || !p.strip || p.finish) continue;
            if (p.opening != Tunnels.CLOSED) { doors.put(p.piece, p.stand); continue; }
            if (in != null || ce.state != ChunkState.DONE) continue;
            for (int[] b : p.boxes) if (x >= b[0] - 1 && x <= b[3] + 1 && z >= b[2] - 1 && z <= b[5] + 1 && y >= b[1] - 2 && y <= b[4] + 1) { in = p.piece; break; }
        }
        return in;
    }

    /** How far a bot walks to {@code to}: out through one mine's entrance and in through the other's, where it must. */
    private static double walk(int x, int y, int z, int[] to, int[] out, int[] into) {
        double d = 0;
        for (int[] door : new int[][]{out, into}) {
            if (door == null) continue;
            d += Math.abs(door[0] - x) + Math.abs(door[2] - z) + 2 * Math.abs(door[1] - y);
            x = door[0]; y = door[1]; z = door[2];
        }
        return d + Math.abs(to[0] - x) + Math.abs(to[2] - z) + 8 * Math.abs(to[1] - y);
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
            if (ce.tunnel == null || ce.tunnel.strip || ce.tunnel.opening != Tunnels.CLOSED) continue;
            Tunnels.Part p = now.get(ce.tunnel.piece + " " + ce.tunnel.slab);
            if (p == null || p.opening == Tunnels.CLOSED) continue;
            ce.tunnel.opening = p.opening;
            ce.tunnel.stand = p.stand;
        }
    }

    /** What a bot needs to know with the lease of a tunnel section. */
    static TunnelGrant grant(FleetJob job, ChunkEntry ce, Function<String, Tunnels.Cells> worlds) {
        Tunnels.Part p = ce.tunnel;
        if (p.strip) return mineGrant(job, ce, worlds);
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

    /** The same in a strip mine: the bot is told one way in, slab by slab, and only the slabs it walks through. */
    private static TunnelGrant mineGrant(FleetJob job, ChunkEntry ce, Function<String, Tunnels.Cells> worlds) {
        Tunnels.Part p = ce.tunnel;
        TunnelGrant g = new TunnelGrant();
        g.finish = p.finish;
        g.boxes = p.boxes;
        g.route = new ArrayList<>();
        Map<Integer, Tunnels.Part> slabs = new HashMap<>();
        Set<Integer> dug = new HashSet<>();
        for (ChunkEntry o : job.chunks.values()) {
            if (o.tunnel == null || o.tunnel.finish || o.tunnel.piece != p.piece) continue;
            slabs.put(o.tunnel.slab, o.tunnel);
            if (o.state == ChunkState.DONE) dug.add(o.tunnel.slab);
        }
        // from the section back to the entrance, through dug slabs only
        Map<Integer, Integer> from = new HashMap<>(Map.of(p.slab, p.slab));
        ArrayDeque<Integer> q = new ArrayDeque<>(List.of(p.slab));
        Tunnels.Part entrance = null;
        while (!q.isEmpty() && entrance == null) {
            Tunnels.Part at = slabs.get(q.poll());
            if (at.opening != Tunnels.CLOSED) entrance = at;
            else for (int n : at.next) if (dug.contains(n) && from.putIfAbsent(n, at.slab) == null) q.add(n);
        }
        List<int[]> open = new ArrayList<>();
        if (entrance != null) {
            g.exits.add(entrance.stand);
            for (int s = entrance.slab; ; s = from.get(s)) {
                Tunnels.Part at = slabs.get(s);
                if (dug.contains(s)) open.addAll(at.boxes);
                if (s == p.slab) {
                    if (p.finish || g.route.isEmpty()) g.route.add(at.stand);
                    break;
                }
                g.route.add(at.stand);
                // to the face itself: a branch is long, and its stand is at the near end
                if (from.get(s) == p.slab && !p.finish) {
                    int[] face = beside(at, p);
                    if (face != null) g.route.add(face);
                }
            }
            int[] to = g.route.get(g.route.size() - 1);
            g.ways.add(new int[]{entrance.stand[0], entrance.stand[1], entrance.stand[2], to[0], to[1], to[2]});
        }
        g.open = Tunnels.merge(open);
        Tunnels.Cells now = worlds == null ? null : worlds.apply(job.dimension);
        if (p.finish) {
            g.torches = p.torches;
            if (now != null) {
                int[] in = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
                for (int[] b : p.boxes) for (int i = 0; i < 3; i++) { in[i] = Math.min(in[i], b[i] - 8); in[i + 3] = Math.max(in[i + 3], b[i + 3] + 8); }
                List<int[]> near = new ArrayList<>();
                for (Tunnels.Part o : slabs.values()) for (int[] b : o.boxes) {
                    if (b[0] <= in[3] && b[3] >= in[0] && b[1] <= in[4] && b[4] >= in[1] && b[2] <= in[5] && b[5] >= in[2]) near.add(b);
                }
                g.seal = Tunnels.holes(p.boxes, near, now);
                // the holes ore was in stay open; one in the floor is filled, to walk on
                g.seal.removeIf(c -> !Tunnels.covers(near, c[0], c[1] + 1, c[2]) && Tunnels.pocket(c, near, now, 48));
            }
        }
        return g;
    }

    /** A floor cell of {@code dug} that touches {@code next}. */
    private static int[] beside(Tunnels.Part dug, Tunnels.Part next) {
        int[] best = null;
        double bestD = Double.MAX_VALUE;
        for (int[] b : next.boxes) for (int x = b[0]; x <= b[3]; x++) for (int z = b[2]; z <= b[5]; z++) for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            for (int y = b[1] - 1; y <= b[1] + 1; y++) {
                int cx = x + d[0], cz = z + d[1];
                if (!Tunnels.covers(dug.boxes, cx, y, cz) || Tunnels.covers(dug.boxes, cx, y - 1, cz)) continue;
                double away = Math.abs(cx - next.stand[0]) + Math.abs(cz - next.stand[2]) + Math.abs(y - next.stand[1]);
                if (away < bestD) { bestD = away; best = new int[]{cx, y, cz}; }
            }
        }
        return best;
    }

    private static int[] way(Tunnels.Part from, Tunnels.Part to) {
        return new int[]{from.stand[0], from.stand[1], from.stand[2], to.stand[0], to.stand[1], to.stand[2], from.opening};
    }
}

package dev.manhattan.jobs;

import java.util.*;

/**
 * Tunnel jobs for a fleet: which dig tasks are tunnels, and how they are shared out so that bots dig from open faces only.
 *
 * <p>Boxes that touch are one piece, over tasks too (an export makes every copy of a module its own task). A piece is a
 * tunnel when it is long, narrow and mostly under ground. It is cut along its length into slabs of {@link #SLAB}
 * blocks, a wide slab into lanes side by side. A slab may be dug when it has an opening (a bot gets there on foot
 * without digging) or lies beside a dug slab that can be reached. A dug slab is finished: holes into caves closed,
 * leftovers taken away, torches set.
 *
 * <p>Pure logic over {@link Cells}. (The solo client has its own plan, dev.manhattan.TunnelPlan: it starts at the bot.)
 */
public final class Tunnels {
    private Tunnels() {}

    /** Blocks along the tunnel one bot digs from where it stands. */
    public static final int SLAB = 4;
    /** How wide a lane is about. */
    public static final int LANE = 5;
    static final int MIN_LENGTH = 6;
    /** Share of the columns with something to dig that must lie under ground. */
    static final double MIN_COVERED = 0.6;
    /** Larger pieces are no tunnels (and are not looked at cell by cell). */
    static final long MAX_CELLS = 600_000;
    /** A torch lights cells up to this many steps away (light 14 there, 1 less each step; monsters need 0). */
    static final int TORCH_STEPS = 12;
    private static final int WALK_LIMIT = 40_000, OUTDOOR_CELLS = 40, WIDE_CELLS = 2_000;

    /** The world as the planner sees it. */
    public interface Cells {
        /** Something to stand on, and that is in the way. */
        boolean solid(int x, int y, int z);
        boolean fluid(int x, int y, int z);
        /** Tree leaves: no roof that makes a tunnel. */
        default boolean canopy(int x, int y, int z) { return false; }
        /** Water to wade through (not lava). */
        default boolean water(int x, int y, int z) { return false; }
        /** Nothing but sky over it. */
        boolean outdoors(int x, int y, int z);
        /** Daylight gets in here: the way out of a tunnel, no cave. */
        default boolean daylight(int x, int y, int z) { return outdoors(x, y, z); }
        /** Nothing that has to be dug (a torch stands for nothing). */
        default boolean empty(int x, int y, int z) { return !solid(x, y, z) && !fluid(x, y, z); }
    }

    public enum Mode {
        AUTO, ALWAYS, NEVER;
        public static Mode of(String s) {
            if (s == null) return AUTO;
            try { return valueOf(s.trim().toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException e) { return AUTO; }
        }
    }

    /** A dig task. Those of one phase may be one tunnel together (no work of another kind has to come between them). */
    public record Task(String id, List<Work.Box> boxes, Mode mode, int phase) {}

    /**
     * Openings of a slab. DARK: only through a cave. POCKET: from under the sky, but nobody gets there on foot from
     * further off (a valley that ends in a drop).
     */
    public static final int CLOSED = 0, OPEN = 1, DARK = 2, POCKET = 3;

    /** One section of a tunnel. Kept with the job (plain fields). */
    public static final class Part {
        public int piece, slab, lane;
        /** false: dig the boxes; true: close holes, clear what is left, set the torches. */
        public boolean finish;
        public List<int[]> boxes = new ArrayList<>();
        /** The slab's opening, and where a bot stands in front of (or in) it; else a floor cell of the slab. */
        public int opening;
        public int[] stand;
        /** Slabs beside this one. */
        public List<Integer> next = new ArrayList<>();
        public List<int[]> torches = new ArrayList<>();
        /** A cave under it: its floor is closed before anyone digs on behind it. */
        public boolean gap;
        /** Of a strip mine ({@link StripMine}): its branch, 0 for the shaft and the corridors every bot walks through. */
        public boolean strip;
        public int branch;
        public transient String task;
        /** Nothing stood in it when it was planned. */
        public transient boolean empty;
    }

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] SIDES = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    public static long key(int x, int y, int z) {
        return ((long) (x & 0x3ffffff) << 38) | ((long) (z & 0x3ffffff) << 12) | (y & 0xfff);
    }
    static int kx(long k) { return (int) (k >> 38); }
    static int kz(long k) { return (int) (k << 26 >> 38); }
    static int ky(long k) { return (int) (k << 52 >> 52); }
    private static long col(int x, int z) { return ((long) x << 32) ^ (z & 0xffffffffL); }
    private static int cx(long c) { return (int) (c >> 32); }
    private static int cz(long c) { return (int) c; }

    /**
     * The sections of every task that is a tunnel (tasks left out are dug as before). {@code note}, if given, hears why a
     * piece is or is not one.
     */
    public static List<Part> plan(List<Task> tasks, Cells w, java.util.function.Consumer<String> note) {
        List<Part> out = new ArrayList<>();
        List<Task> open = new ArrayList<>();
        for (Task t : tasks) if (t.mode() != Mode.NEVER && !t.boxes().isEmpty()) open.add(t);
        Set<String> taken = new HashSet<>();
        // together first, then each task that is part of no tunnel on its own
        List<List<Task>> tries = new ArrayList<>();
        Map<Integer, List<Task>> phases = new LinkedHashMap<>();
        for (Task t : open) phases.computeIfAbsent(t.phase(), k -> new ArrayList<>()).add(t);
        tries.addAll(phases.values());
        for (Task t : open) tries.add(List.of(t));
        int piece = 0;
        for (List<Task> some : tries) {
            List<Task> todo = some.stream().filter(t -> !taken.contains(t.id())).toList();
            if (todo.isEmpty()) continue;
            Map<String, Boolean> whole = new HashMap<>();
            List<Piece> found = new ArrayList<>();
            for (Piece p : pieces(todo)) {
                boolean yes = p.isTunnel(w, note);
                if (yes) found.add(p);
                for (String t : p.tasks) whole.merge(t, yes, Boolean::logicalAnd);
            }
            // a task is dug one way or the other, and with it every piece it is in
            boolean changed = true;
            while (changed) {
                changed = false;
                for (Iterator<Piece> it = found.iterator(); it.hasNext(); ) {
                    Piece p = it.next();
                    if (p.tasks.stream().allMatch(whole::get)) continue;
                    for (String t : p.tasks) whole.put(t, false);
                    it.remove();
                    changed = true;
                }
            }
            for (Piece p : found) {
                out.addAll(p.parts(w, piece++));
                taken.addAll(p.tasks);
            }
        }
        return out;
    }

    /** From here a bot gets out into the open country on foot. */
    static boolean wide(Cells w, int x, int y, int z) {
        return new Piece().new Openings(w).reached(x, y, z) == OPEN;
    }

    private static boolean touch(Work.Box a, Work.Box b) {
        int gx = Math.max(a.x(), b.x()) - Math.min(a.east(), b.east());
        int gy = Math.max(a.y(), b.y()) - Math.min(a.top(), b.top());
        int gz = Math.max(a.z(), b.z()) - Math.min(a.south(), b.south());
        // overlapping, or side by side with a common face
        return Math.max(gx, 0) + Math.max(gy, 0) + Math.max(gz, 0) <= 1;
    }

    private static List<Piece> pieces(List<Task> tasks) {
        List<Work.Box> boxes = new ArrayList<>();
        List<Task> of = new ArrayList<>();
        for (Task t : tasks) for (Work.Box b : t.boxes()) { boxes.add(b); of.add(t); }
        int n = boxes.size();
        int[] root = new int[n];
        for (int i = 0; i < n; i++) root[i] = i;
        Integer[] byX = new Integer[n];
        for (int i = 0; i < n; i++) byX[i] = i;
        Arrays.sort(byX, Comparator.comparingInt(i -> boxes.get(i).x()));
        for (int i = 0; i < n; i++) {
            Work.Box a = boxes.get(byX[i]);
            for (int j = i + 1; j < n && boxes.get(byX[j]).x() <= a.east() + 1; j++) {
                if (touch(a, boxes.get(byX[j]))) root[find(root, byX[i])] = find(root, byX[j]);
            }
        }
        Map<Integer, Piece> out = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            Piece p = out.computeIfAbsent(find(root, i), k -> new Piece());
            p.tasks.add(of.get(i).id());
            p.boxes.add(boxes.get(i));
            p.of.add(of.get(i).id());
            p.forced |= of.get(i).mode() == Mode.ALWAYS;
        }
        return new ArrayList<>(out.values());
    }

    private static int find(int[] root, int i) {
        while (root[i] != i) i = root[i] = root[root[i]];
        return i;
    }

    private static final class Piece {
        final Set<String> tasks = new LinkedHashSet<>();
        final List<Work.Box> boxes = new ArrayList<>();
        final List<String> of = new ArrayList<>();
        boolean forced;
        /** Every cell and the task that has it, and the columns: {lowest y, highest y}. */
        final Map<Long, String> cells = new HashMap<>();
        final Map<Long, int[]> cols = new LinkedHashMap<>();
        private long end;

        boolean isTunnel(Cells w, java.util.function.Consumer<String> note) {
            String why = check(w);
            if (note != null) note.accept(tasks.iterator().next() + (tasks.size() > 1 ? " and " + (tasks.size() - 1) + " more" : "") + ": "
                    + (why == null ? "a tunnel" : "no tunnel, " + why));
            return why == null;
        }

        private String check(Cells w) {
            long volume = 0;
            for (Work.Box b : boxes) volume += (b.east() - b.x() + 1L) * (b.top() - (long) b.y() + 1L) * (b.south() - b.z() + 1L);
            if (volume > MAX_CELLS) return "too big";
            for (int i = 0; i < boxes.size(); i++) {
                Work.Box b = boxes.get(i);
                for (int x = b.x(); x <= b.east(); x++) for (int z = b.z(); z <= b.south(); z++) {
                    int[] c = cols.computeIfAbsent(col(x, z), k -> new int[]{b.y(), b.top()});
                    c[0] = Math.min(c[0], b.y());
                    c[1] = Math.max(c[1], b.top());
                    for (int y = b.y(); y <= b.top(); y++) cells.putIfAbsent(key(x, y, z), of.get(i));
                }
            }
            Map<Long, Integer> d0 = steps(List.of(cols.keySet().iterator().next()));
            if (d0.size() < cols.size()) return "its columns are not one piece";
            end = farthest(d0);
            Map<Long, Integer> da = steps(List.of(end));
            int length = da.get(farthest(da)) + 1;
            if (forced) return null;
            // how wide: the shorter way across each column, the middle one of them
            int[] wide = new int[cols.size()];
            int i = 0;
            for (long c : cols.keySet()) wide[i++] = Math.min(run(c, 1, 0) + run(c, -1, 0) + 1, run(c, 0, 1) + run(c, 0, -1) + 1);
            Arrays.sort(wide);
            int width = wide[wide.length / 2];
            if (length < MIN_LENGTH || length < 3 * width) return length + " long, " + width + " wide";
            int dig = 0, covered = 0;
            for (var e : cols.entrySet()) {
                int x = cx(e.getKey()), z = cz(e.getKey()), top = e.getValue()[1];
                boolean any = false;
                for (int y = e.getValue()[0]; y <= top && !any; y++) any = cells.containsKey(key(x, y, z)) && w.solid(x, y, z) && !w.canopy(x, y, z);
                if (!any) continue;
                dig++;
                // (a cave right over the tunnel is still under ground)
                if (!w.outdoors(x, top + 1, z)) covered++;
            }
            if (dig == 0) return "nothing to dig";
            if (covered < MIN_COVERED * dig) return covered + " of " + dig + " columns under ground";
            return null;
        }

        private int run(long c, int dx, int dz) {
            int n = 0, x = cx(c), z = cz(c);
            while (n < 4096 && cols.containsKey(col(x + dx * (n + 1), z + dz * (n + 1)))) n++;
            return n;
        }

        private Map<Long, Integer> steps(Collection<Long> seeds) { return steps(seeds, DIRS); }

        private Map<Long, Integer> steps(Collection<Long> seeds, int[][] dirs) {
            Map<Long, Integer> dist = new HashMap<>();
            ArrayDeque<Long> q = new ArrayDeque<>();
            for (long s : seeds) if (dist.putIfAbsent(s, 0) == null) q.add(s);
            while (!q.isEmpty()) {
                long k = q.poll();
                for (int[] d : dirs) {
                    long n = col(cx(k) + d[0], cz(k) + d[1]);
                    if (cols.containsKey(n) && dist.putIfAbsent(n, dist.get(k) + 1) == null) q.add(n);
                }
            }
            return dist;
        }

        private static long farthest(Map<Long, Integer> dist) {
            long best = 0;
            int d = -1;
            for (var e : dist.entrySet()) {
                if (e.getValue() > d || e.getValue() == d && e.getKey() < best) { d = e.getValue(); best = e.getKey(); }
            }
            return best;
        }

        /** Every column's step from the tunnel's end: counted from the whole end wall, so the slices lie square to it. */
        private Map<Long, Integer> slices() {
            int[] in = DIRS[0];
            int longest = -1;
            for (int[] d : DIRS) {
                int r = run(end, d[0], d[1]);
                if (r > longest) { longest = r; in = d; }
            }
            List<Long> wall = new ArrayList<>(List.of(end));
            for (int side : new int[]{1, -1}) {
                for (int i = 1; ; i++) {
                    long c = col(cx(end) + in[1] * i * side, cz(end) + in[0] * i * side);
                    if (!cols.containsKey(c) || cols.containsKey(col(cx(c) - in[0], cz(c) - in[1]))) break;
                    wall.add(c);
                }
            }
            // (corner steps too: with sideways ones only the slices ran slantwise behind a bend)
            return steps(wall, new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}});
        }

        List<Part> parts(Cells w, int piece) {
            Map<Long, Integer> slice = slices();
            // slabs: columns of SLAB slices that hang together
            Map<Long, Integer> slabOf = new HashMap<>();
            List<List<Long>> slabs = new ArrayList<>();
            List<Long> order = new ArrayList<>(cols.keySet());
            order.sort(Comparator.<Long>comparingInt(slice::get).thenComparing(Comparator.naturalOrder()));
            for (long c : order) {
                if (slabOf.containsKey(c)) continue;
                int id = slabs.size(), band = slice.get(c) / SLAB;
                List<Long> mine = new ArrayList<>();
                ArrayDeque<Long> q = new ArrayDeque<>(List.of(c));
                slabOf.put(c, id);
                while (!q.isEmpty()) {
                    long k = q.poll();
                    mine.add(k);
                    for (int[] d : DIRS) {
                        long n = col(cx(k) + d[0], cz(k) + d[1]);
                        if (cols.containsKey(n) && slice.get(n) / SLAB == band && slabOf.putIfAbsent(n, id) == null) q.add(n);
                    }
                }
                slabs.add(mine);
            }
            List<TreeSet<Integer>> next = new ArrayList<>();
            for (int i = 0; i < slabs.size(); i++) next.add(new TreeSet<>());
            for (long c : cols.keySet()) for (int[] d : DIRS) {
                Integer o = slabOf.get(col(cx(c) + d[0], cz(c) + d[1]));
                if (o != null && !o.equals(slabOf.get(c))) next.get(slabOf.get(c)).add(o);
            }
            Openings openings = new Openings(w);
            Map<Integer, List<int[]>> torches = torches(slice, slabOf, w);
            List<Part> out = new ArrayList<>();
            for (int id = 0; id < slabs.size(); id++) {
                List<Long> mine = slabs.get(id);
                int[] opening = openings.of(mine);
                int[] stand = opening != null ? new int[]{opening[0], opening[1], opening[2]} : middle(mine);
                // (a slab over the border of two copies stays whole: its part behind the border is no open face)
                Map<Integer, Set<Long>> lanes = new TreeMap<>();
                Map<Integer, String> owner = new HashMap<>();
                Set<Long> all = new HashSet<>();
                int[] cut = lanes(mine, slice);
                for (long c : mine) {
                    int at = cut[0] == 0 ? cx(c) : cz(c), lane = (at - cut[1]) * cut[3] / cut[2];
                    int[] ys = cols.get(c);
                    for (int y = ys[0]; y <= ys[1]; y++) {
                        long k = key(cx(c), y, cz(c));
                        String t = cells.get(k);
                        if (t == null) continue;
                        all.add(k);
                        lanes.computeIfAbsent(lane, x -> new HashSet<>()).add(k);
                        owner.putIfAbsent(lane, t);
                    }
                }
                boolean gap = all.stream().anyMatch(k -> {
                    int x = kx(k), y = ky(k) - 1, z = kz(k);
                    return !cells.containsKey(key(x, y, z)) && !w.solid(x, y, z) && !w.outdoors(x, y, z);
                });
                Part fin = null;
                for (var e : lanes.entrySet()) {
                    Part p = new Part();
                    p.piece = piece;
                    p.slab = id;
                    p.lane = e.getKey();
                    p.task = owner.get(e.getKey());
                    p.boxes = boxes(e.getValue());
                    p.opening = opening == null ? CLOSED : opening[3];
                    p.gap = gap;
                    p.stand = stand;
                    p.next = new ArrayList<>(next.get(id));
                    p.empty = e.getValue().stream().allMatch(k -> w.empty(kx(k), ky(k), kz(k)));
                    out.add(p);
                    if (fin == null) {
                        fin = new Part();
                        fin.piece = piece;
                        fin.slab = id;
                        fin.finish = true;
                        fin.task = p.task;
                        fin.boxes = boxes(all);
                        fin.opening = p.opening;
                        fin.gap = gap;
                        fin.stand = stand;
                        fin.next = p.next;
                        fin.torches = torches.getOrDefault(id, List.of());
                    }
                }
                out.add(fin);
            }
            return out;
        }

        /** How a slab is cut into lanes: {0 along x or 2 along z, from, width, lanes}. */
        private int[] lanes(List<Long> mine, Map<Long, Integer> slice) {
            Map<Integer, int[]> spread = new HashMap<>();
            int x0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z0 = Integer.MAX_VALUE, z1 = Integer.MIN_VALUE;
            for (long c : mine) {
                int x = cx(c), z = cz(c);
                int[] s = spread.computeIfAbsent(slice.get(c), k -> new int[]{x, x, z, z});
                s[0] = Math.min(s[0], x); s[1] = Math.max(s[1], x); s[2] = Math.min(s[2], z); s[3] = Math.max(s[3], z);
                x0 = Math.min(x0, x); x1 = Math.max(x1, x); z0 = Math.min(z0, z); z1 = Math.max(z1, z);
            }
            int sx = 0, sz = 0;
            for (int[] s : spread.values()) { sx = Math.max(sx, s[1] - s[0]); sz = Math.max(sz, s[3] - s[2]); }
            int width = sx >= sz ? x1 - x0 + 1 : z1 - z0 + 1;
            return new int[]{sx >= sz ? 0 : 2, sx >= sz ? x0 : z0, width, Math.max(1, Math.round(width / (float) LANE))};
        }

        /** Something to stand on: rock, or a hole that will be closed (over a valley the tunnel has no floor). */
        private boolean floor(long k, Cells w) {
            int x = kx(k), y = ky(k) - 1, z = kz(k);
            return !cells.containsKey(key(x, y, z)) && (w.solid(x, y, z) || !w.outdoors(x, y, z));
        }

        /** A floor cell about the middle of a slab, on its lowest floor. */
        private int[] middle(List<Long> mine) {
            double mx = 0, mz = 0;
            int low = Integer.MAX_VALUE;
            for (long c : mine) { mx += cx(c); mz += cz(c); low = Math.min(low, cols.get(c)[0]); }
            mx /= mine.size();
            mz /= mine.size();
            int[] best = null;
            double bestD = Double.MAX_VALUE;
            for (long c : mine) {
                double d = Math.abs(cx(c) - mx) + Math.abs(cz(c) - mz) + 8 * (cols.get(c)[0] - low);
                if (d < bestD) { bestD = d; best = new int[]{cx(c), cols.get(c)[0], cz(c)}; }
            }
            return best;
        }

        /** Torch places by slab: along the tunnel, each as far on as it still lights the first dark floor cell. */
        private Map<Integer, List<int[]>> torches(Map<Long, Integer> slice, Map<Long, Integer> slabOf, Cells w) {
            List<Long> floor = new ArrayList<>();
            for (long k : cells.keySet()) if (floor(k, w)) floor.add(k);
            java.util.function.ToIntFunction<Long> at = k -> slice.get(col(kx(k), kz(k)));
            floor.sort(Comparator.comparingInt(at).thenComparing(Comparator.naturalOrder()));
            Set<Long> lit = new HashSet<>();
            Map<Integer, List<int[]>> out = new HashMap<>();
            for (long c : floor) {
                if (lit.contains(c)) continue;
                long best = c;
                double bestScore = Double.NEGATIVE_INFINITY;
                for (long k : near(c)) {
                    if (!floor(k, w)) continue;
                    // far on, and in the middle of the way
                    long column = col(kx(k), kz(k));
                    int side = Math.min(run(column, 1, 0) + run(column, -1, 0), run(column, 0, 1) + run(column, 0, -1));
                    int off = Math.min(Math.abs(run(column, 1, 0) - run(column, -1, 0)), Math.abs(run(column, 0, 1) - run(column, 0, -1)));
                    double score = at.applyAsInt(k) - (side == 0 ? 0 : 0.9 * off);
                    // over a shallow cave only when there is nowhere else
                    if (!w.solid(kx(k), ky(k) - 1, kz(k))) score -= 1000;
                    if (score > bestScore || score == bestScore && k < best) { bestScore = score; best = k; }
                }
                lit.addAll(near(best));
                lit.add(c);
                out.computeIfAbsent(slabOf.get(col(kx(best), kz(best))), x -> new ArrayList<>()).add(new int[]{kx(best), ky(best), kz(best)});
            }
            return out;
        }

        /** The tunnel's cells a torch at {@code from} lights. */
        private Set<Long> near(long from) {
            Map<Long, Integer> dist = new HashMap<>(Map.of(from, 0));
            ArrayDeque<Long> q = new ArrayDeque<>(List.of(from));
            while (!q.isEmpty()) {
                long k = q.poll();
                int d = dist.get(k);
                if (d == TORCH_STEPS) continue;
                for (int[] s : SIDES) {
                    long n = key(kx(k) + s[0], ky(k) + s[1], kz(k) + s[2]);
                    if (cells.containsKey(n) && dist.putIfAbsent(n, d + 1) == null) q.add(n);
                }
            }
            return dist.keySet();
        }

        /** Finds the places a bot can walk to from outside. */
        private final class Openings {
            final Cells w;
            /** Every cell walked so far, and what each walk found: CLOSED, POCKET or OPEN. */
            final Map<Long, Integer> walkOf = new HashMap<>();
            final List<Integer> found = new ArrayList<>();

            Openings(Cells w) { this.w = w; }

            private boolean free(int x, int y, int z) { return !w.solid(x, y, z) && !w.fluid(x, y, z); }

            /** (with the feet in water too: the foot of a ramp by a river is one block under) */
            private boolean stand(int x, int y, int z) { return feet(x, y, z) && free(x, y + 1, z) && w.solid(x, y - 1, z); }

            private boolean feet(int x, int y, int z) { return free(x, y, z) || w.water(x, y, z); }

            /** {x, y, z, OPEN, DARK or POCKET} of the best place to stand in or beside the slab, or null. */
            int[] of(List<Long> slab) {
                int[] best = null;
                for (long c : slab) {
                    int x = cx(c), z = cz(c), lo = cols.get(c)[0];
                    // (what stands over its floor is dug away: then nobody can stand there any more)
                    int hi = cols.get(c)[1];
                    for (int y = lo; y <= hi; y++) best = better(best, x, y, z, 2 * (y - lo) + (y > lo ? 1 : 0));
                    for (int[] d : DIRS) {
                        int ox = x + d[0], oz = z + d[1];
                        if (cols.containsKey(col(ox, oz))) continue;
                        for (int y = lo - 2; y <= hi; y++) best = better(best, ox, y, oz, 2 * Math.abs(y - lo));
                    }
                }
                return best;
            }

            /** (far: how good the place is, less is better) */
            private int[] better(int[] best, int x, int y, int z, int far) {
                if (!stand(x, y, z)) return best;
                int kind = reached(x, y, z);
                if (kind == CLOSED) return best;
                if (kind == OPEN && !w.daylight(x, y, z)) kind = DARK;
                if (best != null && (best[3] < kind || best[3] == kind && best[4] <= far)) return best;
                return new int[]{x, y, z, kind, far};
            }

            /** A bot gets here from the open on foot, 1 up or 3 down at a time, digging nothing (looked for from here out). */
            private int reached(int x0, int y0, int z0) {
                long start = key(x0, y0, z0);
                Integer known = walkOf.get(start);
                if (known != null) return found.get(known);
                int id = found.size(), n = 0, sky = 0;
                found.add(CLOSED);
                ArrayDeque<Long> q = new ArrayDeque<>(List.of(start));
                walkOf.put(start, id);
                while (!q.isEmpty() && n++ < WALK_LIMIT) {
                    long k = q.poll();
                    int x = kx(k), y = ky(k), z = kz(k);
                    if (w.outdoors(x, y, z) && !cells.containsKey(k) && ++sky >= OUTDOOR_CELLS) {
                        found.set(id, sky >= WIDE_CELLS ? OPEN : POCKET);
                    }
                    if (found.get(id) == OPEN) return OPEN;
                    for (int[] d : DIRS) {
                        int nx = x + d[0], nz = z + d[1];
                        for (int dy = 0; dy >= -1; dy--) {   // on, or a step up on the way in
                            if (!feet(nx, y + dy, nz) || dy == 0 && !free(nx, y + 1, nz)) break;
                            if (visit(q, nx, y + dy, nz, id)) break;
                        }
                        for (int dy = 1; dy <= 3 && free(x, y + dy + 1, z); dy++) {   // down on the way in
                            if (visit(q, nx, y + dy, nz, id)) break;
                        }
                    }
                }
                return found.get(id);
            }

            private boolean visit(ArrayDeque<Long> q, int x, int y, int z, int id) {
                if (!stand(x, y, z)) return false;
                Integer other = walkOf.putIfAbsent(key(x, y, z), id);
                if (other == null) q.add(key(x, y, z));
                else if (found.get(other) == OPEN || found.get(id) == CLOSED) found.set(id, found.get(other));   // on by another walk's way
                return true;
            }
        }
    }

    /** Boxes that hold exactly these cells: {x1, y1, z1, x2, y2, z2}. */
    static List<int[]> boxes(Set<Long> cells) {
        List<int[]> runs = new ArrayList<>();
        List<Long> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.<Long>comparingInt(Tunnels::kx).thenComparingInt(Tunnels::kz).thenComparingInt(Tunnels::ky));
        for (long k : sorted) {
            int[] l = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            if (l != null && l[0] == kx(k) && l[2] == kz(k) && l[4] == ky(k) - 1) l[4]++;
            else runs.add(new int[]{kx(k), ky(k), kz(k), kx(k), ky(k), kz(k)});
        }
        return join(join(runs, 2), 0);
    }

    /** The same cells in fewer boxes: a straight tunnel's slabs become one stretch. */
    public static List<int[]> merge(List<int[]> boxes) {
        List<int[]> own = new ArrayList<>();
        for (int[] b : boxes) own.add(b.clone());
        return join(join(own, 0), 2);
    }

    /** Joins boxes that are alike but for the axis (0: x, 2: z) and follow each other on it. */
    private static List<int[]> join(List<int[]> in, int axis) {
        int o = 2 - axis;
        in.sort(Comparator.<int[]>comparingInt(b -> b[1]).thenComparingInt(b -> b[4]).thenComparingInt(b -> b[o]).thenComparingInt(b -> b[o + 3])
                .thenComparingInt(b -> b[axis]));
        List<int[]> out = new ArrayList<>();
        for (int[] b : in) {
            int[] l = out.isEmpty() ? null : out.get(out.size() - 1);
            if (l != null && l[1] == b[1] && l[4] == b[4] && l[o] == b[o] && l[o + 3] == b[o + 3] && l[axis + 3] == b[axis] - 1) l[axis + 3] = b[axis + 3];
            else out.add(b);
        }
        return out;
    }

    /**
     * Holes in the walls, roof and floor of {@code boxes} (part of the tunnel {@code all}): cells right beside it that
     * are open or wet and get no daylight. Where daylight comes in is the way out; the floor is closed wherever there is
     * no open sky over it.
     */
    public static List<int[]> holes(List<int[]> boxes, List<int[]> all, Cells w) {
        List<int[]> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        // water comes in from above: the whole roof then (closed cell by cell it ran on to the next one)
        boolean wet = false;
        for (int[] b : boxes) for (int x = b[0]; x <= b[3] && !wet; x++) for (int z = b[2]; z <= b[5] && !wet; z++) {
            wet = w.fluid(x, b[4] + 1, z) && !covers(all, x, b[4] + 1, z);
        }
        for (int[] b : boxes) for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
            if (x > b[0] && x < b[3] && y > b[1] && y < b[4] && z > b[2] && z < b[5]) continue;
            for (int[] s : SIDES) {
                int nx = x + s[0], ny = y + s[1], nz = z + s[2];
                if (!seen.add(key(nx, ny, nz)) || w.solid(nx, ny, nz) || covers(all, nx, ny, nz)) continue;
                // (the floor is there to walk on: under a roof it is closed whatever light falls in from the side)
                if (s[1] < 0 ? w.outdoors(nx, ny, nz) : w.daylight(nx, ny, nz) && !(s[1] > 0 && wet)) continue;
                out.add(new int[]{nx, ny, nz});
            }
        }
        // the floor first (to stand on), then the walls from below, the roof last
        out.sort(Comparator.comparingInt(c -> c[1]));
        return out;
    }

    /** Whether the open space at {@code c} outside {@code all} is a closed pocket of at most {@code most} dry cells. */
    public static boolean pocket(int[] c, List<int[]> all, Cells w, int most) {
        Set<Long> seen = new HashSet<>(Set.of(key(c[0], c[1], c[2])));
        ArrayDeque<int[]> q = new ArrayDeque<>(List.of(c));
        while (!q.isEmpty()) {
            int[] at = q.poll();
            if (w.fluid(at[0], at[1], at[2]) || seen.size() > most) return false;
            for (int[] s : SIDES) {
                int x = at[0] + s[0], y = at[1] + s[1], z = at[2] + s[2];
                if (w.solid(x, y, z) || covers(all, x, y, z) || !seen.add(key(x, y, z))) continue;
                q.add(new int[]{x, y, z});
            }
        }
        return true;
    }

    public static boolean covers(List<int[]> boxes, int x, int y, int z) {
        for (int[] b : boxes) if (x >= b[0] && x <= b[3] && y >= b[1] && y <= b[4] && z >= b[2] && z <= b[5]) return true;
        return false;
    }

    /** How a section stands. */
    public enum State { TODO, WORK, DONE, FAILED }

    /**
     * Which sections a bot may start now, by index: digs at an open face, and finishing where the digging is through.
     * A slab whose only opening is a cave is finished (closed) last: until then it is a way in. Once the open tunnel
     * leads to it from an entrance the cave is not needed any more, and it is closed like any other.
     */
    public static BitSet open(List<Part> parts, List<State> states) {
        BitSet out = open(parts, states, false);
        // (the entrance side came to nothing: on over the open floor of a cave after all)
        return out.isEmpty() && !states.contains(State.WORK) ? open(parts, states, true) : out;
    }

    /**
     * @param over also dig on over a cave that is still open below while the tunnel has an entrance. (Bots could not
     *             reach the far blocks from the edge, went round through the cave and stayed in it.)
     */
    private static BitSet open(List<Part> parts, List<State> states, boolean over) {
        record Slab(int piece, int slab) {}
        Map<Slab, Boolean> dug = new HashMap<>();
        Map<Integer, Boolean> pieceDug = new HashMap<>();
        Map<Slab, Part> any = new LinkedHashMap<>();
        Set<Slab> falls = new HashSet<>();
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            Slab s = new Slab(p.piece, p.slab);
            any.putIfAbsent(s, p);
            if (p.finish && p.gap && (states.get(i) == State.TODO || states.get(i) == State.WORK)) falls.add(s);
            if (p.finish) continue;
            dug.merge(s, states.get(i) == State.DONE, Boolean::logicalAnd);
            pieceDug.merge(p.piece, states.get(i) == State.DONE, Boolean::logicalAnd);
        }
        // (a pocket is no way in for a tunnel that has another one)
        Set<Integer> entered = new HashSet<>();
        for (Part p : any.values()) if (p.opening == OPEN || p.opening == DARK) entered.add(p.piece);
        // the caves an entrance leads to
        Set<Slab> joined = new HashSet<>();
        ArrayDeque<Slab> q = new ArrayDeque<>();
        for (var e : any.entrySet()) if (e.getValue().opening == OPEN && joined.add(e.getKey())) q.add(e.getKey());
        while (!q.isEmpty()) {
            Slab s = q.poll();
            if (!dug.getOrDefault(s, true) || falls.contains(s)) continue;
            for (int n : any.get(s).next) {
                Slab o = new Slab(s.piece, n);
                if (any.containsKey(o) && joined.add(o)) q.add(o);
            }
        }
        // (one that is closed last of all cannot be waited for, unless the tunnel comes to it from an entrance)
        Set<Integer> entrance = new HashSet<>();
        if (!over) for (Part p : any.values()) if (p.opening == OPEN) entrance.add(p.piece);
        falls.removeIf(s -> any.get(s).opening == DARK && !joined.contains(s) && !entrance.contains(s.piece));
        // the open part of the tunnel, and the faces at its end
        Set<Slab> face = new HashSet<>();
        for (var e : any.entrySet()) {
            int by = e.getValue().opening;
            if (by != CLOSED && (by != POCKET || !entered.contains(e.getKey().piece)) && face.add(e.getKey())) q.add(e.getKey());
        }
        while (!q.isEmpty()) {
            Slab s = q.poll();
            if (!dug.getOrDefault(s, true) || falls.contains(s)) continue;
            for (int n : any.get(s).next) {
                Slab o = new Slab(s.piece, n);
                if (any.containsKey(o) && face.add(o)) q.add(o);
            }
        }
        BitSet out = new BitSet();
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            Slab s = new Slab(p.piece, p.slab);
            if (states.get(i) != State.TODO || !face.contains(s)) continue;
            if (!p.finish) out.set(i);
            else if (dug.getOrDefault(s, true) && (p.opening != DARK || joined.contains(s) || pieceDug.get(p.piece))) out.set(i);
        }
        return out;
    }
}

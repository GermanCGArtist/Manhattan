package dev.manhattan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How clear_area digs a tunnel: from an end inward, never down through the roof.
 *
 * A dig region counts as a tunnel when it is long and narrow (one box or a chain of boxes) and most of it has solid
 * ground right above it. Its (x, z) columns are numbered by how far they lie from the way in (a breadth-first walk
 * over the columns, so a chain of boxes and bends are followed): a column's number is its slice, and a slice is dug
 * at its full height before the next one. The way in is the open side ("mouth") nearest the bot; with none, a ramp
 * one block wide is carved down from the surface at the end nearest the bot, outside the region, and kept.
 *
 * Pure logic over {@link Cells}, so it can be tested without a world.
 */
final class TunnelPlan {
    /** slice() of a cell that is neither in the tunnel nor on its ramp. */
    static final int NONE = Integer.MIN_VALUE;
    /** Columns of a region before it can be a tunnel at all, and how much of its top must be covered. */
    static final int MIN_LENGTH = 6;
    static final double MIN_COVERED = 0.7;
    /** A ramp longer than this (that deep below the surface) is not made. */
    static final int MAX_RAMP = 64;
    /** Columns higher than this are dug from a pillar for their top rows (from the floor the reach ends there). */
    static final int REACH_HEIGHT = 5;

    /** The world as the planner sees it. */
    interface Cells {
        /** Something to stand on. */
        boolean solid(int x, int y, int z);
        /** Walk-through and dry (air, grass, a torch ...). */
        boolean open(int x, int y, int z);
        boolean fluid(int x, int y, int z);
        /** Tree leaves: a canopy over the area, not a roof that makes it a tunnel. */
        default boolean canopy(int x, int y, int z) { return false; }
    }

    /** A place to stand and the slice it digs (it digs that slice and the next); tall: the top rows from a pillar. */
    record Stop(int x, int y, int z, int face, boolean tall) {}

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    final List<int[]> boxes;
    /** column key -> {x, z, yLo, yHi, slice} */
    private final Map<Long, int[]> cols = new HashMap<>();
    /** ramp cell (x, y, z) key -> slice (negative: dug before the tunnel itself) */
    private final Map<Long, Integer> rampCells = new HashMap<>();
    /** Ramp steps, the one next to the tunnel first: {x, feetY, z}. */
    final List<int[]> ramp = new ArrayList<>();
    /** Where the bot stands to start: just outside the mouth, or the surface spot above the ramp; null: no way in. */
    int[] entry;
    int minSlice, maxSlice;
    /** What the last {@link #detect} found and why (for the log). */
    static volatile String lastCheck = "";
    /** A roof cell the last {@link #detect} found covered (for the log), or null. */
    static volatile int[] lastRoof;

    private TunnelPlan(List<int[]> boxes) {
        this.boxes = boxes;
    }

    static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    static long key(int x, int y, int z) {
        return ((long) (x & 0x3ffffff) << 38) | ((long) (z & 0x3ffffff) << 12) | (y & 0xfff);
    }

    // ------------------------------------------------------------------ detection

    /**
     * The plan for digging {@code boxes} (normalized: min corner first) as a tunnel, or null when it is no tunnel (a
     * pit, an open cut, too short). A tunnel without any way in has {@link #entry} null.
     */
    static TunnelPlan detect(List<int[]> boxes, Cells w, int botX, int botY, int botZ) {
        if (boxes == null || boxes.isEmpty()) return null;
        TunnelPlan t = new TunnelPlan(boxes);
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int z = b[2]; z <= b[5]; z++) {
                    int[] c = t.cols.get(key(x, z));
                    if (c == null) t.cols.put(key(x, z), new int[]{x, z, b[1], b[4], NONE});
                    else { c[2] = Math.min(c[2], b[1]); c[3] = Math.max(c[3], b[4]); }
                }
            }
        }
        int n = t.cols.size();
        lastCheck = n + " columns";
        if (n < MIN_LENGTH) return null;
        int covered = 0;
        lastRoof = null;
        for (int[] c : t.cols.values()) {
            if (w.open(c[0], c[3] + 1, c[1]) || w.canopy(c[0], c[3] + 1, c[1])) continue;
            covered++;
            if (lastRoof == null) lastRoof = new int[]{c[0], c[3] + 1, c[1]};
        }
        lastCheck += ", " + covered + " covered";
        if (covered < MIN_COVERED * n) return null;
        // the two ends: the column farthest from any column, and the one farthest from that
        int[] any = t.cols.values().iterator().next();
        Map<Long, Integer> d0 = t.bfs(List.of(key(any[0], any[1])));
        if (d0.size() < n) return null;   // not one connected piece
        long a = farthest(d0);
        Map<Long, Integer> da = t.bfs(List.of(a));
        long b = farthest(da);
        int length = da.get(b) + 1;
        // as wide as the widest band of columns at the same distance from an end (a square from its corner: its side)
        Map<Integer, Integer> band = new HashMap<>();
        for (int d : da.values()) band.merge(d, 1, Integer::sum);
        int width = 0;
        for (int c : band.values()) width = Math.max(width, c);
        lastCheck += ", " + length + " long, " + width + " wide";
        if (length < MIN_LENGTH || length < 3 * width) return null;   // a pit or a wide hall, no tunnel

        List<long[]> mouths = t.mouths(w);   // {columnKey, standX, standY, standZ}
        lastCheck += ", " + mouths.size() + " open sides: a tunnel";
        List<Long> seeds = new ArrayList<>();
        if (!mouths.isEmpty()) {
            long[] best = null;
            double bestD = Double.MAX_VALUE;
            for (long[] m : mouths) {
                double d = sq(m[1] - botX) + sq(m[2] - botY) + sq(m[3] - botZ);
                if (d < bestD) { bestD = d; best = m; }
            }
            t.entry = new int[]{(int) best[1], (int) best[2], (int) best[3]};
            seeds.addAll(t.mouthComponent(mouths, best[0]));
        } else {
            int[] ca = t.cols.get(a), cb = t.cols.get(b);
            boolean aNearer = sq(ca[0] - botX) + sq(ca[1] - botZ) <= sq(cb[0] - botX) + sq(cb[1] - botZ);
            int[] end = aNearer ? ca : cb;
            if (!t.planRamp(w, end, botX, botZ)) return t;   // a tunnel, but no way in: entry stays null
            seeds.add(key(end[0], end[1]));
        }
        Map<Long, Integer> slices = t.bfs(seeds);
        t.maxSlice = 0;
        for (Map.Entry<Long, Integer> e : slices.entrySet()) {
            t.cols.get(e.getKey())[4] = e.getValue();
            t.maxSlice = Math.max(t.maxSlice, e.getValue());
        }
        t.minSlice = -t.ramp.size();
        return t;
    }

    private static double sq(double v) {
        return v * v;
    }

    private static long farthest(Map<Long, Integer> dist) {
        long best = 0;
        int bestD = -1;
        for (Map.Entry<Long, Integer> e : dist.entrySet()) {
            if (e.getValue() > bestD) { bestD = e.getValue(); best = e.getKey(); }
        }
        return best;
    }

    /** Breadth-first steps over the columns (sideways only) from the seeds. */
    private Map<Long, Integer> bfs(List<Long> seeds) {
        Map<Long, Integer> dist = new HashMap<>();
        ArrayDeque<Long> q = new ArrayDeque<>();
        for (long s : seeds) if (cols.containsKey(s) && dist.putIfAbsent(s, 0) == null) q.add(s);
        while (!q.isEmpty()) {
            long k = q.poll();
            int[] c = cols.get(k);
            for (int[] d : DIRS) {
                long nk = key(c[0] + d[0], c[1] + d[1]);
                if (!cols.containsKey(nk) || dist.containsKey(nk)) continue;
                dist.put(nk, dist.get(k) + 1);
                q.add(nk);
            }
        }
        return dist;
    }

    /**
     * The open sides: a column at the region's edge with room to stand right outside it at the tunnel floor (or one
     * lower). The stand is that outside spot.
     */
    private List<long[]> mouths(Cells w) {
        List<long[]> out = new ArrayList<>();
        for (int[] c : cols.values()) {
            int lo = c[2];
            for (int[] d : DIRS) {
                int ox = c[0] + d[0], oz = c[1] + d[1];
                if (cols.containsKey(key(ox, oz))) continue;
                if (!w.open(ox, lo, oz) || !w.open(ox, lo + 1, oz)) continue;
                int standY;
                if (w.solid(ox, lo - 1, oz)) standY = lo;
                else if (w.open(ox, lo - 1, oz) && w.solid(ox, lo - 2, oz)) standY = lo - 1;
                else continue;
                out.add(new long[]{key(c[0], c[1]), ox, standY, oz});
            }
        }
        return out;
    }

    /** The mouth columns joined to {@code start} (side by side along the same open edge). */
    private List<Long> mouthComponent(List<long[]> mouths, long start) {
        Set<Long> all = new HashSet<>();
        for (long[] m : mouths) all.add(m[0]);
        List<Long> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>(List.of(start));
        ArrayDeque<Long> q = new ArrayDeque<>(List.of(start));
        while (!q.isEmpty()) {
            long k = q.poll();
            out.add(k);
            int[] c = cols.get(k);
            for (int[] d : DIRS) {
                long nk = key(c[0] + d[0], c[1] + d[1]);
                if (all.contains(nk) && seen.add(nk)) q.add(nk);
            }
        }
        return out;
    }

    /**
     * A ramp out of the {@code end} column: one block further out and one higher per step, three blocks of air over
     * each step, until a step is open already (the surface). Tries straight out along the tunnel first. False when no
     * direction gets there (water or lava on the way, the region itself, or deeper than {@link #MAX_RAMP}).
     */
    private boolean planRamp(Cells w, int[] end, int botX, int botZ) {
        // straight out of the tunnel first: the side opposite the longest run of columns from the end
        List<int[]> order = new ArrayList<>();
        Map<int[], Integer> run = new HashMap<>();
        for (int[] d : DIRS) {
            int r = 0;
            while (cols.containsKey(key(end[0] - d[0] * (r + 1), end[1] - d[1] * (r + 1)))) r++;
            run.put(d, r);
            order.add(d);
        }
        order.sort(Comparator.comparingInt((int[] d) -> -run.get(d))
                .thenComparingDouble(d -> sq(end[0] + d[0] - botX) + sq(end[1] + d[1] - botZ)));
        for (int[] d : order) {
            if (cols.containsKey(key(end[0] + d[0], end[1] + d[1]))) continue;
            List<int[]> steps = new ArrayList<>();
            int[] top = null;
            boolean ok = true;
            for (int i = 1; i <= MAX_RAMP && ok; i++) {
                int x = end[0] + d[0] * i, z = end[1] + d[1] * i, f = end[2] + i;
                if (cols.containsKey(key(x, z))) { ok = false; break; }
                if (w.open(x, f, z) && w.open(x, f + 1, z)) { top = new int[]{x, f, z}; break; }
                for (int k = -1; k <= 3 && ok; k++) if (w.fluid(x, f + k, z)) ok = false;
                steps.add(new int[]{x, f, z});
            }
            if (!ok || top == null) continue;
            ramp.clear();
            ramp.addAll(steps);
            rampCells.clear();
            int n = steps.size();
            for (int i = 0; i < n; i++) {
                int[] s = steps.get(i);
                for (int k = 0; k < 3; k++) rampCells.put(key(s[0], s[1] + k, s[2]), -(i + 1));
            }
            // the first step up out of the tunnel needs head room for the jump at the tunnel end too
            for (int y = end[3] + 1; y <= end[2] + 2; y++) rampCells.put(key(end[0], y, end[1]), -1);
            entry = top;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ queries

    /** The slice a cell is dug in: a tunnel column's number, a ramp cell's (negative) one, or {@link #NONE}. */
    int slice(int x, int y, int z) {
        int[] c = cols.get(key(x, z));
        if (c != null && y >= c[2] && y <= c[3]) return c[4];
        Integer r = rampCells.get(key(x, y, z));
        return r != null ? r : NONE;
    }

    boolean inRamp(int x, int y, int z) {
        return rampCells.containsKey(key(x, y, z));
    }

    /** {x, z, yLo, yHi, slice} of a tunnel column, or null. */
    int[] column(int x, int z) {
        return cols.get(key(x, z));
    }

    /** The tunnel's columns and ramp steps (as 3-high columns) with a slice in [from, to]: {x, z, yLo, yHi, slice}. */
    List<int[]> columns(int from, int to) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < ramp.size(); i++) {
            int s = -(i + 1);
            if (s < from || s > to) continue;
            int[] r = ramp.get(i);
            out.add(new int[]{r[0], r[2], r[1], r[1] + 2, s});
        }
        for (int[] c : cols.values()) if (c[4] >= from && c[4] <= to) out.add(c);
        return out;
    }

    /**
     * Where to stand, in digging order: the entry first, then on the floor of each slice dug so far, one stop per two
     * slices (each digs its own slice and the next); behind every stop whose slices are higher than the reach, one
     * more for the top rows (from a pillar).
     */
    List<Stop> stops() {
        List<Stop> out = new ArrayList<>();
        int[] prev = entry;
        for (int k = minSlice; k <= maxSlice; k += 2) {
            int[] stand;
            if (k == minSlice) stand = entry;
            else if (k < 0) {   // ramp step -k, stood on from the step above it (index -k)
                int[] s = ramp.get(-k);
                stand = new int[]{s[0], s[1], s[2]};
            } else if (k == 0) {
                stand = ramp.isEmpty() ? entry : new int[]{ramp.get(0)[0], ramp.get(0)[1], ramp.get(0)[2]};
            } else {
                stand = middle(k - 1, k);
            }
            if (stand == null) stand = prev;
            out.add(new Stop(stand[0], stand[1], stand[2], k, false));
            prev = stand;
            if (k >= 0) {
                boolean tall = false;
                for (int[] c : columns(k, k + 1)) if (c[3] - c[2] + 1 > REACH_HEIGHT) tall = true;
                if (tall) {
                    int[] in = middle(k, k + 1);
                    if (in != null) out.add(new Stop(in[0], in[1] + 3, in[2], k + 1, true));
                }
            }
        }
        return out;
    }

    /** The floor spot of slice {@code s} nearest the middle of slice {@code toward}: {x, feetY, z}. */
    private int[] middle(int s, int toward) {
        double mx = 0, mz = 0;
        int n = 0;
        for (int[] c : cols.values()) if (c[4] == toward) { mx += c[0]; mz += c[1]; n++; }
        if (n == 0) for (int[] c : cols.values()) if (c[4] == s) { mx += c[0]; mz += c[1]; n++; }
        if (n == 0) return null;
        mx /= n;
        mz /= n;
        int[] best = null;
        double bestD = Double.MAX_VALUE;
        for (int[] c : cols.values()) {
            if (c[4] != s) continue;
            double d = sq(c[0] - mx) + sq(c[1] - mz);
            if (d < bestD || (d == bestD && best != null && (c[0] < best[0] || (c[0] == best[0] && c[1] < best[2])))) {
                bestD = d;
                best = new int[]{c[0], c[2], c[1]};
            }
        }
        return best;
    }

    /**
     * Boxes {x1, y1, z1, x2, y2, z2} covering every tunnel column with a slice beyond {@code face + 1}: what the path
     * engine must not dig into while the face is at {@code face} (so it never breaks in from above or the side).
     */
    List<int[]> guard(int face) {
        List<int[]> strips = new ArrayList<>();
        List<int[]> far = new ArrayList<>();
        for (int[] c : cols.values()) if (c[4] > face + 1) far.add(c);
        // strips along z with the same x and heights, then those strips joined along x
        far.sort(Comparator.<int[]>comparingInt(c -> c[0]).thenComparingInt(c -> c[2]).thenComparingInt(c -> c[3]).thenComparingInt(c -> c[1]));
        int[] cur = null;
        for (int[] c : far) {
            if (cur != null && cur[0] == c[0] && cur[1] == c[2] && cur[4] == c[3] && cur[5] == c[1] - 1) { cur[5] = c[1]; continue; }
            cur = new int[]{c[0], c[2], c[1], c[0], c[3], c[1]};
            strips.add(cur);
        }
        strips.sort(Comparator.<int[]>comparingInt(s -> s[2]).thenComparingInt(s -> s[5]).thenComparingInt(s -> s[1]).thenComparingInt(s -> s[4]).thenComparingInt(s -> s[0]));
        List<int[]> out = new ArrayList<>();
        int[] box = null;
        for (int[] s : strips) {
            if (box != null && box[2] == s[2] && box[5] == s[5] && box[1] == s[1] && box[4] == s[4] && box[3] == s[0] - 1) { box[3] = s[0]; continue; }
            box = s.clone();
            out.add(box);
        }
        return out;
    }
}

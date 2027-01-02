package dev.harlem.draw;

import dev.harlem.model.RoadDb.P;
import dev.harlem.record.RoadRecorder;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.BooleanSupplier;

/**
 * Suggests a line between two points that were set by hand: along the kind of blocks the points lie on, over what the
 * client has seen. It decides nothing; the line is shown and taken or not.
 *
 * <p><b>Seeds.</b> Seed 0 is the best line. Each further seed makes the stretches of all earlier ones dearer, so it is
 * another way and not the same one with a wobble. Without one the answer is {@link Outcome#NO_OTHER}. The same seed gives
 * the same line as long as the blocks are the same. Pure Java; runs on its own thread.
 */
public final class Finder {

    public enum Outcome { FOUND, GAP, UNSEEN, NO_OTHER, TOO_FAR, CANCELLED }

    /**
     * @param line    the suggested points with both ends; for a gap or an unseen stretch as far as it got
     * @param stop    where it could not go on, else null
     * @param message one line for the screen
     */
    public record Result(Outcome outcome, int seed, List<P> line, P stop, String message) {}

    private static final double OFF_ROAD = 6;
    private static final double EDGE = 0.5;
    private static final double LOW = 2;
    private static final double REPEATED = 4;
    /** A suggestion is another way when this share of it lies off every earlier one. */
    private static final double NEW_SHARE = 0.2;
    private static final int BESIDE = 6;
    /** Another way may cost this many times the best one. */
    private static final double WORST = 4;
    private static final int[][] STEPS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private final Surface world;
    private final P from, to;
    private final IntOpenHashSet blocks = new IntOpenHashSet();
    private final int maxNodes;
    /** The full cell line of every seed so far. */
    private final List<List<P>> tried = new ArrayList<>();
    private final List<Result> results = new ArrayList<>();
    private double bestCost = -1;

    /** {@code like}: further blocks the road is made of (along what is drawn already). */
    public Finder(Surface world, P from, P to, int[] like, int maxNodes) {
        this.world = world;
        this.from = from;
        this.to = to;
        this.maxNodes = maxNodes;
        for (P p : new P[]{from, to}) {
            Surface.Spot s = world.at(p, 2);
            if (s != null) blocks.add(s.block());
        }
        for (int b : like) blocks.add(b);
    }

    /** The suggestion for {@code seed}; earlier ones are worked out first when they are missing. */
    public synchronized Result find(int seed, BooleanSupplier cancelled) {
        while (results.size() <= seed) {
            int n = results.size();
            if (n > 0 && results.get(n - 1).outcome != Outcome.FOUND) return results.get(n - 1);
            Result r = search(n, cancelled);
            if (r.outcome == Outcome.CANCELLED) return r;
            results.add(r);
        }
        return results.get(seed);
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
    }

    private static P pos(long k) {
        return new P((int) (k >> 38), (int) (k & 0xFFF) - 2048, (int) (k << 26 >> 38));
    }

    private record Open(long key, double f, double g) {}

    private Result search(int seed, BooleanSupplier cancelled) {
        Surface.Spot a = world.at(from, 2), b = world.at(to, 2);
        for (P p : new P[]{from, to}) {
            if (world.column(p.x(), p.z()) == null) return new Result(Outcome.UNSEEN, seed, List.of(), p, "Not seen yet at " + p.text() + ": fly over it.");
        }
        if (a == null || b == null) return new Result(Outcome.GAP, seed, List.of(), a == null ? from : to, "Nobody can stand at " + (a == null ? from : to).text() + ".");
        LongOpenHashSet used = new LongOpenHashSet();
        for (List<P> line : tried) for (P p : line) {
            // the ends are common to all ways
            if (p.dist(from) < 24 || p.dist(to) < 24) continue;
            used.add(key(Math.floorDiv(p.x(), BESIDE), 0, Math.floorDiv(p.z(), BESIDE)));
        }
        long start = key(from.x(), a.y(), from.z()), goal = key(to.x(), b.y(), to.z());
        Long2DoubleOpenHashMap cost = new Long2DoubleOpenHashMap();
        cost.defaultReturnValue(Double.POSITIVE_INFINITY);
        Long2LongOpenHashMap came = new Long2LongOpenHashMap();
        LongOpenHashSet closed = new LongOpenHashSet();
        // ties by key, so the same blocks always give the same line
        PriorityQueue<Open> open = new PriorityQueue<>((x, y) -> x.f != y.f ? Double.compare(x.f, y.f) : Long.compare(x.key, y.key));
        cost.put(start, 0);
        open.add(new Open(start, h(pos(start)), 0));
        P nearest = pos(start), unseen = null;
        double nearestD = h(nearest), unseenD = Double.MAX_VALUE;
        boolean full = false;
        while (!open.isEmpty()) {
            Open o = open.poll();
            if (!closed.add(o.key)) continue;
            if ((closed.size() & 1023) == 0 && cancelled.getAsBoolean()) return new Result(Outcome.CANCELLED, seed, List.of(), null, "Cancelled.");
            if (o.key == goal) return found(seed, came, start, goal);
            if (closed.size() > maxNodes) {
                full = true;
                break;
            }
            P p = pos(o.key);
            double d = h(p);
            if (d < nearestD && onRoad(p)) {
                nearestD = d;
                nearest = p;
            }
            for (int[] st : STEPS) {
                int x = p.x() + st[0], z = p.z() + st[1];
                Surface.Spot[] col = world.column(x, z);
                if (col == null) {
                    if (onRoad(p) && d < unseenD) {
                        unseenD = d;
                        unseen = p;
                    }
                    continue;
                }
                for (Surface.Spot s : col) {
                    if (Math.abs(s.y() - p.y()) > 1) continue;
                    if (st[0] != 0 && st[1] != 0 && !corner(p, st)) continue;
                    long k = key(x, s.y(), z);
                    if (closed.contains(k)) continue;
                    double step = (st[0] != 0 && st[1] != 0 ? 1.4142135 : 1) * cellCost(x, z, s);
                    if (!used.isEmpty() && used.contains(key(Math.floorDiv(x, BESIDE), 0, Math.floorDiv(z, BESIDE)))) step *= REPEATED;
                    double g = o.g + step + (s.y() != p.y() ? 0.4 : 0);
                    if (g >= cost.get(k)) continue;
                    cost.put(k, g);
                    came.put(k, o.key);
                    open.add(new Open(k, g + h(new P(x, s.y(), z)), g));
                }
            }
        }
        if (seed > 0) return noOther(seed);
        List<P> soFar = simplify(line(came, start, key(nearest.x(), nearest.y(), nearest.z())));
        if (unseen != null && unseenD <= nearestD + 32) {
            return new Result(Outcome.UNSEEN, seed, soFar, unseen, "Not seen yet from " + unseen.text() + " on: fly over it, or use a straight line.");
        }
        if (full) return new Result(Outcome.TOO_FAR, seed, soFar, nearest, "Too much ground to search: set a point in between.");
        return new Result(Outcome.GAP, seed, soFar, nearest, "The way ends at " + nearest.text() + ".");
    }

    private static Result noOther(int seed) {
        return new Result(Outcome.NO_OTHER, seed, List.of(), null, "No other route found.");
    }

    /** No cutting between two blocks that touch only at their corners. */
    private boolean corner(P p, int[] st) {
        return world.at(new P(p.x() + st[0], p.y(), p.z()), 1) != null && world.at(new P(p.x(), p.y(), p.z() + st[1]), 1) != null;
    }

    private boolean onRoad(P p) {
        Surface.Spot s = world.at(p, 0);
        return s != null && blocks.contains(s.block());
    }

    private double cellCost(int x, int z, Surface.Spot s) {
        double c = s.headroom() < 3 ? LOW : 1;
        if (!blocks.contains(s.block())) return c * OFF_ROAD;
        // towards the middle: a cell at the road's edge costs more
        for (int i = 0; i < 4; i++) {
            Surface.Spot n = world.at(new P(x + STEPS[i][0], s.y(), z + STEPS[i][1]), 1);
            if (n == null || !blocks.contains(n.block())) {
                c += EDGE;
                break;
            }
        }
        return c;
    }

    private double h(P p) {
        int dx = Math.abs(p.x() - to.x()), dz = Math.abs(p.z() - to.z());
        return Math.max(dx, dz) + 0.4142135 * Math.min(dx, dz);
    }

    private static List<P> line(Long2LongOpenHashMap came, long start, long end) {
        List<P> out = new ArrayList<>();
        long k = end;
        out.add(pos(k));
        while (k != start && came.containsKey(k)) {
            k = came.get(k);
            out.add(pos(k));
        }
        Collections.reverse(out);
        return out;
    }

    private Result found(int seed, Long2LongOpenHashMap came, long start, long goal) {
        List<P> cells = line(came, start, goal);
        double c = 0;
        for (P p : cells) c += cellCost(p.x(), p.z(), world.at(p, 0));
        if (seed > 0) {
            int fresh = 0;
            for (P p : cells) if (!besideEarlier(p)) fresh++;
            if (fresh < Math.max(12, cells.size() * NEW_SHARE) || c > bestCost * WORST) return noOther(seed);
        } else {
            bestCost = c;
        }
        tried.add(cells);
        List<P> line = simplify(cells);
        return new Result(Outcome.FOUND, seed, line, null, "Route " + (seed + 1) + ": " + cells.size() + " blocks, " + line.size() + " points.");
    }

    private boolean besideEarlier(P p) {
        for (List<P> line : tried) for (P q : line) if (Math.abs(p.x() - q.x()) <= BESIDE && Math.abs(p.z() - q.z()) <= BESIDE && Math.abs(p.y() - q.y()) <= 4) return true;
        return false;
    }

    /** As few points as follow the road within a block. */
    private static List<P> simplify(List<P> cells) {
        return cells.size() < 3 ? cells : RoadRecorder.simplify(cells, 1.0);
    }
}

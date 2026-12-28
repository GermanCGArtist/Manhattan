package dev.manhattan.jobs;

import java.util.*;

/**
 * The plan of a strip mine: a stair shaft from daylight, on every level a corridor, and from it 1x2 branches to both
 * sides. The sections are {@link Tunnels.Part}s, so they are handed out from open faces like those of a tunnel.
 *
 * <p>The plan looks at the world only for a dry place for the shaft and for caves under the floor. It never looks for
 * ore: which ore is taken is decided by the bots, from what they have uncovered.
 */
public final class StripMine {
    private StripMine() {}

    /** Rock between two branches, height from one level to the next, and how far a branch goes from the corridor. */
    public record Options(int gap, int step, int reach) {
        public Options {
            gap = Math.max(1, Math.min(16, gap));
            step = Math.max(4, Math.min(32, step));
            reach = Math.max(8, Math.min(128, reach));
        }
        public static final Options DEFAULT = new Options(3, 4, 64);
    }

    /** {@code parts} is empty when {@code problem} says why nothing can be dug. */
    public record Plan(List<Tunnels.Part> parts, String problem) {}

    /** One mine (a shaft with its corridors) is at most this long; a larger area gets several. */
    static final int LENGTH = 160;
    static final int BRANCH_PART = 32, CORRIDOR_PART = 8, STAIR_PART = 12;
    /** Blocks from one torch in a branch to the next. (Closer than in a tunnel: the holes ore was in are lit as well.) */
    static final int TORCH_EVERY = 19;
    private static final int MOST_STEPS = 400, MOST_LANES = 6;

    public static Plan plan(String task, List<Work.Box> areas, Options o, Tunnels.Cells w, int firstPiece) {
        List<Tunnels.Part> out = new ArrayList<>();
        int piece = firstPiece, dry = 0;
        String problem = "the area is too small: a strip mine needs 16 x 16 and 2 high";
        for (Work.Box a : areas) {
            boolean alongX = a.east() - a.x() >= a.south() - a.z();
            int l0 = alongX ? a.x() : a.z(), l1 = alongX ? a.east() : a.south();
            int s0 = alongX ? a.z() : a.x(), s1 = alongX ? a.south() : a.east();
            if (l1 - l0 < 15 || s1 - s0 < 15 || a.top() <= a.y()) continue;
            for (int[] u : split(l0, l1, LENGTH)) for (int[] v : split(s0, s1, 2 * o.reach() + 3)) {
                Mine m = new Mine(w, o, alongX, u[0], u[1], v[0], v[1], a.y(), a.top());
                if (!m.shaft()) { problem = "no dry way down from the surface to the area"; continue; }
                out.addAll(m.parts(task, piece++));
                dry++;
            }
        }
        return new Plan(out, dry > 0 ? null : problem);
    }

    /**
     * {@code from..to} in equal stretches of at most {@code most}, a block of rock between two. (Without it the branches
     * of two mines met head to head: each bot closed its end against the other's, 1,200 blocks in cells to be empty.)
     */
    static List<int[]> split(int from, int to, int most) {
        int n = to - from + 1, k = (n + most - 1) / most;
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < k; i++) out.add(new int[]{from + n * i / k + (i > 0 ? 1 : 0), from + n * (i + 1) / k - 1});
        return out;
    }

    /** Along the corridor counts u, across it v. */
    private static final class Mine {
        final Tunnels.Cells w;
        final Options o;
        final boolean alongX;
        final int u0, u1, v0, v1, mid;
        final List<Integer> levels = new ArrayList<>();
        /** Every cell of the mine and its slab. */
        final Map<Long, Integer> slabOf = new LinkedHashMap<>();
        final List<Slab> slabs = new ArrayList<>();
        /** The stairs from the bottom up: {u, floor y, middle v}, and by level the step its corridor leaves from. */
        List<int[]> stairs;
        Map<Integer, int[]> landings;
        int side;

        static final class Slab {
            final List<int[]> cells = new ArrayList<>();
            final List<int[]> torches = new ArrayList<>();
            int branch;
            int[] stand;
            boolean entrance;
        }

        Mine(Tunnels.Cells w, Options o, boolean alongX, int u0, int u1, int v0, int v1, int y, int top) {
            this.w = w; this.o = o; this.alongX = alongX;
            this.u0 = u0; this.u1 = u1; this.v0 = v0; this.v1 = v1;
            mid = (v0 + v1) / 2;
            for (int l = y; l + 1 <= top; l += o.step()) levels.add(l);
        }

        int x(int u, int v) { return alongX ? u : v; }
        int z(int u, int v) { return alongX ? v : u; }
        boolean solid(int u, int y, int v) { return w.solid(x(u, v), y, z(u, v)); }
        boolean fluid(int u, int y, int v) { return w.fluid(x(u, v), y, z(u, v)); }

        /** Picks the shaft with the least water, lava and cave beside it. */
        boolean shaft() {
            long best = Long.MAX_VALUE;
            int centre = (u0 + u1) / 2;
            for (int off = 0; off <= (u1 - u0) / 2 - 4; off += 8) for (int s : off == 0 ? new int[]{1} : new int[]{1, -1}) {
                for (int dir : new int[]{1, -1}) for (int sd : new int[]{1, -1}) {
                    List<int[]> st = new ArrayList<>();
                    Map<Integer, int[]> land = new HashMap<>();
                    long cost = climb(centre + off * s, dir, sd, st, land);
                    if (cost < 0 || cost + off / 2 >= best) continue;
                    best = cost + off / 2;
                    stairs = st;
                    landings = land;
                    side = sd;
                }
                // (a dry shaft in the middle: the corridors get two faces, and there is no need to look on)
                if (best < 20) return true;
            }
            return best < Long.MAX_VALUE;
        }

        /** The way up from the lowest level to daylight; its cost, or -1 when there is none. */
        private long climb(int u, int dir, int sd, List<int[]> st, Map<Integer, int[]> land) {
            int lane = 0, y = levels.get(0), top = levels.get(levels.size() - 1);
            long cost = 0;
            for (int i = 0; i < MOST_STEPS; i++) {
                int v = mid - sd * (4 + 4 * lane);
                if (v - 1 < v0 || v + 1 > v1) return -1;
                if ((y - levels.get(0)) % o.step() == 0 && y <= top && !land.containsKey(y)) {
                    // three steps on the level: the door to the corridor
                    if (u + 2 * dir < u0 + 1 || u + 2 * dir > u1 - 1) {
                        if (lane > 0 || st.isEmpty()) return -1;   // (the corridors are reached from the first lane only)
                        return -1;
                    }
                    if (lane > 0) return -1;
                    land.put(y, new int[]{u, u + dir, u + 2 * dir, v});
                    for (int k = 0; k < 3; k++) { st.add(new int[]{u, y, v}); u += dir; }
                    y++;
                    continue;
                }
                long c = 0;
                boolean out = true;
                for (int d = -1; d <= 1; d++) {
                    for (int h = -1; h <= 3; h++) {
                        if (fluid(u, y + h, v + d)) return -1;
                        if (h >= 0 && !solid(u, y + h, v + d)) c++;
                    }
                    if (fluid(u, y, v + 2 * d) || fluid(u, y + 1, v + 2 * d)) return -1;
                    out &= w.outdoors(x(u, v + d), y, z(u, v + d));
                }
                if (out) {
                    if (y <= top) return -1;   // (a valley cuts through the levels)
                    if (!solid(u, y - 1, v) || !Tunnels.wide(w, x(u, v), y, z(u, v))) return -1;
                    st.add(new int[]{u, y, v});
                    return cost + st.size();
                }
                cost += 2 * c;
                st.add(new int[]{u, y, v});
                if (u + dir < u0 || u + dir > u1) {
                    if (y <= top || ++lane >= MOST_LANES) return -1;
                    // round the corner on one height, into the next lane
                    int next = mid - sd * (4 + 4 * lane);
                    if (next - 1 < v0 || next + 1 > v1) return -1;
                    for (int t = v - sd * 2; ; t -= sd) { st.add(new int[]{u, y, t}); if (t == next) break; }
                    dir = -dir;
                }
                u += dir;
                y++;
            }
            return -1;
        }

        private Slab slab(int branch) {
            Slab s = new Slab();
            s.branch = branch;
            slabs.add(s);
            return s;
        }

        private void cell(Slab s, int u, int y, int v) {
            if (slabOf.putIfAbsent(Tunnels.key(x(u, v), y, z(u, v)), slabs.indexOf(s)) == null) s.cells.add(new int[]{x(u, v), y, z(u, v)});
        }

        List<Tunnels.Part> parts(String task, int piece) {
            // the shaft, from the top down: 3 wide, 3 high (room to jump up a step)
            Slab s = null;
            for (int i = stairs.size() - 1, n = 0; i >= 0; i--, n++) {
                int[] c = stairs.get(i);
                if (n % STAIR_PART == 0) {
                    s = slab(0);
                    s.stand = new int[]{x(c[0], c[2]), c[1], z(c[0], c[2])};
                    s.entrance = n == 0;
                }
                if (n % 9 == 4) s.torches.add(new int[]{x(c[0], c[2] + 1), c[1], z(c[0], c[2] + 1)});
                for (int d = -1; d <= 1; d++) for (int h = 0; h <= 2; h++) cell(s, c[0], c[1] + h, c[2] + d);
            }
            Set<Long> shaft = new HashSet<>(slabOf.keySet());
            int branch = 0;
            for (int li = 0; li < levels.size(); li++) {
                int y = levels.get(li);
                int[] door = landings.get(y);
                Slab d = slab(0);
                d.stand = new int[]{x(door[1], door[3] + side * 2), y, z(door[1], door[3] + side * 2)};
                for (int k = 0; k < 3; k++) for (int h = 0; h < 2; h++) cell(d, door[k], y + h, door[3] + side * 2);
                // the corridor, both ways from the door
                int from = Math.min(door[0], door[2]), to = Math.max(door[0], door[2]);
                List<int[]> runs = new ArrayList<>(List.of(new int[]{from, to}));
                for (int u = to + 1; u <= u1; u += CORRIDOR_PART) runs.add(new int[]{u, Math.min(u1, u + CORRIDOR_PART - 1)});
                for (int u = from - 1; u >= u0; u -= CORRIDOR_PART) runs.add(new int[]{Math.max(u0, u - CORRIDOR_PART + 1), u});
                for (int[] r : runs) {
                    Slab c = slab(0);
                    int m = (r[0] + r[1]) / 2;
                    c.stand = new int[]{x(m, mid), y, z(m, mid)};
                    for (int u = r[0]; u <= r[1]; u++) for (int v = mid - 1; v <= mid + 1; v++) for (int h = 0; h < 2; h++) cell(c, u, y + h, v);
                    // (against the wall, out of the way)
                    if (Math.floorMod(m, 2 * CORRIDOR_PART) < CORRIDOR_PART || r[1] - r[0] < CORRIDOR_PART - 1) c.torches.add(new int[]{x(m, mid - side), y, z(m, mid - side)});
                }
                // the branches; every second level half a gap further on, so the levels do not look at the same rock
                int every = o.gap() + 1;
                for (int u = u0 + (li % 2) * (every / 2); u <= u1; u += every) for (int sd : new int[]{1, -1}) {
                    branch++;
                    Slab c = null;
                    for (int n = 0; ; n++) {
                        int v = mid + sd * (2 + n);
                        if (v < v0 || v > v1 || near(shaft, u, y, v)) break;
                        if (n % BRANCH_PART == 0) {
                            c = slab(branch);
                            c.stand = new int[]{x(u, v), y, z(u, v)};
                        }
                        if (n % TORCH_EVERY == TORCH_EVERY / 2) c.torches.add(new int[]{x(u, v), y, z(u, v)});
                        cell(c, u, y, v);
                        cell(c, u, y + 1, v);
                    }
                }
            }
            return parts(task, piece, neighbours());
        }

        /** Too close to the shaft: the branch would open its wall. */
        private boolean near(Set<Long> shaft, int u, int y, int v) {
            for (int du = -1; du <= 1; du++) for (int dv = -1; dv <= 1; dv++) for (int h = -1; h <= 2; h++) {
                if (shaft.contains(Tunnels.key(x(u + du, v + dv), y + h, z(u + du, v + dv)))) return true;
            }
            return false;
        }

        private List<TreeSet<Integer>> neighbours() {
            List<TreeSet<Integer>> next = new ArrayList<>();
            for (int i = 0; i < slabs.size(); i++) next.add(new TreeSet<>());
            for (int i = 0; i < slabs.size(); i++) for (int[] c : slabs.get(i).cells) {
                for (int[] d : new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}}) {
                    Integer other = slabOf.get(Tunnels.key(c[0] + d[0], c[1], c[2] + d[2]));
                    if (other != null && other != i) { next.get(i).add(other); next.get(other).add(i); }
                }
            }
            return next;
        }

        private List<Tunnels.Part> parts(String task, int piece, List<TreeSet<Integer>> next) {
            List<Tunnels.Part> out = new ArrayList<>();
            for (int i = 0; i < slabs.size(); i++) {
                Slab s = slabs.get(i);
                if (s.cells.isEmpty()) continue;
                boolean gap = false, empty = true;
                Set<Long> keys = new HashSet<>();
                for (int[] c : s.cells) {
                    keys.add(Tunnels.key(c[0], c[1], c[2]));
                    empty &= w.empty(c[0], c[1], c[2]);
                    gap |= !slabOf.containsKey(Tunnels.key(c[0], c[1] - 1, c[2])) && !w.solid(c[0], c[1] - 1, c[2]) && !w.outdoors(c[0], c[1] - 1, c[2]);
                }
                for (boolean finish : new boolean[]{false, true}) {
                    Tunnels.Part p = new Tunnels.Part();
                    p.strip = true;
                    p.branch = s.branch;
                    p.piece = piece;
                    p.slab = i;
                    p.finish = finish;
                    p.task = task;
                    p.boxes = Tunnels.boxes(keys);
                    p.opening = s.entrance ? Tunnels.OPEN : Tunnels.CLOSED;
                    p.stand = s.stand;
                    p.gap = gap;
                    p.next = new ArrayList<>(next.get(i));
                    p.empty = empty;
                    if (finish) p.torches = s.torches;
                    out.add(p);
                }
            }
            return out;
        }
    }
}

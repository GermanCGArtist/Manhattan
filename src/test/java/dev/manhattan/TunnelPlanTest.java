package dev.manhattan;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntBinaryOperator;

/** Offline unit tests for {@link TunnelPlan}: which regions are tunnels, where they are entered, the digging order. */
public class TunnelPlanTest {
    private static int passes = 0;
    private static int fails = 0;

    private static void check(String name, boolean cond) {
        if (cond) passes++;
        else { fails++; System.out.println("FAIL " + name); }
    }

    private static void eq(String name, Object got, Object expected) {
        if (java.util.Objects.equals(got, expected)) passes++;
        else { fails++; System.out.println("FAIL " + name + "\n  expected: " + expected + "\n  got:      " + got); }
    }

    /** Solid up to ground(x, z) (inclusive), air above; cells can be dug out or flooded. */
    static final class World implements TunnelPlan.Cells {
        final IntBinaryOperator ground;
        final Set<Long> air = new HashSet<>(), water = new HashSet<>();

        World(IntBinaryOperator ground) { this.ground = ground; }

        boolean filled(int x, int y, int z) {
            long k = TunnelPlan.key(x, y, z);
            return !air.contains(k) && !water.contains(k) && y <= ground.applyAsInt(x, z);
        }

        @Override public boolean solid(int x, int y, int z) { return filled(x, y, z); }
        @Override public boolean open(int x, int y, int z) { return !filled(x, y, z) && !water.contains(TunnelPlan.key(x, y, z)); }
        @Override public boolean fluid(int x, int y, int z) { return water.contains(TunnelPlan.key(x, y, z)); }
    }

    public static void main(String[] args) {
        testBuriedStraightGetsRamp();
        testMouthEntry();
        testNearestMouthWins();
        testPitAndHallAreNoTunnels();
        testLShapedChain();
        testSlopedChain();
        testRampAvoidsWater();
        testStops();
        testTallStops();
        testGuard();
        testResumeAfterRamp();
        testOpenCanal();

        System.out.println("TunnelPlanTest: " + passes + " passed, " + fails + " failed.");
        if (fails > 0) System.exit(1);
    }

    private static final List<int[]> STRAIGHT = List.of(new int[]{0, 60, 0, 39, 62, 2});

    private static void testBuriedStraightGetsRamp() {
        World w = new World((x, z) -> 79);
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, w, -10, 80, 1);
        check("buried: is a tunnel", t != null);
        if (t == null) return;
        check("buried: has a way in", t.entry != null);
        if (t.entry == null) return;
        eq("buried: entry at the surface west of the tunnel", t.entry[0] + "," + t.entry[1], "-20,80");
        eq("buried: 19 ramp steps", t.ramp.size(), 19);
        eq("buried: min slice", t.minSlice, -19);
        boolean outside = true, roof = true;
        for (int[] s : t.ramp) outside &= s[0] < 0;
        for (int x = 0; x <= 39; x++) for (int z = 0; z <= 2; z++) roof &= t.slice(x, 63, z) == TunnelPlan.NONE;
        check("buried: the ramp lies outside the region", outside);
        check("buried: nothing above the tunnel is dug", roof);
        check("buried: the far end comes last", t.slice(39, 61, 1) > t.slice(1, 61, 1));
        check("buried: the ramp's top step is dug first", t.slice(t.ramp.get(18)[0], t.ramp.get(18)[1], t.ramp.get(18)[2]) == -19);
    }

    /** Ground 79 over the tunnel, 59 (a valley floor at the tunnel's) beyond both ends. */
    private static World valley() {
        return new World((x, z) -> x < 0 || x > 39 ? 59 : 79);
    }

    private static void testMouthEntry() {
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, valley(), -5, 60, 1);
        check("mouth: is a tunnel", t != null && t.entry != null);
        if (t == null || t.entry == null) return;
        eq("mouth: entry just outside the west end", t.entry[0] + "," + t.entry[1], "-1,60");
        eq("mouth: no ramp", t.ramp.size(), 0);
        eq("mouth: the whole west face is slice 0", t.slice(0, 60, 0) + "," + t.slice(0, 62, 2), "0,0");
        eq("mouth: slice = distance from the face", t.slice(10, 61, 1), 10);
        eq("mouth: last slice", t.maxSlice, 39);
    }

    private static void testNearestMouthWins() {
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, valley(), 45, 60, 1);
        check("east bot: entry at the east end", t != null && t.entry != null && t.entry[0] == 40);
        check("east bot: east face first", t != null && t.slice(39, 61, 1) == 0 && t.slice(0, 61, 1) == 39);
    }

    private static void testPitAndHallAreNoTunnels() {
        World open = new World((x, z) -> 59);
        check("open cut is no tunnel", TunnelPlan.detect(STRAIGHT, open, 0, 60, 0) == null);
        World hill = new World((x, z) -> 79);
        check("pit under open sky is no tunnel", TunnelPlan.detect(List.of(new int[]{0, 50, 0, 15, 59, 15}), new World((x, z) -> 59), 0, 60, 0) == null);
        check("a wide buried hall is no tunnel", TunnelPlan.detect(List.of(new int[]{0, 60, 0, 15, 63, 15}), hill, 0, 80, 0) == null);
        check("too short", TunnelPlan.detect(List.of(new int[]{0, 60, 0, 3, 62, 0}), hill, 0, 80, 0) == null);
    }

    private static void testLShapedChain() {
        List<int[]> l = List.of(new int[]{0, 60, 0, 19, 62, 2}, new int[]{17, 60, 3, 19, 62, 22});
        TunnelPlan t = TunnelPlan.detect(l, new World((x, z) -> 79), -10, 80, 1);
        check("L: is a tunnel with a way in", t != null && t.entry != null);
        if (t == null || t.entry == null) return;
        check("L: starts at the west end", t.entry[0] < 0);
        check("L: the bend comes after the first leg", t.slice(18, 61, 1) > t.slice(5, 61, 1));
        check("L: the second leg's end comes last", t.slice(18, 61, 22) > t.slice(18, 61, 5));
        eq("L: the last slice is the far end", t.slice(18, 61, 22) >= t.maxSlice - 2, true);
    }

    private static void testSlopedChain() {
        List<int[]> boxes = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) boxes.add(new int[]{4 * i, 60 - i, 0, 4 * i + 3, 62 - i, 2});
        TunnelPlan t = TunnelPlan.detect(boxes, new World((x, z) -> 79), -10, 80, 1);
        check("slope: is a tunnel", t != null && t.entry != null);
        if (t == null || t.entry == null) return;
        boolean rising = true;
        for (int x = 1; x < 40; x++) rising &= t.slice(x, 60 - x / 4, 1) > t.slice(x - 1, 60 - (x - 1) / 4, 1);
        check("slope: dug downhill in order", rising);
    }

    private static void testRampAvoidsWater() {
        World w = new World((x, z) -> 79);
        for (int x = -30; x < 0; x++) for (int y = 55; y <= 80; y++) w.water.add(TunnelPlan.key(x, y, 1));
        for (int x = -30; x < 0; x++) for (int y = 55; y <= 80; y++) { w.water.add(TunnelPlan.key(x, y, 0)); w.water.add(TunnelPlan.key(x, y, 2)); }
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, w, -10, 80, 1);
        check("water: still a way in", t != null && t.entry != null);
        if (t == null || t.entry == null) return;
        boolean dry = true;
        for (int[] s : t.ramp) for (int k = 0; k < 3; k++) dry &= !w.fluid(s[0], s[1] + k, s[2]);
        check("water: the ramp stays dry", dry);
        check("water: ramp leaves sideways", t.ramp.get(0)[2] < 0 || t.ramp.get(0)[2] > 2);
    }

    private static void testStops() {
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, valley(), -5, 60, 1);
        if (t == null) { check("stops: tunnel", false); return; }
        List<TunnelPlan.Stop> s = t.stops();
        eq("stops: one per two slices", s.size(), 20);
        eq("stops: first at the entry", s.get(0).x() + "," + s.get(0).y() + "," + s.get(0).face(), "-1,60,0");
        TunnelPlan.Stop third = s.get(2);
        eq("stops: third stands in slice 3, faces 4", t.slice(third.x(), third.y(), third.z()) + "," + third.face(), "3,4");
        boolean floor = true;
        for (TunnelPlan.Stop st : s.subList(1, s.size())) floor &= st.y() == 60;
        check("stops: on the tunnel floor", floor);

        TunnelPlan r = TunnelPlan.detect(STRAIGHT, new World((x, z) -> 79), -10, 80, 1);
        if (r == null) return;
        List<TunnelPlan.Stop> rs = r.stops();
        eq("ramp stops: first at the surface", rs.get(0).x() + "," + rs.get(0).y(), "-20,80");
        boolean order = true;
        for (int i = 1; i < rs.size(); i++) order &= rs.get(i).face() > rs.get(i - 1).face();
        check("ramp stops: faces go up", order);
        boolean standsDug = true;
        for (TunnelPlan.Stop st : rs.subList(1, rs.size())) {
            int sl = r.slice(st.x(), st.y(), st.z());
            standsDug &= sl != TunnelPlan.NONE && sl < st.face();
        }
        check("ramp stops: every stand is in a slice dug before", standsDug);
    }

    private static void testTallStops() {
        TunnelPlan t = TunnelPlan.detect(List.of(new int[]{0, 60, 0, 39, 66, 2}), valley(), -5, 60, 1);
        if (t == null) { check("tall: tunnel", false); return; }
        long tall = t.stops().stream().filter(TunnelPlan.Stop::tall).count();
        check("tall: a pillar stop for each face", tall >= 19);
        TunnelPlan.Stop ts = t.stops().stream().filter(TunnelPlan.Stop::tall).findFirst().orElse(null);
        check("tall: three up from the floor", ts != null && ts.y() == 63);
    }

    private static void testGuard() {
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, valley(), -5, 60, 1);
        if (t == null) { check("guard: tunnel", false); return; }
        List<int[]> g = t.guard(10);
        eq("guard: one box", g.size(), 1);
        if (g.size() == 1) eq("guard: from slice 12 on", java.util.Arrays.toString(g.get(0)), "[12, 60, 0, 39, 62, 2]");
        eq("guard: nothing at the end", t.guard(39).size(), 0);
    }

    /** canal_layers: 8 boxes dug into a 4 high plateau from its top: an open cut, no tunnel. */
    private static void testOpenCanal() {
        World w = new World((x, z) -> x >= 96 && x <= 134 && z >= 95 && z <= 105 ? -58 : -61);
        List<int[]> boxes = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) boxes.add(new int[]{100 + 2 * i, i % 2 == 0 ? -61 : -60, 99, 101 + 2 * i, -58, 101});
        TunnelPlan t = TunnelPlan.detect(boxes, w, 98, -57, 97);
        check("open canal is no tunnel", t == null);
    }

    private static void testResumeAfterRamp() {
        World w = new World((x, z) -> 79);
        TunnelPlan t = TunnelPlan.detect(STRAIGHT, w, -10, 80, 1);
        if (t == null || t.entry == null) { check("resume: tunnel", false); return; }
        // the ramp and the first five slices were dug before a restart
        for (int[] s : t.ramp) for (int k = 0; k < 3; k++) w.air.add(TunnelPlan.key(s[0], s[1] + k, s[2]));
        for (int x = 0; x <= 4; x++) for (int z = 0; z <= 2; z++) for (int y = 60; y <= 62; y++) w.air.add(TunnelPlan.key(x, y, z));
        TunnelPlan again = TunnelPlan.detect(STRAIGHT, w, -10, 80, 1);
        check("resume: still a tunnel with a way in", again != null && again.entry != null);
        if (again == null || again.entry == null) return;
        check("resume: no new ramp", again.ramp.isEmpty());
        check("resume: enters at the dug end", again.slice(39, 61, 1) > again.slice(5, 61, 1));
    }
}

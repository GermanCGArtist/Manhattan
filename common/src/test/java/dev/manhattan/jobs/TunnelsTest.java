package dev.manhattan.jobs;

import java.util.*;

/** Offline tests for {@link Tunnels}: what is a tunnel, its sections, faces, torches and holes. */
public class TunnelsTest {
    private static int passes, fails;

    private static void check(String name, boolean ok) {
        if (ok) passes++;
        else { fails++; System.out.println("FAIL " + name); }
    }

    /** Flat ground up to y 63, a hill of stone from {@code x0} to {@code x1} up to {@code top}; cells can be dug or wet. */
    static class World implements Tunnels.Cells {
        final int x0, x1, top;
        final Set<Long> air = new HashSet<>(), water = new HashSet<>();

        World(int x0, int x1, int top) { this.x0 = x0; this.x1 = x1; this.top = top; }

        World dig(int a, int b, int c, int d, int e, int f) {
            for (int x = a; x <= d; x++) for (int y = b; y <= e; y++) for (int z = c; z <= f; z++) air.add(Tunnels.key(x, y, z));
            return this;
        }
        @Override public boolean fluid(int x, int y, int z) { return water.contains(Tunnels.key(x, y, z)); }
        @Override public boolean water(int x, int y, int z) { return fluid(x, y, z); }
        @Override public boolean solid(int x, int y, int z) {
            long k = Tunnels.key(x, y, z);
            return !air.contains(k) && !water.contains(k) && (y <= 63 || y <= top && x >= x0 && x <= x1 && z > -40 && z < 40);
        }
        @Override public boolean outdoors(int x, int y, int z) {
            for (int i = y; i <= top + 1; i++) if (solid(x, i, z)) return false;
            return true;
        }
    }

    static Tunnels.Task task(String id, int... b) {
        List<Work.Box> boxes = new ArrayList<>();
        for (int i = 0; i < b.length; i += 6) boxes.add(Work.Box.of(Arrays.copyOfRange(b, i, i + 6)));
        return new Tunnels.Task(id, boxes, Tunnels.Mode.AUTO, 0);
    }

    static List<Tunnels.Part> plan(Tunnels.Cells w, Tunnels.Task... t) { return Tunnels.plan(List.of(t), w, null); }

    static BitSet open(List<Tunnels.Part> ps, Set<Integer> done) {
        List<Tunnels.State> st = new ArrayList<>();
        for (int i = 0; i < ps.size(); i++) st.add(done.contains(i) ? Tunnels.State.DONE : Tunnels.State.TODO);
        return Tunnels.open(ps, st);
    }

    public static void main(String[] args) {
        World hill = new World(0, 39, 80);
        check("keys", Tunnels.kx(Tunnels.key(-5, -60, 7)) == -5 && Tunnels.ky(Tunnels.key(-5, -60, 7)) == -60 && Tunnels.kz(Tunnels.key(5, 3, -7)) == -7);

        // open at both ends: 10 slabs, two faces, then the ones behind them
        var ps = plan(hill, task("t", 0, 64, 0, 39, 67, 3));
        check("10 slabs with a dig and a finish each", ps.size() == 20);
        check("both ends are open, nothing else", ps.stream().filter(p -> p.opening == Tunnels.OPEN && !p.finish).count() == 2);
        BitSet o = open(ps, Set.of());
        check("two faces to begin with", o.cardinality() == 2);
        int first = o.nextSetBit(0);
        BitSet o2 = open(ps, Set.of(first));
        check("then the next slab and the finishing", o2.cardinality() == 3 && !o2.get(first));
        long cells = ps.stream().filter(p -> !p.finish).flatMap(p -> p.boxes.stream()).mapToLong(b -> (long) (b[3] - b[0] + 1) * (b[4] - b[1] + 1) * (b[5] - b[2] + 1)).sum();
        check("the digs hold every cell once", cells == 40 * 4 * 4);

        // dug one after the other, everything comes up, and no slab before one beside it is dug
        for (var some : List.of(ps, plan(hill, task("t", 0, 64, 0, 39, 71, 14)))) {
            Set<Integer> done = new HashSet<>();
            while (done.size() < some.size()) {
                BitSet now = open(some, done);
                if (now.isEmpty()) break;
                done.add(now.nextSetBit(0));
            }
            check("all of it gets dug", done.size() == some.size());
        }

        // the copies of an export are one tunnel, and a bend is followed
        Tunnels.Task[] copies = new Tunnels.Task[4];
        for (int i = 0; i < 4; i++) copies[i] = task("c" + i, 10 * i, 64, 0, 10 * i + 9, 67, 3);
        var joined = plan(hill, copies);
        check("copies are one piece", joined.stream().mapToInt(p -> p.piece).distinct().count() == 1 && joined.stream().map(p -> p.task).distinct().count() == 4);
        check("copies: two faces", open(joined, Set.of()).cardinality() == 2);
        var phases = Tunnels.plan(List.of(new Tunnels.Task("a", task("a", 0, 64, 0, 19, 67, 3).boxes(), Tunnels.Mode.AUTO, 0),
                new Tunnels.Task("b", task("b", 20, 64, 0, 39, 67, 3).boxes(), Tunnels.Mode.AUTO, 1)), hill, null);
        check("tasks of two phases are two pieces", phases.stream().mapToInt(p -> p.piece).distinct().count() == 2);
        var bend = plan(hill, task("b", 0, 64, 0, 23, 66, 2, 21, 64, 3, 23, 66, 20));
        check("a bend is a tunnel with one way in", !bend.isEmpty() && open(bend, Set.of()).cardinality() == 1);
        var cross = plan(hill, task("x", 0, 64, 0, 39, 66, 2, 18, 64, -15, 20, 66, 18));
        check("a crossing is a tunnel", !cross.isEmpty());

        // wide: lanes side by side
        var road = plan(new World(0, 79, 90), task("r", 0, 64, 0, 79, 73, 14));
        check("a road has three lanes", road.stream().filter(p -> !p.finish).mapToInt(p -> p.lane).max().orElse(0) == 2 && open(road, Set.of()).cardinality() == 6);

        // no tunnels
        check("a trench", plan(new World(0, 39, 67), task("t", 0, 64, 0, 39, 67, 3)).isEmpty());
        check("a pit", plan(hill, task("t", 0, 50, 0, 5, 63, 5)).isEmpty());
        check("a hall", plan(hill, task("t", 0, 64, 0, 19, 67, 15)).isEmpty());
        check("switched off", Tunnels.plan(List.of(new Tunnels.Task("t", task("t", 0, 64, 0, 39, 67, 3).boxes(), Tunnels.Mode.NEVER, 0)), hill, null).isEmpty());
        check("switched on", !Tunnels.plan(List.of(new Tunnels.Task("t", task("t", 0, 64, 0, 39, 67, 3).boxes(), Tunnels.Mode.ALWAYS, 0)), new World(0, 39, 67), null).isEmpty());

        // buried: no way in; a cave under it does not count, one that leads out does
        var buried = plan(hill, task("t", 5, 64, 0, 34, 66, 2));
        check("buried: a tunnel nobody can start", !buried.isEmpty() && open(buried, Set.of()).isEmpty());
        World cave = new World(0, 39, 80).dig(15, 64, 3, 19, 67, 9);
        check("a closed cave is no way in", open(plan(cave, task("t", 5, 64, 0, 34, 66, 2)), Set.of()).isEmpty());
        World out = new World(0, 39, 80).dig(15, 64, 3, 19, 67, 45);
        var side = plan(out, task("t", 5, 64, 0, 34, 66, 2));
        // from the outside a step of 3 up is no way in (the bots walk up 1), one of 1 up and then 3 down is
        World high = new World(0, 39, 80).dig(15, 67, 3, 19, 70, 45);
        check("three up is no way in", open(plan(high, task("t", 5, 65, 0, 34, 68, 2)), Set.of()).isEmpty());
        World low = new World(0, 39, 80).dig(15, 65, 4, 19, 70, 45).dig(15, 62, 3, 19, 70, 3);
        check("one up and three down is", !open(plan(low, task("t", 5, 62, 0, 34, 65, 2)), Set.of()).isEmpty());
        World wet = new World(0, 39, 80).dig(15, 65, 3, 19, 67, 45);
        for (int x = 15; x <= 19; x++) for (int z = 3; z <= 39; z++) wet.water.add(Tunnels.key(x, 64, z));
        check("water to the ankles is a way in", !open(plan(wet, task("t", 5, 64, 0, 34, 66, 2)), Set.of()).isEmpty());
        // a valley high over the tunnel's floor, with a drop at both ends: only when there is no other way in
        World valley = new World(0, 39, 80).dig(15, 70, -40, 24, 80, 40);
        var over = plan(valley, task("t", 0, 64, 0, 39, 72, 4));
        check("a pocket is no face while the ends are open", over.stream().anyMatch(p -> p.opening == Tunnels.POCKET)
                && open(over, Set.of()).stream().allMatch(i -> over.get(i).opening == Tunnels.OPEN) && open(over, Set.of()).cardinality() == 2);
        var only = plan(valley, task("t", 5, 64, 0, 34, 72, 4));
        check("a pocket is one when there is no other", !open(only, Set.of()).isEmpty());
        check("a cave all over it: still a tunnel", !plan(new World(0, 39, 80).dig(2, 68, 0, 37, 70, 2), task("t", 0, 64, 0, 39, 67, 2)).isEmpty());
        var bridge = plan(new World(0, 39, 80).dig(15, 50, -40, 24, 80, 40), task("t", 0, 64, 0, 39, 66, 2));
        check("no torches in the air over a valley", !bridge.isEmpty() && bridge.stream().flatMap(p -> p.torches.stream()).noneMatch(t -> t[0] >= 15 && t[0] <= 24));
        check("a cave that leads out is one", !open(side, Set.of()).isEmpty());

        // torches light every floor cell, and holes are the dark ones only
        Set<Long> lit = new HashSet<>();
        int torches = 0;
        for (var p : road) for (int[] t : p.torches) {
            torches++;
            for (int x = 0; x < 80; x++) for (int z = 0; z < 15; z++) if (Math.abs(x - t[0]) + Math.abs(z - t[2]) <= 13) lit.add(Tunnels.key(x, 64, z));
        }
        check("lit from end to end", lit.size() == 80 * 15);
        check("with few torches: " + torches, torches <= 14);
        List<int[]> all = List.of(new int[]{0, 64, 0, 39, 67, 3});
        check("the cave's side is a hole", Tunnels.holes(all, all, cave).size() == 5 * 4);
        check("the ends are none", Tunnels.holes(all, all, hill).isEmpty());
        World lake = new World(0, 39, 80).dig(10, 68, 0, 14, 81, 3);
        check("a shaft to the sky stays open", Tunnels.holes(all, all, lake).isEmpty());
        lake.water.add(Tunnels.key(10, 68, 0));
        check("with water in it the whole of it is closed", Tunnels.holes(all, all, lake).size() == 5 * 4);

        // a cave under the floor with light from its side: closed, and nobody digs on behind it before
        World under = new World(0, 39, 80) {
            @Override public boolean daylight(int x, int y, int z) { return !solid(x, y, z); }
        }.dig(1, 60, 0, 2, 63, 3);
        check("a cave under the floor is closed in daylight too", Tunnels.holes(all, all, under).size() == 2 * 4);
        var over2 = plan(under, task("t", 5, 64, 0, 39, 67, 3), task("u", 0, 64, 0, 4, 67, 3));
        int dig = -1, fin = -1;
        for (int i = 0; i < over2.size(); i++) {
            var p = over2.get(i);
            if (p.gap && p.opening == Tunnels.OPEN) { if (p.finish) fin = i; else dig = i; }
        }
        check("the slab over it is marked", dig >= 0 && fin >= 0);
        int next = over2.get(dig).next.get(0);
        BitSet before = open(over2, Set.of(dig)), after = open(over2, Set.of(dig, fin));
        check("no digging behind it before the floor is there", before.get(fin) && before.stream().noneMatch(i -> over2.get(i).slab == next)
                && after.stream().anyMatch(i -> over2.get(i).slab == next));

        // a slab with only a cave to it: closed once an entrance leads there, else last
        List<Tunnels.Part> way = new ArrayList<>();
        for (int i = 0; i < 4; i++) for (boolean f : new boolean[]{false, true}) {
            var p = new Tunnels.Part();
            p.slab = i;
            p.finish = f;
            p.opening = i == 0 ? Tunnels.OPEN : i == 2 ? Tunnels.DARK : Tunnels.CLOSED;
            p.gap = i == 2;
            for (int n : new int[]{i - 1, i + 1}) if (n >= 0 && n < 4) p.next.add(n);
            way.add(p);
        }
        check("the cave stays a way in, but nobody digs on over its open floor", !open(way, Set.of(4)).get(5)
                && !open(way, Set.of(4)).get(6) && !open(way, Set.of(4)).get(2) && open(way, Set.of(4)).get(0));
        List<Tunnels.State> lost = new ArrayList<>(Collections.nCopies(way.size(), Tunnels.State.TODO));
        lost.set(4, Tunnels.State.DONE);
        lost.set(0, Tunnels.State.FAILED);
        check("unless the entrance side came to nothing", Tunnels.open(way, lost).get(6));
        lost.set(0, Tunnels.State.WORK);
        check("while someone works there it waits", Tunnels.open(way, lost).isEmpty());
        check("until the entrance leads there", open(way, Set.of(0, 2, 4)).get(5));
        check("and nobody digs on over its gap", !open(way, Set.of(0, 2, 4)).get(6) && open(way, Set.of(0, 2, 4, 5)).get(6));
        for (var p : way) if (p.slab == 0) p.opening = Tunnels.CLOSED;
        check("with no entrance it is closed last", open(way, Set.of(4)).get(6) && !open(way, Set.of(0, 2, 4)).get(5) && open(way, Set.of(0, 2, 4, 6)).get(5));

        System.out.println("TunnelsTest: " + passes + " passed, " + fails + " failed.");
        if (fails > 0) System.exit(1);
    }
}

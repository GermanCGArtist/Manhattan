package dev.manhattan.jobs;

import java.util.*;

/** Offline tests for {@link StripMine}: the plan hangs together, opens nothing it should not, and is dug from the top. */
public class StripMineTest {
    private static int passes, fails;

    private static void check(String name, boolean ok) {
        if (ok) passes++;
        else { fails++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) {
        for (int[] a : new int[][]{{0, 32, 0, 159, 53, 130}, {-200, 16, 40, -100, 40, 300}, {0, 40, 0, 40, 41, 40}, {0, 40, 0, 199, 45, 180}}) {
            var w = new TunnelsTest.World(0, 0, 63);
            var plan = StripMine.plan("m", List.of(Work.Box.of(a)), StripMine.Options.DEFAULT, w, 7);
            String at = Arrays.toString(a) + ": ";
            check(at + "a plan (" + plan.problem() + ")", plan.problem() == null && !plan.parts().isEmpty());
            var parts = plan.parts();
            Map<Long, Integer> cells = new HashMap<>();
            Map<Long, Integer> branch = new HashMap<>();
            boolean twice = false;
            for (var p : parts) if (!p.finish) for (int[] b : p.boxes) for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                twice |= cells.put(Tunnels.key(x, y, z), p.piece * 100_000 + p.slab) != null;
                branch.put(Tunnels.key(x, y, z), p.piece * 100_000 + p.branch);
            }
            check(at + "no cell twice", !twice);
            boolean apart = true;
            for (var e : branch.entrySet()) {
                int x = Tunnels.kx(e.getKey()), y = Tunnels.ky(e.getKey()), z = Tunnels.kz(e.getKey());
                for (int[] d : new int[][]{{1, 0, 0}, {0, 0, 1}, {0, 1, 0}}) {
                    Integer o = branch.get(Tunnels.key(x + d[0], y + d[1], z + d[2]));
                    if (o != null && !o.equals(e.getValue()) && o % 100_000 != 0 && e.getValue() % 100_000 != 0) apart = false;
                }
            }
            check(at + "branches do not touch each other", apart);
            boolean wall = true;
            for (var e : branch.entrySet()) {
                int x = Tunnels.kx(e.getKey()), y = Tunnels.ky(e.getKey()), z = Tunnels.kz(e.getKey());
                for (int[] d : new int[][]{{1, 0, 0}, {0, 0, 1}, {0, 1, 0}}) {
                    Integer o = branch.get(Tunnels.key(x + d[0], y + d[1], z + d[2]));
                    if (o != null && o / 100_000 != e.getValue() / 100_000) wall = false;
                }
            }
            check(at + "a wall between two mines", wall);
            // dug as the faces open, everything gets done, and the first face is under the sky
            Tunnels.State[] st = new Tunnels.State[parts.size()];
            Arrays.fill(st, Tunnels.State.TODO);
            int rounds = 0;
            BitSet o;
            boolean first = true;
            while (!(o = Tunnels.open(parts, Arrays.asList(st))).isEmpty() && rounds++ < 2000) {
                if (rounds == 1) for (int i : o.stream().toArray()) first &= parts.get(i).opening == Tunnels.OPEN && parts.get(i).boxes.stream().mapToInt(b -> b[4]).max().orElse(0) >= 64;
                o.stream().forEach(i -> st[i] = Tunnels.State.DONE);
            }
            check(at + "begins at the surface", first);
            check(at + "all of it can be dug", Arrays.stream(st).allMatch(s -> s == Tunnels.State.DONE));
            check(at + "torches stand in the mine on rock", parts.stream().flatMap(p -> p.torches.stream()).allMatch(t ->
                    cells.containsKey(Tunnels.key(t[0], t[1], t[2])) && !cells.containsKey(Tunnels.key(t[0], t[1] - 1, t[2]))));
            check(at + "stands are floor cells of the mine", parts.stream().allMatch(p -> cells.containsKey(Tunnels.key(p.stand[0], p.stand[1], p.stand[2]))
                    && !cells.containsKey(Tunnels.key(p.stand[0], p.stand[1] - 1, p.stand[2]))));
            System.out.println(at + parts.size() / 2 + " sections, " + cells.size() + " blocks, "
                    + parts.stream().mapToInt(p -> p.torches.size()).sum() + " torches, " + rounds + " rounds");
        }
        // a lake over the middle: the shaft goes down beside it, or not at all
        var wet = new TunnelsTest.World(0, 0, 63);
        for (int x = 40; x < 120; x++) for (int z = 30; z < 100; z++) for (int y = 58; y <= 63; y++) wet.water.add(Tunnels.key(x, y, z));
        var beside = StripMine.plan("m", List.of(Work.Box.of(new int[]{0, 32, 0, 159, 53, 130})), StripMine.Options.DEFAULT, wet, 0);
        boolean dry = true;
        for (var p : beside.parts()) for (int[] b : p.boxes) for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
            for (int[] d : new int[][]{{0, 0, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}}) dry &= !wet.fluid(x + d[0], y + d[1], z + d[2]);
        }
        check("the shaft keeps clear of a lake (" + beside.problem() + ")", !beside.parts().isEmpty() && dry);
        for (int x = -10; x < 170; x++) for (int z = -10; z < 141; z++) wet.water.add(Tunnels.key(x, 63, z));
        check("under a sea there is no plan", StripMine.plan("m", List.of(Work.Box.of(new int[]{0, 32, 0, 159, 53, 130})), StripMine.Options.DEFAULT, wet, 0).parts().isEmpty());
        check("too small an area", StripMine.plan("m", List.of(Work.Box.of(new int[]{0, 32, 0, 9, 53, 9})), StripMine.Options.DEFAULT, wet, 0).problem() != null);
        // a pocket is small, dry and shut
        var rock = new TunnelsTest.World(0, 0, 63).dig(0, 40, 0, 9, 41, 0).dig(3, 41, 1, 3, 41, 3).dig(6, 40, 1, 30, 41, 1);
        var mine = List.of(new int[]{0, 40, 0, 9, 41, 0});
        check("a mined vein is a pocket", Tunnels.pocket(new int[]{3, 41, 1}, mine, rock, 16));
        check("a cave is none", !Tunnels.pocket(new int[]{7, 40, 1}, mine, rock, 16));
        System.out.println("StripMineTest: " + passes + " passed, " + fails + " failed");
        if (fails > 0) System.exit(1);
    }
}

package dev.harlem.draw;

import dev.harlem.model.RoadDb.P;

/** Measures a road where it is clicked: the middle of its surface, its width and the room above it. */
public final class CrossSection {
    private CrossSection() {}

    /** Wider than this is a plaza, not a road: nothing is snapped or measured there. */
    public static final int MAX_WIDTH = 21;

    /** The middle of the road, its width in blocks (0: not a road-like strip) and its headroom. */
    public record Measured(P middle, int width, int headroom) {}

    private static final int[][] AXES = {{1, 0}, {0, 1}, {1, 1}, {1, -1}};

    /** Measures across the narrowest of the four directions at {@code p}; null when nobody can stand there. */
    public static Measured measure(Surface world, P p) {
        Surface.Spot here = world.at(p, 1);
        if (here == null) return null;
        P feet = new P(p.x(), here.y(), p.z());
        int best = Integer.MAX_VALUE;
        int[] axis = null;
        int plus = 0, minus = 0;
        for (int[] a : AXES) {
            int f = run(world, feet, here.block(), a[0], a[1]), b = run(world, feet, here.block(), -a[0], -a[1]);
            // a diagonal step is longer: compare the real widths
            int wide = (int) Math.round((f + b + 1) * (a[0] != 0 && a[1] != 0 ? 1.414 : 1) * 10);
            if (f + b + 1 <= MAX_WIDTH && wide < best) {
                best = wide;
                axis = a;
                plus = f;
                minus = b;
            }
        }
        if (axis == null) return new Measured(feet, 0, here.headroom());
        int shift = Math.floorDiv(plus - minus, 2);
        P mid = new P(feet.x() + axis[0] * shift, feet.y(), feet.z() + axis[1] * shift);
        int room = 15;
        for (int k = -minus; k <= plus; k++) {
            Surface.Spot s = world.at(new P(feet.x() + axis[0] * k, feet.y(), feet.z() + axis[1] * k), 1);
            if (s != null) room = Math.min(room, s.headroom());
        }
        Surface.Spot m = world.at(mid, 1);
        return new Measured(m == null ? mid : new P(mid.x(), m.y(), mid.z()), Math.max(1, (int) Math.round(best / 10.0)), room);
    }

    /** How far the same surface goes on, at the same height or a step beside it. */
    private static int run(Surface world, P from, int block, int dx, int dz) {
        int y = from.y();
        for (int k = 1; k <= MAX_WIDTH; k++) {
            Surface.Spot s = world.at(new P(from.x() + dx * k, y, from.z() + dz * k), 1);
            if (s == null || s.block() != block) return k - 1;
            y = s.y();
        }
        return MAX_WIDTH;
    }
}

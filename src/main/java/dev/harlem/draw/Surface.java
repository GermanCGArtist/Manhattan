package dev.harlem.draw;

import dev.harlem.model.RoadDb.P;

/**
 * Where a player can stand, for the finder, the measuring and the check. Blocks nobody has looked at are unknown, which
 * is neither air nor road.
 */
public interface Surface {

    /** One place to stand in a column: feet at {@code y}, the block below it, and the room above the floor (at most 15). */
    record Spot(int y, int block, int headroom) {}

    Spot[] NONE = new Spot[0];

    /** The places to stand in a column, from the lowest up; null when the column was never seen. */
    Spot[] column(int x, int z);

    /** The name of a block number, for texts. */
    default String blockName(int block) {
        return "block " + block;
    }

    /** The spot at {@code p}, or up to {@code slack} blocks above or below it, nearest first; null when there is none. */
    default Spot at(P p, int slack) {
        Spot[] c = column(p.x(), p.z());
        Spot best = null;
        if (c != null) for (Spot s : c) {
            int d = Math.abs(s.y - p.y());
            if (d <= slack && (best == null || d < Math.abs(best.y - p.y()))) best = s;
        }
        return best;
    }
}

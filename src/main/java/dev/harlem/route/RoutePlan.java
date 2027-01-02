package dev.harlem.route;

import dev.harlem.model.RoadDb.Flags;
import dev.harlem.model.RoadDb.P;

import java.util.List;

/**
 * What {@link HarlemRouter} decided: either go direct (no road is worth it, or none is usable), or a list of legs:
 * walk to an entry, ride one or more roads, walk to the exit's hand-over point, then the goal.
 *
 * @param useRoad    false = walk straight to the goal as Midtown always did
 * @param legs       the legs to run when {@code useRoad}
 * @param roadCost   estimated cost of the road route (blocks of open ground it is worth), or +inf
 * @param directCost estimated cost of walking straight there
 * @param reason     one line for the log, the Monitor and the editor's test button
 */
public record RoutePlan(boolean useRoad, List<Leg> legs, double roadCost, double directCost, String reason) {

    public static RoutePlan direct(double roadCost, double directCost, String reason) {
        return new RoutePlan(false, List.of(), roadCost, directCost, reason);
    }

    /** Every leg of a trip. */
    public sealed interface Leg permits Walk, Ride, Goal {}

    /** Walk over open ground (Midtown with the job's own settings) to {@code target}. */
    public record Walk(P target, String why) implements Leg {}

    /** The last leg: the trip's own goal (Midtown with the job's settings). */
    public record Goal() implements Leg {}

    /**
     * Ride a road: follow {@code points}, staying inside the corridor of each piece.
     *
     * @param roadId   the road (for events and reports)
     * @param roadName "A1"
     * @param points   the centerline, at least two points
     * @param pieces   one per pair of points (size = points.size() - 1)
     */
    public record Ride(String roadId, String roadName, List<P> points, List<Piece> pieces) implements Leg {}

    /**
     * One straight piece of a ride.
     *
     * @param carriageway the carriageway id, or the link id for a connector
     * @param segment     the segment index on the carriageway, -1 for a link or junction connector
     * @param width       corridor width in blocks
     * @param headroom    corridor height above the surface
     * @param flags       what the bot may do here (the road decides)
     * @param exitHere    true when the bot may leave the road at the end of this piece (an exit, or anywhere on a
     *                    Straße)
     * @param closedOff   a bridge, tunnel or walled piece: the bot stays within the road's own width
     */
    public record Piece(String carriageway, int segment, int width, int headroom, Flags flags, boolean exitHere, boolean closedOff) {}

    /** A short text of the route, e.g. "walk 42 → A1 1234 blocks → walk 18". */
    public String summary() {
        if (!useRoad) return "direct (" + reason + ")";
        StringBuilder sb = new StringBuilder();
        for (Leg l : legs) {
            if (!sb.isEmpty()) sb.append(" → ");
            switch (l) {
                case Walk w -> sb.append("walk to ").append(w.target().text());
                case Ride r -> sb.append(r.roadName()).append(' ').append(Math.round(length(r.points()))).append(" blocks");
                case Goal g -> sb.append("goal");
            }
        }
        return sb.toString();
    }

    public static double length(List<P> pts) {
        double l = 0;
        for (int i = 0; i + 1 < pts.size(); i++) l += pts.get(i).dist(pts.get(i + 1));
        return l;
    }
}

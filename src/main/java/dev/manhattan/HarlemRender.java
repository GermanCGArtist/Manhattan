package dev.manhattan;

import dev.harlem.Harlem;
import dev.harlem.exec.HarlemTravel;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.Status;
import dev.harlem.route.RoutePlan;
import net.minecraft.client.Minecraft;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Harlem roads in the world: each road's centerline in its class colour (blue Autobahn, yellow Bundesstrasse, white
 * Strasse; red for a closed or degraded piece, orange in maintenance), access points as small boxes with their
 * names, the running trip and the editor's route test as a green line, and a road being recorded. Only within
 * {@link #RANGE} blocks; off with {@code option("roads.showRoads", false)}.
 */
final class HarlemRender {
    private HarlemRender() {}

    private static final double RANGE = 192;
    private static final int TRIP = 0xFF2BE05A;
    private static final int RECORD = 0xFFFF3BD2;

    static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.levelRenderer == null || mc.player == null || mc.level == null) return;
        boolean editing = HarlemWindow.get().selectedRoadId() != null;
        boolean recording = HarlemWindow.get().recorder().active();
        RoutePlan trip = HarlemTravel.instance().plan();
        RoutePlan test = HarlemWindow.get().testPlan();
        if (!Harlem.config().showRoads && !editing && !recording && trip == null && test == null) return;
        RoadDb db = Harlem.db();
        if (db.roads.isEmpty() && !recording) return;
        String dim = mc.level.dimension().identifier().toString();
        Vec3 me = mc.player.position();
        String selected = HarlemWindow.get().selectedRoadId();
        try (var ignored = mc.levelRenderer.collectPerFrameRenderThreadGizmos()) {
            for (Road r : db.roads) {
                if (!dim.equals(r.dimension)) continue;
                int base = 0xFF000000 | HarlemWindow.roadColor(r);
                float width = r.id.equals(selected) ? 4f : 2f;
                for (Carriageway c : r.carriageways) {
                    for (int i = 0; i + 1 < c.vertices.size(); i++) {
                        P a = c.vertices.get(i), b = c.vertices.get(i + 1);
                        if (!nearPiece(me, a, b)) continue;
                        RoadDb.Segment sg = i < c.segments.size() ? c.segments.get(i) : null;
                        Status st = sg == null ? Status.OPEN : sg.status;
                        int col = st == Status.OPEN ? base : st == Status.MAINTENANCE ? 0xFFFF9A26 : 0xFFFF3B3B;
                        if (sg != null && st == Status.OPEN && sg.damage != null && !sg.damage.isEmpty()) col = 0xFFFF6FD0;
                        if (sg != null && sg.noAccess) col = (col & 0x00FFFFFF) | 0x88000000;   // faded: no way on or off here
                        drawLine(me, centre(a), centre(b), col, width);
                    }
                    if (r.id.equals(selected)) {
                        for (int i = 0; i < c.vertices.size(); i++) {
                            P v = c.vertices.get(i);
                            if (!near(me, v)) continue;
                            Gizmos.cuboid(new AABB(v.x() + 0.35, v.y(), v.z() + 0.35, v.x() + 0.65, v.y() + 0.3, v.z() + 0.65),
                                    GizmoStyle.stroke(base, 2f));
                        }
                    }
                }
                for (AccessPoint ap : r.access) {
                    Carriageway c = r.carriageway(ap.carriageway);
                    if (c == null || ap.vertex >= c.vertices.size()) continue;
                    P v = c.vertices.get(ap.vertex);
                    if (!near(me, v)) continue;
                    Gizmos.cuboid(new AABB(v.x(), v.y(), v.z(), v.x() + 1, v.y() + 1, v.z() + 1).inflate(0.01), GizmoStyle.stroke(0xFF2BE05A, 2.5f));
                    String label = ap.name == null || ap.name.isBlank() ? r.name + " " + ap.kind : ap.name;
                    Gizmos.billboardText(label + " (" + ap.kind.name().toLowerCase() + ")", new Vec3(v.x() + 0.5, v.y() + 1.6, v.z() + 0.5),
                            TextGizmo.Style.forColorAndCentered(0xFFFFFFFF).withScale(0.3f));
                    if (ap.pos != null) Gizmos.line(centre(v), centre(ap.pos), 0xFF2BE05A, 1.5f);
                }
            }
            if (trip != null) drawPlan(trip, me);
            if (test != null && test != trip) drawPlan(test, me);
            if (recording) {
                List<P> pts = HarlemWindow.get().recorder().samples();
                for (int i = Math.max(0, pts.size() - 400); i + 1 < pts.size(); i++) {
                    Gizmos.line(centre(pts.get(i)), centre(pts.get(i + 1)), RECORD, 3f);
                }
            }
        }
    }

    private static void drawPlan(RoutePlan plan, Vec3 me) {
        if (!plan.useRoad()) return;
        for (RoutePlan.Leg leg : plan.legs()) {
            if (leg instanceof RoutePlan.Ride r) {
                for (int i = 0; i + 1 < r.points().size(); i++) {
                    P a = r.points().get(i), b = r.points().get(i + 1);
                    if (!nearPiece(me, a, b)) continue;
                    drawLine(me, centre(a).add(0, 0.25, 0), centre(b).add(0, 0.25, 0), TRIP, 4f);
                }
            } else if (leg instanceof RoutePlan.Walk w) {
                if (near(me, w.target())) {
                    Gizmos.cuboid(new AABB(w.target().x(), w.target().y(), w.target().z(), w.target().x() + 1, w.target().y() + 2, w.target().z() + 1),
                            GizmoStyle.stroke(TRIP, 2f));
                }
            }
        }
    }

    /** True when any part of the piece a→b is within range (a long piece passing by has both ends far away). */
    private static boolean nearPiece(Vec3 me, P a, P b) {
        double dx = b.x() - a.x(), dz = b.z() - a.z(), l2 = dx * dx + dz * dz;
        double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((me.x - a.x()) * dx + (me.z - a.z()) * dz) / l2));
        double qx = a.x() + t * dx - me.x, qz = a.z() + t * dz - me.z;
        return qx * qx + qz * qz <= RANGE * RANGE;
    }

    /**
     * Draws only the part of a→b within range of the player: a line hundreds of blocks long is drawn badly (it
     * jitters and cuts through the ground far away).
     */
    private static void drawLine(Vec3 me, Vec3 a, Vec3 b, int col, float width) {
        double dx = b.x - a.x, dz = b.z - a.z;
        double fx = a.x - me.x, fz = a.z - me.z;
        double qa = dx * dx + dz * dz;
        double t0 = 0, t1 = 1;
        if (qa > 1e-9) {
            double qb = 2 * (fx * dx + fz * dz), qc = fx * fx + fz * fz - RANGE * RANGE;
            double disc = qb * qb - 4 * qa * qc;
            if (disc < 0) return;
            double sq = Math.sqrt(disc);
            t0 = Math.max(0, (-qb - sq) / (2 * qa));
            t1 = Math.min(1, (-qb + sq) / (2 * qa));
            if (t0 >= t1) return;
        }
        Gizmos.line(a.lerp(b, t0), a.lerp(b, t1), col, width);
    }

    private static boolean near(Vec3 me, P p) {
        double dx = me.x - p.x(), dz = me.z - p.z();
        return dx * dx + dz * dz <= RANGE * RANGE;
    }

    private static Vec3 centre(P p) {
        return new Vec3(p.x() + 0.5, p.y() + 0.08, p.z() + 0.5);
    }
}

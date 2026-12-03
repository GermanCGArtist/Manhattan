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
                        if (!near(me, a) && !near(me, b)) continue;
                        Status st = i < c.segments.size() ? c.segments.get(i).status : Status.OPEN;
                        int col = st == Status.OPEN ? base : st == Status.MAINTENANCE ? 0xFFFF9A26 : 0xFFFF3B3B;
                        Gizmos.line(centre(a), centre(b), col, width);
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
                    if (!near(me, a) && !near(me, b)) continue;
                    Gizmos.line(centre(a).add(0, 0.25, 0), centre(b).add(0, 0.25, 0), TRIP, 4f);
                }
            } else if (leg instanceof RoutePlan.Walk w) {
                if (near(me, w.target())) {
                    Gizmos.cuboid(new AABB(w.target().x(), w.target().y(), w.target().z(), w.target().x() + 1, w.target().y() + 2, w.target().z() + 1),
                            GizmoStyle.stroke(TRIP, 2f));
                }
            }
        }
    }

    private static boolean near(Vec3 me, P p) {
        double dx = me.x - p.x(), dz = me.z - p.z();
        return dx * dx + dz * dz <= RANGE * RANGE;
    }

    private static Vec3 centre(P p) {
        return new Vec3(p.x() + 0.5, p.y() + 0.08, p.z() + 0.5);
    }
}

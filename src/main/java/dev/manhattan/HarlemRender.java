package dev.manhattan;

import dev.harlem.Harlem;
import dev.harlem.draw.DraftCheck;
import dev.harlem.draw.RoadDraft;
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

import java.util.ArrayList;
import java.util.List;

/**
 * Harlem roads in the world: each road's centerline in its class colour (blue Autobahn, yellow Bundesstrasse, white
 * Strasse, violet path; red for a closed or degraded piece, orange in maintenance), access points as small boxes with
 * their names, destinations, the running trip and the editor's route test as a green line, and a road being recorded.
 * While roads are edited it shows the draft instead: what is not published has a pink line above it. Only within
 * {@link #RANGE} blocks; off with {@code option("roads.showRoads", false)}.
 */
final class HarlemRender {
    private HarlemRender() {}

    private static final double RANGE = 192;
    private static final int TRIP = 0xFF2BE05A;
    private static final int RECORD = 0xFFFF3BD2;
    private static final int DRAFT = 0xFFFF5BE0, SUGGEST = 0xFFFFC23B, JOIN = 0xFF35E0D0, DOOR = 0xFFC08BFF;

    static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.levelRenderer == null || mc.player == null || mc.level == null) return;
        RoadPen pen = RoadPen.get();
        String selected = pen.on() ? pen.road() : RoadsEditor.get().selectedRoadId();
        boolean editing = pen.on() || RoadsEditor.get().selectedRoadId() != null || RoadTestRide.get().active();
        boolean recording = RoadsEditor.get().recorder().active();
        RoutePlan trip = HarlemTravel.instance().plan();
        RoutePlan test = RoadsEditor.get().testPlan();
        if (!Harlem.config().showRoads && !editing && !recording && trip == null && test == null) return;
        RoadDraft draft = RoadDrafts.draft();
        boolean drawn = editing || recording;
        RoadDb db = drawn ? draft.view() : Harlem.db();
        if (db.roads.isEmpty() && !recording && !pen.on()) return;
        String dim = mc.level.dimension().identifier().toString();
        Vec3 me = mc.player.position();
        try (var ignored = mc.levelRenderer.collectPerFrameRenderThreadGizmos()) {
            for (Road r : db.roads) if (dim.equals(r.dimension)) drawRoad(r, me, r.id.equals(selected), drawn && draft.changed(r.id));
            for (RoadDb.Link l : db.links) drawLink(db, l, dim, me);
            if (drawn) {
                for (RoadDb.Junction j : db.junctions) for (RoadDb.Ref m : j.members) {
                    P p = db.posOf(m);
                    if (p == null || !near(me, p) || !dim.equals(db.roadOf(m.carriageway()).dimension)) continue;
                    Gizmos.cuboid(box(p, 0.25, 0.5), GizmoStyle.stroke(JOIN, 2.5f));
                }
            }
            if (drawn || Harlem.config().showRoads) for (RoadDb.Destination d : db.destinations) drawDestination(db, d, dim, me);
            if (trip != null) drawPlan(trip, me);
            if (test != null && test != trip) drawPlan(test, me);
            if (recording) {
                List<P> pts = RoadsEditor.get().recorder().samples();
                for (int i = Math.max(0, pts.size() - 400); i + 1 < pts.size(); i++) {
                    Gizmos.line(centre(pts.get(i)), centre(pts.get(i + 1)), RECORD, 3f);
                }
            }
            if (editing) {
                for (RoadTestRide.Trouble t : RoadTestRide.get().trouble()) if (near(me, t.at())) mark(t.at(), 0xFFFF3B3B, t.text());
                for (DraftCheck.Issue i : RoadsEditor.get().issues()) {
                    if (i.at() != null && !i.unchecked() && near(me, i.at())) mark(i.at(), 0xFFFF9A26, i.text());
                }
            }
            if (pen.on()) drawPen(pen, me);
        }
    }

    private static void drawRoad(Road r, Vec3 me, boolean selected, boolean draft) {
        int base = 0xFF000000 | RoadsEditor.roadColor(r);
        float width = selected ? 4f : 2f;
        for (Carriageway c : r.carriageways) {
            for (int i = 0; i + 1 < c.vertices.size(); i++) {
                P a = c.vertices.get(i), b = c.vertices.get(i + 1);
                if (!nearPiece(me, a, b)) continue;
                RoadDb.Segment sg = i < c.segments.size() ? c.segments.get(i) : null;
                Status st = sg == null ? Status.OPEN : sg.status;
                int col = st == Status.OPEN ? base : st == Status.MAINTENANCE ? 0xFFFF9A26 : 0xFFFF3B3B;
                if (sg != null && st == Status.OPEN && sg.damage != null && !sg.damage.isEmpty()) col = 0xFFFF6FD0;
                drawLine(me, centre(a), centre(b), col, width);
                // not published yet: a second line floats above it
                if (draft) drawLine(me, centre(a).add(0, 0.45, 0), centre(b).add(0, 0.45, 0), DRAFT, selected ? 3f : 2f);
                if (sg != null) sides(me, centre(a), centre(b), sg, col);
            }
            if (draft && c.vertices.size() == 1) Gizmos.cuboid(box(c.vertices.get(0), 0.3, 0.6), GizmoStyle.stroke(DRAFT, 2.5f));
            if (selected || RoadPen.get().on()) {
                for (P v : c.vertices) {
                    if (near(me, v)) Gizmos.cuboid(box(v, 0.35, 0.3), GizmoStyle.stroke(base, 2f));
                }
            }
        }
        if (r.centre != null && (selected || RoadPen.get().on())) {
            for (int i = 0; i + 1 < r.centre.vertices.size(); i++) {
                P a = r.centre.vertices.get(i), b = r.centre.vertices.get(i + 1);
                if (!nearPiece(me, a, b)) continue;
                boolean unlinked = i < r.centre.pieces.size() && r.centre.pieces.get(i).unlinked;
                drawLine(me, centre(a).add(0, 0.2, 0), centre(b).add(0, 0.2, 0), unlinked ? 0x66FFFFFF : 0xFFFFFFFF, unlinked ? 1f : 2f);
            }
            for (P v : r.centre.vertices) if (near(me, v)) Gizmos.cuboid(box(v, 0.3, 0.5), GizmoStyle.stroke(0xFFFFFFFF, 2f));
        }
        for (P d : r.doors) if (near(me, d)) Gizmos.cuboid(new AABB(d.x(), d.y(), d.z(), d.x() + 1, d.y() + 2, d.z() + 1).inflate(0.02), GizmoStyle.stroke(DOOR, 2.5f));
        for (AccessPoint ap : r.access) {
            Carriageway c = r.carriageway(ap.carriageway);
            if (c == null || ap.vertex >= c.vertices.size()) continue;
            P v = c.vertices.get(ap.vertex);
            if (!near(me, v)) continue;
            Gizmos.cuboid(new AABB(v.x(), v.y(), v.z(), v.x() + 1, v.y() + 1, v.z() + 1).inflate(0.01), GizmoStyle.stroke(0xFF2BE05A, 2.5f));
            String label = ap.name == null || ap.name.isBlank() ? r.name + " " + ap.kind : ap.name;
            text(v, label + " (" + ap.kind.name().toLowerCase() + ")");
            if (ap.pos != null) Gizmos.line(centre(v), centre(ap.pos), 0xFF2BE05A, 1.5f);
        }
    }

    /**
     * What kind of piece it is: a bridge has a line along each side, a walled piece two, a tunnel also one at its roof, and
     * stairs have rungs.
     */
    private static void sides(Vec3 me, Vec3 a, Vec3 b, RoadDb.Segment sg, int col) {
        if (sg.type == RoadDb.SectionType.NORMAL) return;
        double dx = b.x - a.x, dz = b.z - a.z, l = Math.sqrt(dx * dx + dz * dz);
        if (l < 0.5) return;
        Vec3 side = new Vec3(-dz / l, 0, dx / l).scale(Math.max(1, sg.width) / 2.0);
        if (sg.type == RoadDb.SectionType.STAIRS) {
            int n = (int) Math.min(200, l / 2);
            for (int i = 1; i < n; i++) {
                Vec3 p = a.lerp(b, (double) i / n);
                if (Math.hypot(p.x - me.x, p.z - me.z) < 64) Gizmos.line(p.add(side), p.subtract(side), col, 1.5f);
            }
            return;
        }
        int faded = col & 0x00FFFFFF | 0xB0000000;
        double[] heights = sg.type == RoadDb.SectionType.BRIDGE ? new double[]{0.02} : new double[]{0.02, 1};
        for (double h : heights) {
            drawLine(me, a.add(side).add(0, h, 0), b.add(side).add(0, h, 0), faded, 2f);
            drawLine(me, a.subtract(side).add(0, h, 0), b.subtract(side).add(0, h, 0), faded, 2f);
        }
        if (sg.type == RoadDb.SectionType.TUNNEL) {
            double h = Math.max(2, sg.headroom);
            drawLine(me, a.add(0, h, 0), b.add(0, h, 0), faded, 2f);
        }
    }

    private static void drawLink(RoadDb db, RoadDb.Link l, String dim, Vec3 me) {
        Road r = l.from == null ? null : db.roadOf(l.from.carriageway());
        P a = l.from == null ? null : db.posOf(l.from), b = l.to == null ? null : db.posOf(l.to);
        if (r == null || a == null || b == null || !dim.equals(r.dimension)) return;
        List<P> pts = new ArrayList<>();
        pts.add(a);
        pts.addAll(l.path);
        pts.add(b);
        for (int i = 0; i + 1 < pts.size(); i++) {
            if (!nearPiece(me, pts.get(i), pts.get(i + 1))) continue;
            drawLine(me, centre(pts.get(i)), centre(pts.get(i + 1)), l.status == Status.OPEN ? JOIN : 0xFFFF3B3B, 2f);
        }
        P p = pts.get(pts.size() - 2), q = pts.get(pts.size() - 1);
        if (l.oneWay && near(me, q) && p.dist(q) > 1) {
            Vec3 to = centre(q), from = centre(p);
            Gizmos.arrow(to.add(from.subtract(to).normalize().scale(Math.min(3, p.dist(q)))), to, JOIN, 2.5f);
        }
    }

    private static void drawDestination(RoadDb db, RoadDb.Destination d, String dim, Vec3 me) {
        if (!dim.equals(d.dimension) || d.pos == null || !near(me, d.pos)) return;
        P q = d.corner == null ? d.pos : d.corner;
        AABB box = new AABB(Math.min(d.pos.x(), q.x()), Math.min(d.pos.y(), q.y()), Math.min(d.pos.z(), q.z()),
                Math.max(d.pos.x(), q.x()) + 1, Math.max(d.pos.y(), q.y()) + 1, Math.max(d.pos.z(), q.z()) + 1).inflate(0.03);
        Gizmos.cuboid(box, GizmoStyle.stroke(DOOR, 2.5f));
        Gizmos.billboardText(d.name + (d.ends.isEmpty() ? " (no path)" : ""), new Vec3((box.minX + box.maxX) / 2, box.maxY + 0.4, (box.minZ + box.maxZ) / 2),
                TextGizmo.Style.forColorAndCentered(d.ends.isEmpty() ? 0xFFFF9A26 : 0xFFFFFFFF).withScale(0.3f));
        for (RoadDb.Ref e : d.ends) {
            P p = db.posOf(e);
            if (p != null) Gizmos.line(centre(p), box.getCenter(), DOOR, 1.5f);
        }
    }

    private static void drawPen(RoadPen pen, Vec3 me) {
        RoadPen.Aim aim = pen.aim();
        if (aim != null) Gizmos.cuboid(box(aim.feet(), 0, 1), GizmoStyle.stroke(DRAFT, 2.5f));
        P last = pen.lastPoint(), anchor = pen.anchor();
        List<P> way = pen.suggestion();
        if (way != null && !way.isEmpty()) {
            for (int i = 0; i + 1 < way.size(); i++) {
                if (nearPiece(me, way.get(i), way.get(i + 1))) drawLine(me, centre(way.get(i)).add(0, 0.3, 0), centre(way.get(i + 1)).add(0, 0.3, 0), SUGGEST, 4f);
            }
        } else if (last != null && aim != null) {
            drawLine(me, centre(last).add(0, 0.3, 0), centre(aim.feet()).add(0, 0.3, 0), 0xAAFFFFFF, 2f);
        }
        P stop = pen.suggestionStop();
        if (stop != null) mark(stop, 0xFFFF3B3B, "the finder got this far");
        if (anchor != null) {
            Gizmos.cuboid(box(anchor, 0, 1.2), GizmoStyle.stroke(SUGGEST, 3f));
            if (aim != null && pen.rampPoints().isEmpty()) drawLine(me, centre(anchor).add(0, 0.3, 0), centre(aim.feet()).add(0, 0.3, 0), 0xAAFFFFFF, 2f);
        }
        P from = anchor;
        for (P p : pen.rampPoints()) {
            if (from != null) drawLine(me, centre(from), centre(p), JOIN, 2.5f);
            from = p;
        }
        if (!pen.rampPoints().isEmpty() && aim != null) drawLine(me, centre(from), centre(aim.feet()), 0xAAFFFFFF, 2f);
    }

    private static void mark(P p, int col, String label) {
        Gizmos.cuboid(new AABB(p.x(), p.y(), p.z(), p.x() + 1, p.y() + 2, p.z() + 1), GizmoStyle.stroke(col, 3f));
        Gizmos.billboardText(label, new Vec3(p.x() + 0.5, p.y() + 2.5, p.z() + 0.5), TextGizmo.Style.forColorAndCentered(col).withScale(0.3f));
    }

    private static void text(P v, String label) {
        Gizmos.billboardText(label, new Vec3(v.x() + 0.5, v.y() + 1.6, v.z() + 0.5), TextGizmo.Style.forColorAndCentered(0xFFFFFFFF).withScale(0.3f));
    }

    /** A box in the middle of a cell, {@code in} blocks away from its sides. */
    private static AABB box(P p, double in, double high) {
        return new AABB(p.x() + in, p.y(), p.z() + in, p.x() + 1 - in, p.y() + high, p.z() + 1 - in);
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

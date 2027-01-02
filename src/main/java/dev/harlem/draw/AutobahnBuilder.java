package dev.harlem.draw;

import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Centre;
import dev.harlem.model.RoadDb.CentrePiece;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.Segment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Makes the two one-way carriageways of a linked Autobahn from its middle line. Carriageway 0 runs with the line,
 * carriageway 1 against it. Every vertex knows where it comes from ({@link Origin}), so access points, junctions and
 * links stay on their vertex when the line changes.
 */
public final class AutobahnBuilder {
    private AutobahnBuilder() {}

    /** {@code sub} 0: the middle line's vertex {@code piece}; else the {@code sub}-th own point of that unlinked piece. */
    public record Origin(int piece, int sub) {}

    /** One direction as it is made from the middle line. */
    public record Lane(List<P> vertices, List<Segment> segments, List<Origin> origins) {}

    /** Gives every pair of points of the middle line its piece. */
    public static void normalize(Centre c) {
        int want = Math.max(0, c.vertices.size() - 1);
        while (c.pieces.size() > want) c.pieces.remove(c.pieces.size() - 1);
        while (c.pieces.size() < want) c.pieces.add(c.pieces.isEmpty() ? new CentrePiece() : linkedCopy(c.pieces.get(c.pieces.size() - 1)));
        for (CentrePiece p : c.pieces) {
            if (!p.unlinked) continue;
            fit(p.forwardSegs, p.forward.size() + 1, p.cross);
            fit(p.backSegs, p.back.size() + 1, p.cross);
        }
    }

    private static CentrePiece linkedCopy(CentrePiece p) {
        CentrePiece n = new CentrePiece();
        n.cross = p.cross.copy();
        n.cross.paint(RoadDb.SectionType.NORMAL);
        return n;
    }

    private static void fit(List<Segment> segs, int want, Segment like) {
        while (segs.size() > want) segs.remove(segs.size() - 1);
        while (segs.size() < want) segs.add(segs.isEmpty() ? like.copy() : segs.get(segs.size() - 1).copy());
    }

    public static Lane lane(Centre c, boolean forward) {
        int n = c.vertices.size();
        List<P> v = new ArrayList<>();
        List<Segment> segs = new ArrayList<>();
        List<Origin> origins = new ArrayList<>();
        int apart = c.laneWidth + c.gap;
        // the odd block goes to the forward side
        double side = forward ? Math.ceil(apart / 2.0) : -Math.floor(apart / 2.0);
        if (c.leftHand) side = -side;
        for (int i = 0; i < n; i++) {
            v.add(shifted(c.vertices, i, side));
            origins.add(new Origin(i, 0));
            if (i + 1 >= n) break;
            CentrePiece p = c.pieces.get(i);
            List<P> own = p.unlinked ? new ArrayList<>(forward ? p.forward : p.back) : List.of();
            List<Segment> ownSegs = p.unlinked ? new ArrayList<>(forward ? p.forwardSegs : p.backSegs) : List.of(p.cross);
            if (!forward) {   // kept in its own direction of travel
                Collections.reverse(own);
                if (p.unlinked) Collections.reverse(ownSegs);
            }
            for (int k = 0; k <= own.size(); k++) {
                Segment s = ownSegs.get(k).copy();
                if (!p.unlinked) s.width = c.laneWidth;
                segs.add(s);
                if (k < own.size()) {
                    v.add(own.get(k));
                    origins.add(new Origin(i, forward ? k + 1 : own.size() - k));
                }
            }
        }
        if (!forward) {
            Collections.reverse(v);
            Collections.reverse(segs);
            Collections.reverse(origins);
        }
        return new Lane(v, segs, origins);
    }

    /** The middle line's vertex {@code i}, {@code side} blocks to the right of its direction. */
    private static P shifted(List<P> line, int i, double side) {
        double[] in = direction(line, i, -1), out = direction(line, i, 1);
        if (in == null) in = out;
        if (out == null) out = in;
        if (in == null) return line.get(i);
        double nx = -in[1] - out[1], nz = in[0] + out[0], len = Math.hypot(nx, nz);
        if (len < 0.2) {   // turns back on itself
            nx = -out[1];
            nz = out[0];
            len = 1;
        }
        nx /= len;
        nz /= len;
        // in a bend the lanes keep their distance, but never run out to a far point in a sharp one
        double stretch = Math.min(2, 1 / Math.max(0.1, nx * -out[1] + nz * out[0]));
        P p = line.get(i);
        return new P((int) Math.round(p.x() + nx * side * stretch), p.y(), (int) Math.round(p.z() + nz * side * stretch));
    }

    /** The direction into ({@code step} -1) or out of (1) vertex {@code i}, over pieces that go straight up or down. */
    private static double[] direction(List<P> line, int i, int step) {
        for (int k = i; k + step >= 0 && k + step < line.size(); k += step) {
            P a = line.get(Math.min(k, k + step)), b = line.get(Math.max(k, k + step));
            double dx = b.x() - a.x(), dz = b.z() - a.z(), l = Math.hypot(dx, dz);
            if (l > 0) return new double[]{dx / l, dz / l};
        }
        return null;
    }

    /** How a middle line's vertices moved: {@code old} of a vertex that stayed, or -1 for a new one. */
    public interface OldVertex {
        Origin of(Origin now);
    }

    /**
     * Makes both carriageways of {@code road} anew. What a bot reported about a piece stays while the piece stays.
     *
     * @param before the lanes as they were (index 0 and 1), or null
     * @param oldOf  which old vertex a vertex was, or null for a new one
     * @return per carriageway id: old vertex index to new index (-1: gone)
     */
    public static Map<String, int[]> rebuild(Road road, Lane[] before, OldVertex oldOf) {
        normalize(road.centre);
        Map<String, int[]> maps = new HashMap<>();
        for (int k = 0; k < 2; k++) {
            Carriageway cw = road.carriageways.get(k);
            Map<String, Segment> states = new HashMap<>();
            for (int i = 0; i + 1 < cw.vertices.size() && i < cw.segments.size(); i++) {
                states.put(cw.vertices.get(i) + ">" + cw.vertices.get(i + 1), cw.segments.get(i));
            }
            Lane lane = lane(road.centre, k == 0);
            for (int i = 0; i < lane.segments.size(); i++) {
                Segment was = states.get(lane.vertices.get(i) + ">" + lane.vertices.get(i + 1)), now = lane.segments.get(i);
                now.status = was == null ? RoadDb.Status.OPEN : was.status;
                now.damage = was == null ? "" : was.damage;
                now.note = was == null ? "" : was.note;
            }
            if (before != null) {
                int[] map = new int[cw.vertices.size()];
                java.util.Arrays.fill(map, -1);
                Map<Origin, Integer> old = new HashMap<>();
                for (int i = 0; i < before[k].origins.size(); i++) old.put(before[k].origins.get(i), i);
                for (int i = 0; i < lane.origins.size(); i++) {
                    Origin o = oldOf.of(lane.origins.get(i));
                    Integer at = o == null ? null : old.get(o);
                    if (at != null && at < map.length) map[at] = i;
                }
                maps.put(cw.id, map);
            }
            cw.vertices = new ArrayList<>(lane.vertices);
            cw.segments = new ArrayList<>(lane.segments);
            cw.normalize();
        }
        return maps;
    }

    /** Lets each direction of piece {@code i} go its own way from now on. */
    public static void unlink(Centre c, int i) {
        CentrePiece p = c.pieces.get(i);
        if (p.unlinked) return;
        p.unlinked = true;
        p.cross.width = c.laneWidth;
        p.forwardSegs = new ArrayList<>(List.of(p.cross.copy()));
        p.backSegs = new ArrayList<>(List.of(p.cross.copy()));
    }

    /** Both directions follow the middle line again; their own points are gone. */
    public static void link(Centre c, int i) {
        CentrePiece p = c.pieces.get(i);
        p.unlinked = false;
        p.forward.clear();
        p.back.clear();
        p.forwardSegs.clear();
        p.backSegs.clear();
    }
}

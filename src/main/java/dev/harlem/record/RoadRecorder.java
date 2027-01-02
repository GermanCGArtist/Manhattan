package dev.harlem.record;

import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.Segment;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Builds a line by walking, riding or flying along it: feed the place on the road every tick, drop access points where they are, stop,
 * and the walked line is simplified (Douglas–Peucker in the XZ plane, every change of height kept) into vertices.
 * Pure Java; the editor feeds it.
 */
public final class RoadRecorder {

    /** Kept points may stray this far (blocks) from the walked line. */
    public static final double TOLERANCE = 0.5;

    private final List<P> samples = new ArrayList<>();
    private final TreeMap<Integer, AccessKind> marks = new TreeMap<>();
    private boolean active;

    public boolean active() {
        return active;
    }

    public void start() {
        start(JUMP);
    }

    /** {@code jump}: a longer step is a teleport (see {@link #feed}); riding and flying take longer steps than walking. */
    public void start(double jump) {
        this.jump = jump;
        samples.clear();
        marks.clear();
        paused = false;
        active = true;
    }

    public void cancel() {
        active = false;
        samples.clear();
        marks.clear();
    }

    public int sampleCount() {
        return samples.size();
    }

    public int markCount() {
        return marks.size();
    }

    public List<P> samples() {
        return List.copyOf(samples);
    }

    /** A step longer than this (blocks) is a teleport when walking: the recording pauses until you are back. */
    public static final double JUMP = 6;

    private boolean paused;
    private double jump = JUMP;

    /** True while the recording waits for the player to come back to its last point after a jump. */
    public boolean paused() {
        return paused;
    }

    /**
     * One feet position; repeated positions are ignored. After a jump (longer than the recording was started with: a teleport,
     * flying back to the start) nothing is recorded until the player is back within 2 blocks of the last point, so
     * a jump never becomes a straight piece of road.
     */
    public void feed(P p) {
        if (!active || p == null) return;
        if (!samples.isEmpty()) {
            P last = samples.get(samples.size() - 1);
            if (last.equals(p)) return;
            if (paused) {
                if (p.dist(last) > Math.max(2, jump / 4)) return;
                paused = false;
            } else if (p.dist(last) > jump) {
                paused = true;
                return;
            }
        }
        samples.add(p);
    }

    /** An access point at the current position. */
    public void mark(AccessKind kind) {
        if (!active || samples.isEmpty()) return;
        marks.put(samples.size() - 1, kind);
    }

    /**
     * Ends the recording and writes the result into {@code cw} (its vertices and segments) and access points into
     * {@code road}. Returns false (and changes nothing) when fewer than two distinct positions were walked.
     */
    public boolean finish(Road road, Carriageway cw, int width, int headroom) {
        active = false;
        if (samples.size() < 2) return false;
        TreeSet<Integer> keep = new TreeSet<>(marks.keySet());
        List<Integer> kept = simplifyIndices(samples, keep, TOLERANCE);
        cw.vertices = new ArrayList<>();
        for (int i : kept) cw.vertices.add(samples.get(i));
        cw.segments = new ArrayList<>();
        for (int i = 0; i + 1 < cw.vertices.size(); i++) {
            Segment s = new Segment();
            s.width = Math.max(1, width);
            s.headroom = Math.max(2, headroom);
            cw.segments.add(s);
        }
        road.access.removeIf(a -> cw.id.equals(a.carriageway));
        int n = 1;
        for (var e : marks.entrySet()) {
            AccessPoint a = new AccessPoint();
            a.id = RoadDb.newId("ap");
            a.carriageway = cw.id;
            a.vertex = kept.indexOf(e.getKey());
            a.kind = e.getValue();
            a.name = road.name + " " + (a.kind == AccessKind.ON ? "on" : a.kind == AccessKind.OFF ? "off" : "access") + " " + n++;
            road.access.add(a);
        }
        road.updatedMs = System.currentTimeMillis();
        samples.clear();
        marks.clear();
        return true;
    }

    /** What was recorded: the line, and the places of its access points on it. */
    public record Line(List<P> points, List<Mark> marks) {}

    public record Mark(P at, AccessKind kind) {}

    /** Ends the recording and returns its line; null when fewer than two places were recorded. */
    public Line take(double tolerance) {
        active = false;
        if (samples.size() < 2) return null;
        List<P> pts = new ArrayList<>();
        for (int i : simplifyIndices(samples, new TreeSet<>(marks.keySet()), tolerance)) pts.add(samples.get(i));
        List<Mark> out = new ArrayList<>();
        for (var e : marks.entrySet()) out.add(new Mark(samples.get(e.getKey()), e.getValue()));
        samples.clear();
        marks.clear();
        return new Line(pts, out);
    }

    // ------------------------------------------------------------------ simplification

    /** The simplified line as points (see {@link #simplifyIndices}). */
    public static List<P> simplify(List<P> pts, double tolerance) {
        List<P> out = new ArrayList<>();
        for (int i : simplifyIndices(pts, new TreeSet<>(), tolerance)) out.add(pts.get(i));
        return out;
    }

    /**
     * Indices of the points to keep: the ends, every index in {@code keep}, both points around each change of
     * height, and whatever Douglas–Peucker needs in between to stay within {@code tolerance} in XZ.
     */
    public static List<Integer> simplifyIndices(List<P> pts, TreeSet<Integer> keep, double tolerance) {
        int n = pts.size();
        if (n <= 2) {
            List<Integer> all = new ArrayList<>();
            for (int i = 0; i < n; i++) all.add(i);
            return all;
        }
        TreeSet<Integer> anchors = new TreeSet<>(keep);
        anchors.add(0);
        anchors.add(n - 1);
        for (int i = 1; i < n; i++) {
            if (pts.get(i).y() != pts.get(i - 1).y()) {
                anchors.add(i - 1);
                anchors.add(i);
            }
        }
        boolean[] kept = new boolean[n];
        Integer prev = null;
        for (int a : anchors) {
            kept[a] = true;
            if (prev != null) dp(pts, prev, a, tolerance, kept);
            prev = a;
        }
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < n; i++) if (kept[i]) out.add(i);
        return out;
    }

    private static void dp(List<P> pts, int from, int to, double tol, boolean[] kept) {
        if (to - from < 2) return;
        P a = pts.get(from), b = pts.get(to);
        double best = -1;
        int idx = -1;
        for (int i = from + 1; i < to; i++) {
            double d = distToSegmentXZ(pts.get(i), a, b);
            if (d > best) {
                best = d;
                idx = i;
            }
        }
        if (best > tol) {
            kept[idx] = true;
            dp(pts, from, idx, tol, kept);
            dp(pts, idx, to, tol, kept);
        }
    }

    static double distToSegmentXZ(P p, P a, P b) {
        double dx = b.x() - a.x(), dz = b.z() - a.z();
        double l2 = dx * dx + dz * dz;
        double t = l2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((p.x() - a.x()) * dx + (p.z() - a.z()) * dz) / l2));
        double qx = a.x() + dx * t, qz = a.z() + dz * t;
        return Math.hypot(p.x() - qx, p.z() - qz);
    }
}

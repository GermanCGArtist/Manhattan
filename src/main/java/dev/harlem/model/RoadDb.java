package dev.harlem.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Harlem's road database: named roads (A1, B1, S1, ...) as centerline polylines, their access points, at-grade
 * junctions and links between roads. Pure Java (Gson only), so the router and its tests need no Minecraft.
 *
 * <p>Shape: a {@link Road} has one or two {@link Carriageway}s (an Autobahn has one per direction, both one-way).
 * A carriageway is a list of vertices (feet positions on the road surface) and one {@link Segment} between each
 * pair (width, headroom, status). {@link AccessPoint}s say where a bot may get on or off; a Straße needs none,
 * because a bot may join or leave it anywhere.
 */
public final class RoadDb {
    /** 2: paths, section types, destinations, doors, and the middle line of a linked Autobahn. */
    public static final int SCHEMA = 2;
    public static final String OVERWORLD = "minecraft:overworld";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public int schema = SCHEMA;
    /** Raised by every change; the fleet server's revision wins. */
    public long revision;
    public List<Road> roads = new ArrayList<>();
    public List<Junction> junctions = new ArrayList<>();
    public List<Link> links = new ArrayList<>();
    /** What paths lead to: doors, chests, beds and areas. */
    public List<Destination> destinations = new ArrayList<>();
    /** Damage reports from bots (a blocked segment), cleared in the editor. */
    public List<Report> reports = new ArrayList<>();

    // ------------------------------------------------------------------ the parts

    public enum RoadClass {
        AUTOBAHN("A", 0.55, "Autobahn"),
        BUNDESSTRASSE("B", 0.70, "Bundesstrasse"),
        STRASSE("S", 0.85, "Strasse"),
        /** A narrow way to a {@link Destination}; only trips to or from it use it. */
        PATH("P", 0.90, "Path");

        public final String prefix;
        /** Cost per block on this road compared with walking open ground (1.0 = the same). */
        public final double defaultFactor;
        public final String label;

        RoadClass(String prefix, double defaultFactor, String label) {
            this.prefix = prefix;
            this.defaultFactor = defaultFactor;
            this.label = label;
        }

        /** Default flags of a new road of this class (the road decides on the road). */
        public Flags defaultFlags() {
            Flags f = new Flags();
            f.allowFighting = this == STRASSE || this == PATH;
            return f;
        }

        /** Autobahn and Bundesstrasse are only joined at points; a Strasse also along the way where it is open. */
        public boolean joinsAlong() {
            return this == STRASSE;
        }
    }

    /** What a stretch of road is. The type sets {@link Segment#noAccess}; a stretch may then override it. */
    public enum SectionType {
        NORMAL, BRIDGE, TUNNEL, WALLED, STAIRS;

        public boolean noAccessByDefault() {
            return this != NORMAL;
        }
    }

    public enum Status {
        OPEN, DEGRADED, MAINTENANCE, CLOSED;

        public boolean routable() {
            return this == OPEN;
        }
    }

    public enum AccessKind {
        ON, OFF, BOTH;

        public boolean entry() {
            return this != OFF;
        }

        public boolean exit() {
            return this != ON;
        }
    }

    /** A block position (feet). */
    public record P(int x, int y, int z) {
        public double dist(P o) {
            double dx = x - o.x, dy = y - o.y, dz = z - o.z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        public double distXZ(P o) {
            double dx = x - o.x, dz = z - o.z;
            return Math.sqrt(dx * dx + dz * dz);
        }

        public String text() {
            return x + " " + y + " " + z;
        }
    }

    /** What a bot may do on a road. On the road the road decides; off it the job's own settings apply. */
    public static final class Flags {
        public boolean allowBreak = false;
        public boolean allowPlace = false;
        public boolean allowFighting = false;
        /** Below this health (half hearts) a bot that may not fight leaves at the next exit. */
        public int leaveBelowHealth = 8;

        public Flags copy() {
            Flags f = new Flags();
            f.allowBreak = allowBreak;
            f.allowPlace = allowPlace;
            f.allowFighting = allowFighting;
            f.leaveBelowHealth = leaveBelowHealth;
            return f;
        }
    }

    public static final class Segment {
        public int width = 3;
        public int headroom = 3;
        public Status status = Status.OPEN;
        public String note = "";
        public SectionType type = SectionType.NORMAL;
        /**
         * No getting on or off along this piece (walled, a bridge, a tunnel). A bot standing on such a piece never
         * gets a goal off the road, whatever the road's class.
         */
        public boolean noAccess;
        /** Damage a bot saw here (a hole in the floor, ...): still usable, but dearer. Empty = none. */
        public String damage = "";

        /** Paints the piece: its type and the rule that comes with it. */
        public void paint(SectionType t) {
            type = t;
            noAccess = t.noAccessByDefault();
        }

        public Segment copy() {
            Segment s = new Segment();
            s.type = type;
            s.width = width;
            s.headroom = headroom;
            s.status = status;
            s.note = note;
            s.noAccess = noAccess;
            s.damage = damage;
            return s;
        }
    }

    public static final class Carriageway {
        /** Unique in the database, e.g. "r-1a2b3c4d/0". */
        public String id;
        /** Travel only from the first vertex to the last (each Autobahn direction). */
        public boolean oneWay;
        public List<P> vertices = new ArrayList<>();
        /** segments.get(i) lies between vertices i and i + 1. */
        public List<Segment> segments = new ArrayList<>();

        /** Keeps one segment per vertex pair (new ones copy their neighbour's cross-section). */
        public void normalize() {
            int want = Math.max(0, vertices.size() - 1);
            while (segments.size() > want) segments.remove(segments.size() - 1);
            while (segments.size() < want) {
                segments.add(segments.isEmpty() ? new Segment() : segments.get(segments.size() - 1).copy());
                segments.get(segments.size() - 1).status = Status.OPEN;
            }
        }

        public Carriageway copy() {
            Carriageway c = new Carriageway();
            c.id = id;
            c.oneWay = oneWay;
            c.vertices.addAll(vertices);
            for (Segment s : segments) c.segments.add(s.copy());
            return c;
        }

        public double length() {
            double l = 0;
            for (int i = 0; i + 1 < vertices.size(); i++) l += vertices.get(i).dist(vertices.get(i + 1));
            return l;
        }
    }

    public static final class AccessPoint {
        public String id;
        public String name = "";
        public String carriageway;
        public int vertex;
        public AccessKind kind = AccessKind.BOTH;
        /** Where a bot leaves the road onto open ground; null = at the vertex itself. */
        public P pos;

        public AccessPoint copy() {
            AccessPoint a = new AccessPoint();
            a.id = id;
            a.name = name;
            a.carriageway = carriageway;
            a.vertex = vertex;
            a.kind = kind;
            a.pos = pos;
            return a;
        }
    }

    public static final class Road {
        public String id;
        public String name;
        public RoadClass roadClass = RoadClass.STRASSE;
        public String dimension = OVERWORLD;
        public Status status = Status.OPEN;
        public Flags flags = new Flags();
        public List<Carriageway> carriageways = new ArrayList<>();
        public List<AccessPoint> access = new ArrayList<>();
        /** Doors on the way (the lower half's block): opened, walked through and closed again. */
        public List<P> doors = new ArrayList<>();
        /** The drawn middle line of a linked Autobahn; its carriageways are made from it. Null = drawn one by one. */
        public Centre centre;
        public long updatedMs;
        /** Edited here and not yet acknowledged by the fleet server. */
        public transient boolean unsynced;

        /** A deep copy. */
        public Road copy() {
            Road r = new Road();
            r.id = id;
            r.name = name;
            r.roadClass = roadClass;
            r.dimension = dimension;
            r.status = status;
            r.flags = flags.copy();
            for (Carriageway c : carriageways) r.carriageways.add(c.copy());
            for (AccessPoint a : access) r.access.add(a.copy());
            r.doors.addAll(doors);
            r.centre = centre == null ? null : centre.copy();
            r.updatedMs = updatedMs;
            r.unsynced = unsynced;
            return r;
        }

        public Carriageway carriageway(String cwId) {
            for (Carriageway c : carriageways) if (c.id.equals(cwId)) return c;
            return null;
        }

        public double length() {
            double l = 0;
            for (Carriageway c : carriageways) l = Math.max(l, c.length());
            return l;
        }
    }

    /** The middle line of an Autobahn whose two directions are drawn as one (see {@link AutobahnBuilder}). */
    public static final class Centre {
        public List<P> vertices = new ArrayList<>();
        /** pieces.get(i) lies between vertices i and i + 1. */
        public List<CentrePiece> pieces = new ArrayList<>();
        public int laneWidth = 3;
        /** Blocks between the two lanes. */
        public int gap = 1;
        /** Bots keep to the left instead of the right. */
        public boolean leftHand;

        public Centre copy() {
            Centre c = new Centre();
            c.vertices.addAll(vertices);
            for (CentrePiece p : pieces) c.pieces.add(p.copy());
            c.laneWidth = laneWidth;
            c.gap = gap;
            c.leftHand = leftHand;
            return c;
        }
    }

    /** One piece of a middle line: its cross-section, or, unlinked, the points of each direction by themselves. */
    public static final class CentrePiece {
        public Segment cross = new Segment();
        public boolean unlinked;
        /** Unlinked only: the points between this piece's ends, each in its own direction of travel. */
        public List<P> forward = new ArrayList<>();
        public List<P> back = new ArrayList<>();
        /** Unlinked only: the pieces of each direction, one more than its points. */
        public List<Segment> forwardSegs = new ArrayList<>();
        public List<Segment> backSegs = new ArrayList<>();

        public CentrePiece copy() {
            CentrePiece p = new CentrePiece();
            for (Segment s : forwardSegs) p.forwardSegs.add(s.copy());
            for (Segment s : backSegs) p.backSegs.add(s.copy());
            p.cross = cross.copy();
            p.unlinked = unlinked;
            p.forward.addAll(forward);
            p.back.addAll(back);
            return p;
        }
    }

    public enum DestinationKind {
        DOOR, CHEST, BED, AREA
    }

    /** A place paths lead to: one block, or (an area) a box. */
    public static final class Destination {
        public String id;
        public String name = "";
        public DestinationKind kind = DestinationKind.CHEST;
        public String dimension = OVERWORLD;
        /** The block, or one corner of the area. */
        public P pos;
        /** An area's other corner; null for a block. */
        public P corner;
        /** The path ends that lead here. */
        public List<Ref> ends = new ArrayList<>();

        /** True when {@code p} is this place: in the area, or within {@code reach} blocks of the block. */
        public boolean covers(P p, double reach) {
            if (pos == null || p == null) return false;
            if (corner == null) return pos.dist(p) <= reach;
            return p.x >= Math.min(pos.x, corner.x) && p.x <= Math.max(pos.x, corner.x)
                    && p.y >= Math.min(pos.y, corner.y) && p.y <= Math.max(pos.y, corner.y)
                    && p.z >= Math.min(pos.z, corner.z) && p.z <= Math.max(pos.z, corner.z);
        }
    }

    /** An at-grade crossing: a bot may turn from any member onto any other. */
    public static final class Junction {
        public String id;
        public String name = "";
        public List<Ref> members = new ArrayList<>();
    }

    /** A place on a carriageway. */
    public record Ref(String carriageway, int vertex) {}

    /** A ramp or connector from one carriageway to another (one-way unless said otherwise). */
    public static final class Link {
        public String id;
        public String name = "";
        public Ref from;
        public Ref to;
        public boolean oneWay = true;
        /** The path between them, without the two end vertices; empty = straight. */
        public List<P> path = new ArrayList<>();
        public int width = 3;
        public Status status = Status.OPEN;
    }

    /** A bot found a segment it could not pass. */
    public static final class Report {
        public String id;
        public String road;
        public String carriageway;
        public int segment;
        public String reason = "";
        public P pos;
        public String bot = "";
        public long timeMs;
        /** "blocked" (the piece is degraded) or "damage" (it stays open, marked damaged). */
        public String kind = KIND_BLOCKED;
    }

    public static final String KIND_BLOCKED = "blocked";
    public static final String KIND_DAMAGE = "damage";

    /** Junction members farther apart than this are a mistake (a vertex moved away): the junction is ignored. */
    public static final double JUNCTION_MAX = 8;

    // ------------------------------------------------------------------ editing vertices

    /**
     * Where a new vertex at {@code p} belongs: between the two vertices of the piece it lies next to, or before the
     * first / after the last vertex when it is beyond an end.
     */
    public static int insertIndex(Carriageway c, P p) {
        int n = c.vertices.size();
        if (n < 2) return n;
        int bestSeg = -1;
        double bestD = Double.MAX_VALUE, bestT = 0;
        for (int i = 0; i + 1 < n; i++) {
            P a = c.vertices.get(i), b = c.vertices.get(i + 1);
            double dx = b.x() - a.x(), dz = b.z() - a.z(), l2 = dx * dx + dz * dz;
            double t = l2 == 0 ? 0 : ((p.x() - a.x()) * dx + (p.z() - a.z()) * dz) / l2;
            double tc = Math.max(0, Math.min(1, t));
            double d = Math.hypot(p.x() - (a.x() + tc * dx), p.z() - (a.z() + tc * dz));
            if (d < bestD - 1e-9) {
                bestD = d;
                bestSeg = i;
                bestT = t;
            }
        }
        if (bestSeg == 0 && bestT < 0) return 0;
        if (bestSeg == n - 2 && bestT > 1) return n;
        return bestSeg + 1;
    }

    /** Inserts a vertex: the piece it splits keeps its cross-section on both sides; access points move along. */
    public static void insertVertex(Road r, Carriageway c, int at, P p) {
        at = Math.max(0, Math.min(at, c.vertices.size()));
        c.vertices.add(at, p);
        if (c.vertices.size() >= 2) {
            int src = Math.max(0, Math.min(at - 1, c.segments.size() - 1));
            Segment s = c.segments.isEmpty() ? new Segment() : c.segments.get(src).copy();
            c.segments.add(Math.min(at, c.segments.size()), s);
        }
        for (AccessPoint a : r.access) if (a.carriageway.equals(c.id) && a.vertex >= at) a.vertex++;
        c.normalize();
    }

    /** Removes a vertex and the piece after it (the last vertex: the piece before it), with its access points. */
    public static void removeVertex(Road r, Carriageway c, int vi) {
        if (vi < 0 || vi >= c.vertices.size()) return;
        c.vertices.remove(vi);
        if (!c.segments.isEmpty()) c.segments.remove(Math.min(vi, c.segments.size() - 1));
        r.access.removeIf(a -> a.carriageway.equals(c.id) && a.vertex == vi);
        for (AccessPoint a : r.access) if (a.carriageway.equals(c.id) && a.vertex > vi) a.vertex--;
        c.normalize();
    }

    /**
     * Straightens small wobbles (a block or two off to the side, as walking makes them): vertices within
     * {@code tolerance} blocks of the line through the corners are put on that line, and points that then add
     * nothing are dropped. Corners, the ends, changes of height and the vertices in {@code keep} (access points,
     * junctions) stay. Returns the index map old → new (-1 = dropped).
     */
    public static int[] straighten(Carriageway c, double tolerance, java.util.Set<Integer> keep) {
        int n = c.vertices.size();
        int[] map = new int[n];
        for (int i = 0; i < n; i++) map[i] = i;
        if (n < 3) return map;
        List<P> v = c.vertices;
        // Corners: Douglas–Peucker in XZ with the tolerance (heights ignored, so steps do not count as corners).
        boolean[] corner = new boolean[n];
        corner[0] = corner[n - 1] = true;
        for (int k : keep) if (k >= 0 && k < n) corner[k] = true;
        // Where a bridge or tunnel begins and ends stays exactly where it was painted.
        for (int i = 1; i < n - 1 && i < c.segments.size(); i++) {
            Segment a = c.segments.get(i - 1), b = c.segments.get(i);
            if (a.type != b.type || a.noAccess != b.noAccess) corner[i] = true;
        }
        java.util.ArrayDeque<int[]> stack = new java.util.ArrayDeque<>();
        int prev = 0;
        for (int i = 1; i < n; i++) if (corner[i]) {
            stack.push(new int[]{prev, i});
            prev = i;
        }
        while (!stack.isEmpty()) {
            int[] span = stack.pop();
            int a = span[0], b = span[1], far = -1;
            double farD = tolerance;
            for (int i = a + 1; i < b; i++) {
                double d = xzDistToLine(v.get(i), v.get(a), v.get(b));
                if (d > farD) {
                    farD = d;
                    far = i;
                }
            }
            if (far >= 0) {
                corner[far] = true;
                stack.push(new int[]{a, far});
                stack.push(new int[]{far, b});
            }
        }
        // Everything between two corners goes onto the line between them (keeping its height).
        List<P> moved = new ArrayList<>(v);
        int a = 0;
        for (int b = 1; b < n; b++) {
            if (!corner[b]) continue;
            P pa = v.get(a), pb = v.get(b);
            double dx = pb.x() - pa.x(), dz = pb.z() - pa.z(), l2 = dx * dx + dz * dz;
            for (int i = a + 1; i < b; i++) {
                P p = v.get(i);
                double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((p.x() - pa.x()) * dx + (p.z() - pa.z()) * dz) / l2));
                moved.set(i, new P((int) Math.round(pa.x() + t * dx), p.y(), (int) Math.round(pa.z() + t * dz)));
            }
            a = b;
        }
        // Drop what is now redundant: on the line and at the same height as both neighbours.
        List<P> out = new ArrayList<>();
        List<Integer> oldIdx = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            boolean must = corner[i] || moved.get(i).y() != moved.get(i - 1).y() || moved.get(i).y() != moved.get(i + 1).y();
            if (!must || (!out.isEmpty() && moved.get(i).equals(out.get(out.size() - 1)))) {
                map[i] = -1;
                continue;
            }
            map[i] = out.size();
            out.add(moved.get(i));
            oldIdx.add(i);
        }
        // Each new piece takes the cross-section of the first old piece it covers; a closed, degraded or
        // no-access old piece anywhere in it carries over.
        List<Segment> segs = new ArrayList<>();
        for (int k = 0; k + 1 < oldIdx.size(); k++) {
            int from = oldIdx.get(k), to = oldIdx.get(k + 1);
            Segment seg = from < c.segments.size() ? c.segments.get(from).copy() : new Segment();
            for (int i = from; i < to && i < c.segments.size(); i++) {
                Segment o = c.segments.get(i);
                if (o.status != Status.OPEN) seg.status = o.status;
                if (o.noAccess) seg.noAccess = true;
                if (o.damage != null && !o.damage.isEmpty()) seg.damage = o.damage;
            }
            segs.add(seg);
        }
        c.vertices = out;
        c.segments = segs;
        c.normalize();
        return map;
    }

    private static double xzDistToLine(P p, P a, P b) {
        double dx = b.x() - a.x(), dz = b.z() - a.z(), l2 = dx * dx + dz * dz;
        if (l2 == 0) return Math.hypot(p.x() - a.x(), p.z() - a.z());
        double t = Math.max(0, Math.min(1, ((p.x() - a.x()) * dx + (p.z() - a.z()) * dz) / l2));
        return Math.hypot(p.x() - (a.x() + t * dx), p.z() - (a.z() + t * dz));
    }

    /** The position of a junction member or link end, or null when it no longer exists. */
    public P posOf(Ref ref) {
        Carriageway c = ref == null ? null : carriageway(ref.carriageway());
        if (c == null || ref.vertex() < 0 || ref.vertex() >= c.vertices.size()) return null;
        return c.vertices.get(ref.vertex());
    }

    /** True when the junction's members lie close together (see {@link #JUNCTION_MAX}). */
    public boolean junctionSound(Junction j) {
        for (Ref a : j.members) {
            for (Ref b : j.members) {
                P pa = posOf(a), pb = posOf(b);
                if (pa != null && pb != null && pa.dist(pb) > JUNCTION_MAX) return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ lookups

    public Road road(String id) {
        for (Road r : roads) if (r.id.equals(id)) return r;
        return null;
    }

    public Road roadByName(String name) {
        for (Road r : roads) if (r.name.equalsIgnoreCase(name)) return r;
        return null;
    }

    public Road roadOf(String carriagewayId) {
        for (Road r : roads) if (r.carriageway(carriagewayId) != null) return r;
        return null;
    }

    public Carriageway carriageway(String id) {
        Road r = roadOf(id);
        return r == null ? null : r.carriageway(id);
    }

    /** The next free name of a class: A1, A2, ... */
    public String nextName(RoadClass c) {
        for (int i = 1; ; i++) {
            String n = c.prefix + i;
            if (roadByName(n) == null) return n;
        }
    }

    /** A new road with fresh ids, one carriageway (two for an Autobahn), not yet added. */
    public static Road newRoad(String name, RoadClass c) {
        Road r = new Road();
        r.id = newId("r");
        r.name = name;
        r.roadClass = c;
        r.flags = c.defaultFlags();
        int n = c == RoadClass.AUTOBAHN ? 2 : 1;
        for (int i = 0; i < n; i++) {
            Carriageway cw = new Carriageway();
            cw.id = r.id + "/" + i;
            cw.oneWay = c == RoadClass.AUTOBAHN;
            r.carriageways.add(cw);
        }
        r.updatedMs = System.currentTimeMillis();
        return r;
    }

    public static String newId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Replaces (by id) or adds a road. */
    public void upsert(Road r) {
        for (int i = 0; i < roads.size(); i++) {
            if (roads.get(i).id.equals(r.id)) {
                roads.set(i, r);
                return;
            }
        }
        roads.add(r);
    }

    public boolean removeRoad(String id) {
        Road r = road(id);
        if (r == null) return false;
        roads.remove(r);
        java.util.Set<String> cws = new java.util.HashSet<>();
        for (Carriageway c : r.carriageways) cws.add(c.id);
        for (Junction j : junctions) j.members.removeIf(m -> cws.contains(m.carriageway()));
        junctions.removeIf(j -> j.members.size() < 2);
        links.removeIf(l -> cws.contains(l.from.carriageway()) || cws.contains(l.to.carriageway()));
        reports.removeIf(rep -> id.equals(rep.road));
        for (Destination d : destinations) d.ends.removeIf(e -> e.carriageway().startsWith(id + "/"));
        return true;
    }

    /** Fixes what an old or hand-edited file may lack (null lists, segment counts). */
    public RoadDb normalize() {
        if (roads == null) roads = new ArrayList<>();
        if (junctions == null) junctions = new ArrayList<>();
        if (links == null) links = new ArrayList<>();
        if (reports == null) reports = new ArrayList<>();
        if (destinations == null) destinations = new ArrayList<>();
        boolean old = schema < 2;   // before section types: a closed-off piece does not say what it is
        schema = SCHEMA;
        for (Road r : roads) {
            if (r.flags == null) r.flags = r.roadClass == null ? new Flags() : r.roadClass.defaultFlags();
            if (r.roadClass == null) r.roadClass = RoadClass.STRASSE;
            if (r.status == null) r.status = Status.OPEN;
            if (r.dimension == null || r.dimension.isBlank()) r.dimension = OVERWORLD;
            if (r.carriageways == null) r.carriageways = new ArrayList<>();
            if (r.access == null) r.access = new ArrayList<>();
            if (r.doors == null) r.doors = new ArrayList<>();
            for (Carriageway c : r.carriageways) {
                if (c.vertices == null) c.vertices = new ArrayList<>();
                if (c.segments == null) c.segments = new ArrayList<>();
                for (Segment s : c.segments) {
                    if (s.status == null) s.status = Status.OPEN;
                    if (s.damage == null) s.damage = "";
                    if (s.type == null || old && s.noAccess) s.type = s.noAccess ? SectionType.WALLED : SectionType.NORMAL;
                    if (s.note == null) s.note = "";
                }
                c.normalize();
            }
            r.access.removeIf(a -> a.carriageway == null || r.carriageway(a.carriageway) == null);
            for (AccessPoint a : r.access) {
                if (a.kind == null) a.kind = AccessKind.BOTH;
                Carriageway c = r.carriageway(a.carriageway);
                a.vertex = Math.max(0, Math.min(Math.max(0, c.vertices.size() - 1), a.vertex));
            }
        }
        normalizeParts();
        // The same crossing joined twice: keep the first.
        Set<Set<Ref>> seen = new HashSet<>();
        junctions.removeIf(j -> !seen.add(new HashSet<>(j.members)));
        // A junction whose members drifted apart (a vertex moved or the road re-recorded) is not a crossing.
        junctions.removeIf(j -> !junctionSound(j));
        return this;
    }

    /** What junctions, links, destinations and reports may lack. */
    public void normalizeParts() {
        for (Junction j : junctions) if (j.members == null) j.members = new ArrayList<>();
        for (Report rep : reports) if (rep.kind == null) rep.kind = KIND_BLOCKED;
        for (Link l : links) {
            if (l.path == null) l.path = new ArrayList<>();
            if (l.status == null) l.status = Status.OPEN;
        }
        links.removeIf(l -> l.from == null || l.to == null);
        for (Destination d : destinations) {
            if (d.ends == null) d.ends = new ArrayList<>();
            if (d.kind == null) d.kind = DestinationKind.CHEST;
            if (d.dimension == null || d.dimension.isBlank()) d.dimension = OVERWORLD;
        }
        destinations.removeIf(d -> d.id == null || d.pos == null);
    }

    // ------------------------------------------------------------------ JSON

    public String toJson() {
        return GSON.toJson(this);
    }

    public JsonObject toJsonObject() {
        return GSON.toJsonTree(this).getAsJsonObject();
    }

    public static RoadDb fromJson(String json) {
        if (json == null || json.isBlank()) return new RoadDb();
        RoadDb db = GSON.fromJson(json, RoadDb.class);
        return db == null ? new RoadDb() : db.normalize();
    }

    public static RoadDb fromJson(JsonObject json) {
        if (json == null) return new RoadDb();
        RoadDb db = GSON.fromJson(json, RoadDb.class);
        return db == null ? new RoadDb() : db.normalize();
    }

    public static Road roadFromJson(JsonObject json) {
        Road r = GSON.fromJson(json, Road.class);
        RoadDb tmp = new RoadDb();
        tmp.roads.add(r);
        tmp.normalize();
        return r;
    }

    public static JsonObject roadToJson(Road r) {
        return GSON.toJsonTree(r).getAsJsonObject();
    }

    public static Junction junctionFromJson(JsonObject json) {
        return GSON.fromJson(json, Junction.class);
    }

    public static Link linkFromJson(JsonObject json) {
        return GSON.fromJson(json, Link.class);
    }

    public static Report reportFromJson(JsonObject json) {
        return GSON.fromJson(json, Report.class);
    }

    public static JsonObject toJsonObject(Object o) {
        return GSON.toJsonTree(o).getAsJsonObject();
    }

    /** A copy that shares its parts with this one: replace parts in it, never change them. */
    public RoadDb shallowCopy() {
        RoadDb c = new RoadDb();
        c.revision = revision;
        c.roads = new ArrayList<>(roads);
        c.junctions = new ArrayList<>(junctions);
        c.links = new ArrayList<>(links);
        c.destinations = new ArrayList<>(destinations);
        c.reports = new ArrayList<>(reports);
        return c;
    }

    public static Destination destinationFromJson(JsonObject json) {
        return GSON.fromJson(json, Destination.class);
    }

    public Destination destination(String id) {
        for (Destination d : destinations) if (d.id.equals(id)) return d;
        return null;
    }

    public RoadDb copy() {
        RoadDb c = fromJson(toJson());
        for (Road r : roads) if (r.unsynced) {
            Road cr = c.road(r.id);
            if (cr != null) cr.unsynced = true;
        }
        return c;
    }

    public static JsonObject parse(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    public static String classLabel(RoadClass c) {
        return c.label.toLowerCase(Locale.ROOT);
    }
}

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
    public static final int SCHEMA = 1;
    public static final String OVERWORLD = "minecraft:overworld";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public int schema = SCHEMA;
    /** Raised by every change; the fleet server's revision wins. */
    public long revision;
    public List<Road> roads = new ArrayList<>();
    public List<Junction> junctions = new ArrayList<>();
    public List<Link> links = new ArrayList<>();
    /** Damage reports from bots (a blocked segment), cleared in the editor. */
    public List<Report> reports = new ArrayList<>();

    // ------------------------------------------------------------------ the parts

    public enum RoadClass {
        AUTOBAHN("A", 0.55, "Autobahn"),
        BUNDESSTRASSE("B", 0.70, "Bundesstrasse"),
        STRASSE("S", 0.85, "Strasse");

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
            f.allowFighting = this == STRASSE;
            return f;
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

        public Segment copy() {
            Segment s = new Segment();
            s.width = width;
            s.headroom = headroom;
            s.status = status;
            s.note = note;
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
        public long updatedMs;
        /** Edited here and not yet acknowledged by the fleet server. */
        public transient boolean unsynced;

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
        return true;
    }

    /** Fixes what an old or hand-edited file may lack (null lists, segment counts). */
    public RoadDb normalize() {
        if (roads == null) roads = new ArrayList<>();
        if (junctions == null) junctions = new ArrayList<>();
        if (links == null) links = new ArrayList<>();
        if (reports == null) reports = new ArrayList<>();
        for (Road r : roads) {
            if (r.flags == null) r.flags = r.roadClass == null ? new Flags() : r.roadClass.defaultFlags();
            if (r.roadClass == null) r.roadClass = RoadClass.STRASSE;
            if (r.status == null) r.status = Status.OPEN;
            if (r.dimension == null || r.dimension.isBlank()) r.dimension = OVERWORLD;
            if (r.carriageways == null) r.carriageways = new ArrayList<>();
            if (r.access == null) r.access = new ArrayList<>();
            for (Carriageway c : r.carriageways) {
                if (c.vertices == null) c.vertices = new ArrayList<>();
                if (c.segments == null) c.segments = new ArrayList<>();
                for (Segment s : c.segments) if (s.status == null) s.status = Status.OPEN;
                c.normalize();
            }
            r.access.removeIf(a -> a.carriageway == null || r.carriageway(a.carriageway) == null);
            for (AccessPoint a : r.access) {
                if (a.kind == null) a.kind = AccessKind.BOTH;
                Carriageway c = r.carriageway(a.carriageway);
                a.vertex = Math.max(0, Math.min(Math.max(0, c.vertices.size() - 1), a.vertex));
            }
        }
        for (Junction j : junctions) if (j.members == null) j.members = new ArrayList<>();
        // The same crossing joined twice: keep the first.
        Set<Set<Ref>> seen = new HashSet<>();
        junctions.removeIf(j -> !seen.add(new HashSet<>(j.members)));
        for (Link l : links) {
            if (l.path == null) l.path = new ArrayList<>();
            if (l.status == null) l.status = Status.OPEN;
        }
        links.removeIf(l -> l.from == null || l.to == null);
        return this;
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

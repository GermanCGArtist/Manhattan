package dev.harlem;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.route.HarlemRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Harlem, the road engine: the road database (the fleet server's copy wins; a local cache
 * {@code config/harlem-roads.json} keeps it for solo play), the router built from it, and the sync with the fleet
 * server. Edits made without a server stay local, flagged unsynced, and go up on the next connect.
 *
 * <p>Thread use: everything runs on the client thread (fleet messages are handled there too).
 */
public final class Harlem {
    private static final Logger LOGGER = LoggerFactory.getLogger("Harlem");

    /** What the fleet client offers Harlem; null without a fleet. */
    public interface Uplink {
        boolean connected();

        void send(String type, JsonObject body);
    }

    public static final String OP_UPSERT_ROAD = "upsert_road";
    public static final String OP_DELETE_ROAD = "delete_road";
    public static final String OP_UPSERT_JUNCTION = "upsert_junction";
    public static final String OP_DELETE_JUNCTION = "delete_junction";
    public static final String OP_UPSERT_LINK = "upsert_link";
    public static final String OP_DELETE_LINK = "delete_link";
    public static final String OP_CLEAR_REPORT = "clear_report";

    private static volatile RoadDb db = new RoadDb();
    private static volatile HarlemRouter router;
    private static long version;
    private static long routerVersion = -1;
    private static HarlemConfig config = new HarlemConfig();
    private static Path cacheFile;
    private static volatile Uplink uplink;
    /** Roads and other objects deleted while offline: deleted on the server on the next connect. */
    private static final Set<String> pendingDeletes = new LinkedHashSet<>();
    private static final List<JsonObject> pendingReports = new ArrayList<>();
    /** Junction and link edits made offline ({"op", "data"}), sent on the next connect. */
    private static final List<JsonObject> pendingOps = new ArrayList<>();
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private static boolean serverKnown;

    private Harlem() {}

    /** Loads the settings and the cached database. */
    public static synchronized void init(Path configDir) {
        config = HarlemConfig.load(configDir.resolve("harlem.json"));
        HarlemTimings.load(configDir.resolve("harlem-timings.json"));
        cacheFile = configDir.resolve("harlem-roads.json");
        try {
            if (Files.exists(cacheFile)) {
                RoadDb loaded = RoadDb.fromJson(Files.readString(cacheFile, StandardCharsets.UTF_8));
                JsonObject raw = RoadDb.parse(Files.readString(cacheFile, StandardCharsets.UTF_8));
                if (raw.has("unsynced") && raw.get("unsynced").isJsonArray()) {
                    for (JsonElement e : raw.getAsJsonArray("unsynced")) {
                        Road r = loaded.road(e.getAsString());
                        if (r != null) r.unsynced = true;
                    }
                }
                if (raw.has("pendingDeletes") && raw.get("pendingDeletes").isJsonArray()) {
                    for (JsonElement e : raw.getAsJsonArray("pendingDeletes")) pendingDeletes.add(e.getAsString());
                }
                if (raw.has("pendingOps") && raw.get("pendingOps").isJsonArray()) {
                    for (JsonElement e : raw.getAsJsonArray("pendingOps")) pendingOps.add(e.getAsJsonObject());
                }
                db = loaded;
            }
        } catch (Exception e) {
            LOGGER.warn("[Harlem] could not read {}: {}", cacheFile, e.toString());
        }
        version++;
    }

    public static HarlemConfig config() {
        return config;
    }

    /** The current database (do not change it; use {@link #edit}). */
    public static RoadDb db() {
        return db;
    }

    /** The router for the current database (rebuilt after every change). */
    public static synchronized HarlemRouter router() {
        if (router == null || routerVersion != version) {
            router = new HarlemRouter(db);
            routerVersion = version;
        }
        return router;
    }

    public static void onChange(Runnable r) {
        listeners.add(r);
    }

    private static void changed() {
        version++;
        saveCache();
        for (Runnable r : listeners) {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ edits (the editor, the recorder)

    /** Changes one road (or adds it): marks it unsynced and sends it to the server when connected. */
    public static synchronized void putRoad(Road road) {
        road.updatedMs = System.currentTimeMillis();
        road.unsynced = true;
        RoadDb next = db.copy();
        Road old = next.road(road.id);
        List<JsonObject> follow = old == null ? List.of() : remapRefs(next, old, road);
        next.upsert(road);
        next.revision++;
        next.normalize();
        Road stored = next.road(road.id);
        if (stored != null) stored.unsynced = true;
        db = next;
        pendingDeletes.remove(road.id);
        changed();
        sendEdit(OP_UPSERT_ROAD, RoadDb.roadToJson(road));
        for (JsonObject op : follow) {
            if (!sendEdit(op.get("op").getAsString(), op.getAsJsonObject("data"))) pendingOps.add(op);
        }
        if (!follow.isEmpty()) saveCache();
    }

    /**
     * The road's vertices changed (inserted, deleted, re-recorded, straightened): junctions and links still point
     * at vertex numbers, so they follow their vertex by position (the same block, else the nearest vertex within
     * 4 blocks). A junction or link whose vertex is gone loses that end. Returns the junction and link edits to send.
     */
    static List<JsonObject> remapRefs(RoadDb next, Road old, Road now) {
        List<JsonObject> ops = new ArrayList<>();
        java.util.Map<String, int[]> maps = new java.util.HashMap<>();
        for (RoadDb.Carriageway oc : old.carriageways) {
            RoadDb.Carriageway nc = now.carriageway(oc.id);
            if (nc == null || nc.vertices.equals(oc.vertices)) continue;
            int[] m = new int[oc.vertices.size()];
            for (int i = 0; i < m.length; i++) m[i] = follow(nc.vertices, i, oc.vertices.get(i));
            maps.put(oc.id, m);
            HarlemTimings.forget(oc.id);   // piece numbers changed: the old times no longer fit
        }
        if (maps.isEmpty()) return ops;
        for (RoadDb.Junction j : new ArrayList<>(next.junctions)) {
            boolean changed = false;
            List<RoadDb.Ref> members = new ArrayList<>();
            for (RoadDb.Ref r : j.members) {
                int[] m = maps.get(r.carriageway());
                if (m == null) {
                    members.add(r);
                    continue;
                }
                int to = r.vertex() < m.length ? m[r.vertex()] : -1;
                changed |= to != r.vertex();
                if (to >= 0) members.add(new RoadDb.Ref(r.carriageway(), to));
            }
            if (!changed) continue;
            JsonObject op = new JsonObject();
            if (members.size() < 2) {
                next.junctions.remove(j);
                JsonObject body = new JsonObject();
                body.addProperty("id", j.id);
                op.addProperty("op", OP_DELETE_JUNCTION);
                op.add("data", body);
            } else {
                j.members = members;
                op.addProperty("op", OP_UPSERT_JUNCTION);
                op.add("data", RoadDb.toJsonObject(j));
            }
            ops.add(op);
        }
        for (RoadDb.Link l : new ArrayList<>(next.links)) {
            RoadDb.Ref from = remapRef(maps, l.from), to = remapRef(maps, l.to);
            if (from == l.from && to == l.to) continue;
            JsonObject op = new JsonObject();
            if (from == null || to == null) {
                next.links.remove(l);
                JsonObject body = new JsonObject();
                body.addProperty("id", l.id);
                op.addProperty("op", OP_DELETE_LINK);
                op.add("data", body);
            } else {
                l.from = from;
                l.to = to;
                op.addProperty("op", OP_UPSERT_LINK);
                op.add("data", RoadDb.toJsonObject(l));
            }
            ops.add(op);
        }
        return ops;
    }

    /** The same ref if its carriageway did not change; the moved ref; or null when its vertex is gone. */
    private static RoadDb.Ref remapRef(java.util.Map<String, int[]> maps, RoadDb.Ref r) {
        int[] m = r == null ? null : maps.get(r.carriageway());
        if (m == null) return r;
        int to = r.vertex() < m.length ? m[r.vertex()] : -1;
        if (to == r.vertex()) return r;
        return to < 0 ? null : new RoadDb.Ref(r.carriageway(), to);
    }

    /** Where old vertex {@code idx} at {@code pos} went: same block (nearest index first), else within 4 blocks. */
    static int follow(List<RoadDb.P> now, int idx, RoadDb.P pos) {
        if (idx < now.size() && now.get(idx).equals(pos)) return idx;
        int best = -1;
        for (int i = 0; i < now.size(); i++) {
            if (now.get(i).equals(pos) && (best < 0 || Math.abs(i - idx) < Math.abs(best - idx))) best = i;
        }
        if (best >= 0) return best;
        double bestD = 4.01;
        for (int i = 0; i < now.size(); i++) {
            double d = now.get(i).dist(pos);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    public static synchronized void deleteRoad(String roadId) {
        RoadDb next = db.copy();
        if (!next.removeRoad(roadId)) return;
        next.revision++;
        db = next;
        JsonObject body = new JsonObject();
        body.addProperty("id", roadId);
        if (!sendEdit(OP_DELETE_ROAD, body)) pendingDeletes.add(roadId);
        changed();
    }

    /** Any other change (junctions, links): {@code change} runs on a copy, which then becomes the database. */
    public static synchronized void edit(Consumer<RoadDb> change, String op, JsonObject body) {
        RoadDb next = db.copy();
        change.accept(next);
        next.revision++;
        next.normalize();
        db = next;
        changed();
        if (op != null && !sendEdit(op, body)) {
            JsonObject pending = new JsonObject();
            pending.addProperty("op", op);
            pending.add("data", body);
            pendingOps.add(pending);
            saveCache();
        }
    }

    /** A bot could not pass a piece of road: degraded here at once, and reported to the server. */
    public static synchronized void report(RoadDb.Report rep) {
        RoadDb next = db.copy();
        Road r = next.road(rep.road);
        if (r != null) {
            RoadDb.Carriageway c = r.carriageway(rep.carriageway);
            if (c != null && rep.segment >= 0 && rep.segment < c.segments.size()) {
                if (RoadDb.KIND_DAMAGE.equals(rep.kind)) {
                    c.segments.get(rep.segment).damage = rep.reason;   // still open, just dearer
                } else {
                    c.segments.get(rep.segment).status = RoadDb.Status.DEGRADED;
                    c.segments.get(rep.segment).note = rep.reason;
                }
            }
        }
        next.reports.add(rep);
        while (next.reports.size() > 200) next.reports.remove(0);
        db = next;
        changed();
        JsonObject body = RoadDb.toJsonObject(rep);
        Uplink u = uplink;
        if (u != null && u.connected()) {
            u.send(dev.manhattan.fleet.wire.FleetWire.ROAD_REPORT, body);
        } else {
            pendingReports.add(body);
        }
    }

    private static boolean sendEdit(String op, JsonObject payload) {
        Uplink u = uplink;
        if (u == null || !u.connected()) return false;
        JsonObject body = new JsonObject();
        body.addProperty("op", op);
        body.add("data", payload);
        u.send(dev.manhattan.fleet.wire.FleetWire.ROAD_EDIT, body);
        return true;
    }

    // ------------------------------------------------------------------ fleet sync

    public static void setUplink(Uplink u) {
        uplink = u;
    }

    /** Connected (welcome): send what was changed offline. The server answers with a road sync. */
    public static synchronized void onConnected() {
        Uplink u = uplink;
        if (u == null) return;
        for (String id : new ArrayList<>(pendingDeletes)) {
            JsonObject body = new JsonObject();
            body.addProperty("id", id);
            if (sendEdit(OP_DELETE_ROAD, body)) pendingDeletes.remove(id);
        }
        for (Road r : db.roads) if (r.unsynced) sendEdit(OP_UPSERT_ROAD, RoadDb.roadToJson(r));
        for (JsonObject op : pendingOps) sendEdit(op.get("op").getAsString(), op.getAsJsonObject("data"));
        pendingOps.clear();
        for (JsonObject rep : pendingReports) u.send(dev.manhattan.fleet.wire.FleetWire.ROAD_REPORT, rep);
        pendingReports.clear();
    }

    /**
     * The server's database. It wins, except for roads edited here that the server does not have yet (or has
     * in an older state): those stay, still unsynced, until the server's copy catches up.
     */
    public static synchronized void applyServerSync(JsonObject body) {
        if (body == null || !body.has("db")) return;
        RoadDb server = RoadDb.fromJson(body.getAsJsonObject("db"));
        for (Road local : db.roads) {
            if (!local.unsynced) continue;
            Road theirs = server.road(local.id);
            if (theirs == null || theirs.updatedMs < local.updatedMs) {
                if (pendingDeletes.contains(local.id)) continue;
                Road keep = RoadDb.roadFromJson(RoadDb.roadToJson(local));
                keep.unsynced = true;
                server.upsert(keep);
            }
        }
        for (String id : pendingDeletes) server.removeRoad(id);
        serverKnown = true;
        db = server.normalize();
        changed();
    }

    public static boolean serverKnown() {
        return serverKnown;
    }

    public static boolean hasUnsynced() {
        for (Road r : db.roads) if (r.unsynced) return true;
        return !pendingDeletes.isEmpty() || !pendingReports.isEmpty() || !pendingOps.isEmpty();
    }

    private static void saveCache() {
        if (cacheFile == null) return;
        try {
            JsonObject o = db.toJsonObject();
            JsonArray uns = new JsonArray();
            for (Road r : db.roads) if (r.unsynced) uns.add(r.id);
            o.add("unsynced", uns);
            JsonArray dels = new JsonArray();
            for (String id : pendingDeletes) dels.add(id);
            o.add("pendingDeletes", dels);
            JsonArray ops = new JsonArray();
            for (JsonObject op : pendingOps) ops.add(op);
            o.add("pendingOps", ops);
            Files.createDirectories(cacheFile.getParent());
            Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOGGER.warn("[Harlem] could not write {}: {}", cacheFile, e.toString());
        }
    }

    /** For tests: start from this database without files (nothing is written to the cache). */
    public static synchronized void resetForTest(RoadDb fresh) {
        db = fresh;
        cacheFile = null;
        pendingDeletes.clear();
        pendingReports.clear();
        pendingOps.clear();
        serverKnown = false;
        version++;
    }
}

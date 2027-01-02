package dev.manhattan.fleet.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.wire.FleetWire;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The fleet's copy of the Harlem road database (Manhattan's road engine). The server does not route; it keeps the
 * document, applies edits and damage reports, raises the revision and hands the whole document to every bot.
 *
 * <p>The document is Manhattan's {@code dev.harlem.model.RoadDb} as JSON: {@code roads}, {@code junctions},
 * {@code links}, {@code reports}, each an array of objects with an {@code id}. It is stored in
 * {@code <world>/data/manhattan-roads.json} like the fleet state: written atomically by a background thread, the
 * previous good file kept as {@code .bak}, an unreadable file moved aside to {@code .corrupt-<time>}.
 *
 * <p>Conflicts: an upsert of a road older ({@code updatedMs}) than the server's copy is ignored, so the server wins.
 */
public final class RoadCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger("ManhattanFleetServer");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static final String OP_UPSERT_ROAD = "upsert_road";
    public static final String OP_DELETE_ROAD = "delete_road";
    public static final String OP_UPSERT_JUNCTION = "upsert_junction";
    public static final String OP_DELETE_JUNCTION = "delete_junction";
    public static final String OP_UPSERT_LINK = "upsert_link";
    public static final String OP_DELETE_LINK = "delete_link";
    public static final String OP_CLEAR_REPORT = "clear_report";
    public static final String OP_UPSERT_DESTINATION = "upsert_destination";
    public static final String OP_DELETE_DESTINATION = "delete_destination";
    /** Opens or closes a road or one piece of it, without touching what is drawn: {"id", "carriageway", "segment", "status"}. */
    public static final String OP_SET_STATUS = "set_status";
    /** A finished drawing, all of it at once; see {@link #publish}. */
    public static final String OP_PUBLISH = "publish";

    private static final String[] ARRAYS = {"roads", "junctions", "links", "destinations", "reports"};
    /** Changes kept for peers that missed some. */
    private static final int HISTORY = 64;

    private final java.util.ArrayDeque<JsonObject> history = new java.util.ArrayDeque<>();
    /** What the running change touched: array name to ids, and single pieces. */
    private final java.util.Map<String, java.util.Set<String>> touched = new java.util.TreeMap<>();
    private final JsonArray touchedSegments = new JsonArray();
    private JsonObject oldSync;
    private long oldSyncRevision = -1;

    private JsonObject db = empty();
    private Path file;
    private ExecutorService writer;

    private static JsonObject empty() {
        JsonObject o = new JsonObject();
        o.addProperty("schema", 2);
        o.addProperty("revision", 0L);
        o.add("roads", new JsonArray());
        o.add("junctions", new JsonArray());
        o.add("links", new JsonArray());
        o.add("destinations", new JsonArray());
        o.add("reports", new JsonArray());
        return o;
    }

    // ------------------------------------------------------------------ persistence

    /** Loads {@code file} (or its {@code .bak}); without a usable file the database starts empty. */
    public synchronized String load(Path file) {
        this.file = file;
        if (writer == null) {
            writer = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "manhattan-roads-writer");
                t.setDaemon(true);
                return t;
            });
        }
        for (Path p : new Path[]{file, bak()}) {
            if (!Files.exists(p)) continue;
            try {
                JsonObject o = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
                if (schemaOf(o) < 2) keepOld(p);
                db = normalize(o);
                return "Roads loaded from " + p.getFileName() + " (" + array("roads").size() + " roads, revision " + revision() + ")";
            } catch (Exception e) {
                Path aside = moveAside(p);
                LOG.error("[Fleet] Road database {} is unreadable ({}); moved to {}", p, e.toString(), aside.getFileName());
            }
        }
        db = empty();
        return "No road database yet";
    }

    private Path bak() {
        return file.resolveSibling(file.getFileName() + ".bak");
    }

    private static int schemaOf(JsonObject o) {
        return o.has("schema") ? o.get("schema").getAsInt() : 1;
    }

    /** The file as it was before schema 2, once. */
    private void keepOld(Path p) {
        Path copy = file.resolveSibling(file.getFileName() + ".schema1");
        try {
            if (!Files.exists(copy)) Files.copy(p, copy);
        } catch (IOException e) {
            LOG.warn("[Fleet] Could not keep a copy of the old road database: {}", e.toString());
        }
    }

    private static Path moveAside(Path p) {
        Path aside = p.resolveSibling(p.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.move(p, aside);
            return aside;
        } catch (IOException e) {
            return p;
        }
    }

    private void saveAsync() {
        if (file == null || writer == null) return;
        String json = GSON.toJson(db);
        Path target = file;
        writer.execute(() -> {
            try {
                Files.createDirectories(target.getParent());
                if (Files.exists(target)) Files.copy(target, bak(), StandardCopyOption.REPLACE_EXISTING);
                Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                LOG.error("[Fleet] Could not write {}: {}", target, e.toString());
            }
        });
    }

    /** Waits for pending writes (server stop, tests). */
    public synchronized void close() {
        if (writer == null) return;
        writer.shutdown();
        try {
            writer.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writer = null;
    }

    // ------------------------------------------------------------------ the document

    public synchronized long revision() {
        return db.has("revision") ? db.get("revision").getAsLong() : 0L;
    }

    /** The {@link FleetWire#ROAD_SYNC} body: {"revision", "db"}. */
    public synchronized JsonObject syncBody() {
        JsonObject o = new JsonObject();
        o.addProperty("revision", revision());
        o.add("db", db.deepCopy());
        return o;
    }

    /** {@link #syncBody} for peers that know only schema 1: without paths and destinations. */
    public synchronized JsonObject oldSyncBody() {
        if (oldSync != null && oldSyncRevision == revision()) return oldSync;
        JsonObject body = syncBody();
        JsonObject d = body.getAsJsonObject("db");
        d.addProperty("schema", 1);
        d.remove("destinations");
        java.util.Set<String> gone = new java.util.HashSet<>();
        JsonArray kept = new JsonArray();
        for (JsonElement e : d.getAsJsonArray("roads")) {
            JsonObject road = e.getAsJsonObject();
            if (road.has("roadClass") && "PATH".equals(road.get("roadClass").getAsString())) gone.add(id(road));
            else kept.add(road);
        }
        d.add("roads", kept);
        JsonArray junctions = new JsonArray();
        for (JsonElement e : d.getAsJsonArray("junctions")) {
            JsonObject j = e.getAsJsonObject();
            JsonArray members = new JsonArray();
            if (j.has("members")) for (JsonElement m : j.getAsJsonArray("members")) if (!gone.contains(roadIdOf(m.getAsJsonObject()))) members.add(m);
            j.add("members", members);
            if (members.size() >= 2) junctions.add(j);
        }
        d.add("junctions", junctions);
        JsonArray links = new JsonArray();
        for (JsonElement e : d.getAsJsonArray("links")) {
            JsonObject l = e.getAsJsonObject();
            boolean path = false;
            for (String end : new String[]{"from", "to"}) if (l.has(end) && l.get(end).isJsonObject()) path |= gone.contains(roadIdOf(l.getAsJsonObject(end)));
            if (!path) links.add(l);
        }
        d.add("links", links);
        oldSync = body;
        oldSyncRevision = revision();
        return body;
    }

    private static String roadIdOf(JsonObject ref) {
        String cw = ref.has("carriageway") ? ref.get("carriageway").getAsString() : "";
        int slash = cw.lastIndexOf('/');
        return slash < 0 ? cw : cw.substring(0, slash);
    }

    /** The change made last, as a {@link FleetWire#ROAD_DELTA} body. */
    public synchronized JsonObject lastDelta() {
        return history.peekLast();
    }

    public synchronized JsonObject revisionBody() {
        JsonObject o = new JsonObject();
        o.addProperty("revision", revision());
        return o;
    }

    /** The changes after revision {@code have}, oldest first (empty: nothing new), or null when only a full sync will do. */
    public synchronized java.util.List<JsonObject> since(long have) {
        if (have == revision()) return java.util.List.of();
        java.util.List<JsonObject> out = new java.util.ArrayList<>();
        for (JsonObject d : history) if (d.get("from").getAsLong() >= have) out.add(d);
        return out.isEmpty() || out.get(0).get("from").getAsLong() != have ? null : out;
    }

    private void touch(String array, String id) {
        touched.computeIfAbsent(array, k -> new java.util.LinkedHashSet<>()).add(id);
    }

    private JsonArray array(String name) {
        if (!db.has(name) || !db.get(name).isJsonArray()) db.add(name, new JsonArray());
        return db.getAsJsonArray(name);
    }

    private static JsonObject normalize(JsonObject o) {
        JsonObject base = empty();
        for (var e : o.entrySet()) base.add(e.getKey(), e.getValue());
        for (String name : ARRAYS) {
            if (!base.get(name).isJsonArray()) base.add(name, new JsonArray());
        }
        if (schemaOf(o) < 2) {
            for (JsonElement e : base.getAsJsonArray("roads")) eachSegment(e.getAsJsonObject(), (cw, i, seg) -> {
                if (seg.has("noAccess") && seg.get("noAccess").getAsBoolean() && !seg.has("type")) seg.addProperty("type", "WALLED");
            });
            base.addProperty("schema", 2);
        }
        base.remove("unsynced");
        base.remove("pendingDeletes");
        base.remove("pendingOps");
        return base;
    }

    private static String id(JsonElement e) {
        return e != null && e.isJsonObject() && e.getAsJsonObject().has("id") ? e.getAsJsonObject().get("id").getAsString() : null;
    }

    private static int indexOf(JsonArray arr, String id) {
        for (int i = 0; i < arr.size(); i++) if (id.equals(id(arr.get(i)))) return i;
        return -1;
    }

    private interface SegmentVisitor {
        void visit(JsonObject carriageway, int index, JsonObject segment);
    }

    private static void eachSegment(JsonObject road, SegmentVisitor v) {
        if (!road.has("carriageways") || !road.get("carriageways").isJsonArray()) return;
        for (JsonElement c : road.getAsJsonArray("carriageways")) {
            JsonObject cw = c.getAsJsonObject();
            if (!cw.has("segments") || !cw.get("segments").isJsonArray()) continue;
            JsonArray segs = cw.getAsJsonArray("segments");
            for (int i = 0; i < segs.size(); i++) v.visit(cw, i, segs.get(i).getAsJsonObject());
        }
    }

    private void bump() {
        JsonObject delta = new JsonObject();
        delta.addProperty("from", revision());
        delta.addProperty("revision", revision() + 1);
        JsonObject set = new JsonObject(), removed = new JsonObject();
        for (var e : touched.entrySet()) {
            JsonArray now = new JsonArray(), gone = new JsonArray();
            JsonArray arr = array(e.getKey());
            for (String id : e.getValue()) {
                int i = indexOf(arr, id);
                if (i >= 0) now.add(arr.get(i).deepCopy());
                else gone.add(id);
            }
            if (!now.isEmpty()) set.add(e.getKey(), now);
            if (!gone.isEmpty()) removed.add(e.getKey(), gone);
        }
        delta.add("set", set);
        delta.add("removed", removed);
        delta.add("segments", touchedSegments.deepCopy());
        touched.clear();
        while (!touchedSegments.isEmpty()) touchedSegments.remove(0);
        history.add(delta);
        while (history.size() > HISTORY) history.remove();
        db.addProperty("revision", revision() + 1);
        saveAsync();
    }

    /**
     * Applies one {@link FleetWire#ROAD_EDIT}. Returns true when the database changed (then broadcast a sync).
     */
    public synchronized boolean applyEdit(JsonObject body) {
        if (body == null || !body.has("op")) return false;
        String op = body.get("op").getAsString();
        JsonObject data = body.has("data") && body.get("data").isJsonObject() ? body.getAsJsonObject("data") : new JsonObject();
        String id = id(data);
        if (id == null || id.isBlank()) return false;
        boolean changed = switch (op) {
            case OP_UPSERT_ROAD -> upsertRoad(data);
            case OP_DELETE_ROAD -> deleteRoad(id);
            case OP_UPSERT_JUNCTION -> upsert("junctions", data);
            case OP_DELETE_JUNCTION -> remove("junctions", id);
            case OP_UPSERT_LINK -> upsert("links", data);
            case OP_DELETE_LINK -> remove("links", id);
            case OP_UPSERT_DESTINATION -> upsert("destinations", data);
            case OP_DELETE_DESTINATION -> remove("destinations", id);
            case OP_SET_STATUS -> setStatus(data);
            case OP_CLEAR_REPORT -> clearReport(id);
            default -> false;
        };
        if (changed) bump();
        return changed;
    }

    private boolean upsertRoad(JsonObject road) {
        JsonArray roads = array("roads");
        int i = indexOf(roads, id(road));
        if (i >= 0) {
            long theirs = updated(roads.get(i).getAsJsonObject());
            if (updated(road) < theirs) return false;   // older than what the server has: the server wins
            roads.set(i, road.deepCopy());
        } else {
            roads.add(road.deepCopy());
        }
        touch("roads", id(road));
        return true;
    }

    private static long updated(JsonObject o) {
        return o.has("updatedMs") ? o.get("updatedMs").getAsLong() : 0L;
    }

    private boolean deleteRoad(String id) {
        JsonArray roads = array("roads");
        int i = indexOf(roads, id);
        if (i < 0) return false;
        roads.remove(i);
        touch("roads", id);
        String prefix = id + "/";
        JsonArray junctions = array("junctions");
        for (int j = junctions.size() - 1; j >= 0; j--) {
            JsonObject jo = junctions.get(j).getAsJsonObject();
            JsonArray members = jo.has("members") ? jo.getAsJsonArray("members") : new JsonArray();
            int before = members.size();
            for (int m = members.size() - 1; m >= 0; m--) {
                JsonObject mo = members.get(m).getAsJsonObject();
                if (mo.has("carriageway") && mo.get("carriageway").getAsString().startsWith(prefix)) members.remove(m);
            }
            if (members.size() != before) touch("junctions", id(jo));
            if (members.size() < 2) junctions.remove(j);
        }
        JsonArray links = array("links");
        for (int l = links.size() - 1; l >= 0; l--) {
            JsonObject lo = links.get(l).getAsJsonObject();
            if (refersTo(lo, "from", prefix) || refersTo(lo, "to", prefix)) {
                touch("links", id(lo));
                links.remove(l);
            }
        }
        for (JsonElement e : array("destinations")) {
            JsonObject d = e.getAsJsonObject();
            JsonArray ends = d.has("ends") && d.get("ends").isJsonArray() ? d.getAsJsonArray("ends") : new JsonArray();
            for (int k = ends.size() - 1; k >= 0; k--) {
                if (!id.equals(roadIdOf(ends.get(k).getAsJsonObject()))) continue;
                ends.remove(k);
                touch("destinations", id(d));
            }
        }
        JsonArray reports = array("reports");
        for (int r = reports.size() - 1; r >= 0; r--) {
            JsonObject ro = reports.get(r).getAsJsonObject();
            if (ro.has("road") && id.equals(ro.get("road").getAsString())) {
                touch("reports", id(ro));
                reports.remove(r);
            }
        }
        return true;
    }

    private static boolean refersTo(JsonObject link, String end, String prefix) {
        if (!link.has(end) || !link.get(end).isJsonObject()) return false;
        JsonObject ref = link.getAsJsonObject(end);
        return ref.has("carriageway") && ref.get("carriageway").getAsString().startsWith(prefix);
    }

    private boolean upsert(String name, JsonObject item) {
        JsonArray arr = array(name);
        touch(name, id(item));
        int i = indexOf(arr, id(item));
        if (i >= 0) arr.set(i, item.deepCopy());
        else arr.add(item.deepCopy());
        return true;
    }

    private boolean remove(String name, String id) {
        JsonArray arr = array(name);
        int i = indexOf(arr, id);
        if (i < 0) return false;
        touch(name, id);
        arr.remove(i);
        return true;
    }

    private boolean clearReport(String reportId) {
        return remove("reports", reportId);
    }

    /** A road's or one piece's status. Opening a piece also clears its damage and its reports. */
    private boolean setStatus(JsonObject data) {
        int ri = indexOf(array("roads"), id(data));
        if (ri < 0 || !data.has("status")) return false;
        String status = data.get("status").getAsString();
        if (!java.util.Set.of("OPEN", "DEGRADED", "MAINTENANCE", "CLOSED").contains(status)) return false;
        JsonObject road = array("roads").get(ri).getAsJsonObject();
        if (!data.has("segment")) {
            road.addProperty("status", status);
            touch("roads", id(data));
            return true;
        }
        String cwId = data.has("carriageway") ? data.get("carriageway").getAsString() : "";
        int index = data.get("segment").getAsInt();
        boolean[] hit = {false};
        eachSegment(road, (cw, i, seg) -> {
            if (i != index || !cwId.equals(id(cw))) return;
            seg.addProperty("status", status);
            if (status.equals("OPEN")) {
                seg.addProperty("damage", "");
                seg.addProperty("note", "");
            }
            touchSegment(id(road), cwId, i, seg);
            hit[0] = true;
        });
        if (hit[0] && status.equals("OPEN")) {
            JsonArray reports = array("reports");
            for (int k = reports.size() - 1; k >= 0; k--) {
                JsonObject rep = reports.get(k).getAsJsonObject();
                if (rep.has("carriageway") && cwId.equals(rep.get("carriageway").getAsString())
                        && rep.has("segment") && rep.get("segment").getAsInt() == index) remove("reports", id(rep));
            }
        }
        return hit[0];
    }

    private void touchSegment(String road, String cw, int index, JsonObject seg) {
        JsonObject o = new JsonObject();
        o.addProperty("road", road);
        o.addProperty("carriageway", cw);
        o.addProperty("segment", index);
        for (String f : new String[]{"status", "damage", "note"}) if (seg.has(f)) o.add(f, seg.get(f));
        touchedSegments.add(o);
    }

    /**
     * Takes a finished drawing over as one change, so nobody ever sees half of it. {@code data}: {@code set} and
     * {@code removed} as in a delta (roads, junctions, links, destinations), and {@code base}, road id to the
     * {@code updatedMs} the drawing began from. A road changed by somebody else since then is a conflict and nothing is
     * taken over, unless {@code force}.
     *
     * @return the {@link FleetWire#ROAD_RESULT} body
     */
    public synchronized JsonObject publish(JsonObject data) {
        JsonObject result = new JsonObject();
        result.addProperty("id", data.has("id") ? data.get("id").getAsString() : "");
        JsonArray conflicts = new JsonArray();
        result.addProperty("ok", false);
        result.add("conflicts", conflicts);
        JsonObject set = data.has("set") && data.get("set").isJsonObject() ? data.getAsJsonObject("set") : new JsonObject();
        JsonObject removed = data.has("removed") && data.get("removed").isJsonObject() ? data.getAsJsonObject("removed") : new JsonObject();
        for (String name : ARRAYS) {
            if (!set.has(name)) continue;
            for (JsonElement e : set.getAsJsonArray(name)) {
                if (id(e) == null || id(e).isBlank()) {
                    result.addProperty("message", "A drawing with an unnamed part was refused.");
                    return result;
                }
            }
        }
        boolean force = data.has("force") && data.get("force").getAsBoolean();
        JsonObject base = data.has("base") && data.get("base").isJsonObject() ? data.getAsJsonObject("base") : new JsonObject();
        for (var e : base.entrySet()) {
            int i = indexOf(array("roads"), e.getKey());
            long now = i < 0 ? 0 : updated(array("roads").get(i).getAsJsonObject());
            if (now == e.getValue().getAsLong()) continue;
            JsonObject road = i < 0 ? null : array("roads").get(i).getAsJsonObject();
            conflicts.add(road != null && road.has("name") ? road.get("name").getAsString() : "a deleted road");
        }
        if (!conflicts.isEmpty() && !force) {
            result.addProperty("message", "Changed by somebody else since this drawing was begun.");
            return result;
        }
        if (removed.has("roads")) for (JsonElement e : removed.getAsJsonArray("roads")) deleteRoad(e.getAsString());
        for (String name : new String[]{"junctions", "links", "destinations"}) {
            if (removed.has(name)) for (JsonElement e : removed.getAsJsonArray(name)) remove(name, e.getAsString());
        }
        if (set.has("roads")) for (JsonElement e : set.getAsJsonArray("roads")) {
            JsonObject road = e.getAsJsonObject().deepCopy();
            int i = indexOf(array("roads"), id(road));
            if (i >= 0) {
                JsonObject old = array("roads").get(i).getAsJsonObject();
                keepState(old, road);
                road.addProperty("updatedMs", Math.max(updated(road), updated(old) + 1));
                array("roads").set(i, road);
            } else {
                array("roads").add(road);
            }
            touch("roads", id(road));
        }
        for (String name : new String[]{"junctions", "links", "destinations"}) {
            if (set.has(name)) for (JsonElement e : set.getAsJsonArray(name)) upsert(name, e.getAsJsonObject());
        }
        dropStaleReports();
        if (touched.isEmpty()) {
            result.addProperty("message", "Nothing to publish.");
            return result;
        }
        bump();
        result.addProperty("ok", true);
        return result;
    }

    /** What happened to the road while it was being redrawn stays: closed, or a piece reported as blocked or damaged. */
    private static void keepState(JsonObject old, JsonObject now) {
        if (old.has("status")) now.add("status", old.get("status"));
        java.util.Map<String, JsonObject> states = new java.util.HashMap<>();
        eachSegment(old, (cw, i, seg) -> states.put(pieceKey(cw, i), seg));
        eachSegment(now, (cw, i, seg) -> {
            JsonObject was = states.get(pieceKey(cw, i));
            if (was == null) return;
            for (String f : new String[]{"status", "damage", "note"}) if (was.has(f)) seg.add(f, was.get(f));
        });
    }

    /** A piece is the same one while both its ends are where they were. */
    private static String pieceKey(JsonObject cw, int i) {
        JsonArray v = cw.has("vertices") ? cw.getAsJsonArray("vertices") : new JsonArray();
        return i + 1 < v.size() ? id(cw) + " " + v.get(i) + v.get(i + 1) : id(cw) + "#" + i + "?" + System.identityHashCode(cw);
    }

    /** Reports whose piece no longer exists (redrawn or repaired) say nothing any more. */
    private void dropStaleReports() {
        JsonArray reports = array("reports");
        for (int k = reports.size() - 1; k >= 0; k--) {
            JsonObject rep = reports.get(k).getAsJsonObject();
            String road = rep.has("road") ? rep.get("road").getAsString() : "";
            if (!touched.getOrDefault("roads", java.util.Set.of()).contains(road)) continue;
            int ri = indexOf(array("roads"), road), index = rep.has("segment") ? rep.get("segment").getAsInt() : -1;
            String cwId = rep.has("carriageway") ? rep.get("carriageway").getAsString() : "";
            boolean[] marked = {false};
            if (ri >= 0) eachSegment(array("roads").get(ri).getAsJsonObject(), (cw, i, seg) -> {
                if (i != index || !cwId.equals(id(cw))) return;
                marked[0] = seg.has("damage") && !seg.get("damage").getAsString().isEmpty()
                        || seg.has("status") && "DEGRADED".equals(seg.get("status").getAsString());
            });
            if (!marked[0]) remove("reports", id(rep));
        }
    }

    /**
     * Applies one {@link FleetWire#ROAD_REPORT}: keeps the report (at most {@link FleetWire#MAX_ROAD_REPORTS}) and
     * marks the segment DEGRADED. Returns true when the database changed.
     */
    public synchronized boolean applyReport(JsonObject report, String botName) {
        if (report == null || id(report) == null) return false;
        JsonArray reports = array("reports");
        if (indexOf(reports, id(report)) >= 0) return false;   // a resent report
        JsonObject rep = report.deepCopy();
        if (botName != null && !botName.isBlank()) rep.addProperty("bot", botName);
        reports.add(rep);
        touch("reports", id(rep));
        while (reports.size() > FleetWire.MAX_ROAD_REPORTS) {
            touch("reports", id(reports.get(0)));
            reports.remove(0);
        }
        String roadId = rep.has("road") ? rep.get("road").getAsString() : "";
        String cwId = rep.has("carriageway") ? rep.get("carriageway").getAsString() : "";
        int seg = rep.has("segment") ? rep.get("segment").getAsInt() : -1;
        JsonArray roads = array("roads");
        int ri = indexOf(roads, roadId);
        if (ri >= 0 && seg >= 0) {
            JsonObject road = roads.get(ri).getAsJsonObject();
            JsonArray cws = road.has("carriageways") ? road.getAsJsonArray("carriageways") : new JsonArray();
            int ci = indexOf(cws, cwId);
            if (ci >= 0) {
                JsonObject cw = cws.get(ci).getAsJsonObject();
                JsonArray segs = cw.has("segments") ? cw.getAsJsonArray("segments") : new JsonArray();
                if (seg < segs.size()) {
                    JsonObject s = segs.get(seg).getAsJsonObject();
                    String reason = rep.has("reason") ? rep.get("reason").getAsString() : "";
                    boolean damage = rep.has("kind") && "damage".equals(rep.get("kind").getAsString());
                    if (damage) {
                        s.addProperty("damage", reason.isEmpty() ? "damaged" : reason);   // stays open, costs more
                    } else {
                        s.addProperty("status", "DEGRADED");
                        if (!reason.isEmpty()) s.addProperty("note", reason);
                    }
                    touchSegment(roadId, cwId, seg, s);
                }
            }
        }
        bump();
        return true;
    }

    /** For tests and the status command. */
    public synchronized int roadCount() {
        return array("roads").size();
    }

    public synchronized int reportCount() {
        return array("reports").size();
    }
}

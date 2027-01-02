package dev.manhattan.fleet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;

/** Offline tests for {@link RoadCoordinator}: edits, the server-wins rule, damage reports, persistence. */
final class RoadCoordinatorTest {
    private static int passed;

    private RoadCoordinatorTest() {}

    static int runAll() throws Exception {
        passed = 0;
        testUpsertDeleteAndRevision();
        testOlderRoadLoses();
        testReportDegradesSegment();
        testDamageReportKeepsSegmentOpen();
        testPersistenceAndCorruptFile();
        testDeltas();
        testPublishIsOneChange();
        testPublishKeepsState();
        testOldPeersSeeNoPaths();
        testSchemaOneIsKept();
        System.out.println("RoadCoordinatorTest: " + passed + " tests passed.");
        return passed;
    }

    private static JsonObject road(String id, long updated) {
        return JsonParser.parseString("{\"id\":\"" + id + "\",\"name\":\"A1\",\"roadClass\":\"AUTOBAHN\",\"updatedMs\":" + updated
                + ",\"carriageways\":[{\"id\":\"" + id + "/0\",\"oneWay\":true,"
                + "\"vertices\":[{\"x\":0,\"y\":64,\"z\":0},{\"x\":100,\"y\":64,\"z\":0}],"
                + "\"segments\":[{\"width\":3,\"headroom\":3,\"status\":\"OPEN\"}]}]}").getAsJsonObject();
    }

    private static JsonObject edit(String op, JsonObject data) {
        JsonObject o = new JsonObject();
        o.addProperty("op", op);
        o.add("data", data);
        return o;
    }

    private static void testUpsertDeleteAndRevision() {
        RoadCoordinator rc = new RoadCoordinator();
        check(rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10))), "upsert accepted");
        check(rc.roadCount() == 1 && rc.revision() == 1, "one road, revision 1");
        JsonObject junction = JsonParser.parseString("{\"id\":\"j-1\",\"members\":[{\"carriageway\":\"r-1/0\",\"vertex\":1},{\"carriageway\":\"r-2/0\",\"vertex\":0}]}").getAsJsonObject();
        check(rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_JUNCTION, junction)), "junction accepted");
        JsonObject del = new JsonObject();
        del.addProperty("id", "r-1");
        check(rc.applyEdit(edit(RoadCoordinator.OP_DELETE_ROAD, del)), "delete accepted");
        JsonObject db = rc.syncBody().getAsJsonObject("db");
        check(db.getAsJsonArray("roads").isEmpty(), "road gone");
        check(db.getAsJsonArray("junctions").isEmpty(), "junction of a deleted road gone");
        check(!rc.applyEdit(edit(RoadCoordinator.OP_DELETE_ROAD, del)), "deleting twice changes nothing");
        check(!rc.applyEdit(edit("nonsense", del)), "unknown op ignored");
        passed++;
    }

    private static void testOlderRoadLoses() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 200)));
        JsonObject older = road("r-1", 100);
        older.addProperty("name", "OLD");
        check(!rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, older)), "older edit refused");
        JsonObject newer = road("r-1", 300);
        newer.addProperty("name", "A9");
        check(rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, newer)), "newer edit accepted");
        String name = rc.syncBody().getAsJsonObject("db").getAsJsonArray("roads").get(0).getAsJsonObject().get("name").getAsString();
        check(name.equals("A9"), "newer name kept");
        passed++;
    }

    private static void testReportDegradesSegment() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        JsonObject rep = JsonParser.parseString("{\"id\":\"rep-1\",\"road\":\"r-1\",\"carriageway\":\"r-1/0\",\"segment\":0,\"reason\":\"hole\"}").getAsJsonObject();
        check(rc.applyReport(rep, "Bot1"), "report accepted");
        check(!rc.applyReport(rep, "Bot1"), "resent report ignored");
        JsonObject db = rc.syncBody().getAsJsonObject("db");
        JsonObject seg = db.getAsJsonArray("roads").get(0).getAsJsonObject().getAsJsonArray("carriageways").get(0)
                .getAsJsonObject().getAsJsonArray("segments").get(0).getAsJsonObject();
        check("DEGRADED".equals(seg.get("status").getAsString()), "segment degraded");
        check(rc.reportCount() == 1, "report kept");
        JsonObject clear = new JsonObject();
        clear.addProperty("id", "rep-1");
        check(rc.applyEdit(edit(RoadCoordinator.OP_CLEAR_REPORT, clear)) && rc.reportCount() == 0, "report cleared");
        passed++;
    }

    private static void testDamageReportKeepsSegmentOpen() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        JsonObject rep = JsonParser.parseString("{\"id\":\"rep-2\",\"kind\":\"damage\",\"road\":\"r-1\",\"carriageway\":\"r-1/0\",\"segment\":0,\"reason\":\"hole in the floor\"}").getAsJsonObject();
        check(rc.applyReport(rep, "Bot1"), "damage report accepted");
        JsonObject seg = rc.syncBody().getAsJsonObject("db").getAsJsonArray("roads").get(0).getAsJsonObject().getAsJsonArray("carriageways").get(0)
                .getAsJsonObject().getAsJsonArray("segments").get(0).getAsJsonObject();
        check(!seg.has("status") || !"DEGRADED".equals(seg.get("status").getAsString()), "damaged segment stays open");
        check("hole in the floor".equals(seg.get("damage").getAsString()), "damage noted");
        passed++;
    }

    private static JsonObject json(String s) {
        return JsonParser.parseString(s.replace('\'', '"')).getAsJsonObject();
    }

    private static void testDeltas() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        JsonObject d1 = rc.lastDelta();
        check(d1.get("from").getAsLong() == 0 && d1.get("revision").getAsLong() == 1, "delta: numbers");
        check(d1.getAsJsonObject("set").getAsJsonArray("roads").size() == 1, "delta: the new road");
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-2", 10)));
        check(rc.lastDelta().getAsJsonObject("set").getAsJsonArray("roads").size() == 1, "delta: only the changed road");
        rc.applyReport(json("{'id':'rep-1','road':'r-1','carriageway':'r-1/0','segment':0,'reason':'hole'}"), "Bot1");
        JsonObject d3 = rc.lastDelta();
        check(!d3.getAsJsonObject("set").has("roads") && d3.getAsJsonArray("segments").size() == 1, "delta: a report sends one piece, not the road");
        check("DEGRADED".equals(d3.getAsJsonArray("segments").get(0).getAsJsonObject().get("status").getAsString()), "delta: its status");
        check(rc.since(1).size() == 2 && rc.since(3).isEmpty() && rc.since(99) == null && rc.since(-1) == null, "delta: what a peer missed");
        check(rc.applyEdit(edit(RoadCoordinator.OP_SET_STATUS, json("{'id':'r-1','carriageway':'r-1/0','segment':0,'status':'OPEN'}"))), "piece reopened");
        check(rc.reportCount() == 0 && rc.lastDelta().getAsJsonObject("removed").getAsJsonArray("reports").size() == 1, "reopening clears its report");
        rc.applyEdit(edit(RoadCoordinator.OP_DELETE_ROAD, json("{'id':'r-2'}")));
        check(rc.lastDelta().getAsJsonObject("removed").getAsJsonArray("roads").size() == 1, "delta: a deleted road");
        passed++;
    }

    private static void testPublishIsOneChange() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        long before = rc.revision();
        JsonObject data = json("{'id':'p-1','base':{'r-1':10},'removed':{},'set':{'destinations':[{'id':'d-1','pos':{'x':1,'y':64,'z':1},'ends':[{'carriageway':'r-3/0','vertex':1}]}]}}");
        com.google.gson.JsonArray rs = new com.google.gson.JsonArray();
        rs.add(road("r-1", 20));
        rs.add(road("r-3", 20));
        data.getAsJsonObject("set").add("roads", rs);
        JsonObject res = rc.publish(data);
        check(res.get("ok").getAsBoolean() && rc.revision() == before + 1, "publish: one change");
        check(rc.lastDelta().getAsJsonObject("set").getAsJsonArray("roads").size() == 2
                && rc.lastDelta().getAsJsonObject("set").getAsJsonArray("destinations").size() == 1, "publish: all of it");
        JsonObject again = rc.publish(data);
        check(!again.get("ok").getAsBoolean() && again.getAsJsonArray("conflicts").size() == 1 && rc.revision() == before + 1, "publish: a road changed since is a conflict");
        data.addProperty("force", true);
        check(rc.publish(data).get("ok").getAsBoolean(), "publish: unless forced");
        rc.applyEdit(edit(RoadCoordinator.OP_DELETE_ROAD, json("{'id':'r-3'}")));
        check(rc.syncBody().getAsJsonObject("db").getAsJsonArray("destinations").get(0).getAsJsonObject().getAsJsonArray("ends").isEmpty(), "a deleted path leads nowhere");
        passed++;
    }

    private static void testPublishKeepsState() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        rc.applyReport(json("{'id':'rep-1','road':'r-1','carriageway':'r-1/0','segment':0,'reason':'hole'}"), "Bot1");
        rc.applyEdit(edit(RoadCoordinator.OP_SET_STATUS, json("{'id':'r-1','status':'CLOSED'}")));
        JsonObject data = json("{'id':'p','base':{'r-1':10},'set':{'roads':[]}}");
        data.getAsJsonObject("set").getAsJsonArray("roads").add(road("r-1", 20));
        check(rc.publish(data).get("ok").getAsBoolean(), "closing or a report is no conflict");
        JsonObject r1 = rc.syncBody().getAsJsonObject("db").getAsJsonArray("roads").get(0).getAsJsonObject();
        String seg = r1.getAsJsonArray("carriageways").get(0).getAsJsonObject().getAsJsonArray("segments").get(0).getAsJsonObject().get("status").getAsString();
        check("CLOSED".equals(r1.get("status").getAsString()) && "DEGRADED".equals(seg) && rc.reportCount() == 1, "closed and blocked stay so");
        JsonObject moved = road("r-1", 30);
        moved.getAsJsonArray("carriageways").get(0).getAsJsonObject().getAsJsonArray("vertices").get(1).getAsJsonObject().addProperty("x", 150);
        data = json("{'id':'p','set':{'roads':[]}}");
        data.getAsJsonObject("set").getAsJsonArray("roads").add(moved);
        rc.publish(data);
        check(rc.reportCount() == 0, "a redrawn piece starts afresh");
        passed++;
    }

    private static void testOldPeersSeeNoPaths() {
        RoadCoordinator rc = new RoadCoordinator();
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
        JsonObject path = road("r-2", 10);
        path.addProperty("roadClass", "PATH");
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, path));
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_JUNCTION, json("{'id':'j-1','members':[{'carriageway':'r-1/0','vertex':1},{'carriageway':'r-2/0','vertex':0}]}")));
        rc.applyEdit(edit(RoadCoordinator.OP_UPSERT_DESTINATION, json("{'id':'d-1','pos':{'x':1,'y':64,'z':1}}")));
        JsonObject old = rc.oldSyncBody().getAsJsonObject("db");
        check(old.getAsJsonArray("roads").size() == 1 && old.getAsJsonArray("junctions").isEmpty() && !old.has("destinations")
                && old.get("schema").getAsInt() == 1, "old peers get no paths");
        check(rc.syncBody().getAsJsonObject("db").getAsJsonArray("roads").size() == 2, "the database keeps them");
        passed++;
    }

    private static void testSchemaOneIsKept() throws Exception {
        Path dir = Files.createTempDirectory("fleet-roads1-");
        Path file = dir.resolve("manhattan-roads.json");
        JsonObject road = road("r-1", 10);
        road.getAsJsonArray("carriageways").get(0).getAsJsonObject().getAsJsonArray("segments").get(0).getAsJsonObject().addProperty("noAccess", true);
        Files.writeString(file, "{\"schema\":1,\"revision\":5,\"roads\":[" + road + "]}");
        RoadCoordinator rc = new RoadCoordinator();
        rc.load(file);
        JsonObject seg = rc.syncBody().getAsJsonObject("db").getAsJsonArray("roads").get(0).getAsJsonObject().getAsJsonArray("carriageways").get(0)
                .getAsJsonObject().getAsJsonArray("segments").get(0).getAsJsonObject();
        check("WALLED".equals(seg.get("type").getAsString()) && rc.revision() == 5, "schema 1 loads");
        check(Files.readString(dir.resolve("manhattan-roads.json.schema1")).contains("\"schema\":1"), "the old file is kept");
        rc.close();
        try (var l = Files.list(dir)) {
            for (Path p : l.toList()) Files.delete(p);
        }
        Files.delete(dir);
        passed++;
    }

    private static void testPersistenceAndCorruptFile() throws Exception {
        Path dir = Files.createTempDirectory("fleet-roads-");
        try {
            Path file = dir.resolve("manhattan-roads.json");
            RoadCoordinator a = new RoadCoordinator();
            a.load(file);
            a.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-1", 10)));
            a.applyEdit(edit(RoadCoordinator.OP_UPSERT_ROAD, road("r-2", 10)));
            a.close();
            RoadCoordinator b = new RoadCoordinator();
            b.load(file);
            check(b.roadCount() == 2 && b.revision() == 2, "restart keeps roads and revision");
            b.close();
            Files.writeString(file, "{ not json");
            RoadCoordinator c = new RoadCoordinator();
            c.load(file);
            check(c.roadCount() >= 1, "unreadable file: the .bak is used");
            boolean aside;
            try (var s = Files.list(dir)) {
                aside = s.anyMatch(p -> p.getFileName().toString().contains(".corrupt-"));
            }
            check(aside, "unreadable file moved aside");
            c.close();
        } finally {
            FleetReliabilityTest.deleteTree(dir);
        }
        passed++;
    }

    @SuppressWarnings("unused")
    private static JsonArray arr(JsonObject o, String k) {
        return o.getAsJsonArray(k);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("RoadCoordinatorTest failed: " + msg);
    }
}

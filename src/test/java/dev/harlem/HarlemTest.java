package dev.harlem;

import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Junction;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.Status;
import dev.harlem.record.RoadRecorder;
import dev.harlem.route.HarlemRouter;
import dev.harlem.route.RoutePlan;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** Offline checks of Harlem: the road database, the router's rules per class, and walk recording. */
public final class HarlemTest {
    private static int passes;
    private static int fails;

    public static void main(String[] args) {
        testCodecRoundTrip();
        testShortTripGoesDirect();
        testAutobahnUsesRightCarriageway();
        testAutobahnOnOffOnlyWhereAllowed();
        testClosedSegmentIsAvoided();
        testMaintenanceRoadFallsBackToDirect();
        testStrasseJoinsAnywhere();
        testJunctionTurn();
        testNeverAndClassFilter();
        testAlwaysTakesRoadEvenIfDearer();
        testRoadEndsAreAccess();
        testDuplicateJunctionDropped();
        testTouchingRoadsConnect();
        testInsertVertexInPlace();
        testStraighten();
        testNoAccessPieceAndBridge();
        testJunctionsFollowVertices();
        testDamageAndTimingCost();
        testRecorderPausesAfterJump();
        testAlwaysNeedsARide();
        testRecorderSimplifies();
        testRecorderBuildsAccessPoints();
        testSchemaOne();
        testBridgeStartRides();
        testBridgeEscape();
        testLowHealthExitNotOnBridge();
        testPathOnlyForItsDestination();
        testPathFromArea();
        testPathAfterRoad();
        testLargeNetwork();
        System.out.println("HarlemTest summary: " + passes + " passed, " + fails + " failed.");
        if (fails > 0) System.exit(1);
    }

    // ------------------------------------------------------------------ fixtures

    /** A1 runs east along z = 0 (carriageway 0, x 0 → 2000) and back west along z = 8 (carriageway 1). */
    private static RoadDb autobahn() {
        RoadDb db = new RoadDb();
        Road a1 = RoadDb.newRoad("A1", RoadClass.AUTOBAHN);
        Carriageway east = a1.carriageways.get(0), west = a1.carriageways.get(1);
        for (int x = 0; x <= 2000; x += 500) east.vertices.add(new P(x, 64, 0));
        for (int x = 2000; x >= 0; x -= 500) west.vertices.add(new P(x, 64, 8));
        east.normalize();
        west.normalize();
        // East: on at x=0, off at x=2000 and x=1500. West: on at x=2000, off at x=0.
        a1.access.add(ap(east, 0, AccessKind.ON));
        a1.access.add(ap(east, 3, AccessKind.OFF));
        a1.access.add(ap(east, 4, AccessKind.OFF));
        a1.access.add(ap(west, 0, AccessKind.ON));
        a1.access.add(ap(west, 4, AccessKind.OFF));
        db.roads.add(a1);
        return db.normalize();
    }

    private static AccessPoint ap(Carriageway c, int vertex, AccessKind kind) {
        AccessPoint a = new AccessPoint();
        a.id = RoadDb.newId("ap");
        a.carriageway = c.id;
        a.vertex = vertex;
        a.kind = kind;
        return a;
    }

    private static HarlemRouter.Settings auto() {
        return new HarlemRouter.Settings();
    }

    private static RoutePlan.Ride firstRide(RoutePlan plan) {
        for (RoutePlan.Leg l : plan.legs()) if (l instanceof RoutePlan.Ride r) return r;
        return null;
    }

    // ------------------------------------------------------------------ tests

    private static void testCodecRoundTrip() {
        RoadDb db = autobahn();
        db.revision = 7;
        RoadDb back = RoadDb.fromJson(db.toJson());
        check("revision survives", back.revision == 7);
        check("road survives", back.roadByName("A1") != null && back.roadByName("A1").roadClass == RoadClass.AUTOBAHN);
        check("segments survive", back.roadByName("A1").carriageways.get(0).segments.size() == 4);
        check("access survives", back.roadByName("A1").access.size() == 5);
        RoadDb broken = RoadDb.fromJson("{\"roads\":[{\"id\":\"r-x\",\"name\":\"S9\",\"carriageways\":[{\"id\":\"r-x/0\",\"vertices\":[{\"x\":0,\"y\":64,\"z\":0},{\"x\":5,\"y\":64,\"z\":0}]}]}]}");
        check("missing fields are filled", broken.roads.get(0).flags != null && broken.roads.get(0).carriageways.get(0).segments.size() == 1);
    }

    private static void testShortTripGoesDirect() {
        HarlemRouter r = new HarlemRouter(autobahn());
        RoutePlan p = r.route(new P(0, 64, 0), new P(60, 64, 0), auto());
        check("short trip is direct", !p.useRoad());
    }

    private static void testAutobahnUsesRightCarriageway() {
        HarlemRouter r = new HarlemRouter(autobahn());
        RoutePlan east = r.route(new P(0, 64, -20), new P(2000, 64, -20), auto());
        check("eastbound takes the road", east.useRoad());
        RoutePlan.Ride ride = firstRide(east);
        check("eastbound rides carriageway 0", ride != null && ride.pieces().get(0).carriageway().endsWith("/0"));
        check("eastbound ride goes east", ride != null && ride.points().get(ride.points().size() - 1).x() > ride.points().get(0).x());
        RoutePlan west = r.route(new P(2000, 64, 28), new P(0, 64, 28), auto());
        RoutePlan.Ride wr = firstRide(west);
        check("westbound rides carriageway 1", west.useRoad() && wr != null && wr.pieces().get(0).carriageway().endsWith("/1"));
        check("trip ends with the goal", east.legs().get(east.legs().size() - 1) instanceof RoutePlan.Goal);
    }

    private static void testAutobahnOnOffOnlyWhereAllowed() {
        HarlemRouter r = new HarlemRouter(autobahn());
        // Goal at x=1000 east: no eastbound exit there (exits at 1500 and 2000); the bot must not leave at x=1000.
        RoutePlan p = r.route(new P(0, 64, -10), new P(1500, 64, -10), auto());
        RoutePlan.Ride ride = firstRide(p);
        check("leaves at the 1500 exit", p.useRoad() && ride != null && ride.points().get(ride.points().size() - 1).x() == 1500);
        // Starting in the middle (x=1000): there is no on-ramp nearby (within 256), so direct.
        RoutePlan mid = r.route(new P(1000, 64, -10), new P(2000, 64, -10), auto());
        check("no on-ramp near the middle: direct", !mid.useRoad());
    }

    private static void testClosedSegmentIsAvoided() {
        RoadDb db = autobahn();
        db.roadByName("A1").carriageways.get(0).segments.get(1).status = Status.DEGRADED;
        HarlemRouter r = new HarlemRouter(db);
        RoutePlan p = r.route(new P(0, 64, -10), new P(2000, 64, -10), auto());
        check("a degraded segment cuts the road: direct", !p.useRoad());
    }

    private static void testMaintenanceRoadFallsBackToDirect() {
        RoadDb db = autobahn();
        db.roadByName("A1").status = Status.MAINTENANCE;
        RoutePlan p = new HarlemRouter(db).route(new P(0, 64, -10), new P(2000, 64, -10), auto());
        check("road in maintenance is not used", !p.useRoad());
    }

    private static void testStrasseJoinsAnywhere() {
        RoadDb db = new RoadDb();
        Road s1 = RoadDb.newRoad("S1", RoadClass.STRASSE);
        Carriageway c = s1.carriageways.get(0);
        c.vertices.add(new P(0, 64, 0));
        c.vertices.add(new P(0, 64, 3000));
        c.normalize();
        db.roads.add(s1);
        db.normalize();
        HarlemRouter r = new HarlemRouter(db);
        RoutePlan p = r.route(new P(30, 64, 1000), new P(30, 64, 2500), auto());
        check("Straße: joins without an access point", p.useRoad());
        RoutePlan.Ride ride = firstRide(p);
        check("Straße: joins near the start", ride != null && Math.abs(ride.points().get(0).z() - 1000) <= 1);
        check("Straße: leaves near the goal", ride != null && Math.abs(ride.points().get(ride.points().size() - 1).z() - 2500) <= 1);
        RoutePlan back = r.route(new P(30, 64, 2500), new P(30, 64, 1000), auto());
        check("Straße: two-way", back.useRoad());
    }

    private static void testJunctionTurn() {
        RoadDb db = new RoadDb();
        Road b1 = RoadDb.newRoad("B1", RoadClass.BUNDESSTRASSE);
        Road b2 = RoadDb.newRoad("B2", RoadClass.BUNDESSTRASSE);
        Carriageway c1 = b1.carriageways.get(0), c2 = b2.carriageways.get(0);
        c1.vertices.addAll(List.of(new P(0, 64, 0), new P(1000, 64, 0)));
        c2.vertices.addAll(List.of(new P(1000, 64, 0), new P(1000, 64, 1000)));
        c1.normalize();
        c2.normalize();
        b1.access.add(ap(c1, 0, AccessKind.BOTH));
        b2.access.add(ap(c2, 1, AccessKind.BOTH));
        Junction j = new Junction();
        j.id = "j-1";
        j.members.add(new Ref(c1.id, 1));
        j.members.add(new Ref(c2.id, 0));
        db.roads.add(b1);
        db.roads.add(b2);
        db.junctions.add(j);
        db.normalize();
        RoutePlan p = new HarlemRouter(db).route(new P(0, 64, -5), new P(1005, 64, 1000), auto());
        long rides = p.legs().stream().filter(l -> l instanceof RoutePlan.Ride).count();
        check("junction: turns from B1 onto B2", p.useRoad() && rides == 2);
    }

    private static void testRoadEndsAreAccess() {
        // B1 without any access point, x 0 → 1000, two-way. Its ends lead on and off.
        RoadDb db = new RoadDb();
        Road b1 = RoadDb.newRoad("B1", RoadClass.BUNDESSTRASSE);
        Carriageway c = b1.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(500, 64, 0), new P(1000, 64, 0)));
        c.normalize();
        db.roads.add(b1);
        db.normalize();
        HarlemRouter r = new HarlemRouter(db);
        RoutePlan p = r.route(new P(-80, 64, 0), new P(1080, 64, 0), auto());
        check("ends: a road without access points is used", p.useRoad());
        check("ends: two-way, also backwards", r.route(new P(1080, 64, 0), new P(-80, 64, 0), auto()).useRoad());
        RoutePlan mid = r.route(new P(500, 64, 300), new P(1080, 64, 0), auto());
        RoutePlan.Ride ride = firstRide(mid);
        check("ends: no getting on in the middle of a B", ride == null || ride.points().get(0).x() == 0 || ride.points().get(0).x() == 1000);
        // A detour of about 1.7 times the straight distance is still worth it with the default off-road cost.
        RoadDb bow = new RoadDb();
        Road b2 = RoadDb.newRoad("B2", RoadClass.BUNDESSTRASSE);
        Carriageway c2 = b2.carriageways.get(0);
        c2.vertices.addAll(List.of(new P(0, 64, 0), new P(500, 64, 700), new P(1000, 64, 0)));
        c2.normalize();
        bow.roads.add(b2);
        bow.normalize();
        check("ends: a long bow beats swimming straight", new HarlemRouter(bow).route(new P(0, 64, -20), new P(1000, 64, -20), auto()).useRoad());
        // A one-way Autobahn carriageway without ramps: on at its start, off at its end only.
        RoadDb a = new RoadDb();
        Road a1 = RoadDb.newRoad("A1", RoadClass.AUTOBAHN);
        Carriageway e = a1.carriageways.get(0);
        e.vertices.addAll(List.of(new P(0, 64, 0), new P(1000, 64, 0)));
        e.normalize();
        a.roads.add(a1);
        a.normalize();
        HarlemRouter ra = new HarlemRouter(a);
        check("ends: one-way rides its direction", ra.route(new P(-20, 64, 0), new P(1020, 64, 0), auto()).useRoad());
        check("ends: one-way is not ridden backwards", !ra.route(new P(1020, 64, 0), new P(-20, 64, 0), auto()).useRoad());
    }

    /** B2 is one long straight piece; a Strasse starts on it halfway, with no vertex of B2 there. */
    private static void testTouchingRoadsConnect() {
        RoadDb db = new RoadDb();
        Road b2 = RoadDb.newRoad("B2", RoadClass.BUNDESSTRASSE);
        Carriageway cb = b2.carriageways.get(0);
        cb.vertices.addAll(List.of(new P(1802, 75, 1278), new P(358, 75, 1278)));
        cb.normalize();
        b2.access.add(ap(cb, 0, AccessKind.BOTH));
        b2.access.add(ap(cb, 1, AccessKind.BOTH));
        Road s1 = RoadDb.newRoad("S1", RoadClass.STRASSE);
        Carriageway cs = s1.carriageways.get(0);
        cs.vertices.addAll(List.of(new P(1411, 75, 1278), new P(1411, 74, 1225), new P(1411, 71, 1163)));
        cs.normalize();
        db.roads.add(b2);
        db.roads.add(s1);
        db.normalize();
        HarlemRouter r = new HarlemRouter(db);
        RoutePlan p = r.route(new P(1872, 74, 1214), new P(1424, 66, 1137), auto());
        List<String> roads = new ArrayList<>();
        for (RoutePlan.Leg l : p.legs()) if (l instanceof RoutePlan.Ride ride) roads.add(ride.roadName());
        check("touch: B2 then the Strasse that starts on it", p.useRoad() && roads.equals(List.of("B2", "S1")));
        RoutePlan.Ride first = firstRide(p);
        check("touch: leaves B2 where the Strasse starts", first != null && first.points().get(first.points().size() - 1).x() == 1411);
        RoutePlan back = r.route(new P(1424, 66, 1137), new P(1872, 74, 1214), auto());
        check("touch: and back", back.useRoad());
        // The same Strasse 5 blocks higher (on a bridge) does not touch B2.
        for (int i = 0; i < cs.vertices.size(); i++) {
            P v = cs.vertices.get(i);
            cs.vertices.set(i, new P(v.x(), v.y() + 5, v.z()));
        }
        RoutePlan high = new HarlemRouter(db).route(new P(1872, 74, 1214), new P(1424, 66, 1137), auto());
        long rides = high.legs().stream().filter(l -> l instanceof RoutePlan.Ride).count();
        check("touch: a bridge above is not a crossing", rides <= 1);
    }

    private static void testInsertVertexInPlace() {
        Road r = RoadDb.newRoad("B1", RoadClass.BUNDESSTRASSE);
        Carriageway c = r.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(100, 64, 0), new P(200, 64, 0)));
        c.normalize();
        c.segments.get(1).width = 7;
        r.access.add(ap(c, 2, AccessKind.BOTH));
        int at = RoadDb.insertIndex(c, new P(150, 64, 1));
        check("insert: between its neighbours", at == 2);
        RoadDb.insertVertex(r, c, at, new P(150, 64, 1));
        check("insert: in order", c.vertices.get(2).x() == 150 && c.vertices.get(3).x() == 200);
        check("insert: split piece keeps its width", c.segments.size() == 3 && c.segments.get(1).width == 7 && c.segments.get(2).width == 7);
        check("insert: access point moves along", r.access.get(0).vertex == 3);
        check("insert: before the start", RoadDb.insertIndex(c, new P(-30, 64, 0)) == 0);
        check("insert: after the end", RoadDb.insertIndex(c, new P(260, 64, 0)) == c.vertices.size());
        RoadDb.removeVertex(r, c, 2);
        check("remove: access point moves back", r.access.get(0).vertex == 2 && c.segments.get(1).width == 7);
    }

    private static void testStraighten() {
        Carriageway c = new Carriageway();
        c.id = "x/0";
        // A walked line along z=0 with wobbles of one and two blocks, a step down at x=60, and a real corner at x=100.
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(20, 64, 1), new P(40, 64, -2), new P(59, 64, 0), new P(60, 63, 1),
                new P(80, 63, 0), new P(100, 63, 0), new P(100, 63, 50)));
        c.normalize();
        int[] map = RoadDb.straighten(c, 2.5, java.util.Set.of());
        boolean onLine = true;
        for (P v : c.vertices) if (v.x() < 100 && v.z() != 0) onLine = false;
        check("straighten: wobbles on the line", onLine);
        check("straighten: the step stays", c.vertices.contains(new P(59, 64, 0)) && c.vertices.contains(new P(60, 63, 0)));
        check("straighten: the corner stays", c.vertices.contains(new P(100, 63, 0)) && c.vertices.get(c.vertices.size() - 1).equals(new P(100, 63, 50)));
        check("straighten: wobble points dropped", map[1] == -1 && map[2] == -1 && c.vertices.size() == 5);
        check("straighten: segments match", c.segments.size() == c.vertices.size() - 1);
    }

    private static void testNoAccessPieceAndBridge() {
        RoadDb db = new RoadDb();
        Road s1 = RoadDb.newRoad("S1", RoadClass.STRASSE);
        Carriageway c = s1.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(0, 64, 1000), new P(0, 64, 2000), new P(0, 64, 3000)));
        c.normalize();
        c.segments.get(1).noAccess = true;   // z 1000..2000 is walled
        db.roads.add(s1);
        db.normalize();
        HarlemRouter r = new HarlemRouter(db);
        RoutePlan p = r.route(new P(30, 64, 1500), new P(30, 64, 2900), auto());
        RoutePlan.Ride ride = firstRide(p);
        check("no access: does not join a walled piece", ride == null || ride.points().get(0).z() <= 1000 || ride.points().get(0).z() >= 2000);
        // Standing under a bridge (the road 8 blocks overhead): not a way on there.
        RoadDb br = new RoadDb();
        Road s2 = RoadDb.newRoad("S2", RoadClass.STRASSE);
        Carriageway c2 = s2.carriageways.get(0);
        c2.vertices.addAll(List.of(new P(0, 72, 0), new P(0, 72, 3000)));
        c2.normalize();
        br.roads.add(s2);
        br.normalize();
        RoutePlan under = new HarlemRouter(br).route(new P(0, 64, 1500), new P(30, 72, 2900), auto());
        RoutePlan.Ride ur = firstRide(under);
        check("bridge: not joined from straight below", ur == null || Math.abs(ur.points().get(0).z() - 1500) > 3);
    }

    /** A Strasse along z with a bridge at z 1000..2000, 20 blocks over the ground. */
    private static RoadDb bridge(RoadClass cls) {
        RoadDb db = new RoadDb();
        Road s1 = RoadDb.newRoad(cls.prefix + "1", cls);
        Carriageway c = s1.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 84, 0), new P(0, 84, 1000), new P(0, 84, 2000), new P(0, 84, 3000)));
        c.normalize();
        c.segments.get(1).paint(RoadDb.SectionType.BRIDGE);
        db.roads.add(s1);
        return db.normalize();
    }

    private static void testSchemaOne() {
        RoadDb db = RoadDb.fromJson("{\"schema\":1,\"roads\":[{\"id\":\"r-x\",\"name\":\"S9\",\"roadClass\":\"STRASSE\",\"carriageways\":[{\"id\":\"r-x/0\","
                + "\"vertices\":[{\"x\":0,\"y\":64,\"z\":0},{\"x\":9,\"y\":64,\"z\":0},{\"x\":20,\"y\":64,\"z\":0}],\"segments\":[{\"width\":3,\"noAccess\":true},{\"width\":3}]}]}]}");
        Carriageway c = db.roads.get(0).carriageways.get(0);
        check("schema 1: closed off becomes walled", c.segments.get(0).type == RoadDb.SectionType.WALLED && c.segments.get(0).noAccess);
        check("schema 1: the rest is normal", c.segments.get(1).type == RoadDb.SectionType.NORMAL && !c.segments.get(1).noAccess);
        check("schema 1: now schema 2", db.schema == 2 && db.destinations.isEmpty() && db.roads.get(0).doors.isEmpty());
        c.segments.get(0).paint(RoadDb.SectionType.BRIDGE);
        RoadDb back = RoadDb.fromJson(db.toJson());
        check("schema 2: the type survives", back.roads.get(0).carriageways.get(0).segments.get(0).type == RoadDb.SectionType.BRIDGE);
    }

    private static void testBridgeStartRides() {
        HarlemRouter r = new HarlemRouter(bridge(RoadClass.STRASSE));
        check("bridge: standing on it", r.closedAt(new P(1, 84, 1500), RoadDb.OVERWORLD) != null);
        check("bridge: not on the open road", r.closedAt(new P(1, 84, 500), RoadDb.OVERWORLD) == null);
        check("bridge: not where it begins", r.closedAt(new P(0, 84, 1001), RoadDb.OVERWORLD) == null);
        check("bridge: not on the ground below", r.closedAt(new P(0, 64, 1500), RoadDb.OVERWORLD) == null);
        // A goal 40 blocks away on the ground: no short-cut over the side.
        for (HarlemRouter.Mode m : new HarlemRouter.Mode[]{HarlemRouter.Mode.AUTO, HarlemRouter.Mode.ALWAYS}) {
            HarlemRouter.Settings s = auto();
            s.mode = m;
            s.strasse = false;
            RoutePlan p = r.route(new P(0, 84, 1500), new P(40, 64, 1500), s);
            RoutePlan.Ride ride = firstRide(p);
            P off = ride == null ? null : ride.points().get(ride.points().size() - 1);
            check("bridge: rides off it first (" + m + ")", ride != null && p.legs().get(0) == ride && (off.z() <= 1000 || off.z() >= 2000));
        }
        // Onto a goal on the bridge: over the road, not up the side.
        RoutePlan on = r.route(new P(30, 64, 500), new P(0, 84, 1500), auto());
        RoutePlan.Ride ride = firstRide(on);
        check("bridge: a goal on it is reached over the road", ride != null && ride.points().get(ride.points().size() - 1).z() == 1500);
    }

    private static void testBridgeEscape() {
        for (RoadClass cls : new RoadClass[]{RoadClass.STRASSE, RoadClass.AUTOBAHN}) {
            RoadDb db = bridge(cls);
            Carriageway c = db.roads.get(0).carriageways.get(0);
            c.segments.get(1).status = Status.DEGRADED;
            HarlemRouter r = new HarlemRouter(db);
            P me = new P(0, 84, 1500);
            RoutePlan p = r.route(me, new P(0, 84, 2900), auto());
            check("escape: no road on over a broken bridge " + cls, !p.useRoad());
            List<HarlemRouter.Escape> ways = r.escapes(r.closedAt(me, RoadDb.OVERWORLD), me);
            check("escape: back and on " + cls, ways.size() == 2);
            RoutePlan.Ride back = ways.get(0).ride();
            check("escape: back to where the bridge begins " + cls, back.points().get(back.points().size() - 1).equals(new P(0, 84, 1000)));
            check("escape: against the traffic only on a one-way road " + cls, ways.get(0).withTraffic() == (cls == RoadClass.STRASSE) && ways.get(1).withTraffic());
            check("escape: may leave there " + cls, r.closedAt(new P(0, 84, 1000), RoadDb.OVERWORLD) == null);
        }
    }

    private static void testLowHealthExitNotOnBridge() {
        RoadDb db = bridge(RoadClass.STRASSE);
        RoadDb.insertVertex(db.roads.get(0), db.roads.get(0).carriageways.get(0), 2, new P(0, 84, 1500));
        RoutePlan.Ride ride = firstRide(new HarlemRouter(db).route(new P(0, 84, -5), new P(0, 84, 3005), auto()));
        boolean ok = ride != null && ride.pieces().size() == 4;
        check("low health: no leaving in the middle of a bridge", ok && ride.pieces().get(0).exitHere() && !ride.pieces().get(1).exitHere()
                && ride.pieces().get(2).exitHere() && ride.pieces().get(1).closedOff());
    }

    /** S1 along x; path P1 goes from it round a wall to a chest at (500, 64, 40). */
    private static RoadDb withPath() {
        RoadDb db = new RoadDb();
        Road s1 = RoadDb.newRoad("S1", RoadClass.STRASSE), p1 = RoadDb.newRoad("P1", RoadClass.PATH);
        Carriageway c = s1.carriageways.get(0), cp = p1.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(1000, 64, 0)));
        cp.vertices.addAll(List.of(new P(500, 64, 1), new P(520, 64, 20), new P(502, 64, 40)));
        c.normalize();
        cp.normalize();
        db.roads.add(s1);
        db.roads.add(p1);
        RoadDb.Destination d = new RoadDb.Destination();
        d.id = "d-1";
        d.pos = new P(500, 64, 40);
        d.ends.add(new Ref(cp.id, 2));
        db.destinations.add(d);
        return db.normalize();
    }

    private static void testPathOnlyForItsDestination() {
        HarlemRouter r = new HarlemRouter(withPath());
        RoutePlan p = r.route(new P(480, 64, 5), new P(500, 64, 40), auto());
        RoutePlan.Ride ride = firstRide(p);
        check("path: a short trip to its chest takes it", ride != null && ride.roadName().equals("P1") && ride.points().size() == 3);
        check("path: another goal beside it does not", !r.route(new P(480, 64, 5), new P(506, 64, 40), auto()).useRoad());
        HarlemRouter.Settings never = auto();
        never.mode = HarlemRouter.Mode.NEVER;
        check("path: off with the roads", !r.route(new P(480, 64, 5), new P(500, 64, 40), never).useRoad());
        RoutePlan back = r.route(new P(501, 64, 40), new P(480, 64, 5), auto());
        RoutePlan.Ride br = firstRide(back);
        check("path: and back out over it", br != null && br.points().get(0).equals(new P(502, 64, 40)) && br.points().get(br.points().size() - 1).equals(new P(500, 64, 1)));
        RoutePlan mid = r.route(new P(520, 64, 20), new P(500, 64, 40), auto());
        check("path: joined where the bot stands on it", firstRide(mid) != null && firstRide(mid).points().get(0).equals(new P(520, 64, 20)));
    }

    private static void testPathFromArea() {
        RoadDb db = withPath();
        RoadDb.Destination d = db.destinations.get(0);
        d.kind = RoadDb.DestinationKind.AREA;
        d.pos = new P(480, 60, 38);
        d.corner = new P(504, 70, 60);
        HarlemRouter r = new HarlemRouter(db);
        check("area: every chest in it uses the path", firstRide(r.route(new P(480, 64, 5), new P(490, 64, 55), auto())) != null);
        check("area: inside it the bot walks as always", !r.route(new P(481, 64, 40), new P(490, 64, 55), auto()).useRoad());
        check("area: leaving takes the path", firstRide(r.route(new P(490, 64, 55), new P(480, 64, 5), auto())) != null);
    }

    private static void testPathAfterRoad() {
        HarlemRouter r = new HarlemRouter(withPath());
        RoutePlan p = r.route(new P(-20, 64, 0), new P(500, 64, 40), auto());
        List<String> roads = new ArrayList<>();
        for (RoutePlan.Leg l : p.legs()) if (l instanceof RoutePlan.Ride ride) roads.add(ride.roadName());
        check("path: S1, then its path", roads.equals(List.of("S1", "P1")));
        check("path: ends with the goal", p.legs().get(p.legs().size() - 1) instanceof RoutePlan.Goal);
        check("path: a trip past it stays on the road", r.route(new P(-20, 64, 0), new P(1020, 64, 0), auto()).legs().stream()
                .noneMatch(l -> l instanceof RoutePlan.Ride x && x.roadName().equals("P1")));
    }

    /** About 100 km of road in 20000 pieces: building the router and a trip must stay quick. */
    private static void testLargeNetwork() {
        RoadDb db = new RoadDb();
        for (int i = 0; i < 20; i++) {
            Road b = RoadDb.newRoad("B" + (i + 1), RoadClass.BUNDESSTRASSE);
            Carriageway c = b.carriageways.get(0);
            for (int k = 0; k <= 1000; k++) c.vertices.add(i < 10 ? new P(k * 5, 64, i * 500 + k % 2) : new P((i - 10) * 500 + k % 2, 64, k * 5));
            c.normalize();
            db.roads.add(b);
        }
        db.normalize();
        long t0 = System.nanoTime();
        HarlemRouter r = new HarlemRouter(db);
        long t1 = System.nanoTime();
        RoutePlan p = r.route(new P(0, 64, -10), new P(4500, 64, 5010), auto());
        long t2 = System.nanoTime();
        System.out.printf("  100 km network: router %d ms, trip %d ms, %d nodes%n", (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, r.nodeCount());
        check("large: a trip across is found", p.useRoad());
        check("large: quick enough", t1 - t0 < 3_000_000_000L && t2 - t1 < 1_000_000_000L);
    }

    private static void testJunctionsFollowVertices() {
        RoadDb db = new RoadDb();
        Road b1 = RoadDb.newRoad("B1", RoadClass.BUNDESSTRASSE);
        Road b2 = RoadDb.newRoad("B2", RoadClass.BUNDESSTRASSE);
        Carriageway c1 = b1.carriageways.get(0), c2 = b2.carriageways.get(0);
        c1.vertices.addAll(List.of(new P(0, 64, 0), new P(500, 64, 0), new P(1000, 64, 0)));
        c2.vertices.addAll(List.of(new P(500, 64, 0), new P(500, 64, 900)));
        c1.normalize();
        c2.normalize();
        db.roads.add(b1);
        db.roads.add(b2);
        Junction j = new Junction();
        j.id = "j-1";
        j.members.add(new Ref(c1.id, 1));
        j.members.add(new Ref(c2.id, 0));
        db.junctions.add(j);
        db.normalize();
        Road edited = RoadDb.roadFromJson(RoadDb.roadToJson(b1));
        RoadDb.insertVertex(edited, edited.carriageways.get(0), 1, new P(250, 64, 0));
        RoadDb next = db.copy();
        List<com.google.gson.JsonObject> ops = Harlem.remapRefs(next, next.road(b1.id), edited);
        check("junction follows its vertex", next.junctions.get(0).members.contains(new Ref(c1.id, 2)) && ops.size() == 1);
        // A junction whose ends lie far apart is dropped.
        RoadDb far = db.copy();
        far.junctions.get(0).members.set(1, new Ref(c2.id, 1));
        far.normalize();
        check("far-apart junction dropped", far.junctions.isEmpty());
    }

    private static void testDamageAndTimingCost() {
        RoadDb db = new RoadDb();
        Road b1 = RoadDb.newRoad("B1", RoadClass.BUNDESSTRASSE);
        Carriageway c = b1.carriageways.get(0);
        c.vertices.addAll(List.of(new P(0, 64, 0), new P(1000, 64, 0)));
        c.normalize();
        db.roads.add(b1);
        db.normalize();
        P a = new P(-10, 64, 0), b = new P(1010, 64, 0);
        double plain = new HarlemRouter(db).route(a, b, auto()).roadCost();
        c.segments.get(0).damage = "hole in the floor";
        RoutePlan dam = new HarlemRouter(db).route(a, b, auto());
        check("damage: still used", dam.useRoad());
        check("damage: dearer", dam.roadCost() > plain + 100);
        c.segments.get(0).damage = "";
        HarlemTimings.clearForTest();
        HarlemTimings.record(c.id, 0, 1000, 8000);   // 8 ticks per block: twice as slow as expected
        HarlemRouter.Settings s = auto();
        s.timing = HarlemTimings::factor;
        double slow = new HarlemRouter(db).route(a, b, s).roadCost();
        check("timing: a slow piece costs more", slow > plain * 1.5);
        check("timing: a stop is not a measurement", HarlemTimings.factor("y/0", 0) == 1);
        HarlemTimings.clearForTest();
    }

    /** The bots' loop: in ALWAYS, a short chest trip went 300 blocks to a road end and back without riding. */
    private static void testAlwaysNeedsARide() {
        RoadDb db = new RoadDb();
        Road b13 = RoadDb.newRoad("B13", RoadClass.BUNDESSTRASSE);
        Carriageway c = b13.carriageways.get(0);
        c.vertices.addAll(List.of(new P(655, 88, 513), new P(655, 75, 1278), new P(774, 75, 1626)));
        c.normalize();
        db.roads.add(b13);
        db.normalize();
        HarlemRouter r = new HarlemRouter(db);
        HarlemRouter.Settings s = auto();
        s.mode = HarlemRouter.Mode.ALWAYS;
        s.maxApproach = 512;
        check("always: a short trip walks", !r.route(new P(715, 69, 1318), new P(726, 69, 1302), s).useRoad());
        // 200 blocks along nothing: the only "route" walks to the road end and back without riding.
        RoutePlan p = r.route(new P(900, 69, 1500), new P(900, 69, 1700), s);
        check("always: no route without a ride", !p.useRoad() || firstRide(p) != null);
        check("always: still rides when there is road on the way", r.route(new P(640, 88, 520), new P(660, 75, 1270), s).useRoad());
    }

    private static void testRecorderPausesAfterJump() {
        RoadRecorder rec = new RoadRecorder();
        rec.start();
        for (int x = 0; x <= 30; x++) rec.feed(new P(x, 64, 0));
        rec.feed(new P(0, 64, 0));                       // teleported back to the start
        check("recorder: a jump pauses", rec.paused() && rec.sampleCount() == 31);
        rec.feed(new P(5, 64, 0));
        check("recorder: nothing while away", rec.sampleCount() == 31);
        rec.feed(new P(31, 64, 0));                      // back at the last point
        check("recorder: goes on when back", !rec.paused() && rec.sampleCount() == 32);
    }

    private static void testDuplicateJunctionDropped() {
        RoadDb db = new RoadDb();
        for (String id : List.of("j-1", "j-2")) {
            Junction j = new Junction();
            j.id = id;
            j.members.add(new Ref("x/0", 1));
            j.members.add(new Ref("y/0", 0));
            db.junctions.add(j);
        }
        db.normalize();
        check("duplicate junction dropped", db.junctions.size() == 1 && db.junctions.get(0).id.equals("j-1"));
    }

    private static void testNeverAndClassFilter() {
        HarlemRouter r = new HarlemRouter(autobahn());
        HarlemRouter.Settings s = auto();
        s.mode = HarlemRouter.Mode.NEVER;
        check("never: direct", !r.route(new P(0, 64, -10), new P(2000, 64, -10), s).useRoad());
        s = auto();
        s.autobahn = false;
        check("Autobahn not allowed: direct", !r.route(new P(0, 64, -10), new P(2000, 64, -10), s).useRoad());
    }

    private static void testAlwaysTakesRoadEvenIfDearer() {
        HarlemRouter r = new HarlemRouter(autobahn());
        HarlemRouter.Settings s = auto();
        // Goal far off to the side: walking straight is cheaper, but "always" still rides.
        P start = new P(0, 64, -10), goal = new P(1500, 64, 900);
        s.mode = HarlemRouter.Mode.ALWAYS;
        s.maxApproach = 2000;
        check("always: rides", r.route(start, goal, s).useRoad());
    }

    private static void testRecorderSimplifies() {
        List<P> line = new ArrayList<>();
        for (int x = 0; x <= 100; x++) line.add(new P(x, 64, 0));
        check("straight line keeps two points", RoadRecorder.simplify(line, 0.5).size() == 2);
        List<P> bend = new ArrayList<>();
        for (int x = 0; x <= 50; x++) bend.add(new P(x, 64, 0));
        for (int z = 1; z <= 50; z++) bend.add(new P(50, 64, z));
        List<P> sb = RoadRecorder.simplify(bend, 0.5);
        check("a bend keeps its corner", sb.size() == 3 && sb.get(1).equals(new P(50, 64, 0)));
        List<P> step = new ArrayList<>();
        for (int x = 0; x <= 20; x++) step.add(new P(x, x < 10 ? 64 : 65, 0));
        List<Integer> idx = RoadRecorder.simplifyIndices(step, new TreeSet<>(), 0.5);
        check("a step keeps both sides", idx.contains(9) && idx.contains(10));
    }

    private static void testRecorderBuildsAccessPoints() {
        RoadRecorder rec = new RoadRecorder();
        rec.start();
        for (int x = 0; x <= 200; x++) {
            rec.feed(new P(x, 64, 0));
            if (x == 100) rec.mark(AccessKind.OFF);
        }
        rec.mark(AccessKind.BOTH);
        Road road = RoadDb.newRoad("B7", RoadClass.BUNDESSTRASSE);
        Carriageway c = road.carriageways.get(0);
        check("recording finishes", rec.finish(road, c, 5, 3));
        check("marked vertex is kept", c.vertices.contains(new P(100, 64, 0)) && c.vertices.size() == 3);
        check("two access points", road.access.size() == 2 && road.access.get(0).vertex == 1 && road.access.get(1).vertex == 2);
        check("width applied", c.segments.get(0).width == 5);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passes++;
        } else {
            fails++;
            System.out.println("FAIL: " + name);
        }
    }
}

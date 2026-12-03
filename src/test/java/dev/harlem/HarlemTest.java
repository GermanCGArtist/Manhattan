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
        testRecorderSimplifies();
        testRecorderBuildsAccessPoints();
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

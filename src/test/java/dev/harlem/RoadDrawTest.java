package dev.harlem;

import com.google.gson.JsonObject;
import dev.harlem.draw.AutobahnBuilder;
import dev.harlem.draw.CrossSection;
import dev.harlem.draw.DraftCheck;
import dev.harlem.draw.Finder;
import dev.harlem.draw.RoadDraft;
import dev.harlem.draw.RoadDraft.Place;
import dev.harlem.draw.SeenBlocks;
import dev.harlem.draw.Surface;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import dev.harlem.route.HarlemRouter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Offline checks of road drawing: drafts, the linked Autobahn, the finder, what was seen, the check, publishing. */
public final class RoadDrawTest {
    private static int passes, fails;

    public static void main(String[] args) throws Exception {
        testDrawAndUndo();
        testPaintSplits();
        testRefsFollow();
        testAutobahnLinked();
        testAutobahnUnlink();
        testFailedChangeLeavesNothing();
        testPublishAndSave();
        testDeltaOnClient();
        testMeasure();
        testFinder();
        testFinderSeeds();
        testFinderGapAndUnseen();
        testFinderLevels();
        testFinderFar();
        testCheck();
        testSeenBlocks();
        testFirstPoint();
        testChangedWhilePublishing();
        testPublishKeepsState();
        testStraighten();
        testRecordedLine();
        System.out.println("RoadDrawTest summary: " + passes + " passed, " + fails + " failed.");
        if (fails > 0) System.exit(1);
    }

    // ------------------------------------------------------------------ fixtures

    /** A made-up world: a list of spots per column. */
    private static class Grid implements Surface {
        final Map<Long, List<Spot>> cols = new HashMap<>();
        int x0, z0, x1, z1;   // what was seen

        Grid(int x0, int z0, int x1, int z1) {
            this.x0 = x0;
            this.z0 = z0;
            this.x1 = x1;
            this.z1 = z1;
        }

        static long k(int x, int z) {
            return (long) x << 32 ^ z & 0xffffffffL;
        }

        Grid fill(int ax, int az, int bx, int bz, int y, int block) {
            for (int x = ax; x <= bx; x++) for (int z = az; z <= bz; z++) {
                List<Spot> l = cols.computeIfAbsent(k(x, z), q -> new ArrayList<>());
                l.removeIf(s -> s.y() == y);
                l.add(new Spot(y, block, 15));
                l.sort(java.util.Comparator.comparingInt(Spot::y));
            }
            return this;
        }

        Grid clear(int ax, int az, int bx, int bz) {
            for (int x = ax; x <= bx; x++) for (int z = az; z <= bz; z++) cols.remove(k(x, z));
            return this;
        }

        @Override
        public Spot[] column(int x, int z) {
            if (x < x0 || x > x1 || z < z0 || z > z1) return null;
            List<Spot> l = cols.get(k(x, z));
            return l == null ? NONE : l.toArray(NONE);
        }
    }

    private static final int GRASS = 1, STONE = 2;

    private static RoadDraft draft(RoadDb pub) {
        return new RoadDraft(() -> pub);
    }

    private static Place at(RoadDraft d, Road r, String line, P p) {
        return RoadDraft.nearest(d.view().road(r.id), line, p, 100);
    }

    // ------------------------------------------------------------------ the pen's steps

    private static void testFirstPoint() {
        for (RoadClass c : RoadClass.values()) {
            RoadDraft d = draft(new RoadDb());
            Road[] r = new Road[1];
            d.group(() -> {
                r[0] = d.addRoad(c, RoadDb.OVERWORLD);
                d.extend(r[0].id, RoadDraft.mainLine(r[0]), List.of(new P(0, 64, 0)), false, 3, 3);
            });
            String line = RoadDraft.mainLine(r[0]);
            String again = d.extend(r[0].id, line, List.of(new P(100, 64, 0)), false, 3, 3);
            check("pen: first and second point, " + c, again == null && d.view().road(r[0].id).length() >= 100);
            d.undo();
            d.undo();
            check("pen: road and first point are one step, " + c, d.isEmpty());
        }
    }

    private static void testChangedWhilePublishing() {
        RoadDraft d = draft(new RoadDb());
        Road a = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        d.extend(a.id, RoadDraft.mainLine(a), List.of(new P(0, 64, 0), new P(50, 64, 0)), false, 3, 3);
        Road b = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        d.extend(b.id, RoadDraft.mainLine(b), List.of(new P(0, 64, 90), new P(50, 64, 90)), false, 3, 3);
        JsonObject body = d.publishBody(null, false);
        d.extend(a.id, RoadDraft.mainLine(a), List.of(new P(90, 64, 0)), false, 3, 3);
        d.published(body);
        check("publish: what was drawn meanwhile stays a draft", d.changed(a.id) && !d.changed(b.id) && d.view().road(a.id).length() == 90);
        long base = d.publishBody(null, false).getAsJsonObject("base").get(a.id).getAsLong();
        check("publish: and begins from the published road", base == body.getAsJsonObject("set").getAsJsonArray("roads").get(0).getAsJsonObject().get("updatedMs").getAsLong());
    }

    private static void testPublishKeepsState() {
        RoadDb pub = new RoadDb();
        Road r = RoadDb.newRoad("S1", RoadClass.STRASSE);
        r.carriageways.get(0).vertices.addAll(List.of(new P(0, 64, 0), new P(50, 64, 0), new P(100, 64, 0)));
        r.carriageways.get(0).normalize();
        pub.upsert(r);
        RoadDraft d = draft(pub);
        d.movePoint(r.id, RoadDraft.mainLine(r), 2, new P(100, 64, 20));
        pub.road(r.id).status = RoadDb.Status.CLOSED;
        pub.road(r.id).carriageways.get(0).segments.get(0).damage = "hole";
        pub.road(r.id).carriageways.get(0).segments.get(1).damage = "other hole";
        Road sent = RoadDb.roadFromJson(d.publishBody(null, false).getAsJsonObject("set").getAsJsonArray("roads").get(0).getAsJsonObject());
        check("publish: closed meanwhile stays closed", sent.status == RoadDb.Status.CLOSED);
        check("publish: damage stays on an unchanged piece only", sent.carriageways.get(0).segments.get(0).damage.equals("hole")
                && !"other hole".equals(sent.carriageways.get(0).segments.get(1).damage));
    }

    private static void testStraighten() {
        RoadDraft d = draft(new RoadDb());
        Road r = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        String line = RoadDraft.mainLine(r);
        List<P> pts = new ArrayList<>();
        for (int i = 0; i <= 10; i++) pts.add(new P(i * 20, 64, i % 2));
        d.extend(r.id, line, pts, false, 3, 3);
        d.addAccess(at(d, r, line, new P(100, 64, 1)), AccessKind.BOTH);
        check("straighten: works", d.straighten(r.id, line, 2.5) == null);
        Road now = d.view().road(r.id);
        check("straighten: fewer points, the entry stays", now.carriageways.get(0).vertices.size() < 11
                && now.carriageways.get(0).vertices.get(now.access.get(0).vertex).x() == 100);
    }

    private static void testRecordedLine() {
        var rec = new dev.harlem.record.RoadRecorder();
        rec.start(24);
        for (int x = 0; x <= 600; x += 12) {   // a fast glide
            rec.feed(new P(x, 64, 0));
            if (x == 300) rec.mark(AccessKind.ON);
        }
        check("record: gliding is no teleport", !rec.paused() && rec.sampleCount() == 51);
        rec.feed(new P(3000, 64, 0));
        check("record: a teleport pauses", rec.paused());
        var line = rec.take(1.2);
        check("record: ends and the access point", line.points().size() == 3 && line.marks().get(0).at().x() == 300 && !rec.active());
        rec.start(24);
        check("record: too short gives nothing", rec.take(1.2) == null);
    }

    // ------------------------------------------------------------------ drafts

    private static void testDrawAndUndo() {
        RoadDb pub = new RoadDb();
        RoadDraft d = draft(pub);
        Road s = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        String line = RoadDraft.mainLine(s);
        check("draw: named S1", s.name.equals("S1"));
        d.extend(s.id, line, List.of(new P(0, 64, 0)), false, 5, 4);
        d.extend(s.id, line, List.of(new P(5000, 64, 0)), false, 5, 4);
        check("draw: 5 km in two clicks", d.view().road(s.id).length() == 5000 && d.view().road(s.id).carriageways.get(0).segments.get(0).width == 5);
        check("draw: bots do not see it", pub.roads.isEmpty());
        d.extend(s.id, line, List.of(new P(-50, 64, 0)), true, 5, 4);
        check("draw: on at the start", d.view().road(s.id).carriageways.get(0).vertices.get(0).x() == -50);
        d.undo();
        d.undo();
        check("undo: two steps", d.view().road(s.id).carriageways.get(0).vertices.size() == 1);
        d.redo();
        check("redo: one step", d.view().road(s.id).length() == 5000);
        d.discard();
        check("discard", d.isEmpty() && d.view().roads.isEmpty());
        d.undo();
        check("discard can be undone", !d.isEmpty());
    }

    private static void testPaintSplits() {
        RoadDraft d = draft(new RoadDb());
        Road s = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        String line = RoadDraft.mainLine(s);
        d.extend(s.id, line, List.of(new P(0, 64, 0), new P(1000, 64, 0), new P(2000, 64, 0)), false, 3, 3);
        check("paint: ok", d.paint(at(d, s, line, new P(1200, 64, 0)), at(d, s, line, new P(400, 64, 0)), SectionType.BRIDGE) == null);
        var c = d.view().road(s.id).carriageways.get(0);
        check("paint: points where it begins and ends", c.vertices.equals(List.of(new P(0, 64, 0), new P(400, 64, 0), new P(1000, 64, 0), new P(1200, 64, 0), new P(2000, 64, 0))));
        check("paint: only the stretch", !c.segments.get(0).noAccess && c.segments.get(1).noAccess && c.segments.get(2).type == SectionType.BRIDGE && !c.segments.get(3).noAccess);
        d.paint(at(d, s, line, new P(500, 64, 0)), at(d, s, line, new P(600, 64, 0)), SectionType.NORMAL);
        c = d.view().road(s.id).carriageways.get(0);
        check("paint: inside one piece", c.vertices.size() == 7 && c.segments.get(1).noAccess && !c.segments.get(2).noAccess && c.segments.get(3).noAccess);
        d.undo();
        check("paint: one step of undo", d.view().road(s.id).carriageways.get(0).vertices.size() == 5);
        d.paint(at(d, s, line, new P(0, 64, 0)), at(d, s, line, new P(2000, 64, 0)), SectionType.TUNNEL);
        check("paint: all of it adds no points", d.view().road(s.id).carriageways.get(0).vertices.size() == 5
                && d.view().road(s.id).carriageways.get(0).segments.stream().allMatch(x -> x.type == SectionType.TUNNEL));
        check("paint: nothing is too short", d.paint(at(d, s, line, new P(50, 64, 0)), at(d, s, line, new P(50, 64, 0)), SectionType.BRIDGE) != null);
    }

    private static void testRefsFollow() {
        RoadDraft d = draft(new RoadDb());
        Road a = d.addRoad(RoadClass.BUNDESSTRASSE, RoadDb.OVERWORLD), b = d.addRoad(RoadClass.BUNDESSTRASSE, RoadDb.OVERWORLD);
        String la = RoadDraft.mainLine(a), lb = RoadDraft.mainLine(b);
        d.extend(a.id, la, List.of(new P(0, 64, 0), new P(1000, 64, 0)), false, 3, 3);
        d.extend(b.id, lb, List.of(new P(500, 64, 0), new P(500, 64, 900)), false, 3, 3);
        check("junction: made in the middle of a piece", d.addJunction(at(d, a, la, new P(500, 64, 0)), at(d, b, lb, new P(500, 64, 0))) == null);
        check("junction: a point was added for it", d.view().road(a.id).carriageways.get(0).vertices.size() == 3);
        check("access: ok", d.addAccess(at(d, a, la, new P(800, 64, 0)), AccessKind.BOTH) == null);
        d.insertPoint(a.id, la, 0, new P(250, 64, 3));
        RoadDb v = d.view();
        check("junction follows", v.posOf(v.junctions.get(0).members.get(0)).equals(new P(500, 64, 0)));
        Road r = v.road(a.id);
        check("access follows", r.carriageways.get(0).vertices.get(r.access.get(0).vertex).x() == 800);
        d.replaceBetween(a.id, la, 0, 2, List.of(new P(100, 64, 9), new P(200, 64, 9), new P(300, 64, 9)));
        v = d.view();
        check("suggestion put in: points between replaced", v.road(a.id).carriageways.get(0).vertices.size() == 7);
        check("suggestion put in: junction still right", v.posOf(v.junctions.get(0).members.get(0)).equals(new P(500, 64, 0)));
        d.removePoint(a.id, la, 4);
        check("removing its point drops the junction", d.view().junctions.isEmpty());
        d.undo();
        d.deleteRoad(b.id);
        check("deleting a road drops its junction", d.view().junctions.isEmpty() && d.view().roads.size() == 1);
    }

    private static void testAutobahnLinked() {
        RoadDraft d = draft(new RoadDb());
        Road a = d.addRoad(RoadClass.AUTOBAHN, RoadDb.OVERWORLD);
        String mid = RoadDraft.centreId(a.id);
        check("autobahn: drawn by its middle line", RoadDraft.mainLine(a).equals(mid));
        d.extend(a.id, mid, List.of(new P(0, 64, 0), new P(1000, 64, 0), new P(1000, 64, 1000)), false, 3, 4);
        Road r = d.view().road(a.id);
        var f = r.carriageways.get(0);
        var b = r.carriageways.get(1);
        check("autobahn: two lanes, 4 apart", f.vertices.get(0).equals(new P(0, 64, 2)) && b.vertices.get(2).equals(new P(0, 64, -2)));
        check("autobahn: keeps to the right, also round the bend", f.vertices.get(1).equals(new P(998, 64, 2)) && b.vertices.get(1).equals(new P(1002, 64, -2)));
        check("autobahn: one-way each", f.oneWay && b.oneWay && f.vertices.get(2).z() == 1000 && b.vertices.get(0).z() == 1000);
        d.editCentre(a.id, c -> c.leftHand = true);
        check("autobahn: swapped sides", d.view().road(a.id).carriageways.get(0).vertices.get(0).equals(new P(0, 64, -2)));
        d.undo();
        d.paint(at(d, a, mid, new P(200, 64, 0)), at(d, a, mid, new P(400, 64, 0)), SectionType.BRIDGE);
        r = d.view().road(a.id);
        check("autobahn: a bridge in both directions", r.carriageways.get(0).segments.get(1).noAccess && r.carriageways.get(1).segments.get(2).noAccess
                && !r.carriageways.get(1).segments.get(1).noAccess);
        check("autobahn: an exit on one direction", d.addAccess(at(d, a, f.id, new P(700, 64, 2)), AccessKind.OFF) == null);
        r = d.view().road(a.id);
        check("autobahn: not mirrored", r.access.size() == 1 && r.carriageways.get(0).vertices.get(r.access.get(0).vertex).equals(new P(700, 64, 2)));
        d.movePoint(a.id, mid, 0, new P(0, 64, 10));
        d.insertPoint(a.id, mid, 0, new P(100, 64, 10));
        r = d.view().road(a.id);
        check("autobahn: the exit follows", Math.abs(r.carriageways.get(0).vertices.get(r.access.get(0).vertex).x() - 700) <= 1);
        check("autobahn: an entry on the middle line is refused", d.addAccess(at(d, a, mid, new P(700, 64, 0)), AccessKind.ON) != null);
        check("autobahn: a linked lane cannot be moved alone", d.movePoint(a.id, f.id, 1, new P(5, 64, 5)) != null);
    }

    private static void testAutobahnUnlink() {
        RoadDraft d = draft(new RoadDb());
        Road a = d.addRoad(RoadClass.AUTOBAHN, RoadDb.OVERWORLD);
        String mid = RoadDraft.centreId(a.id), f = a.id + "/0", b = a.id + "/1";
        d.extend(a.id, mid, List.of(new P(0, 64, 0), new P(1000, 64, 0)), false, 3, 4);
        check("unlink: ok", d.setLinked(at(d, a, mid, new P(300, 64, 0)), at(d, a, mid, new P(600, 64, 0)), false) == null);
        Road r = d.view().road(a.id);
        check("unlink: only the stretch", !r.centre.pieces.get(0).unlinked && r.centre.pieces.get(1).unlinked && !r.centre.pieces.get(2).unlinked);
        check("unlink: nothing moved yet", r.carriageways.get(0).vertices.size() == 4);
        check("unlink: one direction goes round", d.insertPoint(a.id, f, 1, new P(450, 64, 80)) == null);
        check("unlink: the other through a tunnel", d.paint(at(d, a, b, new P(550, 64, -2)), at(d, a, b, new P(350, 64, -2)), SectionType.TUNNEL) == null);
        r = d.view().road(a.id);
        check("unlink: each its own points", r.carriageways.get(0).vertices.contains(new P(450, 64, 80)) && r.carriageways.get(1).vertices.size() == 6);
        check("unlink: the tunnel is only there", r.carriageways.get(1).segments.stream().filter(s -> s.type == SectionType.TUNNEL).count() == 1
                && r.carriageways.get(0).segments.stream().noneMatch(s -> s.noAccess));
        boolean order = true;
        for (int i = 0; i + 1 < r.carriageways.get(1).vertices.size(); i++) order &= r.carriageways.get(1).vertices.get(i).x() > r.carriageways.get(1).vertices.get(i + 1).x();
        check("unlink: still in order of travel", order);
        d.movePoint(a.id, mid, 0, new P(-100, 64, 0));
        r = d.view().road(a.id);
        check("unlink: own points stay when the middle line moves elsewhere", r.carriageways.get(0).vertices.contains(new P(450, 64, 80)) && r.carriageways.get(1).vertices.size() == 6);
        check("unlink: no cutting it through the middle line", d.insertPoint(a.id, mid, 1, new P(450, 64, 0)) != null);
        Place p0 = at(d, a, mid, new P(310, 64, 0)), p1 = at(d, a, mid, new P(590, 64, 0));
        check("link: warns that points are lost", d.linkingLoses(p0, p1));
        d.setLinked(p0, p1, true);
        check("link: together again", d.view().road(a.id).carriageways.get(0).vertices.size() == 4 && d.view().road(a.id).carriageways.get(1).vertices.size() == 4);
        RoadDraft again = draft(new RoadDb());
        d.undo();
        again.load(d.toJson());
        check("unlink: survives the file", again.view().road(a.id).centre.pieces.get(1).unlinked && again.view().road(a.id).carriageways.get(1).vertices.size() == 6);
    }

    private static void testFailedChangeLeavesNothing() {
        RoadDraft d = draft(new RoadDb());
        Road a = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD), b = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD);
        String la = RoadDraft.mainLine(a), lb = RoadDraft.mainLine(b);
        d.extend(a.id, la, List.of(new P(0, 64, 0), new P(100, 64, 0)), false, 3, 3);
        d.extend(b.id, lb, List.of(new P(0, 64, 50), new P(100, 64, 50)), false, 3, 3);
        String before = d.toJson();
        check("too far for a junction", d.addJunction(at(d, a, la, new P(50, 64, 0)), at(d, b, lb, new P(50, 64, 50))) != null);
        check("and nothing was changed", d.toJson().equals(before));
        d.undo();
        check("undo goes back to the step before", d.view().road(b.id).length() == 0);
    }

    private static void testPublishAndSave() {
        Harlem.resetForTest(new RoadDb());
        RoadDraft d = new RoadDraft(Harlem::db);
        Road s = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD), p = d.addRoad(RoadClass.PATH, RoadDb.OVERWORLD);
        String ls = RoadDraft.mainLine(s), lp = RoadDraft.mainLine(p);
        d.extend(s.id, ls, List.of(new P(0, 64, 0), new P(400, 64, 0)), false, 3, 3);
        d.extend(p.id, lp, List.of(new P(200, 64, 1), new P(200, 64, 30)), false, 1, 2);
        RoadDb.Destination dest = new RoadDb.Destination();
        dest.id = "d-1";
        dest.pos = new P(200, 64, 31);
        d.putDestination(dest);
        d.toggleEnd("d-1", at(d, p, lp, new P(200, 64, 30)));
        JsonObject one = d.publishBody(Set.of(s.id), false);
        check("publish one road: the other part waits", one.getAsJsonObject("set").getAsJsonArray("roads").size() == 1 && one.getAsJsonObject("set").getAsJsonArray("destinations").isEmpty());
        JsonObject[] res = {null};
        Harlem.publish(one, r -> res[0] = r);
        d.published(one);
        check("publish: taken over without a server", res[0].get("ok").getAsBoolean() && Harlem.db().roads.size() == 1 && Harlem.hasUnsynced());
        check("publish: the rest is still a draft", !d.isEmpty() && d.changedRoads().equals(Set.of(p.id)) && d.view().roads.size() == 2);
        JsonObject all = d.publishBody(null, false);
        Harlem.publish(all, r -> {});
        d.published(all);
        check("publish: all", d.isEmpty() && Harlem.db().roads.size() == 2 && Harlem.db().destinations.size() == 1);
        check("publish: bots use it", new HarlemRouter(Harlem.db()).route(new P(190, 64, 3), new P(200, 64, 31), new HarlemRouter.Settings()).useRoad());
        d.deleteRoad(p.id);
        JsonObject del = d.publishBody(null, false);
        Harlem.publish(del, r -> {});
        d.published(del);
        check("publish: a deleted path takes its end along", Harlem.db().roads.size() == 1 && Harlem.db().destinations.get(0).ends.isEmpty() && d.isEmpty());
    }

    private static void testDeltaOnClient() {
        List<JsonObject> sent = new ArrayList<>();
        Harlem.resetForTest(new RoadDb());
        Harlem.setUplink(new Harlem.Uplink() {
            @Override
            public boolean connected() {
                return true;
            }

            @Override
            public void send(String type, JsonObject body) {
                body = body.deepCopy();
                body.addProperty("type", type);
                sent.add(body);
            }
        });
        Harlem.onConnected(2);
        RoadDb server = new RoadDb();
        server.revision = 5;
        Road s = RoadDb.newRoad("S1", RoadClass.STRASSE);
        s.carriageways.get(0).vertices.addAll(List.of(new P(0, 64, 0), new P(10, 64, 0)));
        s.carriageways.get(0).normalize();
        server.roads.add(s);
        JsonObject sync = new JsonObject();
        sync.addProperty("revision", 5);
        sync.add("db", server.toJsonObject());
        Harlem.applyServerSync(sync);
        RoadDb before = Harlem.db();
        Harlem.applyDelta(RoadDb.parse("{\"from\":5,\"revision\":6,\"set\":{},\"removed\":{},\"segments\":[{\"road\":\"" + s.id + "\",\"carriageway\":\"" + s.id + "/0\",\"segment\":0,\"status\":\"DEGRADED\",\"note\":\"hole\"}]}"));
        check("delta: one piece", Harlem.db().roads.get(0).carriageways.get(0).segments.get(0).status == RoadDb.Status.DEGRADED);
        check("delta: the old database is untouched", before.roads.get(0).carriageways.get(0).segments.get(0).status == RoadDb.Status.OPEN);
        sent.clear();
        Harlem.applyDelta(RoadDb.parse("{\"from\":8,\"revision\":9,\"set\":{},\"removed\":{\"roads\":[\"" + s.id + "\"]}}"));
        check("delta: a missed one is asked for, not guessed", Harlem.db().roads.size() == 1 && sent.size() == 1
                && sent.get(0).get("type").getAsString().equals("road_request") && sent.get(0).get("have").getAsLong() == 6);
        Harlem.applyDelta(RoadDb.parse("{\"from\":6,\"revision\":7,\"set\":{},\"removed\":{\"roads\":[\"" + s.id + "\"]}}"));
        check("delta: removed", Harlem.db().roads.isEmpty());
        Harlem.setUplink(null);
        Harlem.resetForTest(new RoadDb());
    }

    // ------------------------------------------------------------------ measuring, finding

    private static void testMeasure() {
        Grid g = new Grid(-50, -50, 50, 50).fill(-50, -50, 50, 50, 64, GRASS).fill(-50, -2, 50, 2, 64, STONE);
        var m = CrossSection.measure(g, new P(7, 64, 2));
        check("measure: middle and width", m.middle().equals(new P(7, 64, 0)) && m.width() == 5);
        check("measure: a plain is no road", CrossSection.measure(g, new P(7, 64, 30)).width() == 0);
        check("measure: nothing there", CrossSection.measure(g, new P(7, 90, 2)) == null);
    }

    private static Finder finder(Grid g, P a, P b) {
        return new Finder(g, a, b, new int[0], 500_000);
    }

    /** An L-shaped stone road in a meadow. */
    private static Grid bend() {
        return new Grid(-20, -20, 220, 220).fill(-20, -20, 220, 220, 64, GRASS).fill(0, 0, 200, 4, 64, STONE).fill(196, 0, 200, 200, 64, STONE);
    }

    private static void testFinder() {
        var r = finder(bend(), new P(0, 64, 2), new P(198, 64, 200)).find(0, () -> false);
        check("finder: found", r.outcome() == Finder.Outcome.FOUND);
        boolean on = true;
        for (P p : r.line()) on &= p.z() <= 4 && p.z() >= 0 || p.x() >= 196;
        check("finder: stays on the road, not across the grass", on && r.line().get(0).equals(new P(0, 64, 2)) && r.line().get(r.line().size() - 1).equals(new P(198, 64, 200)));
        check("finder: few points", r.line().size() <= 8);
        check("finder: always the same", r.line().equals(finder(bend(), new P(0, 64, 2), new P(198, 64, 200)).find(0, () -> false).line()));
        check("finder: can be stopped", finder(new Grid(0, 0, 900, 900).fill(0, 0, 900, 900, 64, GRASS).fill(0, 0, 0, 0, 64, STONE), new P(0, 64, 0), new P(900, 64, 900)).find(0, () -> true).outcome() != Finder.Outcome.NO_OTHER);
    }

    private static void testFinderSeeds() {
        // a ring road: two ways from west to east
        Grid g = new Grid(-20, -120, 320, 120).fill(-20, -120, 320, 120, 64, GRASS)
                .fill(0, -80, 300, -76, 64, STONE).fill(0, 90, 300, 94, 64, STONE).fill(0, -80, 4, 94, 64, STONE).fill(296, -80, 300, 94, 64, STONE);
        Finder f = finder(g, new P(2, 64, 0), new P(298, 64, 0));
        var a = f.find(0, () -> false);
        var b = f.find(1, () -> false);
        check("seeds: two ways", a.outcome() == Finder.Outcome.FOUND && b.outcome() == Finder.Outcome.FOUND);
        check("seeds: the other way round", a.line().stream().anyMatch(p -> p.z() < -70) && b.line().stream().anyMatch(p -> p.z() > 85));
        check("seeds: back to the first is the same", f.find(0, () -> false).line().equals(a.line()));
        check("seeds: asked directly, the same too", finder(g, new P(2, 64, 0), new P(298, 64, 0)).find(1, () -> false).line().equals(b.line()));
        Grid one = new Grid(-20, -40, 220, 40).fill(0, 0, 200, 4, 64, STONE);
        check("seeds: no other route on a single road", finder(one, new P(0, 64, 2), new P(200, 64, 2)).find(1, () -> false).outcome() == Finder.Outcome.NO_OTHER);
    }

    private static void testFinderGapAndUnseen() {
        Grid g = new Grid(-20, -40, 220, 40).fill(0, 0, 200, 4, 64, STONE).clear(100, 0, 103, 4);
        var r = finder(g, new P(0, 64, 2), new P(200, 64, 2)).find(0, () -> false);
        check("gap: said, not guessed", r.outcome() == Finder.Outcome.GAP && r.stop().x() == 99);
        Grid u = new Grid(-20, -40, 120, 40).fill(0, 0, 200, 4, 64, STONE);
        check("unseen: the goal", finder(u, new P(0, 64, 2), new P(200, 64, 2)).find(0, () -> false).outcome() == Finder.Outcome.UNSEEN);
        Grid hole = new Grid(-20, -40, 220, 40) {
            @Override
            public Spot[] column(int x, int z) {
                return x >= 100 && x < 116 ? null : super.column(x, z);
            }
        };
        hole.fill(0, 0, 200, 4, 64, STONE);
        var s = finder(hole, new P(0, 64, 2), new P(200, 64, 2)).find(0, () -> false);
        check("unseen: where the flight left a hole", s.outcome() == Finder.Outcome.UNSEEN && s.stop().x() == 99);
    }

    private static void testFinderLevels() {
        // the same road twice, 20 blocks above each other
        Grid g = new Grid(-20, -40, 220, 40).fill(0, 0, 200, 4, 64, STONE).fill(0, 0, 200, 4, 84, STONE);
        var r = finder(g, new P(0, 84, 2), new P(200, 84, 2)).find(0, () -> false);
        check("levels: stays on the bridge", r.outcome() == Finder.Outcome.FOUND && r.line().stream().allMatch(p -> p.y() == 84));
        check("levels: no jump down", finder(g, new P(0, 84, 2), new P(200, 64, 2)).find(0, () -> false).outcome() == Finder.Outcome.GAP);
    }

    private static void testFinderFar() {
        Grid g = new Grid(-20, -60, 5020, 160).fill(-20, -60, 5020, 160, 64, GRASS);
        for (int x = 0; x <= 5000; x++) {
            int z = (int) Math.round(50 + 45 * Math.sin(x / 120.0));
            g.fill(x, z - 3, x, z + 3, 64, STONE);
        }
        SeenBlocks seen = new SeenBlocks(null, 0);
        seen.number("?");
        int grass = seen.number("grass"), stone = seen.number("stone");
        for (int cx = 0; cx < 312; cx++) for (int cz = -3; cz < 9; cz++) {
            Surface.Spot[][] cols = new Surface.Spot[256][];
            for (int i = 0; i < 256; i++) cols[i] = g.cols.getOrDefault(Grid.k(cx * 16 + i / 16, cz * 16 + i % 16), List.of()).toArray(Surface.NONE);
            seen.put(cx, cz, cols);
        }
        check("far: block numbers", grass == GRASS && stone == STONE);
        long t = System.nanoTime();
        var r = new Finder(seen, new P(0, 64, 50), new P(4980, 64, (int) Math.round(50 + 45 * Math.sin(4980 / 120.0))), new int[0], 3_000_000).find(0, () -> false);
        long ms = (System.nanoTime() - t) / 1_000_000;
        System.out.println("  finder over 5 km of winding road: " + ms + " ms, " + r.line().size() + " points");
        check("far: found", r.outcome() == Finder.Outcome.FOUND);
        check("far: quick enough", ms < 15_000);
    }

    // ------------------------------------------------------------------ check, files

    private static void testCheck() {
        RoadDraft d = draft(new RoadDb());
        Road s = d.addRoad(RoadClass.STRASSE, RoadDb.OVERWORLD), p = d.addRoad(RoadClass.PATH, RoadDb.OVERWORLD);
        String ls = RoadDraft.mainLine(s);
        d.extend(s.id, ls, List.of(new P(0, 84, 2), new P(300, 84, 2)), false, 5, 4);
        d.extend(p.id, RoadDraft.mainLine(p), List.of(new P(150, 84, 9), new P(150, 84, 20)), false, 1, 2);
        Grid g = new Grid(-20, -40, 250, 60).fill(-20, -40, 250, 60, 64, GRASS).fill(0, 0, 100, 4, 84, STONE).fill(0, -20, 49, 30, 84, GRASS).fill(0, 0, 49, 4, 84, STONE);
        g.fill(104, 0, 250, 4, 84, STONE).fill(104, -20, 250, 30, 84, GRASS).fill(104, 0, 250, 4, 84, STONE);
        List<DraftCheck.Issue> is = DraftCheck.check(d.view(), d.changedRoads(), g, q -> null);
        check("check: the gap", has(is, "gap") && is.stream().filter(i -> i.text().contains("gap")).findFirst().get().at().x() == 101);
        check("check: an unpainted bridge", has(is, "Looks like a bridge"));
        check("check: unseen is not called fine", is.stream().anyMatch(i -> i.unchecked() && i.text().startsWith("50 blocks")));
        check("check: the path ends short of the road", has(is, "without meeting it"));
        check("check: the path leads nowhere", has(is, "no destination"));
        d.paint(at(d, s, ls, new P(48, 84, 2)), at(d, s, ls, new P(106, 84, 2)), SectionType.BRIDGE);
        check("check: painted, it is fine", !has(DraftCheck.check(d.view(), Set.of(s.id), g, q -> null), "bridge"));
        d.editStretch(at(d, s, ls, new P(48, 84, 2)), at(d, s, ls, new P(106, 84, 2)), x -> x.noAccess = false);
        check("check: a bridge with access", has(DraftCheck.check(d.view(), Set.of(s.id), g, q -> null), "may step off"));
    }

    private static boolean has(List<DraftCheck.Issue> is, String text) {
        return is.stream().anyMatch(i -> i.text().contains(text));
    }

    private static void testSeenBlocks() throws Exception {
        Path dir = Files.createTempDirectory("seen-");
        try {
            SeenBlocks a = new SeenBlocks(dir, 1 << 20);
            int stone = a.number("minecraft:stone");
            Surface.Spot[][] cols = new Surface.Spot[256][];
            for (int i = 0; i < 256; i++) cols[i] = i == 17 ? new Surface.Spot[]{new Surface.Spot(-60, stone, 2), new Surface.Spot(319, stone, 15)} : Surface.NONE;
            for (int k = -40; k < 40; k++) a.put(k * 16, -3, cols);   // 80 regions: more than stay in memory
            a.save();
            SeenBlocks b = new SeenBlocks(dir, 1 << 20);
            Surface.Spot[] c = b.column(-40 * 256 + 1, -48 + 1);
            check("seen: read back", c != null && c.length == 2 && c[0].equals(new Surface.Spot(-60, stone, 2)) && c[1].y() == 319);
            check("seen: empty is not unseen", b.column(0, -48) != null && b.column(0, -48).length == 0 && b.column(0, 500) == null);
            check("seen: names", b.blockName(stone).equals("minecraft:stone"));
            long size = b.size();
            SeenBlocks small = new SeenBlocks(dir, size / 2);
            small.save();
            check("seen: kept under its limit", small.size() <= size / 2 && small.size() > 0);
            small.clear();
            check("seen: deleted", small.size() == 0 && small.column(1, -47) == null);
        } finally {
            try (var l = Files.list(dir)) {
                for (Path p : l.toList()) Files.delete(p);
            }
            Files.delete(dir);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) passes++;
        else {
            fails++;
            System.out.println("FAIL: " + name);
        }
    }
}

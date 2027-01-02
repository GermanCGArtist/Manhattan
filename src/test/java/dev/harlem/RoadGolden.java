package dev.harlem;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Destination;
import dev.harlem.model.RoadDb.Junction;
import dev.harlem.model.RoadDb.Link;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import dev.harlem.model.RoadDb.Status;
import dev.harlem.route.HarlemRouter;
import dev.harlem.route.RoutePlan;
import dev.harlem.route.RoutePlan.Ride;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Trips that the client and the Engine must plan alike: made-up networks, changes to them, and what the router says.
 * The file is checked here and by the Engine's tests (rust/engine/src/harlem/tests.rs). After a wanted change to the
 * router: run with {@code --write} and change the Engine until its tests pass again.
 */
public final class RoadGolden {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        if (args.length > 1 && args[1].equals("--write")) {
            JsonArray all = new JsonArray();
            for (int seed = 1; seed <= 12; seed++) network(seed, all);
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < all.size(); i++) sb.append(GSON.toJson(all.get(i))).append(i + 1 < all.size() ? ",\n" : "\n]\n");
            Files.createDirectories(file.getParent());
            Files.writeString(file, sb, StandardCharsets.UTF_8);
        }
        RoadDb db = null;
        JsonArray last = null;
        int trips = 0, roads = 0, escapes = 0, rides = 0, wrong = 0;
        for (JsonElement e : JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray()) {
            JsonObject c = e.getAsJsonObject();
            RoadDb before = db;
            db = next(db, c);
            HarlemRouter router = new HarlemRouter(db);
            if (c.has("open")) {
                String open = stillOpen(new HarlemRouter(before), last, router);
                rides += open.length();
                if (!open.equals(c.get("open").getAsString())) {
                    wrong++;
                    System.out.println("FAIL: rides still open " + c.get("open").getAsString() + "\n  now " + open);
                }
            }
            last = c.getAsJsonArray("trips");
            for (JsonElement q : c.getAsJsonArray("trips")) {
                JsonObject want = q.getAsJsonObject(), got = answer(router, want);
                trips++;
                if (want.get("plan").getAsString().contains("R ")) roads++;
                if (!want.get("off").getAsString().isEmpty()) escapes++;
                if (!same(want, got)) {
                    wrong++;
                    System.out.println("FAIL: " + want + "\n  now " + got);
                }
            }
        }
        System.out.println("RoadGolden summary: " + (trips - wrong) + " passed, " + wrong + " failed (" + roads + " by road, " + escapes + " off a bridge, " + rides + " rides across a change).");
        if (wrong > 0 || roads < 100 || escapes < 20 || rides < 50) System.exit(1);
    }

    /** For every ride of those trips, whether it can go on after the change: 1 or 0. */
    private static String stillOpen(HarlemRouter before, JsonArray trips, HarlemRouter now) {
        StringBuilder sb = new StringBuilder();
        for (JsonElement t : trips) for (RoutePlan.Leg l : plan(before, t.getAsJsonObject()).legs())
            if (l instanceof Ride r) sb.append(now.stillOpen(r, 0) ? '1' : '0');
        return sb.toString();
    }

    private static RoadDb next(RoadDb before, JsonObject c) {
        return c.has("db") ? RoadDb.fromJson(c.getAsJsonObject("db")) : changed(before, c.getAsJsonObject("delta"));
    }

    private static RoadDb changed(RoadDb before, JsonObject delta) {
        RoadDb db = Harlem.merge(before, delta);
        db.revision = delta.get("revision").getAsLong();
        return db;
    }

    private static boolean same(JsonObject a, JsonObject b) {
        for (String k : new String[]{"plan", "off"}) if (!a.get(k).equals(b.get(k))) return false;
        return Math.abs(a.get("cost").getAsDouble() - b.get("cost").getAsDouble()) < 1e-6;
    }

    /** The trip with its answer: {from, to, mode, no (classes), dim} and {plan, cost, off}. */
    private static JsonObject answer(HarlemRouter router, JsonObject trip) {
        HarlemRouter.Settings s = settings(trip);
        P from = at(trip, "from"), to = at(trip, "to");
        RoutePlan plan = plan(router, trip);
        JsonObject out = trip.deepCopy();
        StringBuilder sb = new StringBuilder();
        for (RoutePlan.Leg l : plan.legs()) {
            switch (l) {
                case RoutePlan.Walk w -> sb.append("W ").append(w.target().text()).append("; ");
                case RoutePlan.Goal g -> sb.append("G");
                case Ride r -> sb.append(text(r)).append("; ");
            }
        }
        out.addProperty("plan", sb.toString());
        out.addProperty("cost", plan.useRoad() ? plan.roadCost() : -1);
        StringBuilder off = new StringBuilder();
        HarlemRouter.Standing shut = router.closedAt(from, s.dimension);
        if (shut != null) {
            off.append(router.besideOnRoad(shut, to) ? "beside; " : "on; ");
            for (HarlemRouter.Escape x : router.escapes(shut, from)) off.append(x.withTraffic() ? "+" : "-").append(text(x.ride())).append("; ");
        }
        out.addProperty("off", off.toString());
        return out;
    }

    private static HarlemRouter.Settings settings(JsonObject trip) {
        HarlemRouter.Settings s = new HarlemRouter.Settings();
        s.mode = HarlemRouter.Mode.parse(trip.get("mode").getAsString());
        s.autobahn = !trip.get("no").getAsString().contains("A");
        s.strasse = !trip.get("no").getAsString().contains("S");
        s.dimension = trip.get("dim").getAsString();
        return s;
    }

    private static RoutePlan plan(HarlemRouter router, JsonObject trip) {
        return router.route(at(trip, "from"), at(trip, "to"), settings(trip));
    }

    private static String text(Ride r) {
        StringBuilder sb = new StringBuilder("R ").append(r.roadName()).append(' ').append(r.points().get(0).text());
        for (int i = 0; i < r.pieces().size(); i++) {
            RoutePlan.Piece p = r.pieces().get(i);
            sb.append(" [").append(p.carriageway()).append('#').append(p.segment()).append(' ').append(p.width()).append('x').append(p.headroom());
            if (p.flags().allowBreak) sb.append('b');
            if (p.flags().allowFighting) sb.append('f');
            if (p.exitHere()) sb.append('e');
            if (p.closedOff()) sb.append('c');
            sb.append("] ").append(r.points().get(i + 1).text());
        }
        return sb.toString();
    }

    private static P at(JsonObject o, String key) {
        JsonArray a = o.getAsJsonArray(key);
        return new P(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    // ------------------------------------------------------------------ made-up networks

    private static void network(int seed, JsonArray out) {
        Random rnd = new Random(seed);
        RoadDb db = new RoadDb();
        db.revision = 1;
        int count = 5 + rnd.nextInt(6);
        for (int i = 0; i < count; i++) {
            RoadClass c = i == 0 ? RoadClass.AUTOBAHN : i % 3 == 0 ? RoadClass.BUNDESSTRASSE : RoadClass.STRASSE;
            db.roads.add(road(rnd, "r" + i, c.prefix + i, c, i % 2 == 0));
        }
        ramps(rnd, db);
        for (int i = 0; i < 3; i++) path(rnd, db, i);
        crossings(rnd, db);
        db.roads.get(rnd.nextInt(db.roads.size())).status = Status.values()[rnd.nextInt(4)];
        if (seed % 4 == 0) db.roads.get(db.roads.size() - 4).dimension = "minecraft:the_nether";
        JsonObject json = db.toJsonObject();
        if (seed % 5 == 0) {   // as 3.6 wrote it
            json.addProperty("schema", 1);
            for (JsonElement r : json.getAsJsonArray("roads")) for (JsonElement c : r.getAsJsonObject().getAsJsonArray("carriageways"))
                for (JsonElement s : c.getAsJsonObject().getAsJsonArray("segments")) s.getAsJsonObject().remove("type");
        }
        JsonObject first = new JsonObject();
        first.add("db", json);
        RoadDb now = next(null, first);
        trips(rnd, now, first);
        out.add(first);

        // A change as the fleet server sends it: a piece closed, one damaged, a road set anew, one gone.
        JsonObject delta = new JsonObject(), set = new JsonObject(), removed = new JsonObject();
        delta.addProperty("from", 1);
        delta.addProperty("revision", 2);
        JsonArray roads = new JsonArray(), gone = new JsonArray(), segments = new JsonArray();
        Road moved = now.roads.get(1).copy();
        moved.carriageways.get(0).vertices.set(1, moved.carriageways.get(0).vertices.get(1).equals(new P(0, 64, 0)) ? new P(4, 64, 4) : new P(0, 64, 0));
        moved.status = Status.OPEN;
        roads.add(RoadDb.roadToJson(moved));
        set.add("roads", roads);
        gone.add(now.roads.get(2).id);
        removed.add("roads", gone);
        for (int i = 0; i < 4; i++) {
            Road r = now.roads.get(3 + rnd.nextInt(now.roads.size() - 3));
            Carriageway c = r.carriageways.get(0);
            JsonObject s = new JsonObject();
            s.addProperty("road", r.id);
            s.addProperty("carriageway", c.id);
            s.addProperty("segment", rnd.nextInt(c.segments.size()));
            if (i % 2 == 0) s.addProperty("status", "DEGRADED");
            else s.addProperty("damage", "hole");
            segments.add(s);
        }
        delta.add("set", set);
        delta.add("removed", removed);
        delta.add("segments", segments);
        JsonObject second = new JsonObject();
        second.add("delta", delta);
        RoadDb then = next(now, second);
        second.addProperty("open", stillOpen(new HarlemRouter(now), first.getAsJsonArray("trips"), new HarlemRouter(then)));
        trips(rnd, then, second);
        out.add(second);
    }

    private static Road road(Random rnd, String id, String name, RoadClass c, boolean east) {
        Road r = new Road();
        r.id = id;
        r.name = name;
        r.roadClass = c;
        r.flags = c.defaultFlags();
        r.flags.allowBreak = rnd.nextInt(5) == 0;
        int lanes = c == RoadClass.AUTOBAHN ? 2 : 1;
        int off = (rnd.nextInt(9) - 4) * 200, at = -1000 + rnd.nextInt(200), side = 0, y = 64, n = 5 + rnd.nextInt(6);
        List<P> line = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            line.add(east ? new P(at, y, off + side) : new P(off + side, y, at));
            at += 40 + rnd.nextInt(360);
            if (rnd.nextInt(3) == 0) side += rnd.nextInt(60) - 30;
            if (rnd.nextInt(4) == 0) y += rnd.nextInt(7) - 3;
        }
        for (int lane = 0; lane < lanes; lane++) {
            Carriageway w = new Carriageway();
            w.id = id + "/" + lane;
            w.oneWay = lanes == 2 || rnd.nextInt(6) == 0;
            for (P p : line) w.vertices.add(lane == 0 ? p : east ? new P(p.x(), p.y(), p.z() + 6) : new P(p.x() + 6, p.y(), p.z()));
            if (lane == 1) java.util.Collections.reverse(w.vertices);
            w.normalize();
            for (RoadDb.Segment s : w.segments) {
                s.width = 1 + rnd.nextInt(7);
                if (rnd.nextInt(3) == 0) s.paint(SectionType.values()[1 + rnd.nextInt(4)]);
                if (rnd.nextInt(12) == 0) s.status = Status.CLOSED;
                if (rnd.nextInt(8) == 0) s.damage = "hole";
            }
            r.carriageways.add(w);
            for (int k = 0; k < (c == RoadClass.STRASSE ? 1 : 3); k++) {
                AccessPoint a = new AccessPoint();
                a.id = id + "-ap" + lane + k;
                a.carriageway = w.id;
                a.vertex = rnd.nextInt(w.vertices.size());
                a.kind = AccessKind.values()[rnd.nextInt(3)];
                if (rnd.nextBoolean()) {
                    P v = w.vertices.get(a.vertex);
                    a.pos = new P(v.x() + 5, v.y(), v.z() - 4);
                }
                r.access.add(a);
            }
        }
        return r;
    }

    private static void ramps(Random rnd, RoadDb db) {
        for (int i = 0; i < 4; i++) {
            Link l = new Link();
            l.id = "l" + i;
            l.from = any(rnd, db, rnd.nextInt(2));
            l.to = any(rnd, db, 1 + rnd.nextInt(db.roads.size() - 1));
            l.oneWay = rnd.nextBoolean();
            if (i == 1) l.path.add(new P(rnd.nextInt(100), 65, rnd.nextInt(100)));
            db.links.add(l);
        }
    }

    private static Ref any(Random rnd, RoadDb db, int road) {
        Road r = db.roads.get(road);
        Carriageway c = r.carriageways.get(rnd.nextInt(r.carriageways.size()));
        return new Ref(c.id, rnd.nextInt(c.vertices.size()));
    }

    /** A short path off a road's vertex (or off open ground) to a chest or a small room. */
    private static void path(Random rnd, RoadDb db, int i) {
        P at;
        if (i < 2) {
            Road r = db.roads.get(1 + rnd.nextInt(db.roads.size() - 1 - i));
            at = r.carriageways.get(0).vertices.get(rnd.nextInt(r.carriageways.get(0).vertices.size()));
        } else {
            at = new P(rnd.nextInt(800) - 400, 64, rnd.nextInt(800) - 400);
        }
        Road p = new Road();
        p.id = "p" + i;
        p.name = "P" + i;
        p.roadClass = RoadClass.PATH;
        p.flags = RoadClass.PATH.defaultFlags();
        Carriageway w = new Carriageway();
        w.id = p.id + "/0";
        for (int k = 0; k < 4; k++) w.vertices.add(new P(at.x() + 9 * k, at.y(), at.z() + 7 * k));
        w.normalize();
        for (RoadDb.Segment s : w.segments) {
            s.width = 1;
            if (rnd.nextInt(3) == 0) s.paint(SectionType.STAIRS);
        }
        p.carriageways.add(w);
        db.roads.add(p);
        P end = w.vertices.get(3);
        Destination d = new Destination();
        d.id = "d" + i;
        d.pos = new P(end.x() + 1, end.y(), end.z());
        if (i == 1) {
            d.kind = RoadDb.DestinationKind.AREA;
            d.corner = new P(end.x() + 9, end.y() + 3, end.z() + 9);
        }
        d.ends.add(new Ref(w.id, 3));
        db.destinations.add(d);
    }

    /** A junction where two vertices lie close, and one whose members lie far apart. */
    private static void crossings(Random rnd, RoadDb db) {
        Junction far = new Junction();
        far.id = "j-far";
        far.members.add(any(rnd, db, 0));
        far.members.add(any(rnd, db, 1));
        db.junctions.add(far);
        int n = 0;
        for (Road a : db.roads) for (Road b : db.roads) {
            if (a.id.compareTo(b.id) >= 0 || a.roadClass == RoadClass.PATH) continue;
            Carriageway ca = a.carriageways.get(0), cb = b.carriageways.get(0);
            for (int i = 0; i < ca.vertices.size(); i++) for (int k = 0; k < cb.vertices.size(); k++) {
                if (ca.vertices.get(i).dist(cb.vertices.get(k)) > 40 || n >= 3) continue;
                P v = ca.vertices.get(i);
                cb.vertices.set(k, new P(v.x() + 4, v.y(), v.z() + 1));
                Junction j = new Junction();
                j.id = "j" + n++;
                j.members.add(new Ref(ca.id, i));
                j.members.add(new Ref(cb.id, k));
                db.junctions.add(j);
            }
        }
    }

    private static void trips(Random rnd, RoadDb db, JsonObject out) {
        HarlemRouter router = new HarlemRouter(db);
        JsonArray trips = new JsonArray();
        for (int i = 0; i < 40; i++) {
            JsonObject t = new JsonObject();
            t.add("from", place(rnd, db, i));
            t.add("to", place(rnd, db, i / 3));
            t.addProperty("mode", i % 10 == 9 ? "never" : i % 3 == 0 ? "always" : "auto");
            t.addProperty("no", i % 7 == 6 ? "A" : i % 11 == 10 ? "S" : "");
            t.addProperty("dim", i % 13 == 12 ? "minecraft:the_nether" : RoadDb.OVERWORLD);
            trips.add(answer(router, t));
        }
        out.add("trips", trips);
    }

    /** On a road, beside one, at a destination, or anywhere. */
    private static JsonArray place(Random rnd, RoadDb db, int kind) {
        P p;
        if (kind % 5 == 1) {
            Destination d = db.destinations.get(rnd.nextInt(db.destinations.size()));
            p = new P(d.pos.x() + rnd.nextInt(2), d.pos.y(), d.pos.z() + rnd.nextInt(2));
        } else if (kind % 5 == 4) {
            p = new P(rnd.nextInt(2400) - 1200, 64, rnd.nextInt(2400) - 1200);
        } else {
            Road r = db.roads.get(rnd.nextInt(db.roads.size()));
            Carriageway c = r.carriageways.get(rnd.nextInt(r.carriageways.size()));
            int i = rnd.nextInt(c.segments.size());
            P a = c.vertices.get(i), b = c.vertices.get(i + 1);
            double t = rnd.nextDouble();
            int off = kind % 5 == 0 ? 0 : rnd.nextInt(41) - 20;
            p = new P((int) Math.round(a.x() + (b.x() - a.x()) * t) + off, (int) Math.round(a.y() + (b.y() - a.y()) * t),
                    (int) Math.round(a.z() + (b.z() - a.z()) * t) - off);
        }
        JsonArray out = new JsonArray();
        out.add(p.x());
        out.add(p.y());
        out.add(p.z());
        return out;
    }
}

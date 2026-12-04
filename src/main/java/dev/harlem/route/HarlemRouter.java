package dev.harlem.route;

import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Junction;
import dev.harlem.model.RoadDb.Link;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.Segment;
import dev.harlem.route.RoutePlan.Leg;
import dev.harlem.route.RoutePlan.Piece;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Harlem's router, small on purpose. It never looks at terrain: open ground is priced as straight-line distance
 * times {@link Settings#offroadFactor}, roads as their length times their class factor. The graph has one node per
 * road vertex (a few hundred for a whole network), and a query adds a start, a goal and a handful of candidate
 * entries and exits near them. Midtown does every actual step.
 *
 * <p>Rules per class:
 * <ul>
 *   <li>Autobahn: on only at ON (or BOTH) access points, off only at OFF (or BOTH) ones; each carriageway one-way.</li>
 *   <li>Bundesstraße: on and off at its access points; turns at junctions.</li>
 *   <li>Straße: on and off anywhere (the nearest point of each carriageway), plus its access points.</li>
 * </ul>
 * Only OPEN roads, segments and links are used. A router is immutable: build a new one for a new database revision.
 */
public final class HarlemRouter {

    public enum Mode {
        AUTO, ALWAYS, NEVER;

        public static Mode parse(String s) {
            if (s == null) return AUTO;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "always", "on", "true" -> ALWAYS;
                case "never", "off", "false" -> NEVER;
                default -> AUTO;
            };
        }
    }

    /** How to decide; one per query (the job's option plus the editor's factors). */
    public static final class Settings {
        public Mode mode = Mode.AUTO;
        public double offroadFactor = 2.5;
        public double autobahnFactor = RoadClass.AUTOBAHN.defaultFactor;
        public double bundesFactor = RoadClass.BUNDESSTRASSE.defaultFactor;
        public double strasseFactor = RoadClass.STRASSE.defaultFactor;
        public double linkFactor = RoadClass.BUNDESSTRASSE.defaultFactor;
        /** Turning at a junction costs this much (blocks). */
        public double junctionCost = 4;
        /** Entries and exits farther than this from the start / goal are not considered. */
        public int maxApproach = 256;
        /** In AUTO, trips shorter than this never use roads. */
        public int minTripLength = 128;
        /** In AUTO, the road must be at least this much cheaper than walking straight (0.15 = 15 %). */
        public double minSaving = 0.15;
        /** Nearest entries / exits kept per carriageway. */
        public int perCarriageway = 2;
        public boolean autobahn = true;
        public boolean bundesstrasse = true;
        public boolean strasse = true;
        public String dimension = RoadDb.OVERWORLD;
        /**
         * Measured travel times: (carriageway, segment) → a factor on the piece's cost (1 = as expected, 2 = takes
         * twice as long). Null = class costs only.
         */
        public java.util.function.ToDoubleBiFunction<String, Integer> timing;

        public double factor(RoadClass c) {
            return switch (c) {
                case AUTOBAHN -> autobahnFactor;
                case BUNDESSTRASSE -> bundesFactor;
                case STRASSE -> strasseFactor;
            };
        }

        public boolean allows(RoadClass c) {
            return switch (c) {
                case AUTOBAHN -> autobahn;
                case BUNDESSTRASSE -> bundesstrasse;
                case STRASSE -> strasse;
            };
        }
    }

    // ------------------------------------------------------------------ the graph

    private enum Kind { RIDE, JUNCTION, LINK, APPROACH, LEAVE }

    private record Node(P pos, Road road, Carriageway cw, int index) {}

    /** One edge. {@code length} is blocks; the cost comes from the query's settings. */
    private record Edge(int to, Kind kind, double length, Road road, String carriageway, int segment, int width,
                        int headroom, P walkTarget, P via) {}

    private final RoadDb db;
    private final List<Node> nodes = new ArrayList<>();
    private final Map<String, Integer> nodeIndex = new HashMap<>();
    private final List<List<Edge>> adj = new ArrayList<>();
    /** "carriageway#segment" of every piece with reported damage. */
    private final java.util.Set<String> damaged = new java.util.HashSet<>();
    private final long revision;

    public HarlemRouter(RoadDb db) {
        this.db = db;
        this.revision = db.revision;
        build();
    }

    public long revision() {
        return revision;
    }

    public RoadDb db() {
        return db;
    }

    public int nodeCount() {
        return nodes.size();
    }

    private static String key(String cw, int idx) {
        return cw + "#" + idx;
    }

    /** Roads closer than this (blocks, sideways) where one's vertex meets the other connect by themselves. */
    static final double TOUCH = 2.0;
    /** ... and at most this far apart in height (a bridge over a road is not a crossing). */
    static final double TOUCH_Y = 2.0;

    /** Where a vertex of another road meets a segment between its vertices: the segment is split there. */
    private record Split(int segment, double t, P pos, int otherNode) {}

    private void build() {
        for (Road r : db.roads) {
            for (Carriageway c : r.carriageways) {
                for (int i = 0; i < c.vertices.size(); i++) {
                    nodeIndex.put(key(c.id, i), nodes.size());
                    nodes.add(new Node(c.vertices.get(i), r, c, i));
                    adj.add(new ArrayList<>());
                }
            }
        }
        Map<String, List<Split>> splits = touches();
        for (Road r : db.roads) {
            if (!r.status.routable()) continue;
            for (Carriageway c : r.carriageways) {
                List<Split> cs = splits.getOrDefault(c.id, List.of());
                for (int i = 0; i + 1 < c.vertices.size() && i < c.segments.size(); i++) {
                    Segment s = c.segments.get(i);
                    if (!s.status.routable()) continue;
                    if (s.damage != null && !s.damage.isEmpty()) damaged.add(key(c.id, i));
                    // The segment's own run, through the points where another road meets it.
                    int seg = i;
                    List<Split> on = new ArrayList<>();
                    for (Split sp : cs) if (sp.segment == seg) on.add(sp);
                    on.sort(Comparator.comparingDouble(Split::t));
                    int prev = nodeIndex.get(key(c.id, i));
                    P prevPos = c.vertices.get(i);
                    for (int k = 0; k <= on.size(); k++) {
                        int b;
                        P bPos;
                        if (k < on.size()) {
                            b = nodes.size();
                            bPos = on.get(k).pos;
                            nodes.add(new Node(bPos, r, c, -1));
                            adj.add(new ArrayList<>());
                            connect(b, on.get(k).otherNode);
                            connect(on.get(k).otherNode, b);
                        } else {
                            b = nodeIndex.get(key(c.id, i + 1));
                            bPos = c.vertices.get(i + 1);
                        }
                        double len = prevPos.dist(bPos);
                        adj.get(prev).add(new Edge(b, Kind.RIDE, len, r, c.id, i, s.width, s.headroom, null, null));
                        if (!c.oneWay) adj.get(b).add(new Edge(prev, Kind.RIDE, len, r, c.id, i, s.width, s.headroom, null, null));
                        prev = b;
                        prevPos = bPos;
                    }
                }
            }
        }
        for (Junction j : db.junctions) {
            if (!db.junctionSound(j)) continue;   // its vertices drifted apart: not a crossing
            for (Ref from : j.members) {
                Integer a = nodeIndex.get(key(from.carriageway(), from.vertex()));
                if (a == null) continue;
                for (Ref to : j.members) {
                    if (to == from) continue;
                    Integer b = nodeIndex.get(key(to.carriageway(), to.vertex()));
                    if (b == null || a.equals(b)) continue;
                    Node nb = nodes.get(b);
                    if (!nb.road.status.routable() || !nodes.get(a).road.status.routable()) continue;
                    double len = nodes.get(a).pos.dist(nb.pos);
                    adj.get(a).add(new Edge(b, Kind.JUNCTION, len, nb.road, j.id, -1, 3, 3, null, null));
                }
            }
        }
        for (Link l : db.links) {
            if (!l.status.routable()) continue;
            Integer a = nodeIndex.get(key(l.from.carriageway(), l.from.vertex()));
            Integer b = nodeIndex.get(key(l.to.carriageway(), l.to.vertex()));
            if (a == null || b == null) continue;
            Node na = nodes.get(a), nb = nodes.get(b);
            if (!na.road.status.routable() || !nb.road.status.routable()) continue;
            List<P> pts = new ArrayList<>();
            pts.add(na.pos);
            pts.addAll(l.path);
            pts.add(nb.pos);
            double len = RoutePlan.length(pts);
            adj.get(a).add(new Edge(b, Kind.LINK, len, na.road, l.id, -1, l.width, 3, null, null));
            if (!l.oneWay) adj.get(b).add(new Edge(a, Kind.LINK, len, nb.road, l.id, -1, l.width, 3, null, null));
        }
    }

    /**
     * Roads that touch connect without a junction: a vertex of one lying on (or next to) the other, at the same
     * height, is a crossing both ways. Autobahns never connect this way (only through links), so a bridge or a
     * road under an Autobahn stays apart. Returns the segment splits; vertex-to-vertex touches are joined here.
     */
    private Map<String, List<Split>> touches() {
        Map<String, List<Split>> splits = new HashMap<>();
        java.util.Set<String> joined = new java.util.HashSet<>();
        for (Road ra : db.roads) {
            if (ra.roadClass == RoadClass.AUTOBAHN) continue;
            for (Carriageway ca : ra.carriageways) {
                for (int vi = 0; vi < ca.vertices.size(); vi++) {
                    P v = ca.vertices.get(vi);
                    int vn = nodeIndex.get(key(ca.id, vi));
                    for (Road rb : db.roads) {
                        if (rb == ra || rb.roadClass == RoadClass.AUTOBAHN || !rb.dimension.equals(ra.dimension)) continue;
                        for (Carriageway cb : rb.carriageways) {
                            for (int i = 0; i + 1 < cb.vertices.size(); i++) {
                                P a = cb.vertices.get(i), b = cb.vertices.get(i + 1);
                                double dx = b.x() - a.x(), dz = b.z() - a.z();
                                double l2 = dx * dx + dz * dz;
                                double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((v.x() - a.x()) * dx + (v.z() - a.z()) * dz) / l2));
                                double px = a.x() + t * dx, pz = a.z() + t * dz, py = a.y() + t * (b.y() - a.y());
                                if (Math.hypot(v.x() - px, v.z() - pz) > TOUCH || Math.abs(v.y() - py) > TOUCH_Y) continue;
                                double len = Math.sqrt(l2);
                                int other;
                                if (t * len <= 1.5) other = nodeIndex.get(key(cb.id, i));
                                else if ((1 - t) * len <= 1.5) other = nodeIndex.get(key(cb.id, i + 1));
                                else {
                                    // Split points are made later; one per (vertex, segment).
                                    String k = vn + ">" + cb.id + "#s" + i;
                                    if (joined.add(k)) {
                                        P at = new P((int) Math.round(px), (int) Math.round(py), (int) Math.round(pz));
                                        splits.computeIfAbsent(cb.id, x -> new ArrayList<>()).add(new Split(i, t, at, vn));
                                    }
                                    continue;
                                }
                                String k = Math.min(vn, other) + "-" + Math.max(vn, other);
                                if (vn != other && joined.add(k)) {
                                    connect(vn, other);
                                    connect(other, vn);
                                }
                            }
                        }
                    }
                }
            }
        }
        return splits;
    }

    /** A crossing from node {@code a} onto node {@code b}'s road (only between open roads). */
    private void connect(int a, int b) {
        Node na = nodes.get(a), nb = nodes.get(b);
        if (!na.road.status.routable() || !nb.road.status.routable()) return;
        adj.get(a).add(new Edge(b, Kind.JUNCTION, na.pos.dist(nb.pos), nb.road, "touch", -1, 3, 3, null, null));
    }

    private Link link(String id) {
        for (Link l : db.links) if (l.id.equals(id)) return l;
        return null;
    }

    // ------------------------------------------------------------------ queries

    /** A place where a trip may join or leave the network. */
    private record Cand(int node, double walk, P walkTarget, P via, Carriageway cw, int segment, double t, P proj) {}

    /** Plans a trip from {@code start} to {@code goal} (both feet positions). */
    public RoutePlan route(P start, P goal, Settings s) {
        double direct = start.dist(goal);
        double directCost = direct * s.offroadFactor;
        if (s.mode == Mode.NEVER) return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "roads are off for this job");
        // Short trips never take a road, not even in ALWAYS (a 16-block chest trip must not go via a road).
        if (direct < s.minTripLength) {
            return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "short trip (" + Math.round(direct) + " blocks)");
        }
        if (nodes.isEmpty()) return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "no roads");

        List<Cand> entries = candidates(start, s, true, s.maxApproach);
        List<Cand> exits = candidates(goal, s, false, s.maxApproach);
        if (entries.isEmpty()) {
            return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "no road entry within " + s.maxApproach + " blocks" + nearest(start, s, true));
        }
        if (exits.isEmpty()) {
            return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "no road exit within " + s.maxApproach + " blocks of the goal" + nearest(goal, s, false));
        }

        // Virtual nodes after the graph's own: start, goal, then one per projection onto a Straße.
        int n = nodes.size();
        int S = n, G = n + 1;
        List<P> extraPos = new ArrayList<>(List.of(start, goal));
        Map<Integer, List<Edge>> extra = new HashMap<>();
        for (Cand c : entries) {
            int target = c.node;
            if (c.proj != null) {
                target = n + extraPos.size();
                extraPos.add(c.proj);
                Segment seg = c.cw.segments.get(c.segment);
                Road road = db.roadOf(c.cw.id);
                double len = c.cw.vertices.get(c.segment).dist(c.cw.vertices.get(c.segment + 1));
                int fwd = nodeIndex.get(key(c.cw.id, c.segment + 1));
                extra.computeIfAbsent(target, k -> new ArrayList<>()).add(new Edge(fwd, Kind.RIDE, (1 - c.t) * len, road, c.cw.id, c.segment, seg.width, seg.headroom, null, null));
                if (!c.cw.oneWay) {
                    int back = nodeIndex.get(key(c.cw.id, c.segment));
                    extra.get(target).add(new Edge(back, Kind.RIDE, c.t * len, road, c.cw.id, c.segment, seg.width, seg.headroom, null, null));
                }
                // Joining and leaving the same Straße segment.
                for (Cand x : exits) {
                    if (x.proj == null || x.cw != c.cw || x.segment != c.segment) continue;
                    if (x.t < c.t && c.cw.oneWay) continue;
                    int xi = n + extraPos.size();
                    extraPos.add(x.proj);
                    extra.get(target).add(new Edge(xi, Kind.RIDE, Math.abs(x.t - c.t) * len, road, c.cw.id, c.segment, seg.width, seg.headroom, null, null));
                    extra.computeIfAbsent(xi, k -> new ArrayList<>()).add(new Edge(G, Kind.LEAVE, x.walk, road, null, -1, 0, 0, null, null));
                }
            }
            extra.computeIfAbsent(S, k -> new ArrayList<>()).add(new Edge(target, Kind.APPROACH, c.walk, null, null, -1, 0, 0, c.walkTarget, null));
        }
        for (Cand c : exits) {
            if (c.proj != null) {
                int xi = n + extraPos.size();
                extraPos.add(c.proj);
                Segment seg = c.cw.segments.get(c.segment);
                Road road = db.roadOf(c.cw.id);
                double len = c.cw.vertices.get(c.segment).dist(c.cw.vertices.get(c.segment + 1));
                int from = nodeIndex.get(key(c.cw.id, c.segment));
                extra.computeIfAbsent(from, k -> new ArrayList<>()).add(new Edge(xi, Kind.RIDE, c.t * len, road, c.cw.id, c.segment, seg.width, seg.headroom, null, null));
                if (!c.cw.oneWay) {
                    int from2 = nodeIndex.get(key(c.cw.id, c.segment + 1));
                    extra.computeIfAbsent(from2, k -> new ArrayList<>()).add(new Edge(xi, Kind.RIDE, (1 - c.t) * len, road, c.cw.id, c.segment, seg.width, seg.headroom, null, null));
                }
                extra.computeIfAbsent(xi, k -> new ArrayList<>()).add(new Edge(G, Kind.LEAVE, c.walk, road, null, -1, 0, 0, null, null));
            } else {
                extra.computeIfAbsent(c.node, k -> new ArrayList<>()).add(new Edge(G, Kind.LEAVE, c.walk, nodes.get(c.node).road, null, -1, 0, 0, null, c.via));
            }
        }

        int total = n + extraPos.size();
        double[] dist = new double[total];
        Arrays.fill(dist, Double.POSITIVE_INFINITY);
        int[] prevNode = new int[total];
        Edge[] prevEdge = new Edge[total];
        Arrays.fill(prevNode, -1);
        dist[S] = 0;
        PriorityQueue<double[]> pq = new PriorityQueue<>(Comparator.<double[]>comparingDouble(a -> a[0]).thenComparingDouble(a -> a[1]));
        pq.add(new double[]{0, S});
        while (!pq.isEmpty()) {
            double[] top = pq.poll();
            int u = (int) top[1];
            if (top[0] > dist[u]) continue;
            if (u == G) break;
            List<Edge> base = u < n ? adj.get(u) : List.of();
            List<Edge> more = extra.getOrDefault(u, List.of());
            for (int pass = 0; pass < 2; pass++) {
                for (Edge e : pass == 0 ? base : more) {
                    if (e.road != null && (e.kind == Kind.RIDE || e.kind == Kind.JUNCTION || e.kind == Kind.LINK)) {
                        if (!s.allows(e.road.roadClass) || !s.dimension.equals(e.road.dimension)) continue;
                    }
                    double w = cost(e, s);
                    double nd = dist[u] + w;
                    if (nd < dist[e.to]) {
                        dist[e.to] = nd;
                        prevNode[e.to] = u;
                        prevEdge[e.to] = e;
                        pq.add(new double[]{nd, e.to});
                    }
                }
            }
        }
        double roadCost = dist[G];
        if (Double.isInfinite(roadCost)) return RoutePlan.direct(roadCost, directCost, "no open road connects start and goal");
        if (s.mode == Mode.AUTO && roadCost > directCost * (1 - s.minSaving)) {
            return RoutePlan.direct(roadCost, directCost, "walking straight is cheaper (" + Math.round(directCost) + " vs " + Math.round(roadCost) + ")");
        }

        List<Edge> path = new ArrayList<>();
        List<Integer> froms = new ArrayList<>();
        for (int v = G; v != S; v = prevNode[v]) {
            path.add(0, prevEdge[v]);
            froms.add(0, prevNode[v]);
        }
        List<Leg> legs = new ArrayList<>();
        String rideRoad = null;
        String rideName = null;
        List<P> pts = null;
        List<Piece> pieces = null;
        for (int i = 0; i < path.size(); i++) {
            Edge e = path.get(i);
            P from = posOf(froms.get(i), extraPos, n);
            P to = posOf(e.to, extraPos, n);
            switch (e.kind) {
                case APPROACH -> {
                    if (e.walkTarget != null && start.dist(e.walkTarget) > 2) legs.add(new RoutePlan.Walk(e.walkTarget, "to the road"));
                }
                case LEAVE -> {
                    if (pts != null && pts.size() >= 2) legs.add(new RoutePlan.Ride(rideRoad, rideName, List.copyOf(pts), List.copyOf(pieces)));
                    pts = null;
                    if (e.via != null && to.dist(e.via) > 2 && from.dist(e.via) > 2) legs.add(new RoutePlan.Walk(e.via, "off the road"));
                    legs.add(new RoutePlan.Goal());
                }
                default -> {
                    if (from.equals(to)) continue;
                    if (pts != null && !e.road.id.equals(rideRoad)) {
                        if (pts.size() >= 2) legs.add(new RoutePlan.Ride(rideRoad, rideName, List.copyOf(pts), List.copyOf(pieces)));
                        pts = null;
                    }
                    if (pts == null) {
                        pts = new ArrayList<>(List.of(from));
                        pieces = new ArrayList<>();
                        rideRoad = e.road.id;
                        rideName = e.road.name;
                    }
                    pts.add(to);
                    boolean exitHere = e.road.roadClass == RoadClass.STRASSE || (e.to < n && exitAt(nodes.get(e.to)));
                    pieces.add(new Piece(e.carriageway, e.segment, Math.max(1, e.width), Math.max(2, e.headroom), e.road.flags, exitHere));
                }
            }
        }
        double ridden = 0;
        for (Leg l : legs) if (l instanceof RoutePlan.Ride r) ridden += RoutePlan.length(r.points());
        if (ridden < MIN_RIDE) {
            // Walking to a road only to walk away from it again: not a road trip.
            return RoutePlan.direct(roadCost, directCost, "no road on the way (" + Math.round(ridden) + " blocks of road)");
        }
        return new RoutePlan(true, legs, roadCost, directCost, "road saves " + Math.round(directCost - roadCost));
    }

    private P posOf(int v, List<P> extraPos, int n) {
        return v < n ? nodes.get(v).pos : extraPos.get(v - n);
    }

    private double cost(Edge e, Settings s) {
        return switch (e.kind) {
            case RIDE -> e.length * s.factor(e.road.roadClass) * pieceFactor(e, s);
            case JUNCTION -> s.junctionCost + e.length;
            case LINK -> e.length * s.linkFactor;
            case APPROACH, LEAVE -> e.length * s.offroadFactor;
        };
    }

    /** Damaged pieces cost more; measured travel times (when there are any) scale a piece up or down. */
    private double pieceFactor(Edge e, Settings s) {
        if (e.carriageway == null || e.segment < 0) return 1;
        double f = damaged.contains(key(e.carriageway, e.segment)) ? DAMAGE_FACTOR : 1;
        if (s.timing != null) f *= s.timing.applyAsDouble(e.carriageway, e.segment);
        return f;
    }

    /** A route that rides less road than this (blocks) is not taken: the bot walks straight. */
    static final double MIN_RIDE = 16;

    /** How much dearer a piece with reported damage is (it stays usable). */
    static final double DAMAGE_FACTOR = 1.5;

    private boolean exitAt(Node node) {
        if (endAccess(node.cw, node.index, false)) return true;
        for (AccessPoint a : node.road.access) {
            if (a.carriageway.equals(node.cw.id) && a.vertex == node.index && a.kind.exit()) return true;
        }
        return false;
    }

    /**
     * The ends of every road are places to get on and off without an access point: the first vertex is an entry
     * and the last an exit (both ends both ways on a two-way carriageway). A road always leads somewhere.
     */
    static boolean endAccess(Carriageway c, int idx, boolean entry) {
        int last = c.vertices.size() - 1;
        if (last < 1) return false;
        if (entry) return idx == 0 || (!c.oneWay && idx == last);
        return idx == last || (!c.oneWay && idx == 0);
    }

    /** " (nearest: B2, 312 blocks away)" for the reason text, or "" without any road. */
    private String nearest(P p, Settings s, boolean entry) {
        Cand best = null;
        for (Cand c : candidates(p, s, entry, Double.MAX_VALUE)) if (best == null || c.walk < best.walk) best = c;
        if (best == null) return " (no usable road at all: check the road classes allowed and the road status)";
        Road r = db.roadOf(best.cw.id);
        return " (nearest: " + (r == null ? "?" : r.name) + ", " + Math.round(best.walk) + " blocks away; option roads.maxApproach)";
    }

    /** Entries near {@code p} (or exits, for {@code entry} false): nearest few per carriageway. */
    private List<Cand> candidates(P p, Settings s, boolean entry, double limit) {
        Map<String, List<Cand>> perCw = new HashMap<>();
        for (Road r : db.roads) {
            if (!r.status.routable() || !s.allows(r.roadClass) || !s.dimension.equals(r.dimension)) continue;
            for (AccessPoint a : r.access) {
                if (entry ? !a.kind.entry() : !a.kind.exit()) continue;
                Carriageway c = r.carriageway(a.carriageway);
                if (c == null || a.vertex >= c.vertices.size()) continue;
                P at = a.pos != null ? a.pos : c.vertices.get(a.vertex);
                double walk = p.dist(at);
                if (walk > limit) continue;
                int node = nodeIndex.get(key(c.id, a.vertex));
                perCw.computeIfAbsent(c.id, k -> new ArrayList<>())
                        .add(new Cand(node, walk, at, a.pos, c, -1, 0, null));
            }
            for (Carriageway c : r.carriageways) {
                int last = c.vertices.size() - 1;
                for (int idx : last > 0 ? new int[]{0, last} : new int[0]) {
                    if (!endAccess(c, idx, entry)) continue;
                    boolean explicit = false;
                    for (AccessPoint a : r.access) if (a.carriageway.equals(c.id) && a.vertex == idx) explicit = true;
                    if (explicit) continue;
                    P at = c.vertices.get(idx);
                    double walk = p.dist(at);
                    if (walk > limit) continue;
                    perCw.computeIfAbsent(c.id, k -> new ArrayList<>())
                            .add(new Cand(nodeIndex.get(key(c.id, idx)), walk, at, null, c, -1, 0, null));
                }
            }
            if (r.roadClass != RoadClass.STRASSE) continue;
            for (Carriageway c : r.carriageways) {
                Cand best = null;
                for (int i = 0; i + 1 < c.vertices.size() && i < c.segments.size(); i++) {
                    if (!c.segments.get(i).status.routable() || c.segments.get(i).noAccess) continue;
                    P a = c.vertices.get(i), b = c.vertices.get(i + 1);
                    double t = project(p, a, b);
                    P q = lerp(a, b, t);
                    double walk = p.dist(q);
                    if (walk > limit) continue;
                    // Straight above or below (a bridge overhead, a tunnel underneath): not a way on.
                    double side = Math.hypot(p.x() - q.x(), p.z() - q.z());
                    if (Math.abs(p.y() - q.y()) > 3 && side < 8) continue;
                    if (best == null || walk < best.walk) best = new Cand(-1, walk, q, null, c, i, t, q);
                }
                if (best != null) perCw.computeIfAbsent(c.id, k -> new ArrayList<>()).add(best);
            }
        }
        List<Cand> out = new ArrayList<>();
        List<String> keys = new ArrayList<>(perCw.keySet());
        keys.sort(null);
        for (String k : keys) {
            List<Cand> l = perCw.get(k);
            l.sort(Comparator.comparingDouble(Cand::walk));
            out.addAll(l.subList(0, Math.min(Math.max(1, s.perCarriageway), l.size())));
        }
        return out;
    }

    /** Where along a→b (0..1) the point nearest to p lies, in the XZ plane. */
    static double project(P p, P a, P b) {
        double dx = b.x() - a.x(), dz = b.z() - a.z();
        double l2 = dx * dx + dz * dz;
        if (l2 < 1e-9) return 0;
        double t = ((p.x() - a.x()) * dx + (p.z() - a.z()) * dz) / l2;
        return Math.max(0, Math.min(1, t));
    }

    static P lerp(P a, P b, double t) {
        return new P((int) Math.round(a.x() + (b.x() - a.x()) * t), (int) Math.round(a.y() + (b.y() - a.y()) * t),
                (int) Math.round(a.z() + (b.z() - a.z()) * t));
    }

    /**
     * Where a bot standing at {@code p} is on the network: the nearest piece of road whose corridor holds it, or
     * null. Used by the overlay and the editor.
     */
    public Located locate(P p) {
        Located best = null;
        for (Road r : db.roads) {
            for (Carriageway c : r.carriageways) {
                for (int i = 0; i + 1 < c.vertices.size() && i < c.segments.size(); i++) {
                    P a = c.vertices.get(i), b = c.vertices.get(i + 1);
                    P q = lerp(a, b, project(p, a, b));
                    double d = p.distXZ(q);
                    int half = (c.segments.get(i).width + 1) / 2;
                    if (d <= half + 0.5 && Math.abs(p.y() - q.y()) <= 3 && (best == null || d < best.distance)) {
                        best = new Located(r, c, i, d);
                    }
                }
            }
        }
        return best;
    }

    public record Located(Road road, Carriageway carriageway, int segment, double distance) {}

    /** A link by id (for the editor). */
    public Link linkById(String id) {
        return link(id);
    }
}

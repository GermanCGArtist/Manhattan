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
        public double pathFactor = RoadClass.PATH.defaultFactor;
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
                case PATH -> pathFactor;
            };
        }

        public boolean allows(RoadClass c) {
            return switch (c) {
                case AUTOBAHN -> autobahn;
                case BUNDESSTRASSE -> bundesstrasse;
                case STRASSE -> strasse;
                case PATH -> false;   // only trips to or from its destination use a path (see pathRoute)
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
    private final Map<String, Road> roadByCw = new HashMap<>();
    /** Every piece of road by map cell, for "what is near here" without looking at the whole network. */
    private final Map<Long, List<PieceAt>> grid = new HashMap<>();
    /** Connected paths share a number (by road id). */
    private final Map<String, Integer> pathGroup = new HashMap<>();

    /** Piece {@code segment} of a carriageway; {@code order} keeps the database's order. */
    private record PieceAt(int order, Road road, Carriageway cw, int segment) {}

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

    private static final int CELL = 64;

    private static long cell(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    private void index(PieceAt piece) {
        P a = piece.cw.vertices.get(piece.segment), b = piece.cw.vertices.get(piece.segment + 1);
        // Sampled every 16 blocks; each sample reaches far enough that no position beside the road is missed.
        int reach = 8 + Math.max(4, piece.cw.segments.get(piece.segment).width + 2);
        int n = Math.max(1, (int) Math.ceil(a.distXZ(b) / 16));
        for (int k = 0; k <= n; k++) {
            P q = lerp(a, b, (double) k / n);
            for (int cx = Math.floorDiv(q.x() - reach, CELL); cx <= Math.floorDiv(q.x() + reach, CELL); cx++) {
                for (int cz = Math.floorDiv(q.z() - reach, CELL); cz <= Math.floorDiv(q.z() + reach, CELL); cz++) {
                    List<PieceAt> l = grid.computeIfAbsent(cell(cx, cz), x -> new ArrayList<>(4));
                    if (l.isEmpty() || l.get(l.size() - 1) != piece) l.add(piece);
                }
            }
        }
    }

    /** The pieces that may pass within a few blocks of {@code p}, each once, in the database's order. */
    private List<PieceAt> piecesNear(P p) {
        List<PieceAt> l = grid.get(cell(Math.floorDiv(p.x(), CELL), Math.floorDiv(p.z(), CELL)));
        if (l == null) return List.of();
        List<PieceAt> out = new ArrayList<>(new java.util.LinkedHashSet<>(l));
        out.sort(Comparator.comparingInt(PieceAt::order));
        return out;
    }

    private void build() {
        int order = 0;
        for (Road r : db.roads) {
            for (Carriageway c : r.carriageways) {
                roadByCw.put(c.id, r);
                for (int i = 0; i + 1 < c.vertices.size() && i < c.segments.size(); i++) index(new PieceAt(order++, r, c, i));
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
        groupPaths();
    }

    /** Numbers the connected sets of paths. */
    private void groupPaths() {
        int group = 0;
        for (int v = 0; v < nodes.size(); v++) {
            if (!isPath(v) || pathGroup.containsKey(nodes.get(v).road.id)) continue;
            group++;
            java.util.ArrayDeque<Integer> todo = new java.util.ArrayDeque<>();
            todo.add(v);
            java.util.Set<Integer> seen = new java.util.HashSet<>(todo);
            while (!todo.isEmpty()) {
                int u = todo.poll();
                pathGroup.put(nodes.get(u).road.id, group);
                for (Edge e : adj.get(u)) if (isPath(e.to) && seen.add(e.to)) todo.add(e.to);
            }
        }
    }

    private boolean isPath(int node) {
        return nodes.get(node).road.roadClass == RoadClass.PATH;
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
                    for (PieceAt near : piecesNear(v)) {
                        Road rb = near.road;
                        if (rb == ra || rb.roadClass == RoadClass.AUTOBAHN || !rb.dimension.equals(ra.dimension)) continue;
                        Carriageway cb = near.cw;
                        int i = near.segment;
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
        if (s.mode != Mode.NEVER && !pathGroup.isEmpty()) {
            RoutePlan p = pathRoute(start, goal, s);
            if (p != null) return p;
        }
        return roadRoute(start, goal, s, false, false);
    }

    /**
     * A trip over the roads alone. A start on a closed-off piece ({@link #closedAt}) always rides: there is no
     * walking straight from a bridge.
     *
     * @param joinStart {@code start} is a path's end: a road that meets it there can be entered there
     * @param joinGoal  the same for the goal
     */
    private RoutePlan roadRoute(P start, P goal, Settings s, boolean joinStart, boolean joinGoal) {
        double direct = start.dist(goal);
        double directCost = direct * s.offroadFactor;
        if (s.mode == Mode.NEVER) return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "roads are off for this job");
        Standing shut = closedAt(start, s.dimension);
        boolean forced = shut != null;
        // Short trips never take a road, not even in ALWAYS (a 16-block chest trip must not go via a road).
        if (!forced && direct < s.minTripLength) {
            return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "short trip (" + Math.round(direct) + " blocks)");
        }
        if (nodes.isEmpty()) return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "no roads");

        List<Cand> entries, exits;
        if (forced) {
            if (!shut.road.status.routable() || !shut.cw.segments.get(shut.segment).status.routable()) {
                return RoutePlan.direct(Double.POSITIVE_INFINITY, directCost, "standing on a closed piece of " + shut.road.name);
            }
            entries = new ArrayList<>(List.of(shut.cand()));
            exits = candidates(goal, s, false, Double.MAX_VALUE, shut.road);
        } else {
            entries = candidates(start, s, true, s.maxApproach);
            exits = candidates(goal, s, false, s.maxApproach);
            if (joinStart) entries.addAll(0, joining(start, s));
        }
        if (joinGoal) exits.addAll(0, joining(goal, s));
        Standing end = closedAt(goal, s.dimension);
        if (end != null && end.road.status.routable() && end.cw.segments.get(end.segment).status.routable()
                && (s.allows(end.road.roadClass) || forced && end.road == shut.road)) exits.add(0, end.cand());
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
                Road road = roadByCw.get(c.cw.id);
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
                Road road = roadByCw.get(c.cw.id);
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
                        boolean allowed = s.allows(e.road.roadClass) || forced && e.road == shut.road;
                        if (!allowed || !s.dimension.equals(e.road.dimension)) continue;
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
        if (!forced && s.mode == Mode.AUTO && roadCost > directCost * (1 - s.minSaving)) {
            return RoutePlan.direct(roadCost, directCost, "walking straight is cheaper (" + Math.round(directCost) + " vs " + Math.round(roadCost) + ")");
        }

        List<Edge> path = new ArrayList<>();
        List<Integer> froms = new ArrayList<>();
        for (int v = G; v != S; v = prevNode[v]) {
            path.add(0, prevEdge[v]);
            froms.add(0, prevNode[v]);
        }
        List<Leg> legs = legs(start, path, froms, extraPos);
        double ridden = 0;
        for (Leg l : legs) if (l instanceof RoutePlan.Ride r) ridden += RoutePlan.length(r.points());
        if (!forced && ridden < MIN_RIDE) {
            // Walking to a road only to walk away from it again: not a road trip.
            return RoutePlan.direct(roadCost, directCost, "no road on the way (" + Math.round(ridden) + " blocks of road)");
        }
        return new RoutePlan(true, legs, roadCost, directCost, "road saves " + Math.round(directCost - roadCost));
    }

    /** The legs along {@code path}; {@code froms} holds each edge's start node. */
    private List<Leg> legs(P start, List<Edge> path, List<Integer> froms, List<P> extraPos) {
        int n = nodes.size();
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
                    pieces.add(piece(e));
                }
            }
        }
        if (pts != null && pts.size() >= 2) legs.add(new RoutePlan.Ride(rideRoad, rideName, List.copyOf(pts), List.copyOf(pieces)));
        return legs;
    }

    private Piece piece(Edge e) {
        boolean shut = false;
        if (e.segment >= 0) shut = cwOf(e.carriageway).segments.get(e.segment).noAccess;
        boolean exitHere = e.road.roadClass.joinsAlong() && e.segment >= 0 && !shut
                || e.to < nodes.size() && leaveAt(nodes.get(e.to));
        return new Piece(e.carriageway, e.segment, Math.max(1, e.width), Math.max(2, e.headroom), e.road.flags, exitHere, shut);
    }

    private Carriageway cwOf(String id) {
        return roadByCw.get(id).carriageway(id);
    }

    /** A bot may step off the road at this node: an exit, the road's end, or an open stretch of Strasse beside it. */
    private boolean leaveAt(Node node) {
        if (exitAt(node)) return true;
        if (!node.road.roadClass.joinsAlong() || node.index < 0) return false;
        List<Segment> segs = node.cw.segments;
        return node.index > 0 && !segs.get(node.index - 1).noAccess || node.index < segs.size() && !segs.get(node.index).noAccess;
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
        Road r = roadByCw.get(best.cw.id);
        return " (nearest: " + (r == null ? "?" : r.name) + ", " + Math.round(best.walk) + " blocks away; option roads.maxApproach)";
    }

    /** Entries near {@code p} (or exits, for {@code entry} false): nearest few per carriageway. */
    private List<Cand> candidates(P p, Settings s, boolean entry, double limit) {
        return candidates(p, s, entry, limit, null);
    }

    /** {@code also}: this road too, whatever the settings say about its class (a bot has to get off it). */
    private List<Cand> candidates(P p, Settings s, boolean entry, double limit, Road also) {
        Map<String, List<Cand>> perCw = new HashMap<>();
        for (Road r : db.roads) {
            if (!r.status.routable() || !s.allows(r.roadClass) && r != also || !s.dimension.equals(r.dimension)) continue;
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
            if (!r.roadClass.joinsAlong()) continue;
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

    // ------------------------------------------------------------------ closed-off pieces: bridges, tunnels

    /** Where a bot stands on a piece of road: {@code t} along it, at {@code at} on the centreline. */
    public record Standing(Road road, Carriageway cw, int segment, double t, P at) {
        private Cand cand() {
            return new Cand(-1, 0, at, null, cw, segment, t, at);
        }
    }

    /** The pieces whose corridor holds {@code p}, nearest centreline first. */
    private List<Standing> standing(P p, String dimension) {
        List<Standing> out = new ArrayList<>();
        for (PieceAt near : piecesNear(p)) {
            if (dimension != null && !dimension.equals(near.road.dimension)) continue;
            Segment seg = near.cw.segments.get(near.segment);
            P a = near.cw.vertices.get(near.segment), b = near.cw.vertices.get(near.segment + 1);
            double t = project(p, a, b);
            P q = lerp(a, b, t);
            if (p.distXZ(q) > Math.max(1, (seg.width + 1) / 2) + 0.5 || p.y() < q.y() - 2 || p.y() > q.y() + 3) continue;
            out.add(new Standing(near.road, near.cw, near.segment, t, q));
        }
        out.sort(Comparator.comparingDouble(x -> p.dist(x.at)));
        return out;
    }

    /**
     * The closed-off piece (bridge, tunnel, walled) {@code p} stands on, or null when it may walk off the road where it
     * is: no such piece here, an open piece as well, or an exit within 2 blocks.
     */
    public Standing closedAt(P p, String dimension) {
        List<Standing> on = standing(p, dimension);
        for (Standing st : on) {
            if (!st.cw.segments.get(st.segment).noAccess) return null;
            for (int vi = st.segment; vi <= st.segment + 1; vi++) {
                if (p.dist(st.cw.vertices.get(vi)) <= 2 && escapeAt(st, vi)) return null;
            }
        }
        return on.isEmpty() ? null : on.get(0);
    }

    /** Whether the pieces of a ride from {@code from} on are still there and open (the roads may change on the way). */
    public boolean stillOpen(RoutePlan.Ride ride, int from) {
        for (int i = from; i < ride.pieces().size(); i++) {
            Piece p = ride.pieces().get(i);
            if (p.segment() < 0) {
                Link l = link(p.carriageway());
                if (l != null ? !l.status.routable() : !p.carriageway().equals("touch") && db.junctions.stream().noneMatch(j -> j.id.equals(p.carriageway()))) return false;
                continue;
            }
            Road r = roadByCw.get(p.carriageway());
            Carriageway c = r == null ? null : r.carriageway(p.carriageway());
            if (c == null || !r.status.routable() || p.segment() >= c.segments.size() || !c.segments.get(p.segment()).status.routable()) return false;
            P a = c.vertices.get(p.segment()), b = c.vertices.get(p.segment() + 1);
            for (P q : ride.points().subList(i, i + 2)) if (q.dist(lerp(a, b, project(q, a, b))) > 1.5) return false;
        }
        return true;
    }

    /** True when {@code goal} lies on the road beside a bot at {@code from} (a few steps, no leaving the road). */
    public boolean besideOnRoad(Standing from, P goal) {
        if (from.at.dist(goal) > 24) return false;
        for (Standing g : standing(goal, from.road.dimension)) if (g.cw == from.cw) return true;
        return false;
    }

    /** One way off a closed-off piece, along the road to the next place a bot may leave it. */
    public record Escape(RoutePlan.Ride ride, boolean withTraffic) {}

    private boolean escapeAt(Standing st, int vi) {
        int last = st.cw.vertices.size() - 1;
        if (vi == 0 || vi == last) return true;
        List<Segment> segs = st.cw.segments;
        if (!segs.get(vi - 1).noAccess || !segs.get(vi).noAccess) return true;
        return exitAt(nodes.get(nodeIndex.get(key(st.cw.id, vi))));
    }

    /**
     * The ways off for a bot at {@code p} on a closed-off piece, whatever the state of the road: back, then on. Only
     * here may a bot walk against a one-way road's direction.
     */
    public List<Escape> escapes(Standing st, P p) {
        List<Escape> out = new ArrayList<>();
        for (int dir : new int[]{-1, 1}) {
            List<P> pts = new ArrayList<>(List.of(st.at));
            List<Piece> pieces = new ArrayList<>();
            for (int seg = st.segment; seg >= 0 && seg < st.cw.segments.size(); seg += dir) {
                int vi = dir < 0 ? seg : seg + 1;
                Segment sg = st.cw.segments.get(seg);
                P v = st.cw.vertices.get(vi);
                boolean out1 = escapeAt(st, vi);
                if (!v.equals(pts.get(pts.size() - 1))) {
                    pts.add(v);
                    pieces.add(new Piece(st.cw.id, seg, Math.max(1, sg.width), Math.max(2, sg.headroom), st.road.flags, out1, sg.noAccess));
                }
                if (out1) break;
            }
            if (pieces.isEmpty()) continue;
            out.add(new Escape(new RoutePlan.Ride(st.road.id, st.road.name, List.copyOf(pts), List.copyOf(pieces)), dir > 0 || !st.cw.oneWay));
        }
        return out;
    }

    // ------------------------------------------------------------------ paths

    /** A bot this close to a door, chest or bed has come from it. */
    static final double DEST_REACH = 4;

    private static final int PATH_TRIES = 4;
    /** Nor does a shorter trip take a path. */
    private static final double PATH_STEPS = 5;

    /** A way over paths alone, between a place outside and a destination. */
    private record PathRide(int outer, double cost, List<Leg> legs) {}

    private RoadDb.Destination destinationAt(P p, String dimension, double reach) {
        RoadDb.Destination best = null;
        double bestD = Double.MAX_VALUE;
        for (RoadDb.Destination d : db.destinations) {
            if (!d.dimension.equals(dimension) || !d.covers(p, reach) || ends(d).isEmpty()) continue;
            double dist = d.corner == null ? d.pos.dist(p) : reach + d.pos.dist(d.corner);   // a block before an area, a small area first
            if (dist < bestD) {
                bestD = dist;
                best = d;
            }
        }
        return best;
    }

    /** The nodes of a destination's usable path ends. */
    private List<Integer> ends(RoadDb.Destination d) {
        List<Integer> out = new ArrayList<>();
        for (Ref ref : d.ends) {
            Integer v = nodeIndex.get(key(ref.carriageway(), ref.vertex()));
            if (v != null && isPath(v) && nodes.get(v).road.status.routable()) out.add(v);
        }
        return out;
    }

    /** Where the paths of {@code group} are entered and left: loose ends, points on the way, and where a road meets one. */
    private List<Integer> outerNodes(int group) {
        java.util.Set<Integer> inner = new java.util.HashSet<>();
        for (RoadDb.Destination d : db.destinations) inner.addAll(ends(d));
        List<Integer> out = new ArrayList<>();
        for (int v = 0; v < nodes.size(); v++) {
            Node node = nodes.get(v);
            if (!isPath(v) || !node.road.status.routable() || pathGroup.get(node.road.id) != group) continue;
            boolean road = false, path = false;
            for (Edge e : adj.get(v)) {
                if (e.kind == Kind.RIDE) continue;
                if (isPath(e.to)) path = true;
                else road = true;
            }
            boolean point = false;
            for (AccessPoint a : node.road.access) point |= a.carriageway.equals(node.cw.id) && a.vertex == node.index;
            boolean end = endAccess(node.cw, node.index, true) && !path && !inner.contains(v);
            if (road || point || end) out.add(v);
        }
        return out;
    }

    /** Cheapest ways over the paths of one group from {@code from}; arrays of cost and the edge that led there. */
    private record PathTree(double[] cost, Edge[] edge, int[] prev) {}

    private PathTree pathTree(int from, Settings s) {
        int n = nodes.size();
        PathTree t = new PathTree(new double[n], new Edge[n], new int[n]);
        Arrays.fill(t.cost, Double.POSITIVE_INFINITY);
        Arrays.fill(t.prev, -1);
        t.cost[from] = 0;
        PriorityQueue<double[]> pq = new PriorityQueue<>(Comparator.<double[]>comparingDouble(a -> a[0]).thenComparingDouble(a -> a[1]));
        pq.add(new double[]{0, from});
        while (!pq.isEmpty()) {
            double[] top = pq.poll();
            int u = (int) top[1];
            if (top[0] > t.cost[u]) continue;
            for (Edge e : adj.get(u)) {
                if (!isPath(e.to)) continue;
                double nd = t.cost[u] + cost(e, s);
                if (nd < t.cost[e.to]) {
                    t.cost[e.to] = nd;
                    t.edge[e.to] = e;
                    t.prev[e.to] = u;
                    pq.add(new double[]{nd, e.to});
                }
            }
        }
        return t;
    }

    /** The rides from the tree's root to {@code to}, or null when there is no way. */
    private List<Leg> pathLegs(PathTree t, int to) {
        if (Double.isInfinite(t.cost[to])) return null;
        List<Edge> path = new ArrayList<>();
        List<Integer> froms = new ArrayList<>();
        for (int v = to; t.prev[v] >= 0; v = t.prev[v]) {
            path.add(0, t.edge[v]);
            froms.add(0, t.prev[v]);
        }
        return legs(nodes.get(to).pos, path, froms, List.of());
    }

    /**
     * A trip to or from a {@link RoadDb.Destination}: over its path, however short, and over roads or open ground in
     * between. Null when neither end is a destination with a usable path.
     */
    private RoutePlan pathRoute(P start, P goal, Settings s) {
        RoadDb.Destination to = destinationAt(goal, s.dimension, 1.5), from = destinationAt(start, s.dimension, DEST_REACH);
        if (to == null && from == null || to == from) return null;
        if ((to == null || from == null) && start.dist(goal) <= PATH_STEPS) return null;   // to the chest next to it: not out by the path and back
        double directCost = start.dist(goal) * s.offroadFactor;

        // Each way out: where it ends outside, what it costs, its legs. Without a destination the start itself.
        List<PathRide> outs = new ArrayList<>(), ins = new ArrayList<>();
        RoutePlan best = null;
        if (from != null) {
            for (int e : ends(from)) {
                PathTree t = pathTree(e, s);
                double walk = start.dist(nodes.get(e).pos);
                List<Leg> first = walk > 2 ? List.of(new RoutePlan.Walk(nodes.get(e).pos, "to the path")) : List.of();
                if (to != null) {
                    for (int g : ends(to)) {
                        List<Leg> legs = pathLegs(t, g);
                        if (legs != null) best = cheaper(best, join(first, legs, toGoal()), (walk + nodes.get(g).pos.dist(goal)) * s.offroadFactor + t.cost[g], directCost);
                    }
                }
                for (int o : outerNodes(pathGroup.get(nodes.get(e).road.id))) {
                    List<Leg> legs = pathLegs(t, o);
                    if (legs != null) outs.add(new PathRide(o, walk * s.offroadFactor + t.cost[o], join(first, legs)));
                }
            }
            if (outs.isEmpty() && best == null) return null;
        }
        if (to != null) {
            List<Standing> on = from == null ? standing(start, s.dimension) : List.of();
            for (int e : ends(to)) {
                int group = pathGroup.get(nodes.get(e).road.id);
                List<Integer> outer = outerNodes(group);
                double last = nodes.get(e).pos.dist(goal) * s.offroadFactor;
                for (int o : outer) {
                    PathTree t = pathTree(o, s);
                    List<Leg> legs = pathLegs(t, e);
                    if (legs != null) ins.add(new PathRide(o, t.cost[e] + last, join(legs, toGoal())));
                }
                // Already on the path: on from here.
                for (Standing st : on) {
                    if (st.road.roadClass != RoadClass.PATH || pathGroup.get(st.road.id) != group) continue;
                    Segment seg = st.cw.segments.get(st.segment);
                    if (!st.road.status.routable() || !seg.status.routable()) continue;
                    for (int vi = st.segment; vi <= st.segment + 1; vi++) {
                        int v = nodeIndex.get(key(st.cw.id, vi));
                        PathTree t = pathTree(v, s);
                        List<Leg> legs = pathLegs(t, e);
                        if (legs == null) continue;
                        P at = nodes.get(v).pos;
                        List<Leg> first = at.equals(st.at) ? List.of() : List.of(new RoutePlan.Ride(st.road.id, st.road.name, List.of(st.at, at),
                                List.of(new Piece(st.cw.id, st.segment, Math.max(1, seg.width), Math.max(2, seg.headroom), st.road.flags, false, seg.noAccess))));
                        best = cheaper(best, join(first, legs, toGoal()), st.at.dist(at) * s.pathFactor + t.cost[e] + last, directCost);
                    }
                }
            }
            if (ins.isEmpty() && best == null) return null;
        }
        if (best != null) return best;
        for (PathRide out : nearest(from == null ? List.of(new PathRide(-1, 0, List.<Leg>of())) : outs, start, goal)) {
            P a = out.outer < 0 ? start : nodes.get(out.outer).pos;
            for (PathRide in : nearest(to == null ? List.of(new PathRide(-1, 0, List.<Leg>of(new RoutePlan.Goal()))) : ins, a, goal)) {
                P b = in.outer < 0 ? goal : nodes.get(in.outer).pos;
                RoutePlan mid = roadRoute(a, b, s, out.outer >= 0, in.outer >= 0);
                if (!mid.useRoad() && out.outer < 0 && closedAt(a, s.dimension) != null) continue;   // no walking off a bridge
                List<Leg> way = new ArrayList<>();
                if (mid.useRoad()) way.addAll(mid.legs().subList(0, mid.legs().size() - 1));
                P reached = way.isEmpty() ? a : way.get(way.size() - 1) instanceof RoutePlan.Ride r ? r.points().get(r.points().size() - 1)
                        : ((RoutePlan.Walk) way.get(way.size() - 1)).target();
                if (in.outer >= 0 && reached.dist(b) > 2) way.add(new RoutePlan.Walk(b, "to the path"));
                best = cheaper(best, join(out.legs, way, in.legs), out.cost + (mid.useRoad() ? mid.roadCost() : mid.directCost()) + in.cost, directCost);
            }
        }
        return best;
    }

    /** The few rides worth trying: cheapest when the rest is walked straight. */
    private List<PathRide> nearest(List<PathRide> rides, P from, P goal) {
        List<PathRide> l = new ArrayList<>(rides);
        l.sort(Comparator.comparingDouble(r -> r.outer < 0 ? 0 : r.cost + from.dist(nodes.get(r.outer).pos) + nodes.get(r.outer).pos.dist(goal)));
        return l.subList(0, Math.min(PATH_TRIES, l.size()));
    }

    private static List<Leg> toGoal() {
        return List.of(new RoutePlan.Goal());
    }

    @SafeVarargs
    private static List<Leg> join(List<Leg>... parts) {
        List<Leg> out = new ArrayList<>();
        for (List<Leg> p : parts) out.addAll(p);
        return out;
    }

    private static RoutePlan cheaper(RoutePlan best, List<Leg> legs, double cost, double directCost) {
        if (best != null && best.roadCost() <= cost) return best;
        return new RoutePlan(true, legs, cost, directCost, "over the path of its destination");
    }

    /** Places where a road meets a path's end at {@code p}: the road can be joined or left right there. */
    private List<Cand> joining(P p, Settings s) {
        List<Cand> out = new ArrayList<>();
        for (Standing st : standing(p, s.dimension)) {
            if (!s.allows(st.road.roadClass) || st.road.roadClass == RoadClass.AUTOBAHN || !st.road.status.routable()
                    || !st.cw.segments.get(st.segment).status.routable() || p.dist(st.at) > TOUCH + 1) continue;
            out.add(new Cand(-1, p.dist(st.at), st.at, null, st.cw, st.segment, st.t, st.at));
        }
        // A junction or link may span a few blocks more.
        for (int v = 0; v < nodes.size(); v++) {
            if (!isPath(v) || !nodes.get(v).pos.equals(p)) continue;
            for (Edge e : adj.get(v)) {
                Node to = nodes.get(e.to);
                if (e.kind == Kind.RIDE || isPath(e.to) || to.index < 0 || !s.allows(to.road.roadClass)) continue;
                out.add(new Cand(e.to, p.dist(to.pos), to.pos, null, to.cw, -1, 0, null));
            }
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

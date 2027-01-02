package dev.harlem.draw;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Centre;
import dev.harlem.model.RoadDb.CentrePiece;
import dev.harlem.model.RoadDb.Destination;
import dev.harlem.model.RoadDb.Junction;
import dev.harlem.model.RoadDb.Link;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import dev.harlem.model.RoadDb.Segment;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What is being drawn and not yet published: changed roads, junctions, links and destinations over the published
 * network. Bots never see it. Every change is one step of undo; the parts are replaced, never changed in place, so a
 * step costs no more than the road it touches. Pure Java.
 *
 * <p>A line is named by its carriageway's id, or by {@link #centreId} for the middle line of a linked Autobahn.
 */
public final class RoadDraft {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_UNDO = 200;

    /** All of a draft; copied (not deeply) for every step. Gson writes it as it is. */
    private static final class State {
        Map<String, Road> roads = new LinkedHashMap<>();
        Map<String, Junction> junctions = new LinkedHashMap<>();
        Map<String, Link> links = new LinkedHashMap<>();
        Map<String, Destination> destinations = new LinkedHashMap<>();
        Set<String> noRoads = new LinkedHashSet<>();
        Set<String> noJunctions = new LinkedHashSet<>();
        Set<String> noLinks = new LinkedHashSet<>();
        Set<String> noDestinations = new LinkedHashSet<>();
        /** Published roads that were changed: the {@code updatedMs} the change began from. */
        Map<String, Long> base = new LinkedHashMap<>();

        State copy() {
            State s = new State();
            s.roads.putAll(roads);
            s.junctions.putAll(junctions);
            s.links.putAll(links);
            s.destinations.putAll(destinations);
            s.noRoads.addAll(noRoads);
            s.noJunctions.addAll(noJunctions);
            s.noLinks.addAll(noLinks);
            s.noDestinations.addAll(noDestinations);
            s.base.putAll(base);
            return s;
        }

        boolean empty() {
            return roads.isEmpty() && junctions.isEmpty() && links.isEmpty() && destinations.isEmpty() && noRoads.isEmpty()
                    && noJunctions.isEmpty() && noLinks.isEmpty() && noDestinations.isEmpty();
        }
    }

    /** A place on a line: on piece {@code segment}, {@code t} along it. */
    public record Place(String road, String line, int segment, double t, P pos) {}

    private final Supplier<RoadDb> published;
    private State state = new State();
    private final Deque<State> undo = new ArrayDeque<>();
    private final Deque<State> redo = new ArrayDeque<>();
    private long version;
    private RoadDb view;
    private RoadDb viewOf;
    private long viewVersion = -1;
    /** The draft as it was when {@link #publishBody} was last asked. */
    private State sent;

    public RoadDraft(Supplier<RoadDb> published) {
        this.published = published;
    }

    /** Goes up with every change (also by undo). */
    public long version() {
        return version;
    }

    public boolean isEmpty() {
        return state.empty();
    }

    /** The published network with the draft's changes in it. */
    public RoadDb view() {
        RoadDb pub = published.get();
        if (view != null && viewOf == pub && viewVersion == version) return view;
        RoadDb v = pub.shallowCopy();
        v.roads.removeIf(r -> state.noRoads.contains(r.id));
        for (Road r : state.roads.values()) v.upsert(r);
        v.junctions.removeIf(j -> state.noJunctions.contains(j.id) || state.junctions.containsKey(j.id));
        v.junctions.addAll(state.junctions.values());
        v.links.removeIf(l -> state.noLinks.contains(l.id) || state.links.containsKey(l.id));
        v.links.addAll(state.links.values());
        v.destinations.removeIf(d -> state.noDestinations.contains(d.id) || state.destinations.containsKey(d.id));
        v.destinations.addAll(state.destinations.values());
        view = v;
        viewOf = pub;
        viewVersion = version;
        return v;
    }

    public boolean changed(String roadId) {
        return state.roads.containsKey(roadId);
    }

    public Set<String> changedRoads() {
        return Set.copyOf(state.roads.keySet());
    }

    public Set<String> removedRoads() {
        return Set.copyOf(state.noRoads);
    }

    // ------------------------------------------------------------------ steps

    private void step() {
        undo.push(state);
        if (undo.size() > MAX_UNDO) undo.removeLast();
        redo.clear();
        state = state.copy();
        version++;
    }

    /** Several changes as one step of undo. */
    public void group(Runnable changes) {
        int before = undo.size();
        State was = state;
        changes.run();
        if (state == was) return;
        while (undo.size() > before && undo.peek() != was) undo.pop();
        if (undo.isEmpty() || undo.peek() != was) undo.push(was);
    }

    /** Like {@link #group}, but a message means it failed: then nothing has changed. */
    private String attempt(Supplier<String> changes) {
        State was = state;
        String[] err = {null};
        group(() -> err[0] = changes.get());
        if (err[0] != null && state != was) {
            undo.pop();
            state = was;
            version++;
        }
        return err[0];
    }

    public boolean undo() {
        if (undo.isEmpty()) return false;
        redo.push(state);
        state = undo.pop();
        version++;
        return true;
    }

    public boolean redo() {
        if (redo.isEmpty()) return false;
        undo.push(state);
        state = redo.pop();
        version++;
        return true;
    }

    /** Throws everything away (undo brings it back). */
    public void discard() {
        if (isEmpty()) return;
        step();
        state = new State();
    }

    /** Throws the changes to one road away. */
    public void discardRoad(String id) {
        if (!state.roads.containsKey(id) && !state.noRoads.contains(id)) return;
        step();
        state.roads.remove(id);
        state.noRoads.remove(id);
        state.base.remove(id);
        RoadDb pub = published.get();
        if (pub.road(id) != null) return;
        String prefix = id + "/";
        state.junctions.values().removeIf(j -> j.members.stream().anyMatch(m -> m.carriageway().startsWith(prefix)));
        state.links.values().removeIf(l -> l.from.carriageway().startsWith(prefix) || l.to.carriageway().startsWith(prefix));
        for (Destination d : new ArrayList<>(state.destinations.values())) {
            if (d.ends.stream().noneMatch(e -> e.carriageway().startsWith(prefix))) continue;
            Destination n = copy(d);
            n.ends.removeIf(e -> e.carriageway().startsWith(prefix));
            state.destinations.put(n.id, n);
        }
    }

    // ------------------------------------------------------------------ roads

    public static String centreId(String roadId) {
        return roadId + "/c";
    }

    /** The line to draw on for a new or chosen road. */
    public static String mainLine(Road r) {
        return r.centre != null ? centreId(r.id) : r.carriageways.get(0).id;
    }

    /** A new road; an Autobahn is drawn by its middle line. */
    public Road addRoad(RoadClass c, String dimension) {
        Road r = RoadDb.newRoad(view().nextName(c), c);
        r.dimension = dimension;
        if (c == RoadClass.AUTOBAHN) r.centre = new Centre();
        step();
        state.roads.put(r.id, r);
        return r;
    }

    /** A change to a road that leaves its vertices alone (name, width, flags, access points, doors). */
    public void edit(String roadId, Consumer<Road> change) {
        Road r = view().road(roadId);
        if (r == null) return;
        Road n = r.copy();
        change.accept(n);
        step();
        store(n);
    }

    private void store(Road n) {
        Road pub = published.get().road(n.id);
        if (pub != null) state.base.putIfAbsent(n.id, pub.updatedMs);
        for (Carriageway c : n.carriageways) c.normalize();
        state.roads.put(n.id, n);
    }

    public void deleteRoad(String roadId) {
        RoadDb v = view();
        Road r = v.road(roadId);
        if (r == null) return;
        step();
        String prefix = roadId + "/";
        for (Junction j : v.junctions) {
            if (j.members.stream().noneMatch(m -> m.carriageway().startsWith(prefix))) continue;
            Junction n = copy(j);
            n.members.removeIf(m -> m.carriageway().startsWith(prefix));
            put(n);
        }
        for (Link l : v.links) if (l.from.carriageway().startsWith(prefix) || l.to.carriageway().startsWith(prefix)) dropLink(l.id);
        for (Destination d : v.destinations) {
            if (d.ends.stream().noneMatch(e -> e.carriageway().startsWith(prefix))) continue;
            Destination n = copy(d);
            n.ends.removeIf(e -> e.carriageway().startsWith(prefix));
            state.destinations.put(n.id, n);
        }
        state.roads.remove(roadId);
        Road pub = published.get().road(roadId);
        if (pub != null) {
            state.noRoads.add(roadId);
            state.base.putIfAbsent(roadId, pub.updatedMs);
        }
    }

    // ------------------------------------------------------------------ lines

    public static List<P> points(Road r, String line) {
        if (r.centre != null && centreId(r.id).equals(line)) return r.centre.vertices;
        Carriageway c = r.carriageway(line);
        return c == null ? List.of() : c.vertices;
    }

    /** The pieces of a line; changing them changes the road only for a middle line's linked pieces. */
    public static List<Segment> segments(Road r, String line) {
        if (r.centre != null && centreId(r.id).equals(line)) {
            List<Segment> out = new ArrayList<>();
            for (CentrePiece p : r.centre.pieces) out.add(p.cross);
            return out;
        }
        Carriageway c = r.carriageway(line);
        return c == null ? List.of() : c.segments;
    }

    /** What a change did to the numbers of a line's points: old number to new, -1 when gone. */
    private interface LineChange {
        int[] apply(List<P> points, List<Segment> segments);
    }

    /**
     * Changes a line's points. Everything that refers to one of them (access points, junctions, links, destinations)
     * follows it. Returns a message when the line cannot be changed there, else null.
     */
    private String reshape(String roadId, String line, LineChange change) {
        RoadDb v = view();
        Road r = v.road(roadId);
        if (r == null) return "That road is gone.";
        Road n = r.copy();
        Map<String, int[]> maps = new HashMap<>();
        if (n.centre == null) {
            Carriageway c = n.carriageway(line);
            if (c == null) return "That line is gone.";
            maps.put(line, change.apply(c.vertices, c.segments));
            c.normalize();
        } else {
            AutobahnBuilder.normalize(n.centre);
            AutobahnBuilder.Lane[] before = {AutobahnBuilder.lane(n.centre, true), AutobahnBuilder.lane(n.centre, false)};
            if (centreId(roadId).equals(line)) {
                // pieces follow their first point; a split piece becomes two linked ones
                List<CentrePiece> pieces = new ArrayList<>(n.centre.pieces);
                int was = n.centre.vertices.size();
                List<Segment> cross = new ArrayList<>();
                for (CentrePiece p : pieces) cross.add(p.cross);
                SectionType[] types = cross.stream().map(c -> c.type).toArray(SectionType[]::new);
                int[] map = change.apply(n.centre.vertices, cross);
                int now = n.centre.vertices.size();
                int[] back = new int[now];
                java.util.Arrays.fill(back, -1);
                for (int i = 0; i < was; i++) if (map[i] >= 0) back[map[i]] = i;
                List<CentrePiece> next = new ArrayList<>();
                for (int i = 0; i + 1 < now; i++) {
                    boolean same = back[i] >= 0 && back[i] + 1 == back[i + 1] && back[i] < pieces.size();
                    CentrePiece p = same ? pieces.get(back[i]) : new CentrePiece();
                    p.cross = i < cross.size() ? cross.get(i) : p.cross;
                    if (p.unlinked && types[back[i]] != p.cross.type) {   // painted through the middle line: both directions
                        for (Segment sg : p.forwardSegs) sg.paint(p.cross.type);
                        for (Segment sg : p.backSegs) sg.paint(p.cross.type);
                    }
                    next.add(p);
                }
                for (CentrePiece p : pieces) {
                    if (p.unlinked && !next.contains(p)) return "The directions are unlinked there: change each one on its own line.";
                }
                n.centre.pieces = next;
                maps.putAll(AutobahnBuilder.rebuild(n, before, o -> back[o.piece()] < 0 ? null
                        : new AutobahnBuilder.Origin(back[o.piece()], o.sub())));
            } else {
                String no = reshapeLane(n, before, line, change, maps);
                if (no != null) return no;
            }
        }
        step();
        for (var e : maps.entrySet()) {
            Carriageway c = n.carriageway(e.getKey());
            n.access.removeIf(a -> a.carriageway.equals(c.id) && (a.vertex >= e.getValue().length || e.getValue()[a.vertex] < 0));
            for (AccessPoint a : n.access) if (a.carriageway.equals(c.id)) a.vertex = e.getValue()[a.vertex];
        }
        store(n);
        follow(v, maps);
        return null;
    }

    /** One direction of a linked Autobahn: only the own points of its unlinked pieces can change. */
    private static String reshapeLane(Road n, AutobahnBuilder.Lane[] before, String line, LineChange change, Map<String, int[]> maps) {
        int k = n.carriageways.get(0).id.equals(line) ? 0 : 1;
        AutobahnBuilder.Lane lane = before[k];
        List<P> pts = new ArrayList<>(lane.vertices());
        List<Segment> segs = new ArrayList<>(lane.segments());
        int[] map = change.apply(pts, segs);
        // the points that come from the middle line must all be there, unmoved
        int[] anchor = new int[n.centre.vertices.size()];
        for (int i = 0; i < lane.origins().size(); i++) {
            AutobahnBuilder.Origin o = lane.origins().get(i);
            if (o.sub() != 0) continue;
            if (map[i] < 0 || !pts.get(map[i]).equals(lane.vertices().get(i))) return "Both directions share this point: unlink the stretch, or move the middle line.";
            anchor[o.piece()] = map[i];
        }
        boolean forward = k == 0;
        for (int i = 0; i + 1 < anchor.length; i++) {
            int a = forward ? anchor[i] : anchor[i + 1], b = forward ? anchor[i + 1] : anchor[i];
            CentrePiece p = n.centre.pieces.get(i);
            if (!p.unlinked) {
                if (b - a != 1) return "Both directions are linked here: unlink the stretch first.";
                continue;
            }
            List<P> own = new ArrayList<>(pts.subList(a + 1, b));
            List<Segment> ownSegs = new ArrayList<>(segs.subList(a, b));
            if (forward) {
                p.forward = own;
                p.forwardSegs = ownSegs;
            } else {
                p.back = own;
                p.backSegs = ownSegs;
            }
        }
        if (forward ? anchor[0] != 0 : anchor[anchor.length - 1] != 0) return "The ends belong to the middle line.";
        if (pts.size() - 1 != (forward ? anchor[anchor.length - 1] : anchor[0])) return "The ends belong to the middle line.";
        AutobahnBuilder.rebuild(n, null, null);
        maps.put(line, map);
        return null;
    }

    /** Junctions, links and destinations keep pointing at their vertex. */
    private void follow(RoadDb v, Map<String, int[]> maps) {
        for (Junction j : v.junctions) {
            if (j.members.stream().noneMatch(m -> moved(maps, m))) continue;
            Junction n = copy(j);
            n.members.clear();
            for (Ref m : j.members) {
                Ref to = follow(maps, m);
                if (to != null) n.members.add(to);
            }
            put(n);
        }
        for (Link l : v.links) {
            if (!moved(maps, l.from) && !moved(maps, l.to)) continue;
            Link n = copy(l);
            n.from = follow(maps, l.from);
            n.to = follow(maps, l.to);
            if (n.from == null || n.to == null) dropLink(l.id);
            else state.links.put(n.id, n);
        }
        for (Destination d : v.destinations) {
            if (d.ends.stream().noneMatch(m -> moved(maps, m))) continue;
            Destination n = copy(d);
            n.ends.clear();
            for (Ref m : d.ends) {
                Ref to = follow(maps, m);
                if (to != null) n.ends.add(to);
            }
            state.destinations.put(n.id, n);
        }
    }

    private static boolean moved(Map<String, int[]> maps, Ref r) {
        Ref to = follow(maps, r);
        return to == null || !to.equals(r);
    }

    private static Ref follow(Map<String, int[]> maps, Ref r) {
        int[] m = maps.get(r.carriageway());
        if (m == null) return r;
        int to = r.vertex() < m.length ? m[r.vertex()] : -1;
        return to < 0 ? null : to == r.vertex() ? r : new Ref(r.carriageway(), to);
    }

    private void put(Junction n) {
        if (n.members.size() >= 2) state.junctions.put(n.id, n);
        else dropJunction(n.id);
    }

    private void dropJunction(String id) {
        state.junctions.remove(id);
        if (published.get().junctions.stream().anyMatch(j -> id.equals(j.id))) state.noJunctions.add(id);
    }

    private void dropLink(String id) {
        state.links.remove(id);
        if (published.get().links.stream().anyMatch(l -> id.equals(l.id))) state.noLinks.add(id);
    }

    private static int[] identity(int n) {
        int[] m = new int[n];
        for (int i = 0; i < n; i++) m[i] = i;
        return m;
    }

    /** Adds points after the line's end, or before its start. New pieces look like their neighbour, but are normal road. */
    public String extend(String roadId, String line, List<P> points, boolean atStart, int width, int headroom) {
        return reshape(roadId, line, (v, segs) -> {
            int[] map = identity(v.size());
            for (P p : points) {
                if (!v.isEmpty() && v.get(atStart ? 0 : v.size() - 1).equals(p)) continue;
                v.add(atStart ? 0 : v.size(), p);
                if (v.size() > 1) {
                    Segment s = new Segment();
                    s.width = Math.max(1, width);
                    s.headroom = Math.max(2, headroom);
                    segs.add(atStart ? 0 : segs.size(), s);
                }
                if (atStart) for (int i = 0; i < map.length; i++) map[i]++;
            }
            return map;
        });
    }

    public String movePoint(String roadId, String line, int vertex, P to) {
        return reshape(roadId, line, (v, segs) -> {
            if (vertex >= 0 && vertex < v.size()) v.set(vertex, to);
            return identity(v.size());
        });
    }

    public String insertPoint(String roadId, String line, int segment, P p) {
        return reshape(roadId, line, (v, segs) -> {
            int[] map = identity(v.size());
            split(v, segs, map, segment, p);
            return map;
        });
    }

    private static void split(List<P> v, List<Segment> segs, int[] map, int segment, P p) {
        v.add(segment + 1, p);
        segs.add(segment + 1, segs.get(segment).copy());
        for (int i = 0; i < map.length; i++) if (map[i] > segment) map[i]++;
    }

    public String removePoint(String roadId, String line, int vertex) {
        return reshape(roadId, line, (v, segs) -> {
            int[] map = identity(v.size());
            if (vertex < 0 || vertex >= v.size()) return map;
            v.remove(vertex);
            if (!segs.isEmpty()) segs.remove(Math.min(vertex, segs.size() - 1));
            for (int i = 0; i < map.length; i++) map[i] = i == vertex ? -1 : i > vertex ? i - 1 : i;
            return map;
        });
    }

    /** Puts {@code between} (a finder's suggestion) in place of everything between two points of the line. */
    public String replaceBetween(String roadId, String line, int from, int to, List<P> between) {
        int a = Math.min(from, to), b = Math.max(from, to);
        return reshape(roadId, line, (v, segs) -> {
            int[] map = identity(v.size());
            Segment like = segs.get(a).copy();
            for (int i = b - 1; i > a; i--) v.remove(i);
            for (int i = b - 1; i >= a; i--) segs.remove(i);
            List<P> mid = new ArrayList<>(between);
            if (from > to) java.util.Collections.reverse(mid);
            v.addAll(a + 1, mid);
            for (int i = 0; i <= mid.size(); i++) segs.add(a, like.copy());
            for (int i = 0; i < map.length; i++) map[i] = i <= a ? i : i < b ? -1 : i - (b - a - 1) + mid.size();
            return map;
        });
    }

    /** Changes every piece between two places; the line gets a point where the stretch begins and ends. */
    public String editStretch(Place from, Place to, Consumer<Segment> change) {
        if (!from.line.equals(to.line)) return "Both ends of a stretch must be on the same line.";
        Place a = before(from, to) ? from : to, b = a == from ? to : from;
        if (a.pos.dist(b.pos) < 1) return "That stretch is too short.";
        return reshape(a.road, a.line, (v, segs) -> {
            int[] map = identity(v.size());
            int first = a.segment, last = b.segment;
            // the end first, so the start's number still fits
            if (!near(v, last, b.pos)) split(v, segs, map, last, b.pos);
            else if (b.pos.dist(v.get(last)) < 1 && last > first) last--;
            if (!near(v, first, a.pos)) {
                split(v, segs, map, first, a.pos);
                first++;
                last++;
            } else if (a.pos.dist(v.get(first + 1)) < 1 && first < last) {
                first++;
            }
            for (int i = first; i <= last && i < segs.size(); i++) change.accept(segs.get(i));
            return map;
        });
    }

    /**
     * Puts points that are a block or two off to the side back on the line, and drops those that then say nothing.
     * Points something refers to stay.
     */
    public String straighten(String roadId, String line, double tolerance) {
        RoadDb v = view();
        Road r = v.road(roadId);
        if (r == null) return "That road is gone.";
        Set<Integer> keep = new java.util.HashSet<>();
        for (AccessPoint a : r.access) if (a.carriageway.equals(line)) keep.add(a.vertex);
        List<Ref> refs = new ArrayList<>();
        for (Junction j : v.junctions) refs.addAll(j.members);
        for (Link l : v.links) {
            refs.add(l.from);
            refs.add(l.to);
        }
        for (Destination d : v.destinations) refs.addAll(d.ends);
        for (Ref x : refs) if (x.carriageway().equals(line)) keep.add(x.vertex());
        return reshape(roadId, line, (pts, segs) -> {
            Carriageway c = new Carriageway();
            c.vertices = new ArrayList<>(pts);
            c.segments = new ArrayList<>(segs);
            int[] map = RoadDb.straighten(c, tolerance, keep);
            pts.clear();
            pts.addAll(c.vertices);
            segs.clear();
            segs.addAll(c.segments);
            return map;
        });
    }

    /** True when {@code p} is as good as one end of piece {@code i}. */
    private static boolean near(List<P> v, int i, P p) {
        return p.dist(v.get(i)) < 1 || p.dist(v.get(i + 1)) < 1;
    }

    private static boolean before(Place a, Place b) {
        return a.segment < b.segment || a.segment == b.segment && a.t <= b.t;
    }

    public String paint(Place from, Place to, SectionType type) {
        return editStretch(from, to, s -> s.paint(type));
    }

    // ------------------------------------------------------------------ the middle line

    /** Lane width, gap and side of a linked Autobahn. */
    public void editCentre(String roadId, Consumer<Centre> change) {
        Road r = view().road(roadId);
        if (r == null || r.centre == null) return;
        Road n = r.copy();
        AutobahnBuilder.normalize(n.centre);
        AutobahnBuilder.Lane[] before = {AutobahnBuilder.lane(n.centre, true), AutobahnBuilder.lane(n.centre, false)};
        change.accept(n.centre);
        Map<String, int[]> maps = AutobahnBuilder.rebuild(n, before, o -> o);
        step();
        n.access.removeIf(a -> maps.containsKey(a.carriageway) && maps.get(a.carriageway)[a.vertex] < 0);
        for (AccessPoint a : n.access) if (maps.containsKey(a.carriageway)) a.vertex = maps.get(a.carriageway)[a.vertex];
        store(n);
        follow(view(), maps);
    }

    /** True when linking the stretch again would throw own points away. */
    public boolean linkingLoses(Place from, Place to) {
        Road r = view().road(from.road);
        if (r == null || r.centre == null) return false;
        for (int i = Math.min(from.segment, to.segment); i <= Math.max(from.segment, to.segment) && i < r.centre.pieces.size(); i++) {
            CentrePiece p = r.centre.pieces.get(i);
            if (p.unlinked && (!p.forward.isEmpty() || !p.back.isEmpty())) return true;
        }
        return false;
    }

    /** Lets both directions of a stretch of the middle line go their own way, or joins them again. */
    public String setLinked(Place from, Place to, boolean linked) {
        if (!from.line.equals(centreId(from.road)) || !to.line.equals(from.line)) return "Pick both ends on the middle line.";
        Place a = before(from, to) ? from : to, b = a == from ? to : from;
        if (linked) {
            editCentre(a.road, c -> {
                for (int i = a.segment; i <= b.segment && i < c.pieces.size(); i++) AutobahnBuilder.link(c, i);
            });
            return null;
        }
        return attempt(() -> {
            // points where the stretch begins and ends, then everything between them
            String no = editStretch(a, b, s -> {});
            if (no != null) return no;
            Centre now = view().road(a.road).centre;
            int i0 = nearestPoint(now.vertices, a.pos), i1 = nearestPoint(now.vertices, b.pos);
            editCentre(a.road, c -> {
                for (int i = i0; i < Math.max(i1, i0 + 1) && i < c.pieces.size(); i++) AutobahnBuilder.unlink(c, i);
            });
            return null;
        });
    }

    private static int nearestPoint(List<P> v, P p) {
        int best = 0;
        for (int i = 1; i < v.size(); i++) if (v.get(i).dist(p) < v.get(best).dist(p)) best = i;
        return best;
    }

    // ------------------------------------------------------------------ points

    /** The point of the line at {@code place}, made when there is none within a block. */
    public int pointAt(Place place) {
        List<P> v = points(view().road(place.road), place.line);
        int near = nearestPoint(v, place.pos);
        if (v.get(near).dist(place.pos) < 1.5) return near;
        return insertPoint(place.road, place.line, place.segment, place.pos) == null ? place.segment + 1 : -1;
    }

    public String addAccess(Place place, AccessKind kind) {
        if (place.line.equals(centreId(place.road))) return "Entries and exits belong to one direction: pick its line, not the middle.";
        return attempt(() -> {
            int vi = anyPointAt(place);
            if (vi < 0) {
                return "No point could be made there.";
            }
            edit(place.road, r -> {
                r.access.removeIf(a -> a.carriageway.equals(place.line) && a.vertex == vi);
                AccessPoint a = new AccessPoint();
                a.id = RoadDb.newId("ap");
                a.carriageway = place.line;
                a.vertex = vi;
                a.kind = kind;
                a.name = r.name + " " + switch (kind) {
                    case ON -> "on";
                    case OFF -> "off";
                    case BOTH -> "access";
                } + " " + (r.access.size() + 1);
                r.access.add(a);
            });
            return null;
        });
    }

    /** Like {@link #pointAt}, also on one direction of a linked Autobahn: its middle line then gets the point. */
    public int anyPointAt(Place place) {
        int vi = pointAt(place);
        if (vi >= 0) return vi;
        Road r = view().road(place.road);
        if (r == null || r.centre == null) return -1;
        Place mid = nearest(r, centreId(r.id), place.pos, 64);
        if (mid == null || insertPoint(r.id, mid.line, mid.segment, mid.pos) != null) return -1;
        return nearestPoint(points(view().road(place.road), place.line), place.pos);
    }

    public void addDoor(String roadId, P lower) {
        edit(roadId, r -> {
            if (!r.doors.remove(lower)) r.doors.add(lower);
        });
    }

    /** A crossing at grade between two lines; with more roads there already, the new one joins them. */
    public String addJunction(Place a, Place b) {
        if (a.road.equals(b.road)) return "A junction joins two different roads.";
        if (a.line.equals(centreId(a.road)) || b.line.equals(centreId(b.road))) return "Pick one direction of the Autobahn, not its middle line.";
        return attempt(() -> {
            int va = anyPointAt(a), vb = anyPointAt(b);
            if (va < 0 || vb < 0) {
                return "No point could be made there.";
            }
            Ref ra = new Ref(a.line, va), rb = new Ref(b.line, vb);
            RoadDb v = view();
            if (v.posOf(ra).dist(v.posOf(rb)) > RoadDb.JUNCTION_MAX) {
                return "The roads are more than " + (int) RoadDb.JUNCTION_MAX + " blocks apart there: use a ramp.";
            }
            Junction n = null;
            for (Junction j : v.junctions) if (j.members.contains(ra) || j.members.contains(rb)) n = copy(j);
            if (n == null) {
                n = new Junction();
                n.id = RoadDb.newId("j");
                n.name = v.roadOf(a.line).name + " x " + v.roadOf(b.line).name;
            }
            if (!n.members.contains(ra)) n.members.add(ra);
            if (!n.members.contains(rb)) n.members.add(rb);
            step();
            state.junctions.put(n.id, n);
            return null;
        });
    }

    public String addLink(Place from, Place to, List<P> path, boolean oneWay, int width) {
        if (from.line.equals(centreId(from.road)) || to.line.equals(centreId(to.road))) return "Pick one direction of the Autobahn, not its middle line.";
        return attempt(() -> {
            int va = anyPointAt(from), vb = anyPointAt(to);
            if (va < 0 || vb < 0) {
                return "No point could be made there.";
            }
            RoadDb v = view();
            Link l = new Link();
            l.id = RoadDb.newId("l");
            l.name = v.roadOf(from.line).name + " to " + v.roadOf(to.line).name;
            l.from = new Ref(from.line, va);
            l.to = new Ref(to.line, vb);
            l.path.addAll(path);
            l.oneWay = oneWay;
            l.width = Math.max(1, width);
            step();
            state.links.put(l.id, l);
            return null;
        });
    }

    /** Adds or replaces a destination. */
    public void putDestination(Destination d) {
        step();
        state.noDestinations.remove(d.id);
        state.destinations.put(d.id, d);
    }

    /** Joins the path's point at {@code end} to a destination, or takes it away again. */
    public void toggleEnd(String destination, Place end) {
        group(() -> {
            int vi = pointAt(end);
            Destination d = view().destination(destination);
            if (vi < 0 || d == null) return;
            Destination n = copy(d);
            Ref ref = new Ref(end.line, vi);
            if (!n.ends.remove(ref)) n.ends.add(ref);
            putDestination(n);
        });
    }

    public void removeDestination(String id) {
        step();
        state.destinations.remove(id);
        if (published.get().destination(id) != null) state.noDestinations.add(id);
    }

    public void removeJunction(String id) {
        step();
        dropJunction(id);
    }

    public void removeLink(String id) {
        step();
        dropLink(id);
    }

    // ------------------------------------------------------------------ finding places

    /** The nearest place on one line within {@code range} blocks, or null. */
    public static Place nearest(Road r, String line, P p, double range) {
        List<P> v = points(r, line);
        Place best = null;
        double bestD = range;
        for (int i = 0; i + 1 < v.size(); i++) {
            P a = v.get(i), b = v.get(i + 1);
            double dx = b.x() - a.x(), dy = b.y() - a.y(), dz = b.z() - a.z(), l2 = dx * dx + dy * dy + dz * dz;
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy + (p.z() - a.z()) * dz) / l2));
            P q = new P((int) Math.round(a.x() + t * dx), (int) Math.round(a.y() + t * dy), (int) Math.round(a.z() + t * dz));
            double d = Math.sqrt(sq(p.x() - a.x() - t * dx) + sq(p.y() - a.y() - t * dy) + sq(p.z() - a.z() - t * dz));
            if (d <= bestD) {
                bestD = d;
                best = new Place(r.id, line, i, t, q);
            }
        }
        return best;
    }

    private static double sq(double d) {
        return d * d;
    }

    /** The nearest place on any line of the draft's view; the middle line of an Autobahn counts where it is nearer. */
    public Place nearest(P p, String dimension, double range, String notRoad) {
        Place best = null;
        double bestD = range;
        for (Road r : view().roads) {
            if (!r.dimension.equals(dimension) || r.id.equals(notRoad)) continue;
            List<String> lines = new ArrayList<>();
            if (r.centre != null) lines.add(centreId(r.id));
            for (Carriageway c : r.carriageways) lines.add(c.id);
            for (String line : lines) {
                Place at = nearest(r, line, p, bestD);
                if (at == null) continue;
                double d = at.pos.dist(p);
                if (best == null || d < bestD) {
                    best = at;
                    bestD = d;
                }
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ publishing, files

    /** The {@code publish} body for these roads (null: all), with everything that belongs only to them. */
    public JsonObject publishBody(Set<String> only, boolean force) {
        sent = state.copy();
        JsonObject set = new JsonObject(), removed = new JsonObject(), base = new JsonObject();
        JsonArray roads = new JsonArray();
        for (Road r : state.roads.values()) if (only == null || only.contains(r.id)) {
            Road n = r.copy();
            n.updatedMs = System.currentTimeMillis();
            keepState(published.get().road(n.id), n);
            roads.add(RoadDb.roadToJson(n));
        }
        set.add("roads", roads);
        // a part that also touches an unpublished road waits for that road
        Set<String> waiting = new LinkedHashSet<>(state.roads.keySet());
        if (only == null) waiting.clear();
        else waiting.removeAll(only);
        JsonArray junctions = new JsonArray(), links = new JsonArray(), dests = new JsonArray();
        for (Junction j : state.junctions.values()) if (j.members.stream().noneMatch(m -> waits(waiting, m))) junctions.add(RoadDb.toJsonObject(j));
        for (Link l : state.links.values()) if (!waits(waiting, l.from) && !waits(waiting, l.to)) links.add(RoadDb.toJsonObject(l));
        for (Destination d : state.destinations.values()) if (d.ends.stream().noneMatch(m -> waits(waiting, m))) dests.add(RoadDb.toJsonObject(d));
        set.add("junctions", junctions);
        set.add("links", links);
        set.add("destinations", dests);
        JsonArray gone = new JsonArray();
        for (String id : state.noRoads) if (only == null || only.contains(id)) gone.add(id);
        removed.add("roads", gone);
        if (only == null) {
            removed.add("junctions", array(state.noJunctions));
            removed.add("links", array(state.noLinks));
            removed.add("destinations", array(state.noDestinations));
        }
        for (var e : state.base.entrySet()) if (only == null || only.contains(e.getKey())) base.addProperty(e.getKey(), e.getValue());
        JsonObject o = new JsonObject();
        o.addProperty("id", RoadDb.newId("pub"));
        o.add("set", set);
        o.add("removed", removed);
        o.add("base", base);
        if (force) o.addProperty("force", true);
        return o;
    }

    /** What happened to the road while it was redrawn stays: closed, or a piece reported as blocked or damaged. */
    private static void keepState(Road old, Road now) {
        if (old == null) return;
        now.status = old.status;
        for (Carriageway c : now.carriageways) {
            Carriageway o = old.carriageway(c.id);
            if (o == null) continue;
            Map<List<P>, Segment> states = new HashMap<>();
            for (int i = 0; i + 1 < o.vertices.size() && i < o.segments.size(); i++) states.put(List.of(o.vertices.get(i), o.vertices.get(i + 1)), o.segments.get(i));
            for (int i = 0; i + 1 < c.vertices.size() && i < c.segments.size(); i++) {
                Segment was = states.get(List.of(c.vertices.get(i), c.vertices.get(i + 1)));
                if (was == null) continue;
                Segment s = c.segments.get(i);
                s.status = was.status;
                s.damage = was.damage;
                s.note = was.note;
            }
        }
    }

    private static boolean waits(Set<String> waiting, Ref r) {
        for (String id : waiting) if (r.carriageway().startsWith(id + "/")) return true;
        return false;
    }

    private static JsonArray array(Set<String> ids) {
        JsonArray a = new JsonArray();
        for (String id : ids) a.add(id);
        return a;
    }

    /**
     * The publish of {@code body} went through: those parts are no longer a draft, except for what was changed again
     * since it was sent. Undo does not reach behind it.
     */
    public void published(JsonObject body) {
        State n = state.copy(), was = sent == null ? state : sent;
        JsonObject set = body.getAsJsonObject("set"), removed = body.getAsJsonObject("removed");
        for (var e : set.getAsJsonArray("roads")) {
            if (n.roads.get(id(e)) == was.roads.get(id(e)) && !n.noRoads.contains(id(e))) {
                n.roads.remove(id(e));
                n.base.remove(id(e));
            } else {
                n.base.put(id(e), e.getAsJsonObject().get("updatedMs").getAsLong());
            }
        }
        drop(set.getAsJsonArray("junctions"), n.junctions, was.junctions);
        drop(set.getAsJsonArray("links"), n.links, was.links);
        drop(set.getAsJsonArray("destinations"), n.destinations, was.destinations);
        for (var e : removed.getAsJsonArray("roads")) {
            n.noRoads.remove(e.getAsString());
            n.base.remove(e.getAsString());
        }
        if (removed.has("junctions")) {
            n.noJunctions.removeAll(was.noJunctions);
            n.noLinks.removeAll(was.noLinks);
            n.noDestinations.removeAll(was.noDestinations);
        }
        state = n;
        undo.clear();
        redo.clear();
        version++;
    }

    private static <T> void drop(JsonArray sent, Map<String, T> now, Map<String, T> was) {
        for (var e : sent) if (now.get(id(e)) == was.get(id(e))) now.remove(id(e));
    }

    private static String id(com.google.gson.JsonElement e) {
        return e.getAsJsonObject().get("id").getAsString();
    }

    public String toJson() {
        return GSON.toJson(state);
    }

    /** Takes a saved draft over; a broken one is refused with an exception and changes nothing. */
    public void load(String json) {
        State s = GSON.fromJson(json, State.class);
        if (s == null) s = new State();
        RoadDb tmp = new RoadDb();
        tmp.roads.addAll(s.roads.values());
        tmp.normalize();
        tmp.junctions.addAll(s.junctions.values());
        tmp.links.addAll(s.links.values());
        tmp.destinations.addAll(s.destinations.values());
        tmp.normalizeParts();
        state = s;
        undo.clear();
        redo.clear();
        version++;
    }

    static Junction copy(Junction j) {
        Junction n = new Junction();
        n.id = j.id;
        n.name = j.name;
        n.members.addAll(j.members);
        return n;
    }

    static Link copy(Link l) {
        Link n = new Link();
        n.id = l.id;
        n.name = l.name;
        n.from = l.from;
        n.to = l.to;
        n.oneWay = l.oneWay;
        n.path.addAll(l.path);
        n.width = l.width;
        n.status = l.status;
        return n;
    }

    public static Destination copy(Destination d) {
        Destination n = new Destination();
        n.id = d.id;
        n.name = d.name;
        n.kind = d.kind;
        n.dimension = d.dimension;
        n.pos = d.pos;
        n.corner = d.corner;
        n.ends.addAll(d.ends);
        return n;
    }
}

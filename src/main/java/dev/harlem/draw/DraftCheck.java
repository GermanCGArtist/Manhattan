package dev.harlem.draw;

import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.Destination;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import dev.harlem.model.RoadDb.Segment;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Looks a drawing over before it is published. It warns; the user decides. Pure Java. */
public final class DraftCheck {
    private DraftCheck() {}

    /** One thing to look at; {@code at} may be null. {@code unchecked}: the client has not seen the blocks. */
    public record Issue(String road, P at, String text, boolean unchecked) {}

    /** At most this many of one kind per line: a whole wrong road is one problem, not a thousand. */
    private static final int PER_LINE = 5;

    /** Checks these roads of {@code view}. {@code opens}: whether a hand opens the door at a place; null when not seen. */
    public static List<Issue> check(RoadDb view, Set<String> roads, Surface world, java.util.function.Function<P, Boolean> opens) {
        List<Issue> out = new ArrayList<>();
        for (Road r : view.roads) {
            if (!roads.contains(r.id)) continue;
            for (Carriageway c : r.carriageways) {
                if (c.vertices.size() < 2) {
                    if (r.carriageways.size() == 1 || c.oneWay) out.add(new Issue(r.name, null, "Has no line yet.", false));
                    continue;
                }
                if (r.roadClass == RoadClass.AUTOBAHN) ramps(view, r, c, out);
                surface(r, c, world, out);
                loose(view, r, c, out);
            }
            for (P d : r.doors) {
                Boolean ok = opens.apply(d);
                if (ok == null) out.add(new Issue(r.name, d, "Door not checked: not seen.", true));
                else if (!ok) out.add(new Issue(r.name, d, "No door a hand can open (iron doors are not supported).", false));
            }
            if (r.roadClass == RoadClass.PATH && view.destinations.stream().noneMatch(d -> d.ends.stream().anyMatch(e -> e.carriageway().startsWith(r.id + "/")))
                    && !touchesPath(view, r)) {
                out.add(new Issue(r.name, null, "Leads to no destination: no bot will use it.", false));
            }
        }
        for (Destination d : view.destinations) {
            boolean ours = d.ends.stream().anyMatch(e -> roads.stream().anyMatch(id -> e.carriageway().startsWith(id + "/")));
            if (d.ends.isEmpty()) out.add(new Issue(name(d), d.pos, "No path leads to this destination.", false));
            else if (ours && d.ends.stream().noneMatch(e -> reaches(view, d, e))) out.add(new Issue(name(d), d.pos, "Its path ends more than 6 blocks away from it.", false));
        }
        return out;
    }

    private static String name(Destination d) {
        return d.name == null || d.name.isBlank() ? d.kind.name().toLowerCase(java.util.Locale.ROOT) : d.name;
    }

    private static boolean reaches(RoadDb view, Destination d, Ref e) {
        P p = view.posOf(e);
        if (p == null) return false;
        return d.corner == null ? d.covers(p, 6) : d.covers(p, 0) || nearBox(d, p);
    }

    private static boolean nearBox(Destination d, P p) {
        int dx = out(p.x(), d.pos.x(), d.corner.x()), dy = out(p.y(), d.pos.y(), d.corner.y()), dz = out(p.z(), d.pos.z(), d.corner.z());
        return Math.max(dx, Math.max(dy, dz)) <= 6;
    }

    private static int out(int v, int a, int b) {
        return Math.max(0, Math.max(Math.min(a, b) - v, v - Math.max(a, b)));
    }

    private static boolean touchesPath(RoadDb view, Road r) {
        for (Road o : view.roads) {
            if (o == r || o.roadClass != RoadClass.PATH) continue;
            for (Carriageway a : r.carriageways) for (P p : a.vertices) for (Carriageway b : o.carriageways) if (RoadDraft.nearest(o, b.id, p, 2.9) != null) return true;
            for (Carriageway b : o.carriageways) for (P p : b.vertices) for (Carriageway a : r.carriageways) if (RoadDraft.nearest(r, a.id, p, 2.9) != null) return true;
        }
        return false;
    }

    private static void ramps(RoadDb view, Road r, Carriageway c, List<Issue> out) {
        boolean on = false, off = false;
        for (AccessPoint a : r.access) if (a.carriageway.equals(c.id)) {
            on |= a.kind.entry();
            off |= a.kind.exit();
        }
        for (RoadDb.Link l : view.links) {
            on |= l.to.carriageway().equals(c.id);
            off |= l.from.carriageway().equals(c.id);
        }
        String side = c.id.endsWith("/0") ? "Direction 1" : "Direction 2";
        if (!on) out.add(new Issue(r.name, c.vertices.get(0), side + " has no entry: bots get on only at its start.", false));
        if (!off) out.add(new Issue(r.name, c.vertices.get(c.vertices.size() - 1), side + " has no exit: bots get off only at its end.", false));
    }

    /** An end that stops just short of another road was probably meant to meet it. */
    private static void loose(RoadDb view, Road r, Carriageway c, List<Issue> out) {
        for (int vi : new int[]{0, c.vertices.size() - 1}) {
            P p = c.vertices.get(vi);
            if (view.junctions.stream().anyMatch(j -> j.members.contains(new Ref(c.id, vi)))
                    || view.links.stream().anyMatch(l -> l.from.equals(new Ref(c.id, vi)) || l.to.equals(new Ref(c.id, vi)))) continue;
            RoadDraft.Place near = null;
            boolean met = false;
            for (Road o : view.roads) {
                if (o == r || !o.dimension.equals(r.dimension)) continue;
                for (Carriageway oc : o.carriageways) {
                    RoadDraft.Place at = RoadDraft.nearest(o, oc.id, p, 8);
                    if (at == null) continue;
                    boolean touch = p.distXZ(at.pos()) <= 2 && Math.abs(p.y() - at.pos().y()) <= 2;
                    met |= touch && o.roadClass != RoadClass.AUTOBAHN && r.roadClass != RoadClass.AUTOBAHN;
                    near = at;
                }
            }
            if (near != null && !met) {
                out.add(new Issue(r.name, p, "Ends " + Math.round(p.dist(near.pos())) + " blocks from " + view.road(near.road()).name + " without meeting it.", false));
            }
        }
    }

    private static void surface(Road r, Carriageway c, Surface world, List<Issue> out) {
        int unseen = 0, holes = 0, low = 0, narrow = 0, steep = 0, drops = 0;
        P firstUnseen = null;
        for (int i = 0; i + 1 < c.vertices.size(); i++) {
            P a = c.vertices.get(i), b = c.vertices.get(i + 1);
            Segment seg = c.segments.get(i);
            int n = Math.max(1, (int) Math.ceil(a.distXZ(b)));
            if (Math.abs(a.y() - b.y()) > n && steep++ < PER_LINE) out.add(new Issue(r.name, a, "Steeper than a bot can walk.", false));
            boolean inHole = false, inLow = false, inNarrow = false, inDrop = false;
            for (int k = i == 0 ? 0 : 1; k <= n; k++) {
                double t = (double) k / n;
                P p = new P((int) Math.round(a.x() + (b.x() - a.x()) * t), (int) Math.round(a.y() + (b.y() - a.y()) * t), (int) Math.round(a.z() + (b.z() - a.z()) * t));
                if (world.column(p.x(), p.z()) == null) {
                    if (unseen++ == 0) firstUnseen = p;
                    continue;
                }
                Surface.Spot s = world.at(p, 2);
                if (s == null) {
                    if (!inHole && holes++ < PER_LINE) out.add(new Issue(r.name, p, "Nobody can stand here: a gap or a block in the way.", false));
                    inHole = true;
                    continue;
                }
                inHole = false;
                boolean isLow = s.headroom() < seg.headroom;
                if (isLow && !inLow && low++ < PER_LINE) out.add(new Issue(r.name, p, "Only " + s.headroom() + " high, drawn as " + seg.headroom + ".", false));
                inLow = isLow;
                if (k % 4 != 0) continue;   // sideways: every few blocks is enough
                double len = Math.max(1e-6, a.distXZ(b));
                double rx = -(b.z() - a.z()) / len, rz = (b.x() - a.x()) / len;
                int wide = 1, deep = 0;
                for (int side : new int[]{-1, 1}) {
                    boolean walkable = true;
                    for (int w = 1; w <= Math.max(1, seg.width / 2); w++) {
                        P q = new P((int) Math.round(p.x() + rx * w * side), s.y(), (int) Math.round(p.z() + rz * w * side));
                        walkable &= world.column(q.x(), q.z()) == null || world.at(q, 1) != null;
                        if (walkable) wide++;
                    }
                    // beyond the edge: open, with nothing to stand on for 4 blocks down
                    P q = new P((int) Math.round(p.x() + rx * (seg.width / 2 + 2) * side), s.y(), (int) Math.round(p.z() + rz * (seg.width / 2 + 2) * side));
                    Surface.Spot[] col = world.column(q.x(), q.z());
                    if (col != null && openFall(col, s.y())) deep++;
                }
                boolean isNarrow = wide < seg.width - 1;
                if (isNarrow && !inNarrow && narrow++ < PER_LINE) out.add(new Issue(r.name, p, "Only about " + wide + " wide, drawn as " + seg.width + ".", false));
                inNarrow = isNarrow;
                boolean isDrop = deep == 2 && !seg.noAccess;
                if (isDrop && !inDrop && drops++ < PER_LINE) {
                    out.add(new Issue(r.name, p, seg.type == SectionType.BRIDGE ? "A bridge bots may step off: access is allowed here."
                            : "Looks like a bridge, but is not painted as one.", false));
                }
                inDrop = isDrop;
            }
        }
        if (unseen > 0) out.add(new Issue(r.name, firstUnseen, unseen + " blocks not checked: not seen.", true));
    }

    private static boolean openFall(Surface.Spot[] col, int y) {
        int top = Integer.MIN_VALUE;
        for (Surface.Spot s : col) if (s.y() <= y + 1) top = Math.max(top, s.y());
        if (top == Integer.MIN_VALUE) return false;
        // the highest place to stand is far below, and the air over it reaches up to the road
        for (Surface.Spot s : col) if (s.y() == top) return y - top >= 4 && top + Math.min(15, s.headroom()) >= Math.min(y, top + 15);
        return false;
    }
}

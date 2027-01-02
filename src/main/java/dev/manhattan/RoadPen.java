package dev.manhattan;

import dev.harlem.draw.CrossSection;
import dev.harlem.draw.Finder;
import dev.harlem.draw.RoadDraft;
import dev.harlem.draw.RoadDraft.Place;
import dev.harlem.draw.Surface;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Destination;
import dev.harlem.model.RoadDb.DestinationKind;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Ref;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Draws roads in the world. While the pen is on, left and right click and the number keys belong to it (no block is hit
 * or placed): 1 to 9 choose a tool, the same number again changes its kind, left click sets, right click finishes or
 * steps back. Everything goes into the draft ({@link RoadDrafts}); bots see it once it is published.
 */
final class RoadPen {
    private static final RoadPen INSTANCE = new RoadPen();

    static RoadPen get() {
        return INSTANCE;
    }

    enum Tool {
        DRAW("Draw"), SECTION("Section"), ACCESS("Entry / exit"), JOIN("Join roads"), MOVE("Move a point"), INSERT("Add a point"),
        ERASE("Erase"), LINK("Directions"), PLACE("Destination");

        final String label;

        Tool(String label) {
            this.label = label;
        }
    }

    enum Spot { BLOCK, AREA, END }

    /** How far the crosshair reaches. */
    private static final double REACH = 256;
    /** A click this close to a line means that line. */
    private static final double ON_LINE = 4;
    /** The finder gives up after this many blocks looked at. */
    private static final int MAX_NODES = 3_000_000;

    private static KeyMapping finderKey, nextSeed, lastSeed, undoKey, redoKey;

    private boolean on;
    private Tool tool = Tool.DRAW;
    RoadClass newClass = RoadClass.STRASSE;
    private SectionType section = SectionType.BRIDGE;
    private AccessKind access = AccessKind.BOTH;
    private Spot spot = Spot.BLOCK;
    private boolean redraw, linkAgain;
    /** Snap to the middle of the road surface that is clicked. */
    boolean snap = true;

    // the road being drawn
    private String road, line;
    private boolean atStart;
    /** The ends drawn by hand since the pen took this road up: joined to a road they lie on when the line is finished. */
    private boolean newStart;

    // half a step: the first of two clicks
    private Place first;
    private final List<P> way = new ArrayList<>();
    private Place moving;
    private int movingPoint;
    private P corner;
    private String endOf;

    private String message = "";
    private boolean bad;
    private int messageTicks;

    /** What the crosshair is on; {@code feet} is where the click would go. */
    record Aim(BlockPos block, P feet, int width, int headroom) {}

    private Aim aim;

    /** A suggestion of the finder being worked out or shown. */
    private static final class Search {
        final Finder finder;
        final P from, to;
        /** Redraw of a part of a line; null: the line being drawn goes on. */
        Place a, b;
        int seed;
        volatile Finder.Result result;
        volatile boolean running, cancelled;

        Search(Finder finder, P from, P to) {
            this.finder = finder;
            this.from = from;
            this.to = to;
        }
    }

    private Search search;

    private RoadPen() {}

    // ------------------------------------------------------------------ keys

    static void register(KeyMapping.Category category) {
        finderKey = key("finder", com.mojang.blaze3d.platform.InputConstants.KEY_LALT, category);
        lastSeed = key("seed_last", com.mojang.blaze3d.platform.InputConstants.KEY_LBRACKET, category);
        nextSeed = key("seed_next", com.mojang.blaze3d.platform.InputConstants.KEY_RBRACKET, category);
        undoKey = key("undo", com.mojang.blaze3d.platform.InputConstants.KEY_BACKSPACE, category);
        redoKey = key("redo", com.mojang.blaze3d.platform.InputConstants.KEY_BACKSLASH, category);
    }

    private static KeyMapping key(String name, int code, KeyMapping.Category category) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping("key.baritonequeue.roads_" + name, code, category));
    }

    static String keyName(String name) {
        KeyMapping k = switch (name) {
            case "finder" -> finderKey;
            case "last" -> lastSeed;
            case "next" -> nextSeed;
            case "undo" -> undoKey;
            default -> redoKey;
        };
        return k.getTranslatedKeyMessage().getString();
    }

    boolean on() {
        return on;
    }

    Tool tool() {
        return tool;
    }

    Aim aim() {
        return on ? aim : null;
    }

    String message() {
        return messageTicks > 0 ? message : "";
    }

    boolean messageBad() {
        return bad;
    }

    private void say(String text) {
        message = text;
        bad = false;
        messageTicks = 160;
    }

    private void no(String text) {
        message = text;
        bad = true;
        messageTicks = 200;
    }

    /** Null is good: says {@code good}; else the reason why not. */
    private boolean done(String problem, String good) {
        if (problem != null) no(problem);
        else say(good);
        return problem == null;
    }

    // ------------------------------------------------------------------ on and off

    /** Takes the pen up, for a new road or for {@code roadId}. */
    void start(Tool t, String roadId) {
        drop();
        on = true;
        tool = t;
        road = line = null;
        Road r = roadId == null ? null : draft().view().road(roadId);
        if (r != null) {
            newClass = r.roadClass;
            if (t == Tool.DRAW) take(r, RoadDraft.mainLine(r), false);
        }
        messageTicks = 0;
    }

    void stop() {
        if (!on) return;
        finish();
        drop();
        on = false;
    }

    /** Forgets half a step. */
    private void drop() {
        first = null;
        way.clear();
        moving = null;
        corner = null;
        endOf = null;
        dropSearch();
    }

    private void dropSearch() {
        if (search != null) search.cancelled = true;
        search = null;
    }

    /** The road the pen is drawing, or null. */
    String road() {
        return on ? road : null;
    }

    private static RoadDraft draft() {
        return RoadDrafts.draft();
    }

    /** Start of a client tick, before the game looks at its keys: takes the clicks while the pen is on. */
    void early(Minecraft mc) {
        if (finderKey == null) return;
        boolean mine = on && mc.player != null && mc.level != null && mc.gui.screen() == null && !Shell.isOpen();
        if (!mine) {
            for (KeyMapping k : new KeyMapping[]{lastSeed, nextSeed, undoKey, redoKey}) while (k.consumeClick()) {}
            if (on && mc.player == null) stop();
            return;
        }
        aimNow(mc);
        int left = drain(mc.options.keyAttack), right = drain(mc.options.keyUse);
        for (int i = 0; i < mc.options.keyHotbarSlots.length; i++) {
            if (drain(mc.options.keyHotbarSlots[i]) > 0 && i < Tool.values().length) choose(Tool.values()[i], true);
        }
        int back = drain(undoKey), again = drain(redoKey), prev = drain(lastSeed), next = drain(nextSeed);
        check();
        for (int i = 0; i < back; i++) undo();
        for (int i = 0; i < again; i++) say(draft().redo() ? "Done again." : "Nothing to do again.");
        if (next > 0) seed(next);
        if (prev > 0) seed(-prev);
        check();
        if (right > 0) right();
        for (int i = 0; i < Math.min(left, 3); i++) left(mc, finderKey.isDown());
        if (messageTicks > 0) messageTicks--;
        if (search != null && !search.running && search.result != null && messageTicks == 0) tellResult();
    }

    private static int drain(KeyMapping k) {
        int n = 0;
        while (k.consumeClick()) n++;
        if (n > 0 || k.isDown()) k.setDown(false);
        return n;
    }

    void choose(Tool t, boolean cycle) {
        if (tool != t) {
            if (tool == Tool.DRAW) finish();
            drop();
            tool = t;
            return;
        }
        if (!cycle) return;
        drop();
        switch (t) {
            case DRAW -> {
                if (road != null) finish();
                newClass = next(newClass);
            }
            case SECTION -> section = next(section);
            case ACCESS -> access = next(access);
            case INSERT -> redraw = !redraw;
            case LINK -> linkAgain = !linkAgain;
            case PLACE -> spot = next(spot);
            default -> { }
        }
    }

    private static <E extends Enum<E>> E next(E e) {
        E[] all = e.getDeclaringClass().getEnumConstants();
        return all[(e.ordinal() + 1) % all.length];
    }

    /** The road or line may be gone (undo, discarded, deleted by somebody). */
    private void check() {
        Road r = road == null ? null : draft().view().road(road);
        if (r == null || line != null && !line.equals(RoadDraft.centreId(r.id)) && r.carriageway(line) == null) road = line = null;
        if (first != null && draft().view().road(first.road()) == null) drop();
        if (moving != null && draft().view().road(moving.road()) == null) drop();
        if (endOf != null && draft().view().destination(endOf) == null) endOf = null;
    }

    private void undo() {
        if (search != null || first != null || moving != null || corner != null || endOf != null) {
            drop();
            say("Step taken back.");
            return;
        }
        say(draft().undo() ? "Undone." : "Nothing to undo.");
    }

    // ------------------------------------------------------------------ aiming

    private void aimNow(Minecraft mc) {
        aim = null;
        var cam = mc.getCameraEntity();
        if (cam == null) return;
        HitResult hit = cam.pick(REACH, 1f, false);
        if (!(hit instanceof BlockHitResult b) || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos at = b.getBlockPos();
        Surface seen = RoadDrafts.seen();
        // the top of the column that was hit, near the hit
        P p = new P(at.getX(), at.getY() + 1, at.getZ());
        Surface.Spot s = seen.at(p, b.getDirection() == Direction.UP ? 1 : 3);
        aim = new Aim(at, s == null ? p : new P(p.x(), s.y(), p.z()), 0, s == null ? 0 : s.headroom());
    }

    /** The place to draw at: looked at afresh, and moved to the middle of the road when snapping is on. */
    private Aim measured(Minecraft mc, RoadClass c) {
        RoadDrafts.lookAround(mc.level, aim.block.getX(), aim.block.getZ(), CrossSection.MAX_WIDTH);
        aimNow(mc);
        if (aim == null) return null;
        CrossSection.Measured m = CrossSection.measure(RoadDrafts.seen(), aim.feet);
        if (m == null) return aim;
        // an Autobahn with a strip between its directions is clicked on that strip: one lane's middle is not the road's
        // and a path in a room goes where it is clicked, not to the middle of the room
        boolean middle = snap && m.width() > 0 && (c != RoadClass.AUTOBAHN || m.width() >= 7) && (c != RoadClass.PATH || m.width() <= 5);
        int width = c == RoadClass.PATH ? Math.min(3, m.width()) : m.width();
        return new Aim(aim.block, middle ? m.middle() : aim.feet, width, m.headroom());
    }

    /** The line under the crosshair, or null after saying so. */
    private Place onLine(String notRoad) {
        Place at = draft().nearest(aim.feet, RoadDrafts.dimension(), ON_LINE, notRoad);
        if (at == null) no("No road here: point at one of the lines.");
        return at;
    }

    // ------------------------------------------------------------------ clicks

    private void left(Minecraft mc, boolean find) {
        if (aim == null) {
            no("Point at a block (up to " + (int) REACH + " blocks away).");
            return;
        }
        if (search != null) {
            accept();
            return;
        }
        switch (tool) {
            case DRAW -> draw(mc, find);
            case SECTION -> stretch("Stretch is now: " + label(section) + ".", (a, b) -> draft().paint(a, b, section));
            case ACCESS -> {
                Place at = onLine(null);
                if (at != null) at = lane(at);
                if (at != null) done(draft().addAccess(at, access), label(access) + " set on " + name(at.road()) + ".");
            }
            case JOIN -> join();
            case MOVE -> move(mc);
            case INSERT -> insert();
            case ERASE -> erase();
            case LINK -> stretch(linkAgain ? "Both directions follow the middle line again." : "Each direction has its own line here: move its points with 5.", (a, b) -> {
                if (!linkAgain) return draft().setLinked(a, b, false);
                if (draft().linkingLoses(a, b) && !a.equals(losing)) {
                    losing = a;
                    return "This throws away the directions' own points there. Do it again to go on.";
                }
                return draft().setLinked(a, b, true);
            });
            case PLACE -> place(mc);
        }
    }

    private Place losing;

    private void right() {
        if (search != null || first != null || moving != null || corner != null || endOf != null) {
            drop();
            say("Stopped.");
            return;
        }
        if (road != null) finish();
        else stopFromKeys();
    }

    private void stopFromKeys() {
        stop();
        Util.msg("Pen put down. /roads pen takes it up again, /roads opens the editor.");
    }

    private interface Stretch {
        String apply(Place a, Place b);
    }

    private void stretch(String good, Stretch change) {
        Place at = onLine(null);
        if (at == null) return;
        if (tool == Tool.LINK) {
            Road r = draft().view().road(at.road());
            if (r.centre == null) {
                no("Only an Autobahn drawn by its middle line has linked directions.");
                return;
            }
            at = RoadDraft.nearest(r, RoadDraft.centreId(r.id), aim.feet, 64);
        }
        if (first == null) {
            first = at;
            say("Now click where the stretch ends.");
            return;
        }
        // the second click means the same line, also where another one is nearer
        if (!at.line().equals(first.line())) {
            Place same = RoadDraft.nearest(draft().view().road(first.road()), first.line(), aim.feet, 12);
            if (same == null) {
                no("Both ends of a stretch must be on the same line.");
                return;
            }
            at = same;
        }
        if (done(change.apply(first, at), good)) first = null;
    }

    /** One direction of an Autobahn at the crosshair: the middle line has no entries of its own. */
    private Place lane(Place at) {
        Road r = draft().view().road(at.road());
        if (!at.line().equals(RoadDraft.centreId(r.id))) return at;
        Place best = null;
        for (RoadDb.Carriageway c : r.carriageways) {
            Place p = RoadDraft.nearest(r, c.id, aim.feet, 16);
            if (p != null && (best == null || p.pos().dist(aim.feet) < best.pos().dist(aim.feet))) best = p;
        }
        if (best == null) no("Pick one direction of the Autobahn.");
        return best;
    }

    // ------------------------------------------------------------------ 1 draw

    private void draw(Minecraft mc, boolean find) {
        if (road == null) {
            begin(mc);
            return;
        }
        Road r = draft().view().road(road);
        List<P> pts = RoadDraft.points(r, line);
        Aim m = measured(mc, r.roadClass);
        if (m == null) return;
        if (pts.isEmpty()) {
            done(draft().extend(road, line, List.of(m.feet), false, width(m), headroom(m)), r.name + " starts here.");
            return;
        }
        P last = pts.get(atStart ? 0 : pts.size() - 1);
        if (find) {
            search = new Search(new Finder(RoadDrafts.seen(), last, m.feet, new int[0], MAX_NODES), last, m.feet);
            run();
            return;
        }
        if (last.dist(m.feet) < 1) return;
        int gaps = gaps(last, m.feet);
        if (done(draft().extend(road, line, List.of(m.feet), atStart, width(m), headroom(m)),
                r.name + ": " + Math.round(draft().view().road(road).length()) + " blocks." + (gaps > 0 ? "  " + gaps + " blocks of this piece have no floor." : ""))) {
            bad = gaps > 0;
        }
    }

    private static int width(Aim m) {
        return m.width <= 0 ? 3 : Math.min(15, m.width);
    }

    private static int headroom(Aim m) {
        return m.headroom <= 0 ? 3 : Math.min(10, m.headroom);
    }

    /** How many blocks of a straight piece nobody can stand at (only those that were seen). */
    private static int gaps(P a, P b) {
        int n = (int) Math.ceil(a.dist(b)), gaps = 0;
        for (int i = 1; i < n; i++) {
            double t = (double) i / n;
            P p = new P((int) Math.round(a.x() + t * (b.x() - a.x())), (int) Math.round(a.y() + t * (b.y() - a.y())), (int) Math.round(a.z() + t * (b.z() - a.z())));
            if (RoadDrafts.seen().column(p.x(), p.z()) != null && RoadDrafts.seen().at(p, 1) == null) gaps++;
        }
        return gaps;
    }

    /** The first click: goes on with a road of this class that ends here, else starts a new one. */
    private void begin(Minecraft mc) {
        String dim = RoadDrafts.dimension();
        for (Road r : draft().view().roads) {
            if (!dim.equals(r.dimension) || r.roadClass != newClass) continue;
            List<String> lines = new ArrayList<>();
            if (r.centre != null) lines.add(RoadDraft.centreId(r.id));
            else for (RoadDb.Carriageway c : r.carriageways) lines.add(c.id);
            for (String l : lines) {
                List<P> v = RoadDraft.points(r, l);
                if (v.size() < 2) continue;
                boolean end = v.get(v.size() - 1).dist(aim.feet) <= ON_LINE, start = v.get(0).dist(aim.feet) <= ON_LINE;
                if (!end && !start) continue;
                take(r, l, !end);
                say("Going on with " + r.name + (atStart ? " from its start." : "."));
                return;
            }
        }
        Aim m = measured(mc, newClass);
        if (m == null) return;
        Road[] made = new Road[1];
        draft().group(() -> {
            made[0] = draft().addRoad(newClass, dim);
            draft().extend(made[0].id, RoadDraft.mainLine(made[0]), List.of(m.feet), false, width(m), headroom(m));
        });
        take(made[0], RoadDraft.mainLine(made[0]), false);
        newStart = true;
        say(made[0].name + " starts here. Click along the road; right click ends it.");
    }

    private void take(Road r, String l, boolean start) {
        road = r.id;
        line = l;
        atStart = start;
        newStart = false;
    }

    /** The line is done: its new ends are joined to a road they were set on. */
    private void finish() {
        if (road == null) return;
        Road r = draft().view().road(road);
        String id = road, l = line;
        boolean start = atStart, both = newStart;
        road = line = null;
        if (r == null) return;
        List<P> pts = RoadDraft.points(r, l);
        if (pts.size() < 2) {
            say(r.name + " has no length yet.");
            return;
        }
        StringBuilder joined = new StringBuilder();
        if (both || start) joinEnd(id, l, pts.get(0), joined);
        if (both || !start) joinEnd(id, l, pts.get(pts.size() - 1), joined);
        say(r.name + " ends here, " + Math.round(r.length()) + " blocks." + joined);
    }

    private void joinEnd(String id, String l, P end, StringBuilder joined) {
        Road r = draft().view().road(id);
        if (r.centre != null) return;   // an Autobahn is left by ramps
        Place other = draft().nearest(end, r.dimension, 2.5, id);
        Place mine = RoadDraft.nearest(r, l, end, 1);
        if (other == null || mine == null) return;
        Road to = draft().view().road(other.road());
        if (to.roadClass == RoadClass.AUTOBAHN) return;
        int pv = nearestPoint(RoadDraft.points(r, l), end);
        for (RoadDb.Junction j : draft().view().junctions) {
            if (j.members.contains(new Ref(l, pv)) && j.members.stream().anyMatch(m -> m.carriageway().startsWith(to.id + "/"))) return;
        }
        if (draft().addJunction(mine, other) == null) joined.append("  Joined with ").append(to.name).append('.');
    }

    private static int nearestPoint(List<P> v, P p) {
        int best = 0;
        for (int i = 1; i < v.size(); i++) if (v.get(i).dist(p) < v.get(best).dist(p)) best = i;
        return best;
    }

    // ------------------------------------------------------------------ the finder

    private void run() {
        Search s = search;
        s.running = true;
        s.result = null;
        say("Looking for a way ...");
        Thread t = new Thread(() -> {
            Finder.Result r;
            try {
                r = s.finder.find(s.seed, () -> s.cancelled);
            } catch (Throwable e) {
                r = new Finder.Result(Finder.Outcome.CANCELLED, s.seed, List.of(), null, "The finder failed: " + e);
            }
            s.result = r;
            s.running = false;
        }, "Manhattan road finder");
        t.setDaemon(true);
        t.start();
        messageTicks = 0;
    }

    private void seed(int by) {
        if (search == null || search.running) return;
        if (search.result != null && search.result.outcome() != Finder.Outcome.FOUND && by > 0) {
            no(search.result.message());
            return;
        }
        search.seed = Math.max(0, search.seed + (by > 0 ? 1 : -1));
        run();
    }

    private void tellResult() {
        Finder.Result r = search.result;
        if (r.outcome() == Finder.Outcome.FOUND) return;   // the help line says what to do
        message = r.message();
        bad = true;
        messageTicks = 2;
    }

    /** The finder's line being shown, or null. */
    List<P> suggestion() {
        Search s = search;
        return s == null || s.result == null ? null : s.result.line();
    }

    /** Where the finder stopped, or null. */
    P suggestionStop() {
        Search s = search;
        return s == null || s.result == null ? null : s.result.stop();
    }

    private void accept() {
        Search s = search;
        if (s.running) {
            say("Still looking. Right click stops it.");
            return;
        }
        Finder.Result r = s.result;
        if (r == null || r.outcome() != Finder.Outcome.FOUND) {
            dropSearch();
            no((r == null ? "" : r.message() + " ") + "Set points by hand there, or try another place.");
            return;
        }
        List<P> pts = r.line();
        if (s.a != null) {
            RoadDraft d = draft();
            String[] err = {null};
            d.group(() -> {
                int a = d.pointAt(s.a);
                Road now = d.view().road(s.a.road());
                Place bb = RoadDraft.nearest(now, s.b.line(), s.b.pos(), 2);
                int b = bb == null ? -1 : d.pointAt(bb);
                if (b >= 0) a = nearestPoint(RoadDraft.points(d.view().road(s.a.road()), s.a.line()), s.a.pos());
                err[0] = a < 0 || b < 0 || a == b ? "No point could be made there."
                        : d.replaceBetween(s.a.road(), s.a.line(), a, b, pts.subList(Math.min(1, pts.size()), Math.max(1, pts.size() - 1)));
            });
            dropSearch();
            first = null;
            done(err[0], "Drawn again between the two points.");
            return;
        }
        CrossSection.Measured m = CrossSection.measure(RoadDrafts.seen(), s.to);
        int w = m == null || m.width() <= 0 ? 3 : Math.min(15, m.width()), h = m == null ? 3 : Math.max(2, Math.min(10, m.headroom()));
        dropSearch();
        if (road != null) done(draft().extend(road, line, pts, atStart, w, h), "Taken over, " + Math.round(length(pts)) + " blocks.");
    }

    private static double length(List<P> v) {
        double l = 0;
        for (int i = 0; i + 1 < v.size(); i++) l += v.get(i).dist(v.get(i + 1));
        return l;
    }

    // ------------------------------------------------------------------ 4 join

    private void join() {
        if (first == null) {
            Place at = onLine(null);
            if (at != null) at = lane(at);
            if (at == null) return;
            first = at;
            way.clear();
            say("From " + name(at.road()) + ". Now click the other road; points in between make a ramp.");
            return;
        }
        Place at = draft().nearest(aim.feet, RoadDrafts.dimension(), ON_LINE, first.road());
        if (at != null) at = lane(at);
        if (at == null) {
            way.add(aim.feet);
            say("Ramp point " + way.size() + ". Click the other road to finish.");
            return;
        }
        boolean autobahn = draft().view().road(first.road()).roadClass == RoadClass.AUTOBAHN || draft().view().road(at.road()).roadClass == RoadClass.AUTOBAHN;
        boolean ok;
        if (way.isEmpty() && !autobahn && first.pos().dist(at.pos()) <= RoadDb.JUNCTION_MAX) {
            ok = done(draft().addJunction(first, at), "Joined: bots may turn here.");
        } else {
            ok = done(draft().addLink(first, at, List.copyOf(way), true, 3), "Ramp from " + name(first.road()) + " to " + name(at.road()) + " (one way).");
        }
        if (ok) drop();
    }

    // ------------------------------------------------------------------ 5 to 7 points

    private void move(Minecraft mc) {
        if (moving != null) {
            Road r = draft().view().road(moving.road());
            Aim m = measured(mc, r.roadClass);
            if (m != null && done(draft().movePoint(moving.road(), moving.line(), movingPoint, m.feet), "Point moved.")) moving = null;
            return;
        }
        Place at = onLine(null);
        if (at == null) return;
        List<P> pts = RoadDraft.points(draft().view().road(at.road()), at.line());
        int v = nearestPoint(pts, aim.feet);
        if (pts.get(v).dist(aim.feet) > 6) {
            no("No point close by. 6 adds one.");
            return;
        }
        moving = at;
        movingPoint = v;
        say("Point of " + name(at.road()) + " picked up. Click where it goes.");
    }

    private void insert() {
        Place at = onLine(null);
        if (at == null) return;
        if (!redraw) {
            done(draft().insertPoint(at.road(), at.line(), at.segment(), at.pos()), "Point added to " + name(at.road()) + ".");
            return;
        }
        if (first == null) {
            first = at;
            say("Now click the other end of the part to draw again.");
            return;
        }
        Place b = RoadDraft.nearest(draft().view().road(first.road()), first.line(), aim.feet, 12);
        if (b == null || b.pos().dist(first.pos()) < 2) {
            no("Click the same line, further along.");
            return;
        }
        search = new Search(new Finder(RoadDrafts.seen(), first.pos(), b.pos(), new int[0], MAX_NODES), first.pos(), b.pos());
        search.a = first;
        search.b = b;
        run();
    }

    private record Thing(double dist, String label, Runnable erase) {}

    private void erase() {
        RoadDraft d = draft();
        RoadDb v = d.view();
        String dim = RoadDrafts.dimension();
        P at = aim.feet, hit = new P(aim.block.getX(), aim.block.getY(), aim.block.getZ());
        List<Thing> things = new ArrayList<>();
        for (Destination x : v.destinations) {
            if (!dim.equals(x.dimension) || x.pos == null) continue;
            things.add(new Thing(Math.min(x.pos.dist(hit), x.corner == null ? 99 : x.corner.dist(hit)), "Destination " + x.name, () -> d.removeDestination(x.id)));
        }
        for (RoadDb.Junction j : v.junctions) for (Ref m : j.members) {
            P p = v.posOf(m);
            if (p != null && dim.equals(v.roadOf(m.carriageway()).dimension)) things.add(new Thing(p.dist(at), "Junction " + j.name, () -> d.removeJunction(j.id)));
        }
        for (RoadDb.Link l : v.links) {
            List<P> pts = new ArrayList<>(l.path);
            pts.add(v.posOf(l.from));
            pts.add(v.posOf(l.to));
            if (v.roadOf(l.from.carriageway()) == null || !dim.equals(v.roadOf(l.from.carriageway()).dimension)) continue;
            for (P p : pts) if (p != null) things.add(new Thing(p.dist(at), "Ramp " + l.name, () -> d.removeLink(l.id)));
        }
        for (Road r : v.roads) {
            if (!dim.equals(r.dimension)) continue;
            for (P door : r.doors) things.add(new Thing(door.dist(hit), "Door", () -> d.addDoor(r.id, door)));
            for (AccessPoint a : r.access) {
                RoadDb.Carriageway c = r.carriageway(a.carriageway);
                if (c == null || a.vertex >= c.vertices.size()) continue;
                things.add(new Thing(c.vertices.get(a.vertex).dist(at), a.name, () -> d.edit(r.id, n -> n.access.removeIf(x -> x.id.equals(a.id)))));
            }
        }
        // a point of a line counts only when nothing else is there
        Thing best = null;
        for (Thing t : things) if (t.dist <= 3 && (best == null || t.dist < best.dist - 1e-9)) best = t;
        if (best != null) {
            best.erase.run();
            say(best.label + " removed.");
            return;
        }
        Place on = onLine(null);
        if (on == null) return;
        List<P> pts = RoadDraft.points(v.road(on.road()), on.line());
        int i = nearestPoint(pts, at);
        if (pts.get(i).dist(at) > 6) no("No point close by.");
        else done(d.removePoint(on.road(), on.line(), i), "Point removed from " + name(on.road()) + ".");
    }

    // ------------------------------------------------------------------ 9 destinations

    private void place(Minecraft mc) {
        if (endOf != null || spot == Spot.END) {
            pathEnd();
            return;
        }
        if (spot == Spot.AREA) {
            P p = aim.feet;
            if (corner == null) {
                corner = p;
                say("Now click the opposite corner.");
                return;
            }
            // at least a player's height: bots stand on the floor that was clicked
            P a = new P(Math.min(corner.x(), p.x()), Math.min(corner.y(), p.y()) - 1, Math.min(corner.z(), p.z()));
            P b = new P(Math.max(corner.x(), p.x()), Math.max(corner.y(), p.y()) + 3, Math.max(corner.z(), p.z()));
            corner = null;
            add(DestinationKind.AREA, "area", a, b);
            return;
        }
        BlockPos at = aim.block;
        BlockState st = mc.level.getBlockState(at);
        String block = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
        if (dev.harlem.exec.HarlemTravel.opensByHand(mc.level, at)) {
            if (st.getBlock() instanceof DoorBlock && st.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) at = at.below();
            P door = new P(at.getX(), at.getY(), at.getZ());
            Place near = draft().nearest(door, RoadDrafts.dimension(), ON_LINE, null);
            if (near == null) {
                no("No road or path leads through this door yet: draw it first.");
                return;
            }
            boolean there = draft().view().road(near.road()).doors.contains(door);
            draft().addDoor(near.road(), door);
            say(there ? "Door taken off " + name(near.road()) + "." : "Bots on " + name(near.road()) + " open this door and close it behind them.");
            return;
        }
        if (st.getBlock() instanceof DoorBlock) {
            no("Iron doors are not supported: a hand cannot open them.");
            return;
        }
        boolean bed = st.getBlock() instanceof BedBlock;
        boolean chest = st.getBlock() instanceof EnderChestBlock || mc.level.getBlockEntity(at) instanceof net.minecraft.world.Container;
        if (!bed && !chest) {
            no(block + " is neither a chest, a bed nor a door. Press 9 again for an area.");
            return;
        }
        if (bed && st.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD) at = at.relative(st.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite());
        P p = new P(at.getX(), at.getY(), at.getZ());
        add(bed ? DestinationKind.BED : DestinationKind.CHEST, Places.varName(block), p, null);
    }

    private void add(DestinationKind kind, String name, P pos, P far) {
        String dim = RoadDrafts.dimension();
        for (Destination d : draft().view().destinations) {
            if (dim.equals(d.dimension) && pos.equals(d.pos) && java.util.Objects.equals(far, d.corner)) {
                endOf = d.id;
                say(d.name + " is a destination already. Click the end of a path that leads to it.");
                return;
            }
        }
        Destination d = new Destination();
        d.id = RoadDb.newId("d");
        d.kind = kind;
        d.dimension = dim;
        d.pos = pos;
        d.corner = far;
        int n = 1;
        for (Destination o : draft().view().destinations) if (o.kind == kind) n++;
        d.name = name + " " + n;
        // a path that ends here already belongs to it
        for (Road r : draft().view().roads) {
            if (r.roadClass != RoadClass.PATH || !dim.equals(r.dimension)) continue;
            for (RoadDb.Carriageway c : r.carriageways) {
                if (c.vertices.size() < 2) continue;
                for (int i : new int[]{0, c.vertices.size() - 1}) if (d.covers(c.vertices.get(i), far == null ? 4 : 0)) d.ends.add(new Ref(c.id, i));
            }
        }
        draft().putDestination(d);
        if (d.ends.isEmpty()) {
            endOf = d.id;
            say(d.name + " added. Now click the end of the path that leads to it.");
        } else {
            say(d.name + " added; " + (d.ends.size() == 1 ? "the path that ends here leads" : d.ends.size() + " path ends here lead") + " to it.");
        }
    }

    private void pathEnd() {
        if (endOf == null) {
            P hit = new P(aim.block.getX(), aim.block.getY(), aim.block.getZ());
            for (Destination d : draft().view().destinations) {
                if (!RoadDrafts.dimension().equals(d.dimension) || !(d.covers(hit, 1.5) || d.covers(aim.feet, 1.5))) continue;
                endOf = d.id;
                say(d.name + ": click a path's end to add it, or to take it away.");
                return;
            }
            no("Click a destination first.");
            return;
        }
        Place at = null;
        for (Road r : draft().view().roads) {
            if (r.roadClass != RoadClass.PATH || !RoadDrafts.dimension().equals(r.dimension)) continue;
            Place p = RoadDraft.nearest(r, RoadDraft.mainLine(r), aim.feet, ON_LINE);
            if (p != null && (at == null || p.pos().dist(aim.feet) < at.pos().dist(aim.feet))) at = p;
        }
        if (at == null) {
            no("Click the end of a path (P).");
            return;
        }
        Destination d = draft().view().destination(endOf);
        int before = d.ends.size();
        draft().toggleEnd(endOf, at);
        d = draft().view().destination(endOf);
        say(d.ends.size() > before ? name(at.road()) + " leads to " + d.name + "." : name(at.road()) + " no longer leads to " + d.name + ".");
        endOf = null;
    }

    private static String name(String roadId) {
        Road r = draft().view().road(roadId);
        return r == null ? "?" : r.name;
    }

    // ------------------------------------------------------------------ for the display

    static String label(SectionType t) {
        return switch (t) {
            case NORMAL -> "Normal";
            case BRIDGE -> "Bridge (no way off)";
            case TUNNEL -> "Tunnel (no way off)";
            case WALLED -> "Walled (no way off)";
            case STAIRS -> "Stairs";
        };
    }

    static String label(AccessKind k) {
        return switch (k) {
            case ON -> "Entry";
            case OFF -> "Exit";
            case BOTH -> "Entry and exit";
        };
    }

    /** The point the line being drawn goes on from, or null. */
    P lastPoint() {
        if (!on || tool != Tool.DRAW || road == null) return null;
        Road r = draft().view().road(road);
        List<P> pts = r == null ? List.of() : RoadDraft.points(r, line);
        return pts.isEmpty() ? null : pts.get(atStart ? 0 : pts.size() - 1);
    }

    /** The first click of a step that needs two, or null. */
    P anchor() {
        if (!on) return null;
        if (moving != null) {
            Road r = draft().view().road(moving.road());
            List<P> pts = r == null ? List.of() : RoadDraft.points(r, moving.line());
            return movingPoint < pts.size() ? pts.get(movingPoint) : null;
        }
        if (corner != null) return corner;
        if (endOf != null && draft().view().destination(endOf) != null) return draft().view().destination(endOf).pos;
        return first == null ? null : first.pos();
    }

    List<P> rampPoints() {
        return on && tool == Tool.JOIN ? way : List.of();
    }

    /** First line of the help: the tool and what it is set to. */
    String title() {
        String kind = switch (tool) {
            case DRAW -> road == null ? "new " + newClass.label : name(road);
            case SECTION -> label(section);
            case ACCESS -> label(access);
            case INSERT -> redraw ? "draw a part again" : "";
            case LINK -> linkAgain ? "link again" : "unlink";
            case PLACE -> switch (spot) {
                case BLOCK -> "chest, bed or door";
                case AREA -> "area";
                case END -> "end of a path";
            };
            default -> "";
        };
        return (tool.ordinal() + 1) + "  " + tool.label + (kind.isEmpty() ? "" : ": " + kind);
    }

    /** Second line: what a click does now. */
    String help() {
        Search s = search;
        if (s != null) {
            if (s.running) return "Looking for a way ...   right click: stop";
            Finder.Result r = s.result;
            if (r != null && r.outcome() == Finder.Outcome.FOUND) {
                return "Suggestion " + (s.seed + 1) + ", " + Math.round(length(r.line())) + " blocks   left click: take   " + keyName("last") + " / " + keyName("next") + ": another   right click: no";
            }
            return keyName("last") + ": the one before   right click: back";
        }
        return switch (tool) {
            case DRAW -> road == null ? "left click: start, or go on at a road's end   1: other class"
                    : "left click: next point   " + keyName("finder") + " + left click: find the way there   right click: end";
            case SECTION -> first == null ? "click where the stretch begins   2: other kind" : "click where it ends";
            case ACCESS -> "click on a road   3: entry, exit or both";
            case JOIN -> first == null ? "click the road to come from" : "click the other road, or points of a ramp";
            case MOVE -> moving == null ? "click a point" : "click where it goes";
            case INSERT -> redraw ? first == null ? "click where the part begins" : "click where it ends" : "click on a line   6: draw a part again";
            case ERASE -> "click a point, entry, junction, ramp, door or destination";
            case LINK -> first == null ? "click where the stretch begins (Autobahn)   8: " + (linkAgain ? "unlink" : "link again") : "click where it ends";
            case PLACE -> endOf != null ? "click the path's end" : switch (spot) {
                case BLOCK -> "click a chest, a bed, or a door on a path   9: area";
                case AREA -> corner == null ? "click a corner   9: path end" : "click the opposite corner";
                case END -> "click a destination   9: chest, bed or door";
            };
        };
    }

    String keysLine() {
        return "1-9 tools   " + keyName("undo") + " undo   " + keyName("redo") + " redo   right click: put the pen down";
    }

    static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }
}

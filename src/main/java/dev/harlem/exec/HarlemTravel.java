package dev.harlem.exec;

import dev.harlem.Harlem;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.Flags;
import dev.harlem.model.RoadDb.P;
import dev.harlem.route.RoutePlan;
import dev.harlem.route.RoutePlan.Leg;
import dev.harlem.route.RoutePlan.Piece;
import dev.harlem.route.RoutePlan.Ride;
import dev.midtown.api.Area;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import dev.midtown.api.PathEngine;
import dev.midtown.api.RuntimeBus;
import dev.midtown.api.RuntimeEvent;
import dev.midtown.api.TravelHook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs a road trip leg by leg on top of Midtown. Midtown only ever gets short goals: the road entry, a point about
 * {@link #LOOKAHEAD} blocks ahead on the road (with the corridor as the walk boundary and the road's own break and
 * place flags), and finally the trip's own goal.
 *
 * <p>When a piece of road cannot be passed (the leg fails twice, or no progress for a while) the piece is reported
 * as degraded, and the rest of the trip is planned again from where the bot stands; the router no longer uses that
 * piece. After {@link #MAX_REPLANS} the bot walks straight to the goal.
 */
public final class HarlemTravel implements TravelHook {
    private static final Logger LOGGER = LoggerFactory.getLogger("Harlem");

    static final double LOOKAHEAD = 24;
    static final int MAX_REPLANS = 3;
    static final int NO_PROGRESS_TICKS = 600;
    static final int REISSUE_MIN_TICKS = 20;

    private static final HarlemTravel INSTANCE = new HarlemTravel();

    public static HarlemTravel instance() {
        return INSTANCE;
    }

    // the trip
    private boolean active;
    private GoalSpec goal;
    private P goalPos;
    private RoutePlan plan;
    private int legIndex;
    private int replans;
    private boolean leavingEarly;

    // what the job had before (given back when the trip ends or between rides)
    private boolean savedBreak, savedPlace;
    private List<Area> savedConfine = List.of();

    // the current leg
    private int progress;
    private P target;
    private int ticksSinceIssue;
    private int failures;
    private double bestRemaining;
    private int ticksSinceProgress;
    private String onRoad;

    // v2: travel times per piece, and damage seen on the way
    private int rideTicks;
    private int pieceStart;
    private boolean pieceClean;
    private final java.util.Set<String> damageSeen = new java.util.HashSet<>();

    // counters for the Monitor and the in-game tests
    private int tripsStarted, roadEntries, blockedPieces, damageReports;

    private HarlemTravel() {}

    public int tripsStarted() {
        return tripsStarted;
    }

    public int roadEntries() {
        return roadEntries;
    }

    public int blockedPieces() {
        return blockedPieces;
    }

    public int damageReports() {
        return damageReports;
    }

    /** The plan of the running trip (for the overlay), or null. */
    public RoutePlan plan() {
        return active ? plan : null;
    }

    public int legIndex() {
        return legIndex;
    }

    @Override
    public boolean active() {
        return active;
    }

    @Override
    public boolean onGoTo(PathEngine engine, GoalSpec newGoal) {
        if (active && newGoal.equals(goal)) return true;   // the same goal again (a retry loop): keep riding
        if (active) finish(engine, false);
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) return false;
        P to = switch (newGoal) {
            case GoalSpec.Exact e -> p(e.pos());
            case GoalSpec.Near n -> p(n.pos());
            case GoalSpec.XZ xz -> new P(xz.x(), player.blockPosition().getY(), xz.z());
            default -> null;
        };
        if (to == null) return false;
        P from = p(player.blockPosition());
        List<Area> confine = engine.confineArea();
        if (!confine.isEmpty() && inside(confine, player.blockPosition())) return false;   // working inside a job area
        if (Harlem.db().roads.isEmpty()) return false;
        String dim = mc.level.dimension().identifier().toString();
        RoutePlan p = Harlem.router().route(from, to, Harlem.config().settings(dim));
        if (!p.useRoad()) {
            if (from.dist(to) >= Harlem.config().minTripLength) {
                LOGGER.info("[Harlem] {} → {}: {}", from.text(), to.text(), p.summary());
            }
            return false;
        }
        LOGGER.info("[Harlem] {} → {}: {}", from.text(), to.text(), p.summary());
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_ROUTE, RuntimeEvent.Category.WALK, "Harlem", p.summary(), to.x(), to.y(), to.z());
        active = true;
        tripsStarted++;
        goal = newGoal;
        goalPos = to;
        plan = p;
        legIndex = 0;
        replans = 0;
        leavingEarly = false;
        damageSeen.clear();
        savedBreak = engine.allowBreak();
        savedPlace = engine.allowPlace();
        savedConfine = confine;
        startLeg(engine);
        return true;
    }

    @Override
    public EngineStatus status(EngineStatus legStatus) {
        // Between legs (one done, the next not issued yet) the trip is still moving.
        return switch (legStatus) {
            case DONE, IDLE, FAILED -> EngineStatus.MOVING;
            default -> legStatus;
        };
    }

    @Override
    public void onCancel(PathEngine engine) {
        if (active) finish(engine, false);
    }

    // ------------------------------------------------------------------ legs

    private void startLeg(PathEngine engine) {
        progress = 0;
        target = null;
        failures = 0;
        ticksSinceIssue = 0;
        bestRemaining = Double.MAX_VALUE;
        ticksSinceProgress = 0;
        if (legIndex >= plan.legs().size()) {
            handOver(engine);
            return;
        }
        Leg leg = plan.legs().get(legIndex);
        switch (leg) {
            case RoutePlan.Walk w -> {
                leaveRoad(engine);
                // Getting to (or off) a road never breaks the road itself: its walls, its bridge, its floor.
                engine.setNoBreakArea(NO_BREAK, roadBoxes(p(Minecraft.getInstance().player.blockPosition()), w.target()));
                issue(engine, w.target(), 2);
            }
            case RoutePlan.Goal g -> handOver(engine);
            case Ride r -> {
                engine.setNoBreakArea(NO_BREAK, null);
                pieceStart = rideTicks;
                pieceClean = true;
                if (!r.roadName().equals(onRoad)) {
                    onRoad = r.roadName();
                    roadEntries++;
                    P at = r.points().get(0);
                    RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_ENTER, RuntimeEvent.Category.WALK, "Harlem", "on " + r.roadName(), at.x(), at.y(), at.z());
                }
                applyFlags(engine, r.pieces().get(0).flags());
                rideStep(engine, r, true);
            }
        }
    }

    private void nextLeg(PathEngine engine) {
        legIndex++;
        startLeg(engine);
    }

    /** The last leg: give the job its settings back and walk to its goal as Midtown always did. */
    private void handOver(PathEngine engine) {
        GoalSpec g = goal;
        finish(engine, true);
        engine.goToDirect(g);
    }

    private void finish(PathEngine engine, boolean arrived) {
        leaveRoad(engine);
        engine.setNoBreakArea(NO_BREAK, null);
        dev.harlem.HarlemTimings.save();
        engine.setConfineArea(savedConfine);
        active = false;
        plan = null;
        goal = null;
        LOGGER.info("[Harlem] trip {}", arrived ? "handed over for the last steps" : "ended");
    }

    private void leaveRoad(PathEngine engine) {
        if (onRoad != null) {
            LocalPlayer pl = Minecraft.getInstance().player;
            if (pl != null) {
                BlockPos b = pl.blockPosition();
                RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_LEAVE, RuntimeEvent.Category.WALK, "Harlem", "off " + onRoad, b.getX(), b.getY(), b.getZ());
            }
            onRoad = null;
        }
        RuntimeBus.setFightingSuppressed(false);
        RuntimeBus.setOnRoad(false);
        engine.setAllowBreak(savedBreak);
        engine.setAllowPlace(savedPlace);
        engine.setConfineArea(savedConfine);
    }

    private void applyFlags(PathEngine engine, Flags f) {
        engine.setAllowBreak(f.allowBreak);
        engine.setAllowPlace(f.allowPlace);
        RuntimeBus.setFightingSuppressed(!f.allowFighting);
    }

    private void issue(PathEngine engine, P to, int range) {
        target = to;
        ticksSinceIssue = 0;
        engine.goToDirect(GoalSpec.near(new BlockPos(to.x(), to.y(), to.z()), range));
    }

    // ------------------------------------------------------------------ tick

    @Override
    public void tick(PathEngine engine) {
        if (!active) return;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;
        ticksSinceIssue++;
        Leg leg = plan.legs().get(Math.min(legIndex, plan.legs().size() - 1));
        EngineStatus st = engine.rawStatus();
        P me = p(player.blockPosition());
        switch (leg) {
            case RoutePlan.Walk w -> {
                if (st == EngineStatus.DONE || me.dist(w.target()) <= 2.5) {
                    nextLeg(engine);
                } else if (st == EngineStatus.FAILED || st == EngineStatus.IDLE) {
                    if (++failures <= 1) {
                        issue(engine, w.target(), 3);
                    } else {
                        LOGGER.info("[Harlem] cannot reach {}: walking straight to the goal", w.target().text());
                        handOver(engine);
                    }
                }
            }
            case Ride r -> tickRide(engine, r, player, me, st);
            case RoutePlan.Goal g -> handOver(engine);
        }
    }

    private void tickRide(PathEngine engine, Ride r, LocalPlayer player, P me, EngineStatus st) {
        // Where along the ride the bot is (never backwards, at most a few pieces ahead per tick).
        int best = progress;
        double bestD = Double.MAX_VALUE;
        for (int i = progress; i < Math.min(r.pieces().size(), progress + 6); i++) {
            double d = distToPiece(me, r.points().get(i), r.points().get(i + 1));
            if (d < bestD - 0.01) {
                bestD = d;
                best = i;
            }
        }
        rideTicks++;
        if (best != progress) {
            timePiece(r, progress);
            pieceClean = best == progress + 1;   // entered at its start: its time can be measured
            pieceStart = rideTicks;
            progress = best;
            applyFlags(engine, r.pieces().get(progress).flags());
        }

        Piece piece = r.pieces().get(progress);
        RuntimeBus.setFightingSuppressed(!piece.flags().allowFighting);   // renewed every tick, runs out by itself
        RuntimeBus.setOnRoad(true);                                         // eating always runs on a road
        if (rideTicks % 10 == 0) checkFloor(r, me);
        if (!leavingEarly && !piece.flags().allowFighting && player.getHealth() < piece.flags().leaveBelowHealth) {
            leaveEarly(engine, r, me);
            return;
        }

        P end = r.points().get(r.points().size() - 1);
        double remaining = remaining(r, me);
        if (me.dist(end) <= 2.5 || (st == EngineStatus.DONE && target != null && target.equals(end))) {
            timePiece(r, progress);
            if (leavingEarly) {
                legIndex = plan.legs().size() - 1;   // straight to the goal
                startLeg(engine);
            } else {
                nextLeg(engine);
            }
            return;
        }
        if (remaining < bestRemaining - 1) {
            bestRemaining = remaining;
            ticksSinceProgress = 0;
        } else if (++ticksSinceProgress > NO_PROGRESS_TICKS) {
            blocked(engine, r, me, "no progress for " + NO_PROGRESS_TICKS / 20 + " s");
            return;
        }
        if (st == EngineStatus.FAILED) {
            pieceClean = false;
            if (++failures >= 2) {
                blocked(engine, r, me, "Midtown found no way through");
                return;
            }
            rideStep(engine, r, true);
            return;
        }
        boolean near = target != null && me.dist(target) < 8;
        if (st == EngineStatus.DONE || st == EngineStatus.IDLE || (near && ticksSinceIssue >= REISSUE_MIN_TICKS)) {
            rideStep(engine, r, st != EngineStatus.MOVING && st != EngineStatus.PLANNING);
        }
    }

    /** Points the bot at the next lookahead target, with the corridor around it as the walk boundary. */
    private void rideStep(PathEngine engine, Ride r, boolean force) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;
        P me = p(player.blockPosition());
        // Walk forward along the polyline from the bot's projection on the current piece.
        P a = r.points().get(progress), b = r.points().get(progress + 1);
        double t = projT(me, a, b);
        double budget = LOOKAHEAD;
        int idx = progress;
        double segLeft = (1 - t) * a.dist(b);
        P next;
        int lastPiece;
        while (true) {
            if (segLeft >= budget) {
                P s = r.points().get(idx), e = r.points().get(idx + 1);
                double len = s.dist(e);
                double tt = len < 1e-6 ? 1 : 1 - (segLeft - budget) / len;
                next = lerp(s, e, tt);
                lastPiece = idx;
                break;
            }
            budget -= segLeft;
            idx++;
            if (idx >= r.pieces().size()) {
                next = r.points().get(r.points().size() - 1);
                lastPiece = r.pieces().size() - 1;
                break;
            }
            segLeft = r.points().get(idx).dist(r.points().get(idx + 1));
        }
        if (!force && target != null && target.dist(next) < 4) return;
        List<Area> boxes = new ArrayList<>();
        for (int i = Math.max(0, progress - 1); i <= Math.min(r.pieces().size() - 1, lastPiece + 1); i++) {
            boxes.add(corridor(r.points().get(i), r.points().get(i + 1), r.pieces().get(i)));
        }
        engine.setConfineArea(boxes);
        boolean last = next.equals(r.points().get(r.points().size() - 1));
        issue(engine, next, last ? 1 : 2);
    }

    /** Low health on a road that may not be fought on: ride to the next exit, then straight to the goal. */
    private void leaveEarly(PathEngine engine, Ride r, P me) {
        leavingEarly = true;
        int exit = r.pieces().size() - 1;
        for (int i = progress; i < r.pieces().size(); i++) {
            if (r.pieces().get(i).exitHere()) {
                exit = i;
                break;
            }
        }
        List<P> pts = new ArrayList<>(r.points().subList(0, exit + 2));
        List<Piece> pcs = new ArrayList<>(r.pieces().subList(0, exit + 1));
        Ride cut = new Ride(r.roadId(), r.roadName(), pts, pcs);
        List<Leg> legs = new ArrayList<>(plan.legs());
        legs.set(legIndex, cut);
        plan = new RoutePlan(true, legs, plan.roadCost(), plan.directCost(), "leaving early: low health");
        LOGGER.info("[Harlem] health low on {}: leaving at the next exit", r.roadName());
        rideStep(engine, cut, true);
    }

    private void blocked(PathEngine engine, Ride r, P me, String why) {
        Piece piece = r.pieces().get(progress);
        blockedPieces++;
        LOGGER.warn("[Harlem] {} blocked near {}: {}", r.roadName(), me.text(), why);
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_BLOCKED, RuntimeEvent.Category.STUCK, "Harlem",
                r.roadName() + " blocked: " + why, me.x(), me.y(), me.z());
        if (piece.segment() >= 0) {
            RoadDb.Report rep = new RoadDb.Report();
            rep.id = RoadDb.newId("rep");
            rep.road = r.roadId();
            rep.carriageway = piece.carriageway();
            rep.segment = piece.segment();
            rep.reason = why;
            rep.pos = me;
            LocalPlayer pl = Minecraft.getInstance().player;
            rep.bot = pl == null ? "" : pl.getGameProfile().name();
            rep.timeMs = System.currentTimeMillis();
            Harlem.report(rep);
        }
        replan(engine, me);
    }

    private void replan(PathEngine engine, P me) {
        leaveRoad(engine);
        if (++replans > MAX_REPLANS) {
            LOGGER.info("[Harlem] gave up on roads for this trip after {} replans", MAX_REPLANS);
            handOver(engine);
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        String dim = mc.level == null ? RoadDb.OVERWORLD : mc.level.dimension().identifier().toString();
        RoutePlan p = Harlem.router().route(me, goalPos, Harlem.config().settings(dim));
        if (!p.useRoad()) {
            handOver(engine);
            return;
        }
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_ROUTE, RuntimeEvent.Category.REPLAN, "Harlem", "replanned: " + p.summary(),
                goalPos.x(), goalPos.y(), goalPos.z());
        plan = p;
        legIndex = 0;
        startLeg(engine);
    }

    // ------------------------------------------------------------------ v2: times and damage

    static final String NO_BREAK = "harlem-road";
    /** Road pieces this close to the walk's start or end are protected while walking on and off. */
    static final double PROTECT_RANGE = 48;
    /** The floor is checked this far ahead of the bot. */
    static final double FLOOR_AHEAD = 12;

    /** Records how long the bot took for piece {@code i} (only when it rode the whole piece without trouble). */
    private void timePiece(Ride r, int i) {
        if (!pieceClean || i < 0 || i >= r.pieces().size()) return;
        Piece pc = r.pieces().get(i);
        dev.harlem.HarlemTimings.record(pc.carriageway(), pc.segment(), r.points().get(i).dist(r.points().get(i + 1)), rideTicks - pieceStart);
        pieceClean = false;
    }

    /**
     * Looks at the floor ahead along the centreline: a hole (air or liquid where the floor should be, and below it)
     * or liquid on the road is reported as damage. The piece stays open, marked damaged, and costs more.
     */
    private void checkFloor(Ride r, P me) {
        net.minecraft.client.multiplayer.ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;
        for (int i = progress; i < Math.min(r.pieces().size(), progress + 3); i++) {
            Piece pc = r.pieces().get(i);
            if (pc.segment() < 0 || damageSeen.contains(pc.carriageway() + "#" + pc.segment())) continue;
            P a = r.points().get(i), b = r.points().get(i + 1);
            int steps = (int) Math.ceil(a.dist(b));
            for (int k = 0; k <= steps; k++) {
                P q = lerp(a, b, steps == 0 ? 0 : (double) k / steps);
                double d = q.dist(me);
                if (d > FLOOR_AHEAD) continue;
                BlockPos feet = new BlockPos(q.x(), q.y(), q.z());
                if (!level.isLoaded(feet)) continue;
                String what = floorDamage(level, feet);
                if (what == null) continue;
                reportDamage(r, pc, q, what + " at " + q.text());
                break;
            }
        }
    }

    /** What is wrong with the road at {@code feet}, or null. */
    static String floorDamage(net.minecraft.client.multiplayer.ClientLevel level, BlockPos feet) {
        var at = level.getBlockState(feet);
        if (at.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) return "lava on the road";
        if (!at.getFluidState().isEmpty() && !at.isSolid()) return "water on the road";
        var floor = level.getBlockState(feet.below());
        var under = level.getBlockState(feet.below(2));
        boolean floorGone = floor.isAir() || !floor.getFluidState().isEmpty();
        boolean underGone = under.isAir() || !under.getFluidState().isEmpty();
        if (floorGone && underGone && !at.isSolid()) return "hole in the floor";
        return null;
    }

    private void reportDamage(Ride r, Piece pc, P at, String why) {
        damageSeen.add(pc.carriageway() + "#" + pc.segment());
        damageReports++;
        LOGGER.warn("[Harlem] {} damaged: {}", r.roadName(), why);
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_BLOCKED, RuntimeEvent.Category.STUCK, "Harlem", r.roadName() + " damaged: " + why,
                at.x(), at.y(), at.z());
        RoadDb.Report rep = new RoadDb.Report();
        rep.id = RoadDb.newId("rep");
        rep.kind = RoadDb.KIND_DAMAGE;
        rep.road = r.roadId();
        rep.carriageway = pc.carriageway();
        rep.segment = pc.segment();
        rep.reason = why;
        rep.pos = at;
        LocalPlayer pl = Minecraft.getInstance().player;
        rep.bot = pl == null ? "" : pl.getGameProfile().name();
        rep.timeMs = System.currentTimeMillis();
        Harlem.report(rep);
    }

    /** No-break boxes around the road pieces near {@code a} or {@code b}: the corridor plus a block for walls. */
    static List<Area> roadBoxes(P a, P b) {
        List<Area> out = new ArrayList<>();
        for (RoadDb.Road road : Harlem.db().roads) {
            for (RoadDb.Carriageway c : road.carriageways) {
                for (int i = 0; i + 1 < c.vertices.size(); i++) {
                    P s = c.vertices.get(i), e = c.vertices.get(i + 1);
                    RoadDb.Segment seg = i < c.segments.size() ? c.segments.get(i) : new RoadDb.Segment();
                    int n = Math.max(1, (int) Math.ceil(s.dist(e) / 16));
                    for (int k = 0; k < n; k++) {
                        P p0 = lerp(s, e, (double) k / n), p1 = lerp(s, e, (double) (k + 1) / n);
                        if (distToPiece(a, p0, p1) > PROTECT_RANGE && distToPiece(b, p0, p1) > PROTECT_RANGE) continue;
                        int half = Math.max(1, (seg.width + 1) / 2) + 1;
                        out.add(Area.of(Math.min(p0.x(), p1.x()) - half, Math.min(p0.y(), p1.y()) - 1, Math.min(p0.z(), p1.z()) - half,
                                Math.max(p0.x(), p1.x()) + half, Math.max(p0.y(), p1.y()) + Math.max(2, seg.headroom), Math.max(p0.z(), p1.z()) + half));
                        if (out.size() >= 64) return out;
                    }
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ geometry

    /** The walk boundary around one piece: its bounding box, half the width to each side, a block of slack in y. */
    static Area corridor(P a, P b, Piece piece) {
        int half = Math.max(1, (piece.width() + 1) / 2);
        return Area.of(Math.min(a.x(), b.x()) - half, Math.min(a.y(), b.y()) - 1, Math.min(a.z(), b.z()) - half,
                Math.max(a.x(), b.x()) + half, Math.max(a.y(), b.y()) + Math.max(1, piece.headroom() - 1), Math.max(a.z(), b.z()) + half);
    }

    private static double remaining(Ride r, P me) {
        double d = 0;
        for (int i = r.points().size() - 1; i > 0; i--) d += r.points().get(i).dist(r.points().get(i - 1));
        // Cheap and monotone enough for progress checks: distance to the end along the line from the nearest piece.
        double best = Double.MAX_VALUE;
        double acc = 0;
        for (int i = r.pieces().size() - 1; i >= 0; i--) {
            P a = r.points().get(i), b = r.points().get(i + 1);
            double t = projT(me, a, b);
            double here = (1 - t) * a.dist(b) + acc + distToPiece(me, a, b);
            best = Math.min(best, here);
            acc += a.dist(b);
        }
        return Math.min(best, d);
    }

    static double projT(P p, P a, P b) {
        double dx = b.x() - a.x(), dz = b.z() - a.z();
        double l2 = dx * dx + dz * dz;
        if (l2 < 1e-9) return 0;
        return Math.max(0, Math.min(1, ((p.x() - a.x()) * dx + (p.z() - a.z()) * dz) / l2));
    }

    static double distToPiece(P p, P a, P b) {
        double t = projT(p, a, b);
        double qx = a.x() + (b.x() - a.x()) * t, qy = a.y() + (b.y() - a.y()) * t, qz = a.z() + (b.z() - a.z()) * t;
        double dx = p.x() - qx, dy = p.y() - qy, dz = p.z() - qz;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    static P lerp(P a, P b, double t) {
        return new P((int) Math.round(a.x() + (b.x() - a.x()) * t), (int) Math.round(a.y() + (b.y() - a.y()) * t),
                (int) Math.round(a.z() + (b.z() - a.z()) * t));
    }

    private static boolean inside(List<Area> boxes, BlockPos pos) {
        for (Area a : boxes) if (a.contains(pos)) return true;
        return false;
    }

    private static P p(BlockPos b) {
        return new P(b.getX(), b.getY(), b.getZ());
    }
}

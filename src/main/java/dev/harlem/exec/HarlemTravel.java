package dev.harlem.exec;

import dev.harlem.Harlem;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.Flags;
import dev.harlem.model.RoadDb.P;
import dev.harlem.route.HarlemRouter;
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
 *
 * <p>Except on a closed-off piece (a bridge, a tunnel): from there a bot never gets a goal off the road. Without a
 * road on, it goes back along the road to the last place where it may leave it ({@link HarlemRouter#escapes}), the
 * only case in which it walks against a one-way road, and plans again there. With that way shut too it waits and says so.
 */
public final class HarlemTravel implements TravelHook {
    private static final Logger LOGGER = LoggerFactory.getLogger("Harlem");

    static final double LOOKAHEAD = 24;
    static final int MAX_REPLANS = 3;
    static final int NO_PROGRESS_TICKS = 600;
    static final int REISSUE_MIN_TICKS = 20;
    static final int STUCK_RETRY_TICKS = 600;

    private static final HarlemTravel INSTANCE = new HarlemTravel();

    public static HarlemTravel instance() {
        return INSTANCE;
    }

    // the trip
    private boolean active;
    private GoalSpec goal;
    private P goalPos;
    private RoutePlan plan;
    /** The roads as they were when last looked at. */
    private HarlemRouter plannedWith;
    private int legIndex;
    private int replans;
    private boolean leavingEarly;

    // off a closed-off piece
    private boolean escaping;
    /** Rides against the order of the carriageway's vertices (tells "back" from "on"). */
    private boolean rodeBackwards;
    private final java.util.Set<Boolean> escapesTried = new java.util.HashSet<>();
    private boolean escapeForward;
    private boolean stuck;
    private int stuckTicks;
    private long stuckRevision;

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

    /** True while the bot waits on a bridge or in a tunnel with both ways shut. */
    public boolean stuck() {
        return active && stuck;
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
        HarlemRouter.Standing shut = Harlem.router().closedAt(from, dim);
        if (shut != null && Harlem.router().besideOnRoad(shut, to)) return false;   // a few steps along the bridge itself
        if (!p.useRoad() && shut == null) {
            if (from.dist(to) >= Harlem.config().minTripLength) {
                LOGGER.info("[Harlem] {} → {}: {}", from.text(), to.text(), p.summary());
            }
            return false;
        }
        LOGGER.info("[Harlem] {} → {}: {}", from.text(), to.text(), p.summary());
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_ROUTE, RuntimeEvent.Category.WALK, "Harlem", p.summary(), to.x(), to.y(), to.z());
        active = true;
        plannedWith = Harlem.router();
        tripsStarted++;
        goal = newGoal;
        goalPos = to;
        plan = p;
        legIndex = 0;
        replans = 0;
        leavingEarly = false;
        escaping = false;
        stuck = false;
        rodeBackwards = false;
        escapesTried.clear();
        damageSeen.clear();
        savedBreak = engine.allowBreak();
        savedPlace = engine.allowPlace();
        savedConfine = confine;
        if (p.useRoad()) startLeg(engine);
        else handOver(engine);   // on a bridge without a road on: off it first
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
        if (holdToRoad(engine)) return;
        GoalSpec g = goal;
        finish(engine, true);
        engine.goToDirect(g);
    }

    /**
     * On a closed-off piece with a goal off the road: takes the bot along the road to where it may leave. False when
     * it may walk freely from here.
     */
    private boolean holdToRoad(PathEngine engine) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return false;
        P me = p(player.blockPosition());
        HarlemRouter router = Harlem.router();
        HarlemRouter.Standing st = router.closedAt(me, dimension());
        if (st == null || router.besideOnRoad(st, goalPos)) return false;
        List<HarlemRouter.Escape> ways = new ArrayList<>(router.escapes(st, me));   // back, then on
        if (rodeBackwards) java.util.Collections.reverse(ways);
        for (HarlemRouter.Escape way : ways) {
            boolean forward = forward(way.ride());
            if (escapesTried.contains(forward)) continue;
            escapeForward = forward;
            escaping = true;
            LOGGER.warn("[Harlem] on a closed-off piece of {} at {}: along the road to {}{}", st.road().name, me.text(),
                    way.ride().points().get(way.ride().points().size() - 1).text(), way.withTraffic() ? "" : ", against its direction");
            plan = new RoutePlan(true, List.of(way.ride()), plan.roadCost(), plan.directCost(), "off " + st.road().name + " at the next place to leave it");
            legIndex = 0;
            startLeg(engine);
            return true;
        }
        escaping = false;
        stuck = true;
        stuckTicks = 0;
        stuckRevision = Harlem.db().revision;
        LOGGER.warn("[Harlem] stuck on {} at {}: both ways along the road are blocked", st.road().name, me.text());
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_BLOCKED, RuntimeEvent.Category.STUCK, "Harlem",
                "stuck on " + st.road().name + ": both ways are blocked", me.x(), me.y(), me.z());
        issue(engine, me, 1);   // stays where it is
        return true;
    }

    /** True when the ride follows its carriageway's vertices upwards. */
    private static boolean forward(Ride r) {
        RoadDb.Carriageway c = Harlem.db().carriageway(r.pieces().get(0).carriageway());
        int seg = r.pieces().get(0).segment();
        if (c == null || seg < 0 || seg + 1 >= c.vertices.size()) return true;
        P a = c.vertices.get(seg), b = c.vertices.get(seg + 1), x = r.points().get(0), y = r.points().get(1);
        double along = (double) (b.x() - a.x()) * (y.x() - x.x()) + (double) (b.y() - a.y()) * (y.y() - x.y()) + (double) (b.z() - a.z()) * (y.z() - x.z());
        return along >= 0;
    }

    private static String dimension() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null ? RoadDb.OVERWORLD : mc.level.dimension().identifier().toString();
    }

    private void finish(PathEngine engine, boolean arrived) {
        stuck = false;
        escaping = false;
        dev.midtown.plan.WorldSnapshot.forgetRoadDoors();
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
        if (stuck) {
            // again when the road was changed, and every half minute (a mob in the way moves on)
            if (++stuckTicks < STUCK_RETRY_TICKS && Harlem.db().revision == stuckRevision) return;
            stuck = false;
            escapesTried.clear();
            planAgain(engine, p(player.blockPosition()));
            return;
        }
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

        HarlemRouter now = Harlem.router();
        if (now != plannedWith) {
            // a road closed or moved on the way
            plannedWith = now;
            if (!escaping && !now.stillOpen(r, progress)) {
                LOGGER.info("[Harlem] the road ahead has changed: planning again");
                leaveRoad(engine);
                planAgain(engine, me);
                return;
            }
        }
        Piece piece = r.pieces().get(progress);
        RuntimeBus.setFightingSuppressed(!piece.flags().allowFighting);   // renewed every tick, runs out by itself
        RuntimeBus.setOnRoad(true);                                         // eating always runs on a road
        if (rideTicks % 10 == 0) checkFloor(r, me);
        if (!leavingEarly && !piece.flags().allowFighting && player.getHealth() < piece.flags().leaveBelowHealth) {
            leaveEarly(engine, r, me);
            return;
        }

        if (!escaping && piece.segment() >= 0) rodeBackwards = !forwardAt(r, progress);
        P end = r.points().get(r.points().size() - 1);
        double remaining = remaining(r, me);
        if (doors(r, player, me, remaining)) {
            ticksSinceProgress = 0;
            return;
        }
        // off a closed-off piece right up to its end: closedAt() lets go within 2 blocks of it, and a bot that stops short is
        // held again and sent the other way
        if (me.dist(end) <= (escaping ? 1.5 : 2.5) || (!escaping && st == EngineStatus.DONE && target != null && target.equals(end))) {
            timePiece(r, progress);
            if (escaping) {
                escaping = false;
                escapesTried.clear();
                planAgain(engine, me);
            } else if (leavingEarly) {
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
        double budget = Math.min(LOOKAHEAD, toClosedDoor(r, me));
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
        if (escaping) escapesTried.add(escapeForward);
        blockedPieces++;
        LOGGER.warn("[Harlem] {} blocked near {}: {}", r.roadName(), me.text(), why);
        RuntimeBus.emitAt(RuntimeEvent.Type.ROAD_BLOCKED, RuntimeEvent.Category.STUCK, "Harlem",
                r.roadName() + " blocked: " + why, me.x(), me.y(), me.z());
        if (piece.segment() >= 0 && !alreadyBlocked(piece)) {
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
        planAgain(engine, me);
    }

    /** True when the piece is known to be impassable: no second report for it. */
    private static boolean alreadyBlocked(Piece piece) {
        RoadDb.Carriageway c = Harlem.db().carriageway(piece.carriageway());
        return c != null && piece.segment() < c.segments.size() && c.segments.get(piece.segment()).status == RoadDb.Status.DEGRADED;
    }

    /** Plans the rest of the trip from {@code me}. */
    private void planAgain(PathEngine engine, P me) {
        RoutePlan p = Harlem.router().route(me, goalPos, Harlem.config().settings(dimension()));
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

    private static boolean forwardAt(Ride r, int i) {
        return forward(new Ride(r.roadId(), r.roadName(), r.points().subList(i, i + 2), r.pieces().subList(i, i + 1)));
    }

    // ------------------------------------------------------------------ doors

    /** A door this far behind is closed. */
    private static final double DOOR_PASSED = 1.3;
    private static final double DOOR_REACH = 3.5;
    private int doorWait;

    /** The doors of the road being ridden. */
    private static List<P> doorsOf(Ride r) {
        RoadDb.Road road = Harlem.db().road(r.roadId());
        return road == null ? List.of() : road.doors;
    }

    /** Opens a door just ahead and closes the one just passed. True while it waits for a door to open. */
    private boolean doors(Ride r, LocalPlayer player, P me, double remaining) {
        if (doorWait > 0) doorWait--;
        var level = Minecraft.getInstance().level;
        if (level == null) return false;
        for (P d : doorsOf(r)) {
            BlockPos at = new BlockPos(d.x(), d.y(), d.z());
            if (player.getEyePosition().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(at)) > DOOR_REACH + 1 || !opensByHand(level, at)) continue;
            boolean open = level.getBlockState(at).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN);
            double ahead = remaining - remaining(r, d);   // how far the door lies ahead (negative: behind)
            if (open) dev.midtown.plan.WorldSnapshot.openRoadDoor(at);
            if (!open && ahead > -0.5 && me.dist(d) <= DOOR_REACH) {
                if (doorWait == 0) click(player, at);
                return true;
            }
            if (open && ahead < -DOOR_PASSED && doorWait == 0 && !someoneAt(level, player, at)) click(player, at);
        }
        return false;
    }

    private void click(LocalPlayer player, BlockPos at) {
        var hit = new net.minecraft.world.phys.BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(at),
                net.minecraft.core.Direction.getApproximateNearest(player.getEyePosition().subtract(net.minecraft.world.phys.Vec3.atCenterOf(at))), at, false);
        Minecraft.getInstance().gameMode.useItemOn(player, net.minecraft.world.InteractionHand.MAIN_HAND, hit);
        player.swing(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
        doorWait = 12 + java.util.concurrent.ThreadLocalRandom.current().nextInt(8);   // two bots in step would open and shut it for good
    }

    /** A door or gate a hand can open (iron doors need a button). */
    public static boolean opensByHand(net.minecraft.world.level.BlockGetter level, BlockPos at) {
        var block = level.getBlockState(at).getBlock();
        return block instanceof net.minecraft.world.level.block.FenceGateBlock
                || block instanceof net.minecraft.world.level.block.DoorBlock door && door.type().canOpenByHand();
    }

    /**
     * Somebody else is in the doorway or about to come through it after this bot: that one closes the door. Who stands on
     * this bot's side does not count: two that went through side by side each left it to the other.
     */
    private static boolean someoneAt(net.minecraft.client.multiplayer.ClientLevel level, LocalPlayer me, BlockPos at) {
        var door = net.minecraft.world.phys.Vec3.atBottomCenterOf(at);
        var mine = me.position().subtract(door);
        for (var other : level.players()) {
            if (other == me) continue;
            var theirs = other.position().subtract(door);
            double far = theirs.length();
            if (far < 1 || far < 2.5 && theirs.x * mine.x + theirs.z * mine.z < 0) return true;
        }
        return false;
    }

    /** Blocks along the ride to the cell before the next closed door, or a very long way. */
    private double toClosedDoor(Ride r, P me) {
        var level = Minecraft.getInstance().level;
        double best = Double.MAX_VALUE, here = remaining(r, me);
        if (level == null) return best;
        for (P d : doorsOf(r)) {
            BlockPos at = new BlockPos(d.x(), d.y(), d.z());
            if (me.dist(d) > LOOKAHEAD * 2 || !level.isLoaded(at) || !opensByHand(level, at)) continue;
            if (level.getBlockState(at).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN)) {
                dev.midtown.plan.WorldSnapshot.openRoadDoor(at);
                continue;
            }
            double ahead = here - remaining(r, d);
            if (ahead > 0) best = Math.min(best, Math.max(0, ahead - 1));
        }
        return best;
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
        int half = Math.max(1, piece.closedOff() ? piece.width() / 2 : (piece.width() + 1) / 2);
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

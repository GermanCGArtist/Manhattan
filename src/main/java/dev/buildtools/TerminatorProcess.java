package dev.buildtools;
import dev.manhattan.WorkBoundary;
import dev.manhattan.jobs.Work.Action;

import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import dev.midtown.body.BodyController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.buildtools.Config.cfg;

/**
 * Fills the water of the selection strictly from the bottom up.
 *
 * A "wet cell" is every cell that holds water and is not a solid block: plain water, seagrass, kelp, bubble columns.
 * A wet cell is only filled when no wet cell is left below it in its column (inside the selection), so no water is
 * ever sealed in. Kelp and other plants that cannot be built over are broken first.
 *
 * Where it works from:
 *   - dry ground, or water one block deep with the head dry (wading): it reaches about 3 blocks down;
 *   - dive mode (option buildtools.dive, on by default) for what is deeper: it picks a spot on the bottom next to the
 *     cell, with open water straight up to the surface (never under a roof), swims there along the surface, sinks
 *     down, places blocks while its air lasts, and comes up again. Midtown does not steer in the water: it got stuck
 *     there before; this process holds the movement keys itself.
 * The next cell is looked for in the whole selection (nearest first), so a long area is worked through to the end, and
 * after an interruption (bed, eating, a fight) it simply walks back.
 * With sand, gravel or concrete powder it drops the block into the top of a column; it sinks by itself.
 */
public final class TerminatorProcess extends Feature {
    private static final Logger LOGGER = LoggerFactory.getLogger(TerminatorProcess.class);
    private static final String MOTOR_OWNER = "terminator";

    private static final double REACH = 4.3;
    private static final int WALK_TIMEOUT = 20 * 40;
    private static final int RANGE = 5;
    private static final int BREAK_TIMEOUT = 20 * 4;
    private static final int TARGET_TIMEOUT = 20 * 3;     // a cell that turned out to be out of reach: next one
    private static final int MAX_FRUITLESS = 120;         // decisions in a row without placing anything: give up
    private static final int AIR_LOW = 110;               // of 300: come up for air
    private static final int SWIM_STUCK = 20 * 4;
    private static final int DIVE_TIMEOUT = 20 * 25;

    private enum State { WORK, WALK, SWIM, SINK, UNDER, PILLAR, RISE }

    private boolean working;
    private Item preferred;
    private boolean falling;
    private final Placer placer = new Placer();
    private State state = State.WORK;
    private BlockPos current, breaking, goal, diveSpot, diveTarget;
    private int walkTicks, placed, breakTicks, countBefore, targetTicks, fruitless, stateTicks, stuckTicks;
    private int stepAside;   // times we stepped out of a wet cell we were standing in (its block can't go where we are)
    private double lastDist;
    private int placedAtDive;
    private BlockPos walkTarget;   // the cell the current walk is for
    private long stepTick, tickCount;
    private long lastHeartbeatTick;
    private boolean keysHeld;
    private final Map<BlockPos, Integer> failures = new HashMap<>();
    private final Set<BlockPos> badStand = new HashSet<>(), badDive = new HashSet<>();
    private final List<int[]> boxes = new ArrayList<>();
    private int[] lastResult = {0, 0, 0};
    private String lastReason = "";
    private boolean ranOut;
    private Boolean breakBefore;   // the player's own allowBreak, given back at the end
    private Boolean placeBefore;   // the player's own allowPlace, given back at the end

    // ------------------------------------------------------------------ sealed-in water: open, fill, close

    /** Blocks broken per fill to get at water sealed in by solid blocks (each is put back right after). */
    static final int MAX_OPENINGS = 12;
    private static final int NUDGE_TICKS = 25;   // edging (sneaking) towards a cell that was not in reach on arrival

    private enum OpenPhase { NONE, WALK, BREAK, FILL, CLOSE, SETTLE }

    /** {@code cells}: what is filled through the hole, bottom first (the wet cell, or the whole column under the hole). */
    private record Opening(BlockPos wet, BlockPos hole, BlockPos stand, List<BlockPos> cells) {}

    /** Walks to opening stands that failed (no way there, or only through water) before the fill stops opening. */
    static final int MAX_OPEN_WALK_FAILS = 2;
    /** The planner's no-break boxes while walking to an opening: every block touching water near it. */
    private static final String OPEN_NO_BREAK = "terminator-opening-water";

    private OpenPhase openPhase = OpenPhase.NONE;
    private BlockPos openWet, openHole, openStand;
    private int openTicks, openings;
    private final Placer opener = new Placer();
    private final Set<BlockPos> openTried = new HashSet<>();
    private final List<BlockPos> leftOpen = new ArrayList<>();
    private int nudgeTicks;
    private boolean sneakHold;
    private final List<BlockPos> openCells = new ArrayList<>();
    private BlockPos openCur;
    private int openWalkFails, openCenterTicks;
    private final Set<BlockPos> openAnnounced = new HashSet<>();
    private Boolean openBreakBefore, openPlaceBefore;   // the engine's own break/place, given back after the walk
    // rising: whether it gets anywhere (U1 East Airport, 2026-12-11: pushing at a block at the feet until it drowned)
    private double riseBestY, riseBestDist;
    private int riseStall;
    private boolean riseBroke;

    private void setState(State next) {
        if (state != next) {
            LOGGER.info("[Terminator] state {} -> {}", state, next);
            if (next == State.RISE) {
                riseStall = 0;
                riseBroke = false;
                riseBestY = -Double.MAX_VALUE;
                riseBestDist = Double.MAX_VALUE;
            }
            state = next;
        }
    }

    private void markBadStand(BlockPos s) {
        if (s != null && badStand.add(s)) {
            LOGGER.info("[Terminator] badStand added: {}", s.toShortString());
        }
    }

    private void markBadDive(BlockPos s) {
        if (s != null && badDive.add(s)) {
            LOGGER.info("[Terminator] badDive added: {}", s.toShortString());
        }
    }

    TerminatorProcess() {
        super("BuildTools terminator", 13);
    }

    @Override
    boolean busy() {
        return working;
    }

    int[] lastResult() {
        return lastResult;
    }

    boolean ranOut() {
        return ranOut;
    }

    String lastReason() {
        return lastReason;
    }

    /** Starts on the current selection; returns an error text or null. */
    String startNow(Item item) {
        return startNow(item, null);
    }

    /** Starts within {@code explicitBoxes} (or the current selection when null); returns an error text or null. */
    public String startNow(Item item, List<int[]> explicitBoxes) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return "Not in a world.";
        if (working) return "The water fill is already running.";
        if (item != null && !(item instanceof BlockItem)) return "'" + BuiltInRegistries.ITEM.getKey(item).getPath() + "' cannot be placed as a block.";
        if (item != null && Util.slotOf(p, item) < 0) return "There is no " + BuiltInRegistries.ITEM.getKey(item).getPath() + " in the inventory.";
        if (item == null && Util.countThrowaway(p) == 0) return "I have no blocks to fill with (dirt, cobblestone ... or name one: fill_water(\"dirt\")).";
        boxes.clear();
        if (explicitBoxes != null) {
            for (int[] b : explicitBoxes) {
                if (b != null && b.length >= 6) {
                    boxes.add(new int[]{
                            Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                            Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
                    });
                }
            }
        } else {
            boxes.addAll(dev.manhattan.Areas.read());
            if (boxes.isEmpty() && Config.cfg.corner1 != null && Config.cfg.corner2 != null) {
                boxes.add(new int[]{
                        Math.min(Config.cfg.corner1[0], Config.cfg.corner2[0]), Math.min(Config.cfg.corner1[1], Config.cfg.corner2[1]), Math.min(Config.cfg.corner1[2], Config.cfg.corner2[2]),
                        Math.max(Config.cfg.corner1[0], Config.cfg.corner2[0]), Math.max(Config.cfg.corner1[1], Config.cfg.corner2[1]), Math.max(Config.cfg.corner1[2], Config.cfg.corner2[2])});
            }
        }
        if (boxes.isEmpty()) return "Select the area first: area(\"name\"), select(corner1, corner2).";
        boundary = new WorkBoundary(boxes, pos -> true,Action.BREAK,Action.PLACE,Action.FLUID);
        preferred = item;
        falling = item instanceof BlockItem bi && bi.getBlock() instanceof FallingBlock;
        Placer.preferred = item;
        failures.clear();
        badStand.clear();
        badDive.clear();
        current = null;
        goal = null;
        breaking = null;
        diveSpot = null;
        setState(State.WORK);
        walkTicks = 0;
        placed = 0;
        fruitless = 0;
        stepAside = 0;
        lastReason = "";
        ranOut = false;
        lastHeartbeatTick = 0;
        ownCellPillars = 0;
        supportRounds = 0;
        openPhase = OpenPhase.NONE;
        openings = 0;
        openTried.clear();
        leftOpen.clear();
        openCells.clear();
        openCur = null;
        openWalkFails = 0;
        openAnnounced.clear();
        nudgeTicks = 0;
        sneakHold = false;
        breakBefore = RegionRules.setOwnBreak(false);
        placeBefore = RegionRules.setOwnPlace(false);
        working = true;
        if (cfg.fillBelow && !falling) {
            int added = extendBelow(mc.level);
            if (added > 0) Util.msg("The water goes on under the selection's floor: filling " + added + " cells below it too, so the rest has something to sit on.");
        }
        warnWaterBelow(mc.level);
        Util.msg("Filling the water from the bottom up" + (item != null ? " with " + BuiltInRegistries.ITEM.getKey(item).getPath() : "")
                + (falling ? " (it sinks to the bottom by itself)" : cfg.dive ? " (diving where it is too deep)" : "") + ".");
        return null;
    }

    private void giveBackBreak() {
        escapeWalk = false;
        if (breakBefore != null) {
            RegionRules.setOwnBreak(breakBefore);
            breakBefore = null;
        }
        if (placeBefore != null) {
            RegionRules.setOwnPlace(placeBefore);
            placeBefore = null;
        }
    }

    // walking: the goal, and whether we are getting closer
    private boolean triedNear, triedExact;
    /** This walk may place blocks: the bot filled the cells around itself and can only pillar out. */
    private boolean escapeWalk;
    private int ownCellPillars;   // times this fill swam up out of its own cell to fill it (bounded, no loop)
    private int supportRounds;    // times this fill added support cells outside the selection (bounded, no loop)

    /**
     * Shut in: every block around the head is solid, so there is no walking or stepping out of here without placing
     * (the bot filled the cells around itself at the bottom of a pit). Water around counts as a way out.
     */
    private static boolean boxedIn(Level level, LocalPlayer p) {
        if (p.isInWater() && p.isUnderWater()) return false;
        BlockPos head = p.blockPosition().above();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (open(level, head.relative(d))) return false;
        }
        return open(level, head.above());   // something overhead as well: pillaring would not help
    }

    /** Placing goes back off after an escape walk (it was only for climbing out). */
    private void endEscape() {
        if (!escapeWalk) return;
        escapeWalk = false;
        RegionRules.setOwnPlace(false);
        LOGGER.info("[Terminator] escape walk over: placing off again");
    }
    private double bestGoalDist;
    private int noProgress;

    private void startWalk(Level level, BlockPos to) {
        endEscape();
        nudgeTicks = 0;
        sneakHold = false;
        releaseKeys();
        goal = to;
        setState(State.WALK);
        walkTicks = 0;
        noProgress = 0;
        bestGoalDist = Double.MAX_VALUE;
        LocalPlayer p = Minecraft.getInstance().player;
        boolean inWet = p != null && (p.isInWater() || p.isUnderWater()
                || p.blockPosition().equals(walkTarget)
                || (inSelection(p.blockPosition()) && wet(level, p.blockPosition())));
        boolean useLoS = diveSpot == null && walkTarget != null && !inWet;
        triedNear = !useLoS;
        triedExact = !useLoS && diveSpot == null;
        GoalSpec spec = useLoS
                ? GoalSpec.lineOfSight(walkTarget, 4.5)
                : (triedExact ? GoalSpec.exact(to) : GoalSpec.near(to, 1));
        LOGGER.info("[Terminator] startWalk: to={} useLoS={} walkTarget={} goal={}",
                to.toShortString(), useLoS,
                (walkTarget == null ? "none" : walkTarget.toShortString()),
                to.toShortString());
        EngineSelector.current().goTo(spec);
    }

    void cancel() {
        LOGGER.info("[Terminator] cancel");
        EngineSelector.current().cancel();
        openWalkDone();
        giveBackBreak();
        working = false;
        current = null;
        goal = null;
        breaking = null;
        diveSpot = null;
        openPhase = OpenPhase.NONE;
        nudgeTicks = 0;
        sneakHold = false;
        setState(State.WORK);
        lastHeartbeatTick = 0;
        Placer.preferred = null;
        releaseKeys();
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
    }

    // ------------------------------------------------------------------ keys (routed through BodyController)

    private void hold(boolean forward, boolean jump, boolean sneak) {
        Minecraft mc = Minecraft.getInstance();
        if (!BodyController.INSTANCE.acquire(mc, MOTOR_OWNER)) return;
        BodyController.INSTANCE.setMovementKeys(mc, forward, false, false, false, jump, sneak, false);
        keysHeld = forward || jump || sneak;
    }

    private void releaseKeys() {
        Minecraft mc = Minecraft.getInstance();
        if (!keysHeld && !BodyController.INSTANCE.isOwnedBy(MOTOR_OWNER)) return;
        BodyController.INSTANCE.releaseIfOwner(mc, MOTOR_OWNER);
        keysHeld = false;
    }

    private WorkBoundary boundary;

    @Override
    void tick() {
        tickCount++;
        if (!working) {
            if (keysHeld && stepTick < tickCount - 1) releaseKeys();
            return;
        }
        stepTick = tickCount;
        boundary.run(this::stepInternal);
    }

    // ------------------------------------------------------------------ geometry

    private boolean inSelection(BlockPos pos) {
        for (int[] b : boxes) {
            if (pos.getX() >= b[0] && pos.getX() <= b[3] && pos.getY() >= b[1] && pos.getY() <= b[4] && pos.getZ() >= b[2] && pos.getZ() <= b[5]) return true;
        }
        return false;
    }

    /** Holds water and is not a solid block: water, seagrass, kelp, bubble column, ... (a waterlogged stair is solid). */
    static boolean wet(Level level, BlockPos pos) {
        BlockState s = level.getBlockState(pos);
        return s.getFluidState().is(FluidTags.WATER) && !s.isSolid();
    }

    private static boolean dry(Level level, BlockPos pos) {
        BlockState s = level.getBlockState(pos);
        return s.getCollisionShape(level, pos).isEmpty() && s.getFluidState().isEmpty();
    }

    /** Nothing to bump into: air or water. */
    private static boolean open(Level level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    /** A cell the player can stand in without swimming: solid dry ground below, a dry head, feet dry or in shallow water. */
    private static boolean stand(Level level, BlockPos c) {
        BlockState feet = level.getBlockState(c);
        boolean feetOk = feet.getCollisionShape(level, c).isEmpty() && (feet.getFluidState().isEmpty() || wet(level, c));
        return feetOk && dry(level, c.above()) && (!wet(level, c) || dry(level, c.above(2))) && Util.isSolid(level, c.below());
    }

    /** No wet cell below this one in its column (inside the selection): filling it can never trap water. */
    private boolean columnBelowDry(Level level, BlockPos pos) {
        BlockPos.MutableBlockPos m = pos.mutable();
        for (int i = 0; i < 384; i++) {
            m.move(Direction.DOWN);
            if (!inSelection(m)) return true;
            if (wet(level, m)) return false;
            if (Util.isSolid(level, m)) return true;
        }
        return true;
    }

    private boolean fillable(Level level, BlockPos pos) {
        return failures.getOrDefault(pos, 0) < 3 && fillableIgnoringFailures(level, pos);
    }

    private boolean fillableIgnoringFailures(Level level, BlockPos pos) {
        if (!inSelection(pos) || !wet(level, pos)) return false;
        if (falling) {
            BlockPos up = pos.above();
            return (!inSelection(up) || !wet(level, up)) && (Placer.hasClickable(level, pos) || breakable(level, pos));
        }
        return columnBelowDry(level, pos) && (Placer.hasClickable(level, pos) || breakable(level, pos));
    }

    private static boolean breakable(Level level, BlockPos pos) {
        BlockState s = level.getBlockState(pos);
        return !s.canBeReplaced() && !s.isAir() && s.getDestroySpeed(level, pos) >= 0 && s.getDestroySpeed(level, pos) < 1.0f;
    }

    /** How deep {@link #extendBelow} follows the water under the floor. */
    static final int FILL_BELOW_MAX = 48;

    /**
     * Adds a one-column box under every bottom cell that has water right below it, down to the floor of that water
     * (B2 Los2, 2026-12-08: tunnel fill chunks ended "0 cells filled, 100 still water" try after try, the bottom
     * cells having nothing but water around and below them). Returns the cells added.
     */
    private int extendBelow(Level level) {
        List<int[]> extra = new ArrayList<>();
        int cells = 0;
        for (int[] b : new ArrayList<>(boxes)) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int z = b[2]; z <= b[5]; z++) {
                    BlockPos bottom = new BlockPos(x, b[1], z);
                    if (!level.hasChunkAt(bottom) || !wet(level, bottom)) continue;
                    BlockPos under = bottom.below();
                    if (inSelection(under) || !wet(level, under)) continue;
                    int y = under.getY();
                    while (y - 1 >= level.getMinY() && b[1] - (y - 1) <= FILL_BELOW_MAX && wet(level, new BlockPos(x, y - 1, z))
                            && !inSelection(new BlockPos(x, y - 1, z))) {
                        y--;
                    }
                    extra.add(new int[]{x, y, z, x, b[1] - 1, z});
                    cells += b[1] - y;
                }
            }
        }
        boxes.addAll(extra);
        return cells;
    }

    /** Rounds of {@link #addSupports} per fill. */
    static final int SUPPORT_ROUNDS = 2;
    /** Support cells added per round at most. */
    static final int SUPPORT_MAX = 16;

    /**
     * For every wet cell of the selection that could not be filled (no face to click, or every stand for it failed),
     * adds the wet neighbour right outside the selection that does have a face (beside it or under it) as a one-cell
     * box, and lets the cell be tried again. Filled first, that neighbour is the face the cell was missing (B2 Los2,
     * 2026-12-09: single water cells on a tunnel chunk's edge, with only water outside, ended "1 still water" try after
     * try). Returns the cells added.
     */
    private int addSupports(Level level) {
        List<BlockPos> stuck = new ArrayList<>();
        for (int[] b : new ArrayList<>(boxes)) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (level.hasChunkAt(pos) && wet(level, pos)) stuck.add(pos);
                    }
                }
            }
        }
        int added = 0;
        for (BlockPos t : stuck) {
            if (added >= SUPPORT_MAX) break;
            BlockPos best = null;
            for (Direction d : Direction.values()) {
                if (d == Direction.UP) continue;   // a block above gives no face to fill from the bottom up
                BlockPos n = t.relative(d);
                if (inSelection(n) || !level.hasChunkAt(n) || !wet(level, n) || protectedAt(n)) continue;
                if (!Placer.hasClickable(level, n)) continue;
                best = n;
                if (d == Direction.DOWN) break;   // under it is best: it is filled from the bottom up anyway
            }
            if (best == null) continue;
            boxes.add(new int[]{best.getX(), best.getY(), best.getZ(), best.getX(), best.getY(), best.getZ()});
            failures.remove(t);
            failures.remove(best);
            added++;
        }
        if (added > 0) badStand.clear();
        LOGGER.info("[Terminator] supports: {} stuck cells, {} supports added (round {})", stuck.size(), added, supportRounds);
        return added;
    }

    private void warnWaterBelow(Level level) {
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int z = b[2]; z <= b[5]; z++) {
                    BlockPos under = new BlockPos(x, b[1] - 1, z);
                    // a cell under the floor that extendBelow took in (or another box holds) is filled, not sealed in
                    // (U1 East Airport, 2026-12-11: this warned right after "filling 4 cells below it too")
                    if (level.hasChunkAt(under) && !inSelection(under) && wet(level, under) && wet(level, under.above())) {
                        Util.warn("fill-below", "There is water right under the bottom of the selection. It stays there, sealed in. "
                                + "Make the selection reach down to the floor of the water if that matters.");
                        return;
                    }
                }
            }
        }
    }

    /** A dry spot to stand on next to the feet (solid below, room for the body, no water), nearest first. */
    private BlockPos asideSpot(Level level, BlockPos feet) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockPos f = feet.offset(dx, dy, dz);
                    if (Util.isSolid(level, f) || Util.isSolid(level, f.above()) || !Util.isSolid(level, f.below())) continue;
                    if (!level.getFluidState(f).isEmpty() || !level.getFluidState(f.above()).isEmpty()) continue;
                    double d = f.distSqr(feet);
                    if (d < bestD) { bestD = d; best = f; }
                }
            }
        }
        return best;
    }

    private static Vec3 eyeAt(BlockPos feet) {
        return new Vec3(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
    }

    /** Wet cell to work on from where the player is now, lowest first, or null. Never the column we dive in. */
    private BlockPos findInReach(Minecraft mc, LocalPlayer p, Level level) {
        Vec3 eye = p.getEyePosition();
        BlockPos base = BlockPos.containing(eye);
        BlockPos feet = p.blockPosition();
        boolean underwater = p.isUnderWater() || state == State.UNDER || state == State.SINK;
        var box = p.getBoundingBox().inflate(0.35, 0, 0.35);
        List<BlockPos> cand = new ArrayList<>();
        for (int dx = -RANGE; dx <= RANGE; dx++) {
            for (int dy = -RANGE - 1; dy <= RANGE; dy++) {
                for (int dz = -RANGE; dz <= RANGE; dz++) {
                    BlockPos pos = base.offset(dx, dy, dz);
                    if (pos.equals(feet) || pos.equals(feet.above())) continue;
                    if (underwater && pos.getY() > feet.getY() - 1 && pos.getX() + 1 > box.minX && pos.getX() < box.maxX
                            && pos.getZ() + 1 > box.minZ && pos.getZ() < box.maxZ) continue;   // never over any column the body touches
                    if (underwater && diveSpot != null && pos.getX() == diveSpot.getX() && pos.getZ() == diveSpot.getZ() && pos.getY() >= diveSpot.getY()) continue;   // the way up stays open
                    if (eye.distanceTo(Vec3.atCenterOf(pos)) > REACH + 0.6) continue;
                    if (fillable(level, pos)) cand.add(pos);
                }
            }
        }
        cand.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(c -> eye.distanceToSqr(Vec3.atCenterOf(c))));
        for (BlockPos pos : cand) {
            if (breakable(level, pos)) {
                if (eye.distanceTo(Vec3.atCenterOf(pos)) <= REACH) return pos;
                continue;
            }
            Placer probe = new Placer();
            probe.start(pos, Placer.Mode.BLOCK);
            if (probe.canReach(mc, p)) return pos;
        }
        return null;
    }

    // ------------------------------------------------------------------ where to go next

    private record Plan(BlockPos target, BlockPos stand, boolean dive) {}

    private static boolean protectedAt(BlockPos c) {
        if (!cfg.protect) return false;
        for (Config.Zone z : cfg.zones) if (z.contains(c)) return true;
        return false;
    }

    /** A dry (or wading) spot from which the cell is in reach, or null. */
    private BlockPos standFor(Level level, BlockPos t) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dy = -1; dy <= 5; dy++) {
                    BlockPos s = t.offset(dx, dy, dz);
                    if (s.equals(t) || s.equals(t.above()) || badStand.contains(s) || !level.hasChunkAt(s)) continue;
                    double d = eyeAt(s).distanceTo(Vec3.atCenterOf(t));
                    if (d > REACH + 0.5 || d >= bestD || !stand(level, s)) continue;
                    // only where a face to click is really visible from there (else it walks there for nothing)
                    if (!breakable(level, t) && !Placer.placeableFrom(level, Minecraft.getInstance().player, eyeAt(s), t)) continue;
                    best = s;
                    bestD = d;
                }
            }
        }
        return best;
    }

    /**
     * A spot on the bottom from which the cell is in reach while diving: solid below, room for the body, not the cell's
     * own column, and open water (or air) straight up to the surface, so the way up can never be blocked.
     */
    private BlockPos diveSpotFor(Level level, BlockPos t) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        boolean bestFloor = false;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -3; dy <= 2; dy++) {
                    if (dx == 0 && dz == 0 && dy < 1) continue;   // its own column only from above (a narrow hole)
                    BlockPos s = t.offset(dx, dy, dz);
                    if (badDive.contains(s) || !level.hasChunkAt(s)) continue;
                    if (!wet(level, s) || !open(level, s.above())) continue;
                    if (level.getBlockState(s).getBlock() instanceof net.minecraft.world.level.block.BubbleColumnBlock) continue;
                    // a floor to stand on is best; without one it hovers there (no floor needed, any depth)
                    boolean floor = Util.isSolid(level, s.below());
                    if (!floor && !wet(level, s.below())) continue;
                    double d = eyeAt(s).distanceTo(Vec3.atCenterOf(t));
                    if (d > REACH + 0.3 || surfaceAbove(level, s) == null) continue;
                    if (!breakable(level, t) && !Placer.placeableFrom(level, Minecraft.getInstance().player, eyeAt(s), t)) continue;
                    if (bestFloor && !floor) continue;
                    if (floor == bestFloor && d >= bestD) continue;
                    best = s;
                    bestD = d;
                    bestFloor = floor;
                }
            }
        }
        return best;
    }

    /** The first air cell straight above (the surface), when the way up is all water; null if something is in the way. */
    static BlockPos surfaceAbove(Level level, BlockPos s) {
        BlockPos.MutableBlockPos m = s.mutable();
        for (int i = 0; i < 40; i++) {
            m.move(Direction.UP);
            BlockState st = level.getBlockState(m);
            if (!st.getCollisionShape(level, m).isEmpty()) return null;
            if (st.getBlock() instanceof net.minecraft.world.level.block.BubbleColumnBlock) return null;   // pushes up (or drags down): no diving there
            if (st.getFluidState().isEmpty()) {
                BlockPos surface = m.immutable();
                BlockPos head = surface.above();
                BlockState hs = level.getBlockState(head);
                if (!hs.getCollisionShape(level, head).isEmpty() || !hs.getFluidState().isEmpty()) return null;
                LocalPlayer p = Minecraft.getInstance().player;
                if (p != null && (int) Math.floor(p.getY()) > surface.getY()) {
                    int top = (int) Math.floor(p.getY()) + 1;
                    for (int y = surface.getY() + 1; y <= top; y++) {
                        BlockPos c = new BlockPos(surface.getX(), y, surface.getZ());
                        if (!level.getBlockState(c).getCollisionShape(level, c).isEmpty()) return null;
                    }
                }
                // Reject a shallow submerged air pocket under a water-covered roof (even if player is below/null)
                boolean sawSolid = false;
                for (int j = 2; j <= 16; j++) {
                    BlockPos c = surface.above(j);
                    BlockState cs = level.getBlockState(c);
                    if (!cs.getFluidState().isEmpty()) {
                        if (sawSolid || j <= 4) return null;
                    }
                    if (!cs.getCollisionShape(level, c).isEmpty()) {
                        if (j <= 4) sawSolid = true;
                        else break;
                    }
                }
                return surface;
            }
        }
        return null;
    }

    /** The nearest cell of the whole selection that can be filled from somewhere: a dry stand first, else a dive spot. */
    private Plan plan(LocalPlayer p, Level level) {
        BlockPos me = p.blockPosition();
        List<BlockPos> cand = new ArrayList<>();
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int z = b[2]; z <= b[5]; z++) {
                    for (int y = b[1]; y <= b[4]; y++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!level.hasChunkAt(pos)) break;
                        if (!wet(level, pos)) continue;
                        // Three failed walk attempts mean dry stands exist geometrically but aren't reachable.
                        // Keep the cell eligible here so the dive planner can take over instead of discarding it.
                        if (fillableIgnoringFailures(level, pos)) cand.add(pos);
                    }
                }
            }
        }
        cand.sort(Comparator.comparingDouble(c -> c.distSqr(me) + c.getY() * 0.0));
        int tried = 0;
        long deadline = System.nanoTime() + 60_000_000L;   // at most ~60 ms per decision, however many cells
        Plan dive = null;
        for (BlockPos t : cand) {
            if (++tried > 80 && (System.nanoTime() > deadline || dive != null)) break;
            if (failures.getOrDefault(t, 0) >= 3) {
                if (cfg.dive && !falling && failures.get(t) < 6) {
                    BlockPos d = diveSpotFor(level, t);
                    if (d != null) return new Plan(t, d, true);
                }
                continue;
            }
            BlockPos s = standFor(level, t);
            if (s != null) return new Plan(t, s, false);
            if (dive == null && cfg.dive && !falling) {
                BlockPos d = diveSpotFor(level, t);
                if (d != null) dive = new Plan(t, d, true);
            }
        }
        return dive;
    }

    /** A dry spot at the water's edge near the dive spot, preferring the player's side of the lake. */
    private BlockPos shoreNear(Level level, BlockPos spot, BlockPos surface, BlockPos me) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -16; dx <= 16; dx++) {
            for (int dz = -16; dz <= 16; dz++) {
                for (int dy = -2; dy <= 3; dy++) {
                    BlockPos c = surface.offset(dx, dy - 1, dz);
                    if (badStand.contains(c) || !level.hasChunkAt(c)) continue;
                    double d = c.distSqr(surface) + 0.25 * c.distSqr(me);
                    if (d >= bestD || !stand(level, c)) continue;
                    if (!touchesWater(level, c)) continue;
                    best = c;
                    bestD = d;
                }
            }
        }
        return best;
    }

    private static boolean touchesWater(Level level, BlockPos c) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (wet(level, c.relative(d)) || wet(level, c.relative(d).below())) return true;
        }
        return false;
    }

    private int materialCount(LocalPlayer p) {
        if (preferred != null) {
            int n = 0;
            for (int i = 0; i < 36; i++) if (p.getInventory().getItem(i).is(preferred)) n += p.getInventory().getItem(i).getCount();
            return n;
        }
        return Util.countThrowaway(p);
    }

    // ------------------------------------------------------------------ doing it

    @Override
    boolean active() {
        if (working && Minecraft.getInstance().player == null) cancel();
        return working;
    }

    private void stepInternal() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (!working || p == null || mc.level == null || mc.gameMode == null) return;
        Level level = mc.level;

        if (materialCount(p) == 0) {
            ranOut = true;
            finish(level, "I ran out of blocks to fill with.");
            return;
        }
        // under water without a plan (after an interruption, or a dive that went wrong): come up first
        if (p.isUnderWater() && state != State.SINK && state != State.UNDER && state != State.PILLAR && state != State.RISE) {
            if (state == State.WALK) {
                EngineSelector.current().cancel();
                if (goal != null) {
                    markBadStand(goal);
                    goal = null;
                }
                if (diveSpot != null) {
                    markBadDive(diveSpot);
                    diveSpot = null;
                }
                giveBackBreak();
            }
            setState(State.RISE);
            stateTicks = 0;
        }
        if (p.isUnderWater() && p.getAirSupply() < AIR_LOW && state != State.RISE) {
            abortWork(mc);
            setState(State.RISE);
            stateTicks = 0;
        }

        if (state == State.UNDER && ++stateTicks > DIVE_TIMEOUT) {
            abortWork(mc);
            markBadDive(diveSpot);
            setState(State.RISE);
            stateTicks = 0;
            return;
        }

        // a block next to sealed-in water is being opened, the water filled through the hole, the hole closed
        if (openPhase != OpenPhase.NONE) {
            if (p.isUnderWater() || state != State.WORK && state != State.WALK) endOpening(level, "the way there went under water");
            else {
                tickOpening(mc, p, level);
                return;
            }
        }

        // one placement (or a plant to break) in progress
        boolean busyWithCell = workOnCell(mc, p, level);
        if (busyWithCell) return;

        if (tickCount - lastHeartbeatTick >= 100) {
            lastHeartbeatTick = tickCount;
            EngineStatus engStatus = EngineSelector.current().status();
            LOGGER.info("[Terminator] heartbeat: state={} pos={} goal={} diveSpot={} engineStatus={} placed={} fruitless={}",
                    state, p.blockPosition().toShortString(),
                    (goal == null ? "none" : goal.toShortString()),
                    (diveSpot == null ? "none" : diveSpot.toShortString()),
                    engStatus, placed, fruitless);
        }

        switch (state) {
            case RISE -> { rise(p, level); return; }
            case SWIM -> { swim(mc, p, level); return; }
            case SINK -> { sink(mc, p, level); return; }
            case PILLAR -> { pillar(mc, p, level); return; }
            case UNDER -> {
                if (stateTicks > DIVE_TIMEOUT) { markBadDive(diveSpot); setState(State.RISE); stateTicks = 0; return; }
                holdPosition(p);
                BlockPos t = findInReach(mc, p, level);
                if (t != null) { begin(mc, p, level, t); return; }
                BlockPos feet = p.blockPosition();
                if (!falling && p.getAirSupply() >= AIR_LOW && surfaceAbove(level, feet) != null
                        && (fillable(level, feet.below()) || fillable(level, feet) || fillable(level, feet.above()))) {
                    setState(State.PILLAR);
                    stateTicks = 0;
                    hold(false, true, false);
                    return;
                }
                if (placed == placedAtDive && diveSpot != null) markBadDive(diveSpot);
                setState(State.RISE);
                stateTicks = 0;
                return;
            }
            default -> { }
        }
        if (sneakHold && state != State.WALK) hold(false, false, true);
        else releaseKeys();

        // from where we stand (not while climbing out of a hole: a cell in reach from down there would cancel the
        // climb after one block, and the bot would place one block, get shut in again and start over)
        BlockPos target = escapeWalk ? null : findInReach(mc, p, level);
        if (target != null) { begin(mc, p, level, target); return; }

        // walking to a stand already
        if (state == State.WALK && goal != null) {
            boolean nudgedOut = false;
            if (nudgeTicks > 0) {
                if (nudgeTicks++ <= NUDGE_TICKS) { nudge(p); return; }
                nudgeTicks = 0;
                sneakHold = false;
                nudgedOut = true;
                LOGGER.info("[Terminator] edging up did not bring {} into reach", walkTarget == null ? "none" : walkTarget.toShortString());
            }
            EngineStatus engStatus = EngineSelector.current().status();
            boolean inLiquid = p.isInWater() || p.isUnderWater();
            boolean needExactDry = inLiquid && !wet(level, goal);
            boolean arrived = nudgedOut || needExactDry
                    ? (p.blockPosition().equals(goal) || (!inLiquid && engStatus == EngineStatus.DONE))
                    : (triedExact
                        ? (p.blockPosition().equals(goal) || engStatus == EngineStatus.DONE)
                        : (p.blockPosition().distSqr(goal) <= 2 || engStatus == EngineStatus.DONE));
            boolean engFailed = engStatus == EngineStatus.FAILED;
            double dist = Math.sqrt(p.blockPosition().distSqr(goal));
            if (dist < bestGoalDist - 1) { bestGoalDist = dist; noProgress = 0; }
            else noProgress++;

            if (arrived && diveSpot != null) {
                EngineSelector.current().cancel();
                setState(State.SWIM);
                stateTicks = 0;
                stuckTicks = 0;
                lastDist = Double.MAX_VALUE;
                return;
            }
            // at the stand, but the real eye is short of the one the stand was judged from (it stops at the cell's
            // edge): edge up towards the cell, sneaking so it cannot fall in (U1 East Airport, 2026-12-11: a 1x1 hole
            // in the pit floor, "0 cells filled" in 2 s, three arrivals in a row counted as failures of the cell)
            if (arrived && !nudgedOut && triedExact && diveSpot == null && walkTarget != null && !escapeWalk && !p.isInWater()) {
                EngineSelector.current().cancel();
                nudgeTicks = 1;
                sneakHold = true;
                LOGGER.info("[Terminator] at {} but {} is not in reach from the eye: edging towards it",
                        p.blockPosition().toShortString(), walkTarget.toShortString());
                nudge(p);
                return;
            }
            if (!arrived && (engFailed || noProgress > 20 * 15) && !triedNear) {
                triedNear = true;
                noProgress = 0;
                LOGGER.info("[Terminator] WALK retry triedNear: goal={} engStatus={}", goal.toShortString(), engStatus);
                EngineSelector.current().goTo(GoalSpec.near(goal, 1));
                return;
            }
            if ((engFailed || arrived || noProgress > 20 * 15) && !triedExact && !nudgedOut) {
                triedExact = true;
                triedNear = true;
                noProgress = 0;
                LOGGER.info("[Terminator] WALK retry triedExact: goal={} engStatus={}", goal.toShortString(), engStatus);
                EngineSelector.current().goTo(GoalSpec.exact(goal));
                return;
            }
            if (!arrived && !engFailed && noProgress <= 20 * 15 && ++walkTicks <= WALK_TIMEOUT * 6) return;
            // shut in by its own fill: the one way out is up, so this walk may place (only if placing was allowed
            // before the fill switched it off)
            if (!arrived && engFailed && !escapeWalk && Boolean.TRUE.equals(placeBefore) && diveSpot == null
                    && boxedIn(level, p) && materialCount(p) > 1) {
                escapeWalk = true;
                RegionRules.setOwnPlace(true);
                noProgress = 0;
                walkTicks = 0;
                LOGGER.info("[Terminator] boxed in at {}: climbing out to {} with placing allowed",
                        p.blockPosition().toShortString(), goal.toShortString());
                EngineSelector.current().goTo(GoalSpec.near(goal, 1));
                return;
            }
            // standing in a wet cell of the pit with every way out filled or flooded (a corner at the bottom): no
            // stand can be walked to, but the cell itself can go, by swimming up and placing under the feet
            BlockPos feetNow = p.blockPosition();
            if (!arrived && engFailed && !escapeWalk && diveSpot == null && p.isInWater() && ownCellPillars < 4
                    && fillable(level, feetNow) && surfaceAbove(level, feetNow) != null && materialCount(p) > 0) {
                ownCellPillars++;
                EngineSelector.current().cancel();
                goal = null;
                LOGGER.info("[Terminator] no way out of {}: swimming up and filling the cell itself", feetNow.toShortString());
                setState(State.PILLAR);
                stateTicks = 0;
                hold(false, true, false);
                return;
            }
            endEscape();
            EngineSelector.current().cancel();
            markBadStand(goal);
            if (!arrived && diveSpot != null) {
                for (Direction d : Direction.Plane.HORIZONTAL) markBadStand(goal.relative(d));
                markBadDive(diveSpot);
                diveSpot = null;
            }
            if (walkTarget != null) failures.merge(walkTarget, arrived ? 1 : 3, Integer::sum);
            goal = null;
        }

        if (++fruitless > MAX_FRUITLESS) { finish(level, null); return; }
        Plan plan = plan(p, level);
        if (plan == null) {
            LOGGER.info("[Terminator] plan: none found");
            // the last wet cell may be the one we stand in: nothing goes where the body is, so step out of it first
            BlockPos feet = p.blockPosition();
            boolean inWetCell = (inSelection(feet) && wet(level, feet)) || (inSelection(feet.above()) && wet(level, feet.above()));
            if (inWetCell && stepAside < 3) {
                BlockPos aside = asideSpot(level, feet);
                if (aside != null) {
                    stepAside++;
                    startWalk(level, aside);
                    return;
                }
            }
            if (supportRounds < SUPPORT_ROUNDS) {
                supportRounds++;
                int added = addSupports(level);
                if (added > 0) {
                    fruitless = 0;
                    Util.msg("The last water cells have nothing to build against from where I can stand: filling "
                            + added + " water cell" + (added == 1 ? "" : "s") + " right outside the selection first, to place against.");
                    return;
                }
            }
            if (openings < MAX_OPENINGS && !falling && openWalkFails < MAX_OPEN_WALK_FAILS) {
                Opening o = planOpening(p, level);
                if (o != null) {
                    startOpening(level, p, o);
                    return;
                }
            }
            finish(level, null);
            return;
        }
        LOGGER.info("[Terminator] plan selected: dive={} target={} stand={}",
                plan.dive, plan.target.toShortString(), plan.stand.toShortString());
        walkTicks = 0;
        sneakHold = false;
        if (!plan.dive) {
            diveSpot = null;
            walkTarget = plan.target;
            startWalk(level, plan.stand);
            if (p.blockPosition().distSqr(goal) > 64 * 64) Util.msg("Walking to the next part (" + goal.toShortString() + ").");
            return;
        }
        diveSpot = plan.stand;
        diveTarget = plan.target;
        walkTarget = plan.target;
        BlockPos surface = surfaceAbove(level, diveSpot);
        if (p.isInWater() && !p.isUnderWater() && surface != null && p.blockPosition().distSqr(surface) <= 64 * 64) {
            setState(State.SWIM);
            stateTicks = 0;
            stuckTicks = 0;
            lastDist = Double.MAX_VALUE;
            return;
        }
        BlockPos shore = surface == null ? null : shoreNear(level, diveSpot, surface, p.blockPosition());
        if (shore == null) {
            markBadDive(diveSpot);
            diveSpot = null;
            return;
        }
        startWalk(level, shore);
        Util.msg("Too deep to reach from the shore: diving at " + diveSpot.toShortString() + ".");
    }

    /** Places / breaks the current cell; false when nothing is in progress. */
    private boolean workOnCell(Minecraft mc, LocalPlayer p, Level level) {
        if (breaking != null) {
            if (!breakable(level, breaking) || ++breakTicks > BREAK_TIMEOUT) {
                if (breakTicks > BREAK_TIMEOUT) failures.merge(breaking, 1, Integer::sum);
                BodyController.INSTANCE.stopBreaking(mc);
                breaking = null;
                return false;
            }
            BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
            holdPosition(p);
            if (Util.aimAt(p, Vec3.atCenterOf(breaking))) {
                BodyController.INSTANCE.breakBlockTick(mc, breaking);
            }
            return true;
        }
        if (current == null) return false;
        if (!wet(level, current) && !falling) {
            done();
            return false;
        }
        BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
        Placer.Status st = placer.tick(mc, p);
        if (falling && materialCount(p) < countBefore) {
            placed += countBefore - materialCount(p);
            fruitless = 0;
            current = null;
            return false;
        }
        if (st == Placer.Status.DONE) {
            done();
            return false;
        }
        if (st == Placer.Status.FAILED || (++targetTicks > TARGET_TIMEOUT && !placer.canReach(mc, p)) || targetTicks > TARGET_TIMEOUT * 2) {
            failures.merge(current, 1, Integer::sum);
            current = null;
            return false;
        }
        holdPosition(p);
        return true;
    }

    private void done() {
        placed++;
        fruitless = 0;
        current = null;
    }

    private void begin(Minecraft mc, LocalPlayer p, Level level, BlockPos t) {
        endEscape();
        nudgeTicks = 0;   // in reach now (sneaking, if it edged up: holdPosition keeps that while placing)
        if (state == State.WALK) {
            EngineSelector.current().cancel();
            setState(State.WORK);
        }
        goal = null;
        if (breakable(level, t)) {
            breaking = t;
            breakTicks = 0;
            return;
        }
        placer.start(t, Placer.Mode.BLOCK);
        current = t;
        targetTicks = 0;
        countBefore = materialCount(p);
    }

    private void abortWork(Minecraft mc) {
        current = null;
        if (breaking != null) BodyController.INSTANCE.stopBreaking(mc);
        breaking = null;
    }

    /** Under water: stay put (sneak keeps it on the bottom), or swim straight up while pillaring. */
    private void holdPosition(LocalPlayer p) {
        if (state == State.PILLAR) {
            hold(false, true, false);
            return;
        }
        if (state != State.UNDER || diveSpot == null) {
            if (sneakHold) hold(false, false, true);   // edged up to a hole: sneaking keeps it from falling in
            else releaseKeys();
            return;
        }
        // stay over the spot: sneak sinks, jump rises; do not touch yaw while Placer/breaking is aiming
        double dx = (diveSpot.getX() + 0.5) - p.getX();
        double dz = (diveSpot.getZ() + 0.5) - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        boolean forward = false;
        if (current == null && breaking == null && dist > 0.4) {
            face(p, diveSpot.getX() + 0.5, diveSpot.getZ() + 0.5);
            forward = aligned;
        }
        boolean floor = Util.isSolid(Minecraft.getInstance().level, diveSpot.below());
        double y = p.getY(), want = diveSpot.getY();
        boolean up = !floor && y < want - 0.15;
        boolean down = floor || y > want + 0.25;
        hold(forward, up, down && !up);
    }

    /** One tick of edging up to the cell the walk was for: turned towards it, sneaking forward (sneak stops at the edge). */
    private void nudge(LocalPlayer p) {
        if (walkTarget == null) { hold(false, false, true); return; }
        double dist = face(p, walkTarget.getX() + 0.5, walkTarget.getZ() + 0.5);
        hold(dist > 0.15 && aligned, false, true);
    }

    // ------------------------------------------------------------------ sealed-in water

    /**
     * Water no face can be seen of from anywhere, as the dig left it sealed in the wall or floor of the pit (U1 East
     * Airport, 2026-12-11: pockets of 1 to 9 cells ended "0 cells filled" with the bot standing next to them): a solid
     * block of the selection on its side or on top of it (never under it, never in a protected zone, never one that
     * would let other water in) is broken from a stand that sees it and that, with the block gone, sees a face to place
     * against in the wet cell. Then the cell is filled through the hole and the hole closed again.
     */
    private Opening planOpening(LocalPlayer p, Level level) {
        BlockPos me = p.blockPosition();
        List<BlockPos> cand = new ArrayList<>();
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int z = b[2]; z <= b[5]; z++) {
                    for (int y = b[1]; y <= b[4]; y++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!level.hasChunkAt(pos)) break;
                        if (!wet(level, pos) || openTried.contains(pos) || failures.getOrDefault(pos, 0) >= 3) continue;
                        // a cell with no water under it, or the top of a column of water (filled bottom-up through
                        // the block over it: U1 East Airport, 2026-12-11, water under the pit's rim and floor)
                        if (columnBelowDry(level, pos) || !wet(level, pos.above())) cand.add(pos);
                    }
                }
            }
        }
        cand.sort(Comparator.comparingDouble(c -> c.distSqr(me)));
        long deadline = System.nanoTime() + 80_000_000L;
        int tried = 0;
        for (BlockPos w : cand) {
            if (++tried > 64 || System.nanoTime() > deadline) break;
            boolean column = !columnBelowDry(level, w);
            List<BlockPos> cells = column ? columnUnder(level, w) : List.of(w);
            if (cells == null) continue;
            for (Direction d : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                if (column && d != Direction.UP) break;   // only from above can a whole column be filled
                BlockPos hole = w.relative(d);
                if (!openable(level, hole, w)) continue;
                BlockPos s = standToOpen(level, p, cells.get(0), hole);
                if (s != null) return new Opening(w, hole, s, cells);
            }
        }
        return null;
    }

    /**
     * The wet cells of the selection from {@code top} straight down, bottom first, or null when water goes on under the
     * last of them (filling would seal it in).
     */
    private List<BlockPos> columnUnder(Level level, BlockPos top) {
        List<BlockPos> run = new ArrayList<>();
        BlockPos c = top;
        while (run.size() < FILL_BELOW_MAX + 64 && inSelection(c) && wet(level, c)) {
            run.add(c);
            c = c.below();
        }
        if (run.isEmpty() || wet(level, c)) return null;
        java.util.Collections.reverse(run);
        return run;
    }

    /** A block of the selection that may be broken to get at the wet cell {@code w} beside it. */
    private boolean openable(Level level, BlockPos hole, BlockPos w) {
        if (!inSelection(hole) || protectedAt(hole) || !level.hasChunkAt(hole) || !Util.isSolid(level, hole)) return false;
        BlockState s = level.getBlockState(hole);
        float hard = s.getDestroySpeed(level, hole);
        if (hard < 0 || hard > 5f || level.getBlockEntity(hole) != null) return false;
        if (s.getBlock() instanceof FallingBlock || level.getBlockState(hole.above()).getBlock() instanceof FallingBlock) return false;
        for (Direction d : Direction.values()) {   // no other water may run in through the hole
            BlockPos n = hole.relative(d);
            if (!n.equals(w) && !level.getFluidState(n).isEmpty()) return false;
        }
        return true;
    }

    /** A dry stand from which the hole can be broken and, once it is gone, a block put into the wet cell. */
    private BlockPos standToOpen(Level level, LocalPlayer p, BlockPos w, BlockPos hole) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dy = -2; dy <= 4; dy++) {
                    BlockPos s = hole.offset(dx, dy, dz);
                    if (badStand.contains(s) || !level.hasChunkAt(s)) continue;
                    if (s.equals(hole) || s.above().equals(hole) || s.below().equals(hole) || s.equals(w) || s.above().equals(w)) continue;
                    if (wet(level, s)) continue;   // the water let out would run around the feet
                    double d = eyeAt(s).distanceTo(Vec3.atCenterOf(hole));
                    if (d > REACH || d >= bestD || !stand(level, s)) continue;
                    if (!Placer.breakableFrom(level, p, eyeAt(s), hole)) continue;
                    if (!Placer.placeableFrom(level, p, eyeAt(s), w, hole)) continue;
                    best = s;
                    bestD = d;
                }
            }
        }
        return best;
    }

    private void startOpening(Level level, LocalPlayer p, Opening o) {
        openings++;
        openWet = o.wet();
        openHole = o.hole();
        openStand = o.stand();
        openCells.clear();
        openCells.addAll(o.cells());
        openCur = null;
        openCenterTicks = 0;
        openTicks = 0;
        openPhase = OpenPhase.WALK;
        fruitless = 0;
        diveSpot = null;
        goal = null;
        walkTarget = null;
        nudgeTicks = 0;
        sneakHold = false;
        releaseKeys();
        setState(State.WORK);
        LOGGER.info("[Terminator] opening: wet={} hole={} stand={} cells={}", openWet.toShortString(), openHole.toShortString(),
                openStand.toShortString(), openCells.size());
        if (openAnnounced.add(openWet)) {
            Util.msg("Water shut in at " + openWet.toShortString() + (openCells.size() > 1 ? " (" + openCells.size() + " cells deep)" : "")
                    + " with nothing to place against: opening " + openHole.toShortString() + " to fill it through, then closing it again.");
        }
        if (!p.blockPosition().equals(openStand)) {
            openWalkStart(level);
            EngineSelector.current().goTo(GoalSpec.exact(openStand));
        }
    }

    /**
     * The stand may be cut off (an air bubble in the ground, a ledge high on the pit wall: U1 East Airport, 2026-12-11,
     * "could not walk there" every time): the walk to it may dig and pillar, as far as the player allows that, but never
     * break a block touching water near the pocket (nor the block to open), so nothing runs out on the way.
     */
    private void openWalkStart(Level level) {
        openWalkDone();
        var engine = EngineSelector.current();
        engine.setNoBreakArea(OPEN_NO_BREAK, waterGuard(level, openHole));
        if (Boolean.TRUE.equals(breakBefore)) openBreakBefore = RegionRules.setOwnBreak(true);
        if (Boolean.TRUE.equals(placeBefore) && !escapeWalk) openPlaceBefore = RegionRules.setOwnPlace(true);
    }

    /** Gives the engine back what {@link #openWalkStart} changed. */
    private void openWalkDone() {
        var engine = EngineSelector.current();
        engine.setNoBreakArea(OPEN_NO_BREAK, null);
        if (openBreakBefore != null) {
            RegionRules.setOwnBreak(openBreakBefore);
            openBreakBefore = null;
        }
        if (openPlaceBefore != null) {
            RegionRules.setOwnPlace(openPlaceBefore);
            openPlaceBefore = null;
        }
    }

    /** Every dry block touching water within 8 blocks of the hole, and the hole itself, as one-block boxes. */
    private static List<dev.midtown.api.Area> waterGuard(Level level, BlockPos hole) {
        Set<BlockPos> out = new HashSet<>();
        out.add(hole);
        for (BlockPos q : BlockPos.betweenClosed(hole.offset(-8, -8, -8), hole.offset(8, 8, 8))) {
            if (!level.hasChunkAt(q) || level.getFluidState(q).isEmpty()) continue;
            for (Direction d : Direction.values()) {
                BlockPos n = q.relative(d);
                if (level.getFluidState(n).isEmpty()) out.add(n.immutable());
            }
        }
        List<dev.midtown.api.Area> boxes = new ArrayList<>();
        for (BlockPos c : out) boxes.add(dev.midtown.api.Area.of(c.getX(), c.getY(), c.getZ(), c.getX(), c.getY(), c.getZ()));
        return boxes;
    }

    private void tickOpening(Minecraft mc, LocalPlayer p, Level level) {
        openTicks++;
        switch (openPhase) {
            case WALK -> {
                EngineStatus st = EngineSelector.current().status();
                if (p.blockPosition().equals(openStand) || st == EngineStatus.DONE) {
                    EngineSelector.current().cancel();
                    openWalkDone();
                    if (openCenterTicks == 0) releaseKeys();
                    Vec3 eye = p.getEyePosition();
                    if (!Placer.breakableFrom(level, p, eye, openHole) || !Placer.placeableFrom(level, p, eye, openCells.get(0), openHole)) {
                        // the stand was judged from its middle: step there first, sneaking (it may be a ledge)
                        double cx = openStand.getX() + 0.5 - p.getX(), cz = openStand.getZ() + 0.5 - p.getZ();
                        if (p.blockPosition().equals(openStand) && cx * cx + cz * cz > 0.15 * 0.15 && ++openCenterTicks <= 30) {
                            double dist = face(p, openStand.getX() + 0.5, openStand.getZ() + 0.5);
                            hold(dist > 0.1 && aligned, false, true);
                            return;
                        }
                        endOpening(level, p.blockPosition().equals(openStand) ? "it cannot be reached from the stand " + openStand.toShortString()
                                : "the walk ended at " + p.blockPosition().toShortString() + ", not at " + openStand.toShortString());
                        return;
                    }
                    releaseKeys();
                    opener.start(openHole, Placer.Mode.BREAK);
                    openPhase = OpenPhase.BREAK;
                    openTicks = 0;
                    return;
                }
                if (st == EngineStatus.FAILED || openTicks > WALK_TIMEOUT) {
                    endOpening(level, "no way to the stand " + openStand.toShortString() + (st == EngineStatus.FAILED ? "" : " in time"));
                }
            }
            case BREAK -> {
                if (!Util.isSolid(level, openHole)) {
                    mc.gameMode.stopDestroyBlock();
                    openCur = null;
                    openPhase = OpenPhase.FILL;
                    openTicks = 0;
                    return;
                }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                Placer.Status s = opener.tick(mc, p);
                if (s == Placer.Status.FAILED || openTicks > 20 * 20) {
                    mc.gameMode.stopDestroyBlock();
                    openTried.add(openWet);
                    endOpening(level, "could not break it: " + opener.failure());
                }
            }
            case FILL -> {
                if (openCur != null && !wet(level, openCur)) {
                    placed++;
                    fruitless = 0;
                    openCur = null;
                }
                if (openCur == null) {   // the next cell through the hole, bottom first
                    for (BlockPos c : openCells) if (wet(level, c)) { openCur = c; break; }
                    if (openCur == null) { startClose(); return; }
                    placer.start(openCur, Placer.Mode.BLOCK);
                    openTicks = 0;
                    return;
                }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                Placer.Status s = placer.tick(mc, p);
                if (s == Placer.Status.FAILED || openTicks > 20 * 8) {
                    openTried.add(openWet);
                    failures.merge(openCur, 1, Integer::sum);
                    LOGGER.info("[Terminator] opening: could not fill {} ({})", openCur.toShortString(), placer.failure());
                    Util.msg("Could not fill " + openCur.toShortString() + " through " + openHole.toShortString() + ": " + placer.failure()
                            + ". Closing it again.");
                    startClose();
                }
            }
            case CLOSE -> {
                if (Util.isSolid(level, openHole)) { openPhase = OpenPhase.SETTLE; openTicks = 0; return; }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                Placer.Status s = placer.tick(mc, p);
                if (s == Placer.Status.FAILED || openTicks > 20 * 8) {
                    leftOpen.add(openHole);
                    LOGGER.info("[Terminator] opening: could not close {} ({})", openHole.toShortString(), placer.failure());
                    openPhase = OpenPhase.SETTLE;
                    openTicks = 0;
                }
            }
            case SETTLE -> {
                // water that ran out of the hole for a moment dries up; until then it would look like cells to fill
                releaseKeys();
                if (openTicks % 5 == 0 && (openTicks > 20 * 5 || !flowingNear(level, openHole))) endOpening(level, null);
            }
            default -> endOpening(level, null);
        }
    }

    private void startClose() {
        placer.start(openHole, Placer.Mode.BLOCK);
        openPhase = OpenPhase.CLOSE;
        openTicks = 0;
    }

    private void endOpening(Level level, String why) {
        openWalkDone();
        if (why != null) {
            LOGGER.info("[Terminator] opening of {} for {} given up: {}", openHole.toShortString(), openWet.toShortString(), why);
            Util.msg("Could not open " + openHole.toShortString() + " for the water shut in at " + openWet.toShortString() + ": " + why + ".");
        }
        if (openPhase.ordinal() > OpenPhase.BREAK.ordinal() && openPhase != OpenPhase.SETTLE
                && openHole != null && !Util.isSolid(level, openHole) && !leftOpen.contains(openHole)) leftOpen.add(openHole);
        if (why != null && openPhase == OpenPhase.WALK) {
            // the stand only: another may do; but a fill does not walk in vain again and again
            markBadStand(openStand);
            if (++openWalkFails >= MAX_OPEN_WALK_FAILS) {
                LOGGER.info("[Terminator] opening: {} walks to a stand failed, no more openings", openWalkFails);
            }
        } else if (why != null) {
            openTried.add(openWet);
        }
        openPhase = OpenPhase.NONE;
        openCur = null;
        EngineSelector.current().cancel();
        releaseKeys();
    }

    /** Flowing (not source) water within a few blocks of the cell. */
    private static boolean flowingNear(Level level, BlockPos c) {
        for (BlockPos q : BlockPos.betweenClosed(c.offset(-7, -3, -7), c.offset(7, 1, 7))) {
            var f = level.getFluidState(q);
            if (!f.isEmpty() && f.is(FluidTags.WATER) && !f.isSource()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ diving

    /** Turns towards a point (yaw only) and says how far away it is, horizontally. */
    private static double face(LocalPlayer p, double x, double z) {
        double dx = x - p.getX(), dz = z - p.getZ();
        float yaw = BodyController.yawTo(dx, dz);
        float d = Mth.wrapDegrees(yaw - p.getYRot());
        BodyController.INSTANCE.aimYawSmooth(p, yaw, 45f);
        double dist = Math.sqrt(dx * dx + dz * dz);
        aligned = Math.abs(d) < 30 || dist >= 2.0;   // close by: turn first, then walk (else it circles the spot)
        return dist;
    }

    private static boolean aligned = true;

    /** At the surface, towards the water above the dive spot. */
    private void swim(Minecraft mc, LocalPlayer p, Level level) {
        if (diveSpot == null) { setState(State.WORK); releaseKeys(); return; }
        p.setSprinting(false);
        double dist = face(p, diveSpot.getX() + 0.5, diveSpot.getZ() + 0.5);
        if (dist < 0.2) {
            setState(State.SINK);
            stateTicks = 0;
            hold(false, false, false);
            return;
        }
        if (dist < lastDist - 0.05) { lastDist = dist; stuckTicks = 0; }
        else if (++stuckTicks > SWIM_STUCK) {   // something in the way
            markBadDive(diveSpot);
            diveSpot = null;
            setState(State.WORK);
            releaseKeys();
            return;
        }
        hold(dist > 0.2 && aligned, true, false);
    }

    /** Straight down to the spot on the bottom. */
    private double sinkBestY;
    private int sinkStill;

    private void sink(Minecraft mc, LocalPlayer p, Level level) {
        if (stateTicks == 0) { sinkBestY = p.getY(); sinkStill = 0; }
        if (++stateTicks > 20 * 12 || !wet(level, diveSpot) || !open(level, diveSpot.above())) {   // could not get down, or it changed
            markBadDive(diveSpot);
            setState(State.RISE);
            stateTicks = 0;
            return;
        }
        p.setSprinting(false);
        double dist = face(p, diveSpot.getX() + 0.5, diveSpot.getZ() + 0.5);
        boolean floor = Util.isSolid(level, diveSpot.below());
        boolean down = floor ? p.getY() < diveSpot.getY() + 0.2 && (p.onGround() || p.getDeltaMovement().y > -0.01)
                : p.getY() < diveSpot.getY() + 0.25;   // hovering: deep enough is enough
        if (!down && p.isUnderWater()) {   // something in reach on the way down: start right away
            BlockPos t = findInReach(mc, p, level);
            if (t != null) down = true;
        }
        if (down) {
            placedAtDive = placed;
            setState(State.UNDER);
            stateTicks = 0;
            hold(false, false, !floor || p.getY() > diveSpot.getY() + 0.2);
            return;
        }
        // not getting deeper (a ledge, something pushing up): another spot
        if (p.getY() < sinkBestY - 0.1) { sinkBestY = p.getY(); sinkStill = 0; }
        else if (++sinkStill > 60) {
            LOGGER.info("[Terminator] sink stalled: pos=({}, {}, {}) dist={} onGround={} inWater={} swimming={} feet={} diveSpot={}",
                    String.format("%.2f", p.getX()), String.format("%.2f", p.getY()), String.format("%.2f", p.getZ()),
                    String.format("%.2f", dist), p.onGround(), p.isInWater(), p.isSwimming(),
                    level.getBlockState(p.blockPosition()).getBlock().getName().getString(), diveSpot.toShortString());
            markBadDive(diveSpot);
            setState(State.RISE);
            stateTicks = 0;
            return;
        }
        // over the middle of the hole first; sneaking before centered would sink onto a submerged rim
        boolean centered = dist < 0.15;
        hold(!centered && aligned, false, centered && !p.onGround());
    }

    /** Swims straight up a column while placing blocks underneath, filling a 1x1 shaft or final column in one trip. */
    private void pillar(Minecraft mc, LocalPlayer p, Level level) {
        BlockPos feet = p.blockPosition();
        if (!p.isInWater()) {
            setState(State.WORK);
            diveSpot = null;
            releaseKeys();
            return;
        }
        if (p.getAirSupply() < AIR_LOW || ++stateTicks > DIVE_TIMEOUT || surfaceAbove(level, feet) == null) {
            setState(State.RISE);
            stateTicks = 0;
            return;
        }
        boolean anyFillable = fillable(level, feet.below()) || fillable(level, feet) || fillable(level, feet.above());
        if (!anyFillable) {
            setState(State.RISE);
            stateTicks = 0;
            return;
        }
        hold(false, true, false);
        BlockPos below = feet.below();
        if (p.getY() >= feet.getY() && fillable(level, below)) {
            begin(mc, p, level, below);
        }
    }

    /** Up to the surface for air (and to go on from there): into a column with open water above, digging if need be. */
    private void rise(LocalPlayer p, Level level) {
        Minecraft mc = Minecraft.getInstance();
        abortWork(mc);
        if (!p.isUnderWater() && (!p.isInWater() || ++stateTicks > 10)) {
            setState(State.WORK);
            diveSpot = null;
            releaseKeys();
            return;
        }
        if (++stateTicks > 20 * 30) {   // cannot get up at all: let go, the player must help
            releaseKeys();
            finish(level, "Could not come up from the water.");
            return;
        }
        BlockPos feet = p.blockPosition();
        BlockPos open = surfaceAbove(level, feet) != null ? feet : null;
        if (open == null) {   // something above: the nearest column next to us that is open to the surface
            double best = Double.MAX_VALUE;
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        BlockPos c = feet.offset(dx, dy, dz);
                        double d = c.distSqr(feet);
                        if (d >= best || !open(level, c) || !open(level, c.above()) || surfaceAbove(level, c) == null) continue;
                        best = d;
                        open = c;
                    }
                }
            }
        }
        if (open != null) {
            double dx = (open.getX() + 0.5) - p.getX(), dz = (open.getZ() + 0.5) - p.getZ();
            double hd = Math.sqrt(dx * dx + dz * dz);
            if (p.getY() > riseBestY + 0.1 || hd < riseBestDist - 0.1) {
                riseBestY = Math.max(riseBestY, p.getY());
                riseBestDist = Math.min(riseBestDist, hd);
                riseStall = 0;
            } else riseStall++;
            if (riseStall <= 30) {
                double dist = face(p, open.getX() + 0.5, open.getZ() + 0.5);
                hold(dist > 0.3 && aligned, true, false);
                return;
            }
            // not getting there (a block at the feet between it and the way up, a ceiling over the head: U1 East
            // Airport, 2026-12-11, bots drowned pushing at it): break what is in the way at the feet, else the roof
            if (open.getX() != feet.getX() || open.getZ() != feet.getZ()) {
                BlockPos block = new BlockPos(open.getX(), feet.getY(), open.getZ());
                BlockState bs = level.getBlockState(block);
                if (!bs.getCollisionShape(level, block).isEmpty() && bs.getDestroySpeed(level, block) >= 0 && !protectedAt(block)) {
                    if (riseStall == 31) LOGGER.info("[Terminator] rise stuck at {}: breaking {} on the way to {}",
                            feet.toShortString(), block.toShortString(), open.toShortString());
                    hold(false, false, true);   // on the bottom: breaking while floating is five times slower
                    dev.midtown.body.HotbarController.selectBestTool(mc, p, bs, 0);   // by hand, under water: minutes
                    if (Util.aimAt(p, Vec3.atCenterOf(block))) BodyController.INSTANCE.breakBlockTick(mc, block);
                    riseBroke = true;
                    return;
                }
                if (riseBroke) {   // it is gone: on towards the way up
                    riseBroke = false;
                    riseStall = 0;
                    riseBestDist = Double.MAX_VALUE;
                    hold(true, true, false);
                    return;
                }
            }
            if (riseStall == 31) LOGGER.info("[Terminator] rise stuck at {}: breaking the roof", feet.toShortString());
        }
        // nowhere open nearby (or no getting there): break the block above the head
        BlockPos roof = BlockPos.containing(p.getEyePosition()).above();
        BlockState rs = level.getBlockState(roof);
        if (!rs.getCollisionShape(level, roof).isEmpty() && rs.getDestroySpeed(level, roof) >= 0) {
            hold(false, true, false);
            dev.midtown.body.HotbarController.selectBestTool(mc, p, rs, 0);
            if (Util.aimAt(p, Vec3.atCenterOf(roof))) {
                BodyController.INSTANCE.breakBlockTick(mc, roof);
            }
            return;
        }
        hold(false, true, false);
    }

    // ------------------------------------------------------------------ the end

    private void finish(Level level, String reason) {
        LOGGER.info("[Terminator] finish: placed={} fruitless={} reason={}", placed, fruitless, reason);
        int left = 0, notLoaded = 0;
        outer:
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        if (left >= 100_000) break outer;
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!level.hasChunkAt(pos)) notLoaded++;
                        else if (wet(level, pos)) left++;
                    }
                }
            }
        }
        if (reason == null && left > 0) {
            reason = cfg.dive
                    ? "The rest has nothing to build against yet, is cut off, or was not loaded."
                    : "The rest cannot be reached without swimming. Dive mode is off: option(\"buildtools.dive\", true).";
        }
        LOGGER.info("[Terminator] finish: left={} notLoaded={}", left, notLoaded);
        if (left > 0) {   // say where, so it can be looked at
            BlockPos me = Minecraft.getInstance().player == null ? BlockPos.ZERO : Minecraft.getInstance().player.blockPosition();
            List<BlockPos> rest = new ArrayList<>();
            for (int[] b : boxes) {
                for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (level.hasChunkAt(pos) && wet(level, pos)) rest.add(pos);
                }
            }
            rest.sort(Comparator.comparingDouble(c -> c.distSqr(me)));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(3, rest.size()); i++) sb.append(i > 0 ? ", " : "").append(rest.get(i).toShortString());
            Util.msg("Nearest water left: " + sb + ".");
            System.out.println("[BuildTools] water left (nearest 20): " + rest.subList(0, Math.min(20, rest.size())));
        }
        if (openPhase != OpenPhase.NONE && openHole != null && !Util.isSolid(level, openHole)) leftOpen.add(openHole);
        openPhase = OpenPhase.NONE;
        nudgeTicks = 0;
        sneakHold = false;
        leftOpen.removeIf(c -> !level.hasChunkAt(c) || Util.isSolid(level, c));
        if (!leftOpen.isEmpty()) {
            Util.msg("I opened " + leftOpen.size() + " block" + (leftOpen.size() == 1 ? "" : "s") + " to get at sealed-in water and could not close "
                    + (leftOpen.size() == 1 ? "it" : "them") + " again: " + leftOpen.get(0).toShortString() + (leftOpen.size() > 1 ? ", ..." : "") + ".");
        }
        lastResult = new int[]{placed, left, notLoaded};
        lastReason = reason == null ? "" : reason;
        EngineSelector.current().cancel();
        openWalkDone();
        giveBackBreak();
        working = false;
        current = null;
        goal = null;
        breaking = null;
        diveSpot = null;
        setState(State.WORK);
        lastHeartbeatTick = 0;
        Placer.preferred = null;
        releaseKeys();
        Util.msg("Water fill done: " + placed + " cell" + (placed == 1 ? "" : "s") + " filled"
                + (left > 0 ? ", " + left + " still water" : ", no water left")
                + (notLoaded > 0 ? " (" + notLoaded + " cells not loaded, not checked)" : "")
                + (reason != null ? ". " + reason : "."));
    }

    @Override
    public void onLostControl() {   // e.g. #stop
        if (working) cancel();
    }

    /** Counts wet cells inside {@code boxes} that TerminatorProcess targets (water, seagrass, kelp, etc.). */
    public static int countWater(Level level, List<int[]> boxes) {
        if (level == null || boxes == null || boxes.isEmpty()) return 0;
        int count = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int[] b : boxes) {
            if (b == null || b.length < 6) continue;
            int x0 = Math.min(b[0], b[3]), x1 = Math.max(b[0], b[3]);
            int y0 = Math.min(b[1], b[4]), y1 = Math.max(b[1], b[4]);
            int z0 = Math.min(b[2], b[5]), z1 = Math.max(b[2], b[5]);
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    for (int y = y0; y <= y1; y++) {
                        pos.set(x, y, z);
                        if (!level.hasChunkAt(pos)) continue;
                        if (wet(level, pos)) count++;
                    }
                }
            }
        }
        return count;
    }
}

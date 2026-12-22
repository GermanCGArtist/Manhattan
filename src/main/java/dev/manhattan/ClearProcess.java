package dev.manhattan;
import dev.manhattan.WorkBoundary;
import dev.manhattan.jobs.Work.Action;

import dev.midtown.api.Area;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import dev.midtown.body.BodyController;
import dev.midtown.body.HotbarController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * clear_area(): mines out the selection without Midtown's builder.
 *
 * It works from the top down in passes three blocks thick (feet, head and the block above the head). In each pass it
 * walks lanes along the long side, six blocks apart, and stops every three blocks. At each stop it breaks everything
 * in reach before moving on, one block per tick when the block breaks at once (Haste + Efficiency), otherwise as fast
 * as the game allows. Short steps on level ground it walks itself; longer or awkward moves go to Midtown (which may
 * dig while this runs). Drops near the lane are picked up on the way. Blocks next to water or lava are left alone, so
 * nothing floods; protected areas and Midtown's do-not-break list are respected. What is left at the end can be
 * finished with another clear_area(). At the end it says where the time went.
 *
 * An "on" block (eating, a fight, a trip to the bed or the dump chest) only pauses it: afterwards it walks back to the
 * stop it was at and carries on, keeping the blocks it already gave up on. Every 5 minutes of work it writes where the
 * time went so far into the game log ("[Queue] clear_area progress").
 */
public final class ClearProcess {
    private static final String MOTOR_OWNER = "clear";
    private static final int LANE = 6, STEP = 3;
    private int pass = 3;   // layers per pass (2 or 3: feet and head, plus the block above the head)
    private static final int TRAVEL_TIMEOUT = 20 * 45, WALK_STUCK = 30, BREAK_TIMEOUT = 20 * 8, PICK_TIMEOUT = 20 * 3;
    private static final int REPORT_EVERY = 20 * 60 * 5;

    private enum State { NEXT, TRAVEL, WALK, WORK, SEAL, PICK, EXIT, TORCH, CRAFT }
    /** Name of the no-place area that keeps the cleared boxes clear while the bot climbs out of its pit. */
    private static final String KEEP_CLEAR = "clear_area_keep_clear";
    private static final String WRITES = "clear_area_writes";
    /** Earlier sections travel may still dig through but not build in: they are done, nobody clears them again. */
    private static final String DONE_SECTIONS = "clear_area_done_sections";
    /** Cleared boxes later trips should not pillar up in when there is another way out (see setSoftNoPlaceArea). */
    private static final String CLEARED = "clear_area_cleared";
    private static final int CLEARED_MAX = 64;
    private static final java.util.ArrayDeque<Area> cleared = new java.util.ArrayDeque<>();
    private static Object clearedWorld;
    private BlockPos exitStand;
    private final java.util.ArrayDeque<BlockPos> ascent = new java.util.ArrayDeque<>();
    private boolean swimmingUp;

    private static volatile boolean activeClear;

    private boolean working;
    private boolean paused;          // suspended by an "on" block: carryOn() goes on from here
    private boolean usingExplicitBoxes;
    private boolean leftoverCleanupPass;
    private boolean scaffoldCleanupPass;
    private List<int[]> pausedBoxes;
    private int resumes, travelFails;
    private double travelBest;       // closest Midtown has got to the stop it travels to
    private long workTicks;
    private State state = State.NEXT;
    private final List<int[]> boxes = new ArrayList<>();
    private int yTop, yBottom, feetY;
    private boolean lastPass;
    private final List<BlockPos> stops = new ArrayList<>();
    private int stop;
    private BlockPos target, breaking;
    private boolean exactTarget;     // target is a spot in the air reached by pillaring: go exactly there
    private boolean pillarChosen;    // this stop's stand is a pillar top (pillarStand)
    // a pillar built below the job's floor, into ground an earlier section already cleared: dug back down once its
    // stop is done, else it stays there for good (trench r11: overhangs at y 81 over a cleared 14 deep trench)
    private BlockPos teardownTop;
    // the foot of this stop's pillar: reached first, then the pillar straight up from it (trench r12: a search for
    // the pillar top from afar ran out of budget on the surface above it and never tried the 12 high pillar)
    private BlockPos footLeg;
    private int teardownFootY;
    private BlockPos teardownBlock;
    private int teardownTicks;
    private ItemEntity item;
    private int stateTicks, breakTicks, stuck, fallResets;
    private double lastDist;
    private Boolean breakBefore;
    private final Set<BlockPos> skipped = new HashSet<>();
    private final Set<Integer> ignoredItems = new HashSet<>();
    private long stepTick, tickCount;
    private boolean keysHeld;
    private boolean midtownTraveling;
    private Shaft.Spec shaft;                     // the stair shaft of this dig (kept, and carved step by step), or null
    private final List<BlockPos> deferred = new ArrayList<>();   // stops behind a gap, tried again at the end of the pass
    private boolean retryingDeferred, allowBridge;
    private final Set<BlockPos> shaftStops = new HashSet<>();
    private final Set<BlockPos> plugStops = new HashSet<>();    // cleanup stops beside a wet block: stood on exactly   // stops on the shaft's steps: stood on exactly, to carve the next step
    private int gapSkipped;
    // sealing: a block next to water or lava gets a junk block put into that fluid cell first, then is mined
    private final dev.buildtools.Api.CellFiller filler = new dev.buildtools.Api.CellFiller();
    private final List<BlockPos> wetInReach = new ArrayList<>();   // wet blocks seen by the last nextBlock()
    private final Set<BlockPos> sealFailed = new HashSet<>();      // fluid cells a block could not be put into
    private final Set<BlockPos> wetSkipped = new HashSet<>();
    // a block whose fluid is out of sight behind it (a wall of water): mined first, then the fluid is plugged at once
    private BlockPos plugAfter;
    private int cleanupRound;   // leftover passes run so far
    private int wetLeft;        // wet blocks the last leftover pass found
    private boolean refilling;                                     // the plug failed: the hole gets a block back
    private final java.util.Map<BlockPos, BlockPos> plugGaveUp = new java.util.HashMap<>();   // refilled block -> the stand it was tried from      // in skipped only because no seal could be placed from that stop
    private BlockPos sealCell;
    private int sealsHere, sealStop = -1, sealed;
    // a stream with no source left that runs dry by itself: the blocks it wets wait for it (per stop, a while)
    private boolean draining;
    private int drainWait, drainStop = -1;
    private static final int DRAIN_WAIT_TICKS = 20 * 10;   // lava runs dry slowly (a level each 1.5 s)
    private static final int UPSTREAM_MAX = 512;

    // tunnel mode (see TunnelPlan): dug from the way in, a slice at a time; the rest of the tunnel is off limits meanwhile
    private TunnelPlan tunnel;
    private int face;                                                // the slice being dug: wanted() goes up to face + 1
    private int guardFace = Integer.MIN_VALUE;                       // the face the path engine's guard was last set for
    private final java.util.Map<BlockPos, Integer> stopFace = new java.util.HashMap<>();
    private final Set<BlockPos> tallStops = new HashSet<>();        // stops for the top rows of a high tunnel (from a pillar)
    private static final String TUNNEL_GUARD = "manhattan_tunnel_guard";
    // permanent wall torches in a tunnel, wherever the dug floor gets dark enough for monsters (block light 0)
    private final Set<BlockPos> torches = new HashSet<>();         // placed by us: never broken, never counted as left
    private final Set<BlockPos> torchBad = new HashSet<>();        // spots a torch would not go
    private BlockPos torchWall;
    private Direction torchFace;
    private Vec3 torchAim;
    private int torchClicks, torchWait, craftStep;
    private boolean torchWarned, noCraft;
    private static final int MAX_SEALS_PER_STOP = 48;
    private static final boolean SEAL_DEBUG = Boolean.getBoolean("manhattan.sealDebug") || System.getenv("MANHATTAN_SEAL_DEBUG") != null;

    // where the time goes
    private int broken, tBreak, tWalk, tTravel, tPick, tOther, nearFluid;
    private long started;
    private String failure;
    private double result;

    public static boolean isClearWorking() {
        return activeClear;
    }

    boolean working() {
        return working;
    }

    String failure() {
        return failure;
    }

    double result() {
        return result;
    }

    /** Starts on the current selection; returns an error text or null. */
    String begin() {
        return begin(3);
    }

    /** layers: how many layers one pass takes off (2 = feet and head, 3 = also the block above the head). */
    String begin(int layers) {
        return begin(layers, null);
    }

    /** Starts clearing {@code explicitBoxes} (or the current selection when null) without mutating global Areas selection. */
    private dev.midtown.api.BlockFilter filter;

    public String begin(int layers, List<int[]> explicitBoxes) {
        return begin(layers,explicitBoxes,null);
    }

    private WorkBoundary sealBoundary;

    private boolean placementEnabled() {
        return sealBoundary != null || dev.buildtools.Api.placeAllowed();
    }

    String begin(int layers,List<int[]> explicitBoxes,dev.midtown.api.BlockFilter requested) {
        return begin(layers, explicitBoxes, requested, false);
    }

    String begin(int layers,List<int[]> explicitBoxes,dev.midtown.api.BlockFilter requested, boolean seal) {
        pass = Math.max(1, Math.min(3, layers));
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return "Not in a world.";
        if (working) return "clear_area is already running.";
        if (seal && (requested != null || dev.manhattan.fleet.FleetClient.instance().isWorkerActive()))
            return "Adjacent sealing requires a local, unfiltered clear.";
        filter = requested;
        paused = false;
        boxes.clear();
        if (explicitBoxes != null) {
            usingExplicitBoxes = true;
            for (int[] b : explicitBoxes) {
                if (b != null && b.length >= 6) {
                    boxes.add(new int[]{
                            Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                            Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
                    });
                }
            }
        } else {
            usingExplicitBoxes = false;
            boxes.addAll(Areas.read());
        }
        shaft = Shaft.current;
        Shaft.stopClimb();
        keepShaft();
        if (boxes.isEmpty()) return "Select the area first: area(\"name\") or select(corner1, corner2).";
        // A separate placement-only grant for the explicitly requested fluid shell.
        sealBoundary = seal ? new WorkBoundary(boxes.stream().map(b -> new int[]{
                b[0]-1,b[1],b[2]-1,b[3]+1,b[4]+1,b[5]+1}).toList(),
                pos -> pos.equals(sealCell) && (mayMine(pos) || (!mc.level.getFluidState(pos).isEmpty()
                        && java.util.Arrays.stream(Direction.values()).anyMatch(d -> mayMine(pos.relative(d))))),
                Action.PLACE) : null;
        boundary = requested==null ? new WorkBoundary(boxes, pos -> true, Action.BREAK,Action.PLACE)
                : new WorkBoundary(boxes,pos -> requested.matches(mc.level.getBlockState(pos)),Action.BREAK);
        yTop = Integer.MIN_VALUE;
        yBottom = Integer.MAX_VALUE;
        for (int[] b : boxes) { yTop = Math.max(yTop, b[4]); yBottom = Math.min(yBottom, b[1]); }
        // Sparse targets do not form walkable layers. Begin from available
        // ground, where a lower cut can expose higher targets in the same pass.
        feetY = filter == null ? Math.max(yBottom, yTop - (pass - 1)) : yBottom;
        lastPass = feetY == yBottom;
        leftoverCleanupPass = false;
        teardownTop = null; released.clear(); disturbedRun = false; settleWait = settleRescans = 0; settling = false;
        cleanupRound = 0;
        wetLeft = 0;
        scaffoldCleanupPass = false;
        skipped.clear();
        sealFailed.clear();
        wetSkipped.clear();
        plugAfter = null;
        refilling = false;
        plugGaveUp.clear();
        sealed = 0;
        ignoredItems.clear();
        gapSkipped = 0;
        releaseGuard();
        tunnel = null;
        torches.clear();
        torchBad.clear();
        torchWarned = noCraft = false;
        if (shaft == null) {   // a stair shaft means a pit
            TunnelPlan tp = TunnelPlan.detect(boxes, cells(mc.level), mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ());
            int[] roof = TunnelPlan.lastRoof;
            System.out.println("[Queue] clear_area tunnel check: " + TunnelPlan.lastCheck + (roof == null ? "" : " (roof e.g. "
                    + mc.level.getBlockState(new BlockPos(roof[0], roof[1], roof[2])) + " at " + roof[0] + " " + roof[1] + " " + roof[2] + ")"));
            if (tp != null && tp.entry == null) {
                Util.msg("This looks like a tunnel, but it has no open end and no dry way down to it from the surface: digging it from the top instead.");
            } else if (tp != null) {
                tunnel = tp;
            }
        }
        if (tunnel != null) {
            feetY = yBottom;
            lastPass = true;
            planTunnel();
        } else {
            planPass(mc.level);
        }
        broken = tBreak = tWalk = tTravel = tPick = tOther = nearFluid = resumes = travelFails = 0;
        boxedAt = null;
        boxedFails = boxedWait = boxedWaits = 0;
        workTicks = 0;
        started = System.currentTimeMillis();
        failure = null;
        state = State.NEXT;
        breaking = null;
        item = null;
        planAscent(mc.level, mc.player);
        swimmingUp = false;
        if (boxes.size() == 1 && mc.player.isUnderWater() && tunnel == null && filter == null) {
            int[] b = boxes.get(0);
            swimmingUp = b[0] == b[3] && b[2] == b[5] && mc.player.getBlockX() == b[0]
                    && mc.player.getBlockZ() == b[2] && mc.player.getBlockY() < yBottom && lastPass;
        }
        // the way between stops may need digging: Midtown may break blocks while this runs
        breakBefore = dev.buildtools.Api.setOwnBreak(true);   // near a safe area it still stays off there
        writesOn = false;
        grantWrites();
        working = true;
        activeClear = true;
        if (tunnel == null) Util.msg("Clearing the area from the top, " + pass + " layers per pass.");
        else Util.msg("Digging the area as a tunnel, " + (tunnel.maxSlice + 1) + " blocks long, from "
                + (tunnel.ramp.isEmpty() ? "its open end at " : "a ramp down from ") + tunnel.entry[0] + " " + tunnel.entry[1] + " " + tunnel.entry[2]
                + (Config.cfg.tunnelTorches ? ", lighting it with torches as it goes." : "."));
        return null;
    }

    void cancel() {
        paused = false;
        releaseShaft();
        EngineSelector.current().setWriteArea(WRITES, null);   // a paused run kept it
        EngineSelector.current().setNoPlaceArea(DONE_SECTIONS, null);
        if (!working) return;
        working = false;
        activeClear = false;
        end();
    }

    /** An "on" block takes over: stop moving and breaking, but keep the plan, the stop and what was given up on. */
    void suspendRun() {
        if (!working) { paused = false; return; }
        working = false;
        activeClear = false;
        end();
        grantWrites();   // the trip to a chest or the bed starts in the dig: its way out may need a step cut
        paused = true;
        pausedBoxes = new ArrayList<>(boxes);
        // leaving the hole (food, a chest, the bed): by the stairs, not by whatever the pathfinder makes of the pit
        if (shaft != null) Shaft.startClimb();
    }

    /** After the "on" block: on from the same stop (or from scratch if the selection changed meanwhile). */
    String carryOn() {
        Minecraft mc = Minecraft.getInstance();
        if (!paused || mc.player == null || mc.level == null) {
            return usingExplicitBoxes && pausedBoxes != null
                    ? begin(pass, pausedBoxes, filter, sealBoundary != null) : begin(pass, null, filter);
        }
        if (!usingExplicitBoxes) {
            List<int[]> now = Areas.read();
            boolean same = now.size() == pausedBoxes.size();
            for (int i = 0; same && i < now.size(); i++) same = java.util.Arrays.equals(now.get(i), pausedBoxes.get(i));
            if (!same) { paused = false; return begin(pass,null,filter); }
        }
        paused = false;
        failure = null;
        state = State.NEXT;
        breaking = null;
        item = null;
        resumes++;
        breakBefore = dev.buildtools.Api.setOwnBreak(true);
        grantWrites();
        working = true;
        activeClear = true;
        Util.msg("Carrying on clearing at stop " + Math.min(stop + 1, stops.size()) + " of " + stops.size()
                + " (layer y " + feetY + ", " + broken + " blocks so far).");
        return null;
    }

    private static final String SHAFT_KEEP = "manhattan_stair_shaft";

    /** The pathfinder may walk the shaft but never digs into the part that stays (see {@link Shaft#keepBoxes}). */
    private void keepShaft() {
        if (shaft == null) return;
        int yMin = Integer.MAX_VALUE;
        for (int[] b : boxes) yMin = Math.min(yMin, b[1]);
        List<Area> keep = new ArrayList<>();
        for (int[] k : Shaft.keepBoxes(shaft, yMin)) keep.add(new Area(k[0], k[1], k[2], k[3], k[4], k[5]));
        EngineSelector.current().setProtectedArea(SHAFT_KEEP, keep);
    }

    private void releaseShaft() {
        if (shaft != null) EngineSelector.current().removeProtectedArea(SHAFT_KEEP);
        releaseGuard();
    }

    // ------------------------------------------------------------------ tunnel mode

    /** The world for {@link TunnelPlan}, read from the level (unloaded cells count as solid ground). */
    private static TunnelPlan.Cells cells(Level level) {
        return new TunnelPlan.Cells() {
            @Override public boolean solid(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                return !level.hasChunkAt(p) || dev.buildtools.Api.solid(level, p);
            }
            @Override public boolean open(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                return level.hasChunkAt(p) && passable(level, p);
            }
            @Override public boolean fluid(int x, int y, int z) {
                return !level.getFluidState(new BlockPos(x, y, z)).isEmpty();
            }
            @Override public boolean canopy(int x, int y, int z) {
                return level.getBlockState(new BlockPos(x, y, z)).getBlock()
                        instanceof net.minecraft.world.level.block.LeavesBlock;
            }
        };
    }

    /**
     * Would clear_area dig these boxes as a tunnel? Then they must not be cut into chunks: each chunk would be dug on
     * its own, from wherever the path engine gets into it, instead of the tunnel from its end.
     */
    static boolean isTunnel(List<int[]> raw) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || raw == null || raw.isEmpty() || Shaft.current != null) return false;
        List<int[]> norm = new ArrayList<>();
        for (int[] b : raw) {
            if (b == null || b.length < 6) continue;
            norm.add(new int[]{Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                    Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])});
        }
        TunnelPlan tp = TunnelPlan.detect(norm, cells(mc.level), mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ());
        return tp != null && tp.entry != null;
    }

    /** The stops of the whole tunnel, from the way in to the far end (each with the slice it digs). */
    private void planTunnel() {
        stops.clear();
        stop = 0;
        deferred.clear();
        retryingDeferred = false;
        allowBridge = false;
        shaftStops.clear();
        plugStops.clear();
        stopFace.clear();
        tallStops.clear();
        for (TunnelPlan.Stop s : tunnel.stops()) {
            BlockPos b = new BlockPos(s.x(), s.y(), s.z());
            stops.add(b);
            stopFace.merge(b, s.face(), Math::max);
            if (s.tall()) tallStops.add(b);
        }
        face = tunnel.minSlice;
        updateGuard();
    }

    /** The face a stop digs to; a stop of the leftover passes (no face of its own) digs everything. */
    private int faceOf(BlockPos s) {
        Integer f = stopFace.get(s);
        return f != null ? f : tunnel.maxSlice + 2;
    }

    /**
     * Keeps the path engine out of the part of the tunnel beyond the face (it would dig its own way in, down through
     * the roof) and off our torches.
     */
    private void updateGuard() {
        if (tunnel == null || face == guardFace) return;
        guardFace = face;
        List<Area> keep = new ArrayList<>();
        for (int[] g : tunnel.guard(face)) keep.add(new Area(g[0], g[1], g[2], g[3], g[4], g[5]));
        for (BlockPos t : torches) keep.add(new Area(t.getX(), t.getY(), t.getZ(), t.getX(), t.getY(), t.getZ()));
        if (keep.isEmpty()) EngineSelector.current().removeProtectedArea(TUNNEL_GUARD);
        else EngineSelector.current().setProtectedArea(TUNNEL_GUARD, keep);
    }

    private void releaseGuard() {
        if (guardFace != Integer.MIN_VALUE) EngineSelector.current().removeProtectedArea(TUNNEL_GUARD);
        guardFace = Integer.MIN_VALUE;
    }

    /** The leftover stops in the order the tunnel was dug (nearest the way in first), not top-down. */
    private void sortByTunnel() {
        if (tunnel == null) return;
        List<BlockPos> rest = new ArrayList<>(stops.subList(stop, stops.size()));
        rest.sort(java.util.Comparator.comparingInt(this::sliceNear));
        for (int i = 0; i < rest.size(); i++) stops.set(stop + i, rest.get(i));
    }

    private int sliceNear(BlockPos b) {
        for (int r = 0; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                int[] c = tunnel.column(b.getX() + dx, b.getZ() + dz);
                if (c != null) return c[4];
            }
        }
        return tunnel.maxSlice + 1;
    }

    /** Room to pillar straight up to {@code s} in the tunnel: free there and above, a free column down to a floor. */
    private static boolean pillarUp(Level level, BlockPos s) {
        if (!passable(level, s) || !passable(level, s.above())) return false;
        BlockPos q = s.below();
        for (int h = 0; h < 20; h++, q = q.below()) {
            if (dev.buildtools.Api.solid(level, q)) return true;
            if (!passable(level, q)) return false;
        }
        return false;
    }

    /** Wanted blocks near a tall stop ({@code s} 3 above the floor) too high to reach from the floor itself. */
    private boolean topWork(Level level, BlockPos s, double reach) {
        Vec3 eye = new Vec3(s.getX() + 0.5, s.getY() + 1.62, s.getZ() + 0.5);
        int r = (int) Math.ceil(reach);
        for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) for (int dy = 2; dy <= r + 1; dy++) {
            BlockPos b = s.offset(dx, dy, dz);
            if (eye.distanceTo(Vec3.atCenterOf(b)) <= reach && wanted(level, b)) return true;
        }
        return false;
    }

    static boolean isTorch(BlockState s) {
        return s.getBlock() instanceof net.minecraft.world.level.block.TorchBlock;   // floor and wall, soul torches too
    }

    // ------------------------------------------------------------------ torches

    /**
     * After a stop: if the floor dug last is dark enough for monsters (block light 0), starts putting a torch on the
     * tunnel wall at head height (or crafting torches first). True when it did (state is then TORCH or CRAFT).
     */
    private boolean startTorch(Level level, LocalPlayer p) {
        if (filter != null || tunnel == null || !Config.cfg.tunnelTorches || face < tunnel.minSlice) return false;
        if (!dark(level)) return false;
        if (dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.TORCH) == 0) return startCraft(p);
        Vec3 eye = p.getEyePosition();
        double reach = reach(p);
        BlockPos bestWall = null;
        Direction bestFace = null;
        Vec3 bestAim = null;
        int bestSlice = Integer.MIN_VALUE;
        double bestD = Double.MAX_VALUE;
        for (int[] c : tunnel.columns(face - 3, face + 1)) {
            BlockPos at = new BlockPos(c[0], c[2] + 1, c[1]);
            if (torchBad.contains(at) || !level.getBlockState(at).isAir()) continue;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos wall = at.relative(d);
                if (tunnel.slice(wall.getX(), wall.getY(), wall.getZ()) != TunnelPlan.NONE) continue;   // dug later, or the tunnel
                if (!dev.buildtools.Api.solid(level, wall) || SchemPlacer.isInteractive(level.getBlockState(wall).getBlock())) continue;
                Direction f = d.getOpposite();
                Vec3 into = Vec3.atCenterOf(wall).add(f.getStepX() * 0.45, 0, f.getStepZ() * 0.45);
                if (eye.distanceTo(into) > reach) continue;
                BlockHitResult hit = level.clip(new ClipContext(eye, into, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
                if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(wall) || hit.getDirection() != f) continue;
                double dist = eye.distanceToSqr(hit.getLocation());
                if (c[4] > bestSlice || (c[4] == bestSlice && dist < bestD)) {
                    bestSlice = c[4];
                    bestD = dist;
                    bestWall = wall;
                    bestFace = f;
                    bestAim = hit.getLocation();
                }
            }
        }
        if (bestWall == null) return false;
        torchWall = bestWall;
        torchFace = bestFace;
        torchAim = bestAim;
        torchClicks = torchWait = 0;
        state = State.TORCH;
        stateTicks = 0;
        return true;
    }

    /** Any floor dug in the last few slices with block light 0 (where monsters spawn)? */
    private boolean dark(Level level) {
        for (int[] c : tunnel.columns(face - 3, face + 1)) {
            BlockPos floor = new BlockPos(c[0], c[2], c[1]);
            if (!passable(level, floor) || !dev.buildtools.Api.solid(level, floor.below())) continue;
            if (level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, floor) == 0) return true;
        }
        return false;
    }

    /**
     * Out of torches: craft some from coal or charcoal and sticks (sticks from planks first). False, with a word
     * once, when there is nothing to make them from: the digging goes on unlit.
     */
    private boolean startCraft(LocalPlayer p) {
        if (!noCraft) {
            int coal = dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.COAL) + dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.CHARCOAL);
            int sticks = dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.STICK);
            if (coal > 0 && (sticks > 0 || planks(p) > 0)) {
                craftStep = sticks > 0 ? 2 : 1;
                if (beginCraftStep(p)) {
                    state = State.CRAFT;
                    stateTicks = 0;
                    return true;
                }
            }
            noCraft = true;
        }
        if (!torchWarned) {
            torchWarned = true;
            Util.msg("Out of torches and nothing to make them from (coal or charcoal and sticks or planks): digging on unlit.");
        }
        return false;
    }

    private static int planks(LocalPlayer p) {
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.is(net.minecraft.tags.ItemTags.PLANKS)) n += st.getCount();
        }
        return n;
    }

    /** Starts the crafting helper on sticks (step 1) or torches (step 2); false if no recipe could be started. */
    private boolean beginCraftStep(LocalPlayer p) {
        int coal = dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.COAL) + dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.CHARCOAL);
        int sticks = dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.STICK);
        net.minecraft.world.item.Item out = craftStep == 1 ? net.minecraft.world.item.Items.STICK : net.minecraft.world.item.Items.TORCH;
        int count = craftStep == 1 ? Math.min(coal, 8) : Math.min(32, Math.min(coal, sticks) * 4);
        if (count <= 0) return false;
        var list = dev.westside.recipe.Recipes.byOutput().get(dev.westside.recipe.Recipes.idOf(out));
        if (list == null) return false;
        releaseKeys();   // the crafting helper works the inventory; nothing of ours moves meanwhile
        for (dev.westside.recipe.Recipe r : list) {
            if (r.width() > 2 || r.height() > 2) continue;   // the inventory's 2x2 grid only: no table down here
            if (QueueMod.craft.begin(r, count, null) != null) continue;
            if (!QueueMod.craft.working()) continue;   // nothing of this recipe at hand (bamboo sticks ...): the next one
            System.out.println("[Queue] clear_area crafting " + count + " " + ChestOp.name(out) + " for the tunnel");
            return true;
        }
        return false;
    }

    private void end() {
        Minecraft mc = Minecraft.getInstance();
        if (breaking != null) {
            BodyController.INSTANCE.stopBreaking(mc);
            breaking = null;
        }
        releaseKeys();
        if (midtownTraveling) {
            EngineSelector.current().cancel();
            midtownTraveling = false;
        }
        if (breakBefore != null) dev.buildtools.Api.setOwnBreak(breakBefore);
        breakBefore = null;
        if (sealCell != null) { filler.cancel(); sealCell = null; }
        EngineSelector.current().setNoPlaceArea(KEEP_CLEAR, null);
        EngineSelector.current().setWriteArea(WRITES, null);
        EngineSelector.current().setNoPlaceArea(DONE_SECTIONS, null);
    }

    /**
     * Lets travel between stops break and place inside the job's own boxes, and nowhere else: a step cut into a
     * ledge, a pillar up to a high block, a way out of a pit the digging left (trench run 2026-12-16: without it
     * workers stranded on ledges and in pits of their own dig for hours). What is placed there is cleared with
     * the rest; the job's allowBreak/allowPlace still decide whether either happens.
     */
    private void grantWrites() {
        if (!writesOn && !fallenUnder()) {   // plain travel first: it found every stop the suite asks for without writes
            deepGrant = false;
            EngineSelector.current().setWriteArea(WRITES, null);
            EngineSelector.current().setNoPlaceArea(DONE_SECTIONS, null);
            return;
        }
        for (int[] b : boxes) {
            boolean known = false;
            for (int[] r : RECENT_BOXES) if (java.util.Arrays.equals(r, b)) { known = true; break; }
            if (!known) RECENT_BOXES.addLast(b.clone());
        }
        // only the neighbourhood of this job: earlier sections of the same dig, not some other job's area
        RECENT_BOXES.removeIf(r -> { for (int[] b : boxes) if (r[0] <= b[3] + NEAR && r[3] >= b[0] - NEAR
                && r[2] <= b[5] + NEAR && r[5] >= b[2] - NEAR) return false; return true; });
        while (RECENT_BOXES.size() > 96) RECENT_BOXES.removeFirst();
        List<Area> grant = new ArrayList<>();
        for (int[] b : RECENT_BOXES) grant.add(new Area(b[0], b[1], b[2], b[3], b[4], b[5]));
        // fallen under a box's bottom (a cave or a flooded hole below the floor): the way back up may need a
        // pillar or a step cut there; the pillar refills the column it climbs. Only while the player is down there.
        LocalPlayer player = Minecraft.getInstance().player;
        deepGrant = false;
        if (player != null) {
            int px = player.getBlockX(), py = player.getBlockY(), pz = player.getBlockZ();
            for (int[] b : RECENT_BOXES) {
                if (px >= b[0] - 1 && px <= b[3] + 1 && pz >= b[2] - 1 && pz <= b[5] + 1 && py < b[1] && py >= b[1] - DEEP) {
                    grant.add(new Area(b[0] - 1, b[1] - DEEP, b[2] - 1, b[3] + 1, b[1] - 1, b[5] + 1));
                    deepGrant = true;
                }
            }
        }
        EngineSelector.current().setWriteArea(WRITES, grant);
        List<Area> done = new ArrayList<>();
        for (int[] r : RECENT_BOXES) {
            boolean touches = false;
            for (int[] b : boxes) if (r[0] <= b[3] + 1 && r[3] >= b[0] - 1 && r[1] <= b[4] + 1 && r[4] >= b[1] - 1
                    && r[2] <= b[5] + 1 && r[5] >= b[2] - 1) { touches = true; break; }
            if (!touches) done.add(new Area(r[0], r[1], r[2], r[3], r[4], r[5]));
        }
        EngineSelector.current().setNoPlaceArea(DONE_SECTIONS, done);
    }

    /**
     * Boxes of the clears this client ran lately, all still granted: a worker that built a pillar or a bridge in its
     * last section must be able to step off it once a new section is its job (trench run 7: the editor stood an
     * hour on its own pillar, every way down needing a write outside the new section).
     */
    private static final java.util.ArrayDeque<int[]> RECENT_BOXES = new java.util.ArrayDeque<>();
    /** How far under a box's bottom a fallen player may still dig or pillar its way back up. */
    private static final int DEEP = 24;
    /** Earlier boxes further than this from every box of the current job are no longer granted. */
    private static final int NEAR = 32;
    private boolean deepGrant;
    /**
     * Set once travel to a stop has failed in this run: from then on travel may write in the granted boxes. Not
     * from the start, because a path that tunnels in from the side when walking round would do loses to falling
     * gravel and sand (clear_falling/clear_box, clearcheck-3).
     */
    private boolean writesOn;

    private void needWrites() {
        if (writesOn) return;
        writesOn = true;
        grantWrites();
    }

    /** Under a granted box's bottom, inside its footprint (fallen into a cave or a flooded hole below the floor). */
    private boolean fallenUnder() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return false;
        List<int[]> all = new ArrayList<>(boxes);
        all.addAll(RECENT_BOXES);
        for (int[] b : all)
            if (p.getBlockX() >= b[0] - 1 && p.getBlockX() <= b[3] + 1 && p.getBlockZ() >= b[2] - 1
                    && p.getBlockZ() <= b[5] + 1 && p.getBlockY() < b[1] && p.getBlockY() >= b[1] - DEEP) return true;
        return false;
    }

    /** Inside the cleared boxes' x/z footprint (any height). */
    private boolean inFootprint(BlockPos p) {
        for (int[] b : boxes) {
            if (p.getX() >= b[0] && p.getX() <= b[3] && p.getZ() >= b[2] && p.getZ() <= b[5]) return true;
        }
        return false;
    }

    /**
     * Done digging, but standing in a pit lower than the ground around it: climb out now, while breaking is still
     * allowed, with placing inside the cleared boxes forbidden, so Midtown cuts a step into the rim instead of
     * pillaring out (a pillar block left in the cleared area, as chest trips that follow may not break). Returns
     * false when no climb is needed (the ground around is not higher) or no way out is known.
     */
    private boolean startExit(Level level, LocalPlayer p) {
        BlockPos feet = p.blockPosition();
        if (!inFootprint(feet)) return false;
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int[] b : boxes) {
            if (feet.getX() < b[0] || feet.getX() > b[3] || feet.getZ() < b[2] || feet.getZ() > b[5]) continue;
            int[][] edges = {
                    {b[0] - 1, feet.getZ()}, {b[3] + 1, feet.getZ()}, {feet.getX(), b[2] - 1}, {feet.getX(), b[5] + 1}};
            for (int[] c : edges) {
                if (inFootprint(new BlockPos(c[0], feet.getY(), c[1]))) continue;   // another box continues there
                BlockPos stand = surfaceStand(level, c[0], c[1], b[4] + 4, b[1] - 2);
                if (stand == null) continue;
                double d = feet.distSqr(stand);
                // a stair dug through the wall that holds water or lava back floods the dig: other edges first
                if (wetColumn(level, c[0], c[1], feet.getY(), stand.getY() + 1)) d += 1e6;
                if (d < bestD) {
                    bestD = d;
                    best = stand;
                }
            }
        }
        if (best == null || best.getY() <= feet.getY()) return false;   // walking out needs no climb
        exitStand = best;
        List<Area> keep = new ArrayList<>();
        for (int[] b : boxes) keep.add(new Area(b[0], b[1], b[2], b[3], b[4], b[5]));
        EngineSelector.current().setNoPlaceArea(KEEP_CLEAR, keep);
        System.out.println("[Queue] clear_area climbing out of the pit to " + best.toShortString()
                + " (no blocks placed in the cleared area)");
        state = State.EXIT;
        stateTicks = 0;
        midtownTraveling = false;
        return true;
    }

    /** Fluid in or right beside column (x, z) between y0 and y1. */
    private static boolean wetColumn(Level level, int x, int z, int y0, int y1) {
        for (int y = y0; y <= y1; y++) {
            BlockPos at = new BlockPos(x, y, z);
            if (!level.getFluidState(at).isEmpty()) return true;
            for (Direction d : Direction.Plane.HORIZONTAL)
                if (!level.getFluidState(at.relative(d)).isEmpty()) return true;
        }
        return false;
    }

    /** The highest spot to stand in column (x, z) between yHigh and yLow: solid below, two free above. */
    private static BlockPos surfaceStand(Level level, int x, int z, int yHigh, int yLow) {
        for (int y = yHigh; y >= yLow; y--) {
            BlockPos at = new BlockPos(x, y, z);
            if (!level.hasChunkAt(at)) return null;
            if (dev.buildtools.Api.solid(level, at.below())
                    && level.getBlockState(at).getCollisionShape(level, at).isEmpty()
                    && level.getBlockState(at.above()).getCollisionShape(level, at.above()).isEmpty()
                    && level.getFluidState(at).isEmpty()) {
                return at;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ the plan

    private boolean inSelection(BlockPos p) {
        return inSelection(p, 0);
    }

    private boolean inSelection(BlockPos p, int pad) {
        for (int[] b : boxes) {
            if (p.getX() >= b[0] - pad && p.getX() <= b[3] + pad
                    && p.getY() >= b[1] - pad && p.getY() <= b[4] + pad
                    && p.getZ() >= b[2] - pad && p.getZ() <= b[5] + pad) return true;
        }
        return false;
    }

    /** The stops of one pass: lanes along the long side of each box, serpentine, plus ledges/bridges. */
    private void planPass(Level level) {
        stops.clear();
        stop = 0;
        deferred.clear();
        retryingDeferred = false;
        allowBridge = false;
        shaftStops.clear();
        plugStops.clear();
        addShaftStops();
        // A selective dig leaves the surrounding rock in place. Lane centers
        // inside that rock are neither usable stands nor evidence of coverage.
        if (filter != null) {
            addUncoveredBridgeStops(level);
            // A selective job may start on a scaffold built for a high log.
            // Work here before following a canopy stop that walks off it.
            LocalPlayer player = Minecraft.getInstance().player;
            if (player != null && player.onGround() && workAt(level, player.blockPosition(), reach(player))) {
                BlockPos here = player.blockPosition();
                stops.remove(here);
                stops.add(0, here);
            }
            return;
        }
        for (int[] b : boxes) {
            if (feetY < b[1] || feetY > b[4] + pass) continue;
            boolean alongZ = (b[5] - b[2]) >= (b[3] - b[0]);
            int c1 = alongZ ? b[0] : b[2], c2 = alongZ ? b[3] : b[5];
            int a1 = alongZ ? b[2] : b[0], a2 = alongZ ? b[5] : b[3];
            List<Integer> lanes = new ArrayList<>();
            if (c2 - c1 <= 4) lanes.add((c1 + c2) / 2);
            else {
                for (int c = c1 + 2; c < c2 - 2; c += LANE) lanes.add(c);
                if (lanes.get(lanes.size() - 1) < c2 - 2) lanes.add(c2 - 2);
            }
            boolean forward = true;
            for (int c : lanes) {
                List<Integer> along = new ArrayList<>();
                for (int a = a1; a <= a2; a += STEP) along.add(a);
                if (along.get(along.size() - 1) != a2) along.add(a2);
                if (!forward) java.util.Collections.reverse(along);
                for (int a : along) stops.add(alongZ ? new BlockPos(c, feetY, a) : new BlockPos(a, feetY, c));
                forward = !forward;
            }
        }
        addUncoveredBridgeStops(level);
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null && shaft == null && player.getBlockY() > feetY
                && (wanted(level, player.blockPosition().below()) || workAt(level, player.blockPosition(), reach(player)))) {
            // Start the cut from the top instead of routing off a ledge
            // toward a stop still buried inside this pass.
            stops.add(0, player.blockPosition());
        }
    }

    /**
     * The steps of the shaft that belong to this pass (their floor at feetY or higher), each carved from the step above
     * it, top down: the corner of a shaft is out of sight from the lanes, so it is dug from the stairs themselves.
     */
    private void addShaftStops() {
        if (shaft == null) return;
        for (int n = 1; shaft.topY() + 1 - n >= Math.max(feetY, yBottom); n++) {
            BlockPos from = shaft.stand(n - 1);
            stops.add(from);
            shaftStops.add(from);
        }
    }

    /** Appends standing stops for any wanted blocks in this pass band not reachable from a solid grid stop. */
    private void addUncoveredBridgeStops(Level level) {
        final double reach = 4.4;
        final double reachSq = reach * reach;
        List<BlockPos> validStops = new ArrayList<>();
        for (BlockPos s : stops) {
            if (dev.buildtools.Api.solid(level, s.below())) validStops.add(s);
        }
        int bandTop = filter == null ? Math.min(yTop, feetY + pass) : yTop;
        for (int[] b : boxes) {
            int yMin = Math.max(feetY, b[1]);
            int yMax = Math.min(bandTop, b[4]);
            if (yMin > yMax) continue;
            for (int y = yMax; y >= yMin; y--) {
                for (int x = b[0]; x <= b[3]; x++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!level.hasChunkAt(pos) || !wanted(level, pos) || skipWet(level, pos)) continue;
                        if (coveredByStop(validStops, pos, reachSq)) continue;
                        BlockPos stand = findStand(level, pos, reachSq);
                        if (stand != null) {
                            stops.add(stand);
                            validStops.add(stand);
                        }
                    }
                }
            }
        }
        addUncoveredScaffoldStops(level, validStops, reachSq);
    }

    /** Appends top-down stops for any recorded scaffold blocks within {@code selection.inflate(2)} at {@code y >= feetY}. */
    private void addUncoveredScaffoldStops(Level level, List<BlockPos> validStops, double reachSq) {
        List<BlockPos> spots = new ArrayList<>();
        for (BlockPos pos : dev.buildtools.Api.scaffoldSpots()) {
            if (pos.getY() >= feetY && inSelection(pos, 2)) {
                spots.add(pos);
            }
        }
        if (spots.isEmpty()) return;
        spots.sort((a, b) -> Integer.compare(b.getY(), a.getY()));
        for (BlockPos pos : spots) {
            if (!level.hasChunkAt(pos) || !wanted(level, pos) || skipWet(level, pos)) continue;
            if (coveredByStop(validStops, pos, reachSq)) continue;
            BlockPos stand = findStand(level, pos, reachSq);
            if (stand != null) {
                stops.add(stand);
                validStops.add(stand);
            }
        }
    }

    private static double eyeDistSq(BlockPos feet, BlockPos target) {
        double dx = target.getX() - feet.getX();
        double dy = (target.getY() + 0.5) - (feet.getY() + 1.62);
        double dz = target.getZ() - feet.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private boolean coveredByStop(List<BlockPos> validStops, BlockPos target, double reachSq) {
        var mc = Minecraft.getInstance();
        for (BlockPos s : validStops) {
            if (Math.abs(s.getX() - target.getX()) <= 5
                    && Math.abs(s.getZ() - target.getZ()) <= 5
                    && eyeDistSq(s, target) <= reachSq
                    && (filter == null || clipAt(mc.player, mc.level, Vec3.atBottomCenterOf(s).add(0, 1.62, 0),
                    Vec3.atCenterOf(target), target) != null)) {
                return true;
            }
        }
        return false;
    }

    /** Lowest layer of the job in the target's column (the floor the player walks on once it is cleared). */
    private int floorAt(BlockPos target) {
        int floor = Integer.MAX_VALUE, any = Integer.MAX_VALUE;
        for (int[] b : boxes) {
            any = Math.min(any, b[1]);
            if (target.getX() >= b[0] && target.getX() <= b[3] && target.getZ() >= b[2] && target.getZ() <= b[5])
                floor = Math.min(floor, b[1]);
        }
        return floor != Integer.MAX_VALUE ? floor : any == Integer.MAX_VALUE ? Integer.MIN_VALUE : any;
    }

    /**
     * A stand (or the foot of a pillar) more than a step below the job's floor under {@code target} while the player
     * works at the floor or above it: a pit or cave under the floor, often with no way back up (trench run
     * 2026-12-16: a worker went down a 5 deep opening for a floating block and found no path anywhere for an hour).
     */
    private boolean underFloor(BlockPos stand, BlockPos target) {
        LocalPlayer player = Minecraft.getInstance().player;
        int floor = floorAt(target);
        return stand.getY() < floor - 1 && player != null && player.getBlockY() >= floor - 1;
    }

    /** Finds a safe standable spot within eye reach of {@code target}, preferring floor below over bridge top. */
    private BlockPos findStand(Level level, BlockPos target, double reachSq) {
        LocalPlayer player = Minecraft.getInstance().player;
        // The underside of a full block six cells up is 4.38 blocks
        // above a standing eye, even when its centre is out of range.
        BlockPos under = target.below(6);
        if (leftoverCleanupPass && reachSq >= 4.38 * 4.38 && player != null && under.getY() >= floorAt(target) - 1
                && dev.buildtools.Api.solid(level, under.below())
                && passable(level, under) && passable(level, under.above())
                && clipAt(player, level, Vec3.atBottomCenterOf(under).add(0, 1.62, 0),
                        Vec3.atCenterOf(target), target) != null) return under;
        BlockPos best = null;
        int bestTier = Integer.MAX_VALUE;
        int bestDistSq = Integer.MAX_VALUE;
        for (int dy = -5; dy <= 2; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    int distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > 36) continue;
                    BlockPos stand = target.offset(dx, dy, dz);
                    if (!level.hasChunkAt(stand)) continue;
                    if (eyeDistSq(stand, target) > reachSq && !(leftoverCleanupPass
                            && faceDistanceSq(Vec3.atBottomCenterOf(stand).add(0, 1.62, 0), target) <= reachSq)) continue;
                    if (!dev.buildtools.Api.solid(level, stand.below())) continue;
                    if (!passable(level, stand) || !passable(level, stand.above())) continue;
                    int tier = stand.getY() <= target.getY() ? 0 : (!stand.below().equals(target) ? 1 : 2);
                    if ((filter != null || leftoverCleanupPass) && player != null && clipAt(player, level,
                            Vec3.atBottomCenterOf(stand).add(0, 1.62, 0), Vec3.atCenterOf(target), target) == null)
                        tier += 100;
                    // Prefer staying on the accessible surface over dropping to a ledge below it.
                    if (filter != null && player != null)
                        tier += 3 * Math.abs(stand.getY() - player.getBlockY());
                    // Below the bottom of the job is a cave or pit under the floor: often no way back up without
                    // placing in the cleared area (trench run 2026-12-16: bots dropped 5 blocks into an opening
                    // under the floor and found no way anywhere for hours, even as a last resort). A step down
                    // is fine; deeper is not a stand while the player works at the floor or above it (a raised
                    // box, a tree crown, is still reached from the ground below). The block is reached later
                    // from the cleared neighbours.
                    if (underFloor(stand, target)) continue;
                    if (stand.getY() < floorAt(target)) tier += 50;
                    if (tier < bestTier || (tier == bestTier && distSq < bestDistSq)) {
                        best = stand;
                        bestTier = tier;
                        bestDistSq = distSq;
                    }
                }
            }
        }
        return best;
    }

    /** Appends stops for any remaining wanted blocks anywhere in the selection (floor stand or pillar stand). */
    private void addLeftoverCleanupStops(Level level) {
        final double reach = 4.4;
        final double reachSq = reach * reach;
        // blocks beside water or lava that could not be sealed or plugged from their lane stop: another try from
        // right next to them, where the fluid behind can be seen through the hole once the block is mined
        LocalPlayer pl = Minecraft.getInstance().player;
        if (pl != null && placementEnabled() && dev.buildtools.Api.sealBlock(pl) != null) {
            for (BlockPos w : wetSkipped) if (skipped.remove(w)) nearFluid--;
            for (BlockPos w : plugGaveUp.keySet()) if (skipped.remove(w)) nearFluid--;   // once more, from right beside it
            sealFailed.clear();   // a fluid cell out of sight from a lane stop may be in sight from beside the block
            wetSkipped.clear();
        }
        if (SEAL_DEBUG) System.out.println("[seal] cleanup junk=" + (pl == null ? null : dev.buildtools.Api.sealBlock(pl)) + " skipped=" + skipped.size() + " feetY=" + feetY);
        final double nearSq = 2.6 * 2.6;
        wetLeft = 0;
        List<BlockPos> validStops = new ArrayList<>();
        List<BlockPos> wetStops = new ArrayList<>();
        for (int[] b : boxes) {
            for (int y = b[4]; y >= b[1]; y--) {
                for (int x = b[0]; x <= b[3]; x++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (SEAL_DEBUG && nextToFluid(level, pos)) System.out.println("[seal] cleanup cell " + pos.toShortString() + " wanted=" + wanted(level, pos) + " skipWet=" + skipWet(level, pos) + " stand=" + findStand(level, pos, 2.6 * 2.6));
                        if (!level.hasChunkAt(pos) || !wanted(level, pos) || skipWet(level, pos)) continue;
                        boolean wet = nextToFluid(level, pos);
                        if (wet) wetLeft++;
                        BlockPos stand = wet && pl != null ? plugStand(level, pl, pos) : null;
                        if (stand != null) {   // checked from there: each wet block gets its own
                            if (!wetStops.contains(stand)) { stops.add(stand); wetStops.add(stand); plugStops.add(stand); }
                            continue;
                        }
                        if (wet ? besideStop(wetStops, pos) : coveredByStop(validStops, pos, reachSq)) continue;
                        if (wet) stand = findStand(level, pos, nearSq);
                        if (wet && stand != null) { stops.add(stand); wetStops.add(stand); plugStops.add(stand); continue; }
                        stand = findStand(level, pos, reachSq);
                        // a stand that cannot see the block (an overhang under ground outside the job, trench r11)
                        // is no stand: from a pillar below it can be reached
                        if (stand != null && pl != null && clipAt(pl, level, Vec3.atBottomCenterOf(stand).add(0, 1.62, 0),
                                Vec3.atCenterOf(pos), pos) == null) {
                            BlockPos pillar = pillarStand(level, pos, reach);
                            if (pillar != null) stand = pillar;
                        }
                        if (stand == null) {
                            stand = pillarStand(level, pos, reach);
                        }
                        if (stand != null) {
                            stops.add(stand);
                            validStops.add(stand);
                        }
                    }
                }
            }
        }
    }

    /**
     * The nearest stand from which every fluid cell feeding a wet block can be plugged once the block is mined (under
     * a low lintel that can be a block further back than right beside it); null if there is none.
     */
    private BlockPos plugStand(Level level, LocalPlayer p, BlockPos w) {
        List<BlockPos> feed = new ArrayList<>();
        for (Direction d : Direction.values())
            if (d != Direction.DOWN && feedsFrom(level, w.relative(d))) feed.add(w.relative(d));
        if (feed.isEmpty()) return null;
        BlockPos best = null;
        int bestDistSq = Integer.MAX_VALUE;
        int bestN = 0;   // fluid cells pluggable from there: all if it can be, else as many as can (a corner)
        for (int dy = -2; dy <= 1; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    int distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > 13) continue;
                    BlockPos stand = w.offset(dx, dy, dz);
                    if (feed.contains(stand) || feed.contains(stand.above()) || !level.hasChunkAt(stand)) continue;
                    if (!dev.buildtools.Api.solid(level, stand.below())) continue;
                    if (!passable(level, stand) || !passable(level, stand.above())) continue;
                    if (!level.getBlockState(stand).getFluidState().isEmpty() || !level.getBlockState(stand.above()).getFluidState().isEmpty()) continue;
                    Vec3 eye = new Vec3(stand.getX() + 0.5, stand.getY() + 1.62, stand.getZ() + 0.5);
                    if (eye.distanceTo(Vec3.atCenterOf(w)) > 4.2) continue;
                    int n = 0;
                    for (BlockPos f : feed)
                        if (!dev.buildtools.Api.protectedAt(f) && dev.buildtools.Api.canFillAfterBreak(level, p, eye, f, w)) n++;
                    if (n > 0 && n < feed.size() && !dev.buildtools.Api.canFillAfterBreak(level, p, eye, w, w)) continue;   // no way back
                    if (n > bestN || (n == bestN && n > 0 && distSq < bestDistSq)) { best = stand; bestDistSq = distSq; bestN = n; }
                }
            }
        }
        if (SEAL_DEBUG) System.out.println("[seal] plug stand " + w.toShortString() + " -> " + (best == null ? null : best.toShortString()));
        return best;
    }

    /** A stop at most one block away sideways (close enough to try a plug, see startSeal). */
    private static boolean besideStop(List<BlockPos> stops, BlockPos pos) {
        for (BlockPos s : stops)
            if (Math.abs(s.getX() - pos.getX()) <= 1 && Math.abs(s.getZ() - pos.getZ()) <= 1) return true;
        return false;
    }

    /** Goes to the next pass down; false when this was the last one. */
    private boolean nextPass(Level level) {
        if (lastPass) {
            // the leftover pass runs again (up to 3 times) while it gets wet blocks done: a corner with fluid on two
            // sides gets one side plugged per round
            if (!scaffoldCleanupPass && (!leftoverCleanupPass || (cleanupRound < 3 && wetLeft > 0))) {
                boolean first = !leftoverCleanupPass;
                int wetBefore = wetLeft;
                leftoverCleanupPass = true;
                cleanupRound++;
                stops.clear();
                stop = 0;
                deferred.clear();
                retryingDeferred = false;
                allowBridge = true;
                if (tunnel != null) { face = tunnel.maxSlice + 2; updateGuard(); }   // all of it, nothing guarded
                addLeftoverCleanupStops(level);
                if (!first && wetLeft >= wetBefore) { stops.clear(); wetLeft = 0; }   // no headway: stop trying
                if (!stops.isEmpty()) return true;
            }
            if (!scaffoldCleanupPass) {
                scaffoldCleanupPass = true;
                stops.clear();
                stop = 0;
                deferred.clear();
                retryingDeferred = false;
                allowBridge = false;
                addUncoveredScaffoldStops(level, new ArrayList<>(), 4.4 * 4.4);
                if (!stops.isEmpty()) return true;
            }
            return false;
        }
        feetY = Math.max(yBottom, feetY - pass);
        lastPass = feetY == yBottom;
        planPass(level);
        return true;
    }

    // ------------------------------------------------------------------ what to break

    private static boolean protectedOrForbidden(BlockState s, BlockPos p) {
        return dev.buildtools.Api.protectedAt(p);
    }

    private static boolean nextToFluid(Level level, BlockPos p) {
        for (Direction d : Direction.values()) {
            if (d == Direction.DOWN) continue;
            if (!level.getBlockState(p.relative(d)).getFluidState().isEmpty()) return true;
        }
        return false;
    }

    /** A block of the selection this pass (and anything above it that is still there) should break. */
    private boolean wanted(Level level, BlockPos p) {
        if ((ascent.isEmpty() && tunnel == null && p.getY() < feetY) || skipped.contains(p)) return false;
        if (dev.midtown.plan.PeerTraffic.protectsBreakHere(Minecraft.getInstance(), p)) return false; // a bot stands on it
        if (shaft != null && Shaft.inFootprint(shaft, p) && !Shaft.isCarve(shaft, p, feetY)) return false;   // the shaft stays
        if (tunnel != null) {
            // a tunnel: its slices up to the one after the face (and its ramp), scaffolding of ours beside it
            int sl = tunnel.slice(p.getX(), p.getY(), p.getZ());
            if (sl == TunnelPlan.NONE ? !(inSelection(p, 2) && dev.buildtools.Api.isScaffold(level, p)) : sl > face + 1) return false;
        } else if (!inSelection(p) && !(inSelection(p, 2) && dev.buildtools.Api.isScaffold(level, p))) return false;
        BlockState s = level.getBlockState(p);
        if (s.isAir() || !s.getFluidState().isEmpty()) return false;
        if (filter != null && !filter.matches(s)) return false;
        if (filter == null && tunnel != null && isTorch(s)) return false;   // unless explicitly targeted
        float hard = s.getDestroySpeed(level, p);
        if (hard < 0) return false;
        return !protectedOrForbidden(s, p);
    }

    private double reach(LocalPlayer p) {
        return Math.min(4.4, p.blockInteractionRange() - 0.1);
    }

    /** Is there anything to break within reach of a stop (worked out without going there)? */
    private boolean workAt(Level level, BlockPos feet, double reach) {
        Vec3 eye = new Vec3(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
        int r = (int) Math.ceil(reach);
        int minDy = Math.max(-r, feetY - feet.getY());
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = minDy; dy <= r + 1; dy++) {
                    BlockPos b = feet.offset(dx, dy, dz);
                    if (faceDistanceSq(eye, b) > reach * reach) continue;
                    if (wanted(level, b) && !skipWet(level, b)) return true;
                }
            }
        }
        return false;
    }

    /** A block next to water or lava that is not worth a stop: it cannot be sealed (no placing or no junk block). */
    private boolean skipWet(Level level, BlockPos pos) {
        if (!nextToFluid(level, pos)) return false;
        LocalPlayer p = Minecraft.getInstance().player;
        return p == null || !placementEnabled() || dev.buildtools.Api.sealBlock(p) == null;
    }

    /** Sealing is possible: placing is allowed and the player carries a junk block to seal with. */
    private boolean canSeal(LocalPlayer p) {
        if (sealStop != stop) { sealStop = stop; sealsHere = 0; }
        return sealsHere < MAX_SEALS_PER_STOP && placementEnabled() && dev.buildtools.Api.sealBlock(p) != null;
    }

    /**
     * Starts putting a junk block into a fluid cell next to one of the wet blocks in reach (highest first), so that
     * block can be mined without letting the water in. False when none can be sealed from here: those blocks are
     * then left as before ("next to water or lava").
     */
    private boolean startSeal(LocalPlayer p, Level level) {
        draining = false;
        if (wetInReach.isEmpty()) return false;
        Vec3 eye = p.getEyePosition();
        wetInReach.sort((a, b) -> b.getY() - a.getY());
        if (drainStop != stop) { drainStop = stop; drainWait = 0; }
        List<BlockPos> dryingWet = new ArrayList<>();
        for (BlockPos w : wetInReach) {
            boolean onlyDraining = true, anyDraining = false;
            for (Direction d : Direction.values()) {
                if (d == Direction.DOWN) continue;
                BlockPos f = w.relative(d);
                var fs = level.getBlockState(f).getFluidState();
                if (fs.isEmpty() || sealFailed.contains(f)) continue;
                // flowing water or lava: the source that feeds it gets the block, not the current (one block dries
                // the whole stream instead of a block per flowing cell). A stream no source feeds any more drains by
                // itself: waited for. A source out of reach: the current is blocked here, as before.
                BlockPos target = f;
                if (!fs.isSource()) {
                    List<BlockPos> sources = new ArrayList<>();
                    boolean known = upstreamSources(level, f, sources);
                    if (known && sources.isEmpty()) { anyDraining = true; continue; }
                    sources.sort(java.util.Comparator.comparingDouble(s -> eye.distanceToSqr(Vec3.atCenterOf(s))));
                    for (BlockPos s : sources) {
                        if (sealFailed.contains(s) || dev.buildtools.Api.protectedAt(s) || !level.hasChunkAt(s)) continue;
                        if (!dev.buildtools.Api.canFillFrom(level, p, eye, s)) continue;
                        target = s;
                        break;
                    }
                    if (SEAL_DEBUG) System.out.println("[seal] flow " + f.toShortString() + " sources=" + sources.size() + " known=" + known + " -> " + target.toShortString());
                }
                onlyDraining = false;
                if (dev.buildtools.Api.protectedAt(target) || !level.hasChunkAt(target)) continue;
                if (!dev.buildtools.Api.canFillFrom(level, p, eye, target)) continue;
                filler.start(target, dev.buildtools.Api.sealBlock(p));
                sealCell = target;
                sealsHere++;
                return true;
            }
            if (onlyDraining && anyDraining) dryingWet.add(w);
        }
        // blocks wet only from a stream that is running dry: left alone a little while, mined once it is gone
        if (!dryingWet.isEmpty() && drainWait < DRAIN_WAIT_TICKS) {
            wetInReach.removeAll(dryingWet);
            draining = true;
        }
        // the fluid hides behind the block (a wall of water or lava): mine the block, then plug the fluid through the
        // hole straight away, before more than a cell's worth flows in. Only when every fluid cell beside it can be
        // plugged from here once it is gone, and enough junk is at hand.
        net.minecraft.world.item.Item junk = dev.buildtools.Api.sealBlock(p);
        for (BlockPos w : wetInReach) {
            if (p.blockPosition().equals(plugGaveUp.get(w)) || clipTo(p, level, w) == null) continue;   // tried from here already
            int cells = 0, can = 0, blind = 0;
            boolean ok = true;
            for (Direction d : Direction.values()) {
                if (d == Direction.DOWN) continue;
                BlockPos f = w.relative(d);
                if (!feedsFrom(level, f)) continue;
                cells++;
                if (dev.buildtools.Api.protectedAt(f) || !level.hasChunkAt(f)) { ok = false; break; }
                // right next to the block it is worth a try even when the face to click is not in sight yet: the
                // hole gets its block back if the plug fails
                if (sealFailed.contains(f)) continue;
                if (dev.buildtools.Api.canFillAfterBreak(level, p, eye, f, w)) can++;
                else if (close(eye, w)) blind++;
            }
            // a plug that may not close every fluid cell needs the way back: the hole must take its block again
            if (ok && can + blind > 0 && can < cells && !dev.buildtools.Api.canFillAfterBreak(level, p, eye, w, w)) {
                if (SEAL_DEBUG) System.out.println("[seal] no refill from here " + w.toShortString());
                ok = false;
            }
            can += blind;
            // the leftover pass also takes a block of which only some fluid cells can be plugged from here (a
            // corner): the rest are left to the next round, the hole gets its block back meanwhile
            if (ok && can < cells && !(leftoverCleanupPass && can > 0)) ok = false;
            if (SEAL_DEBUG) System.out.println("[seal] plug? " + w.toShortString() + " ok=" + ok + " cells=" + cells + " eye=" + eye);
            if (ok && cells > 0 && junk != null && dev.buildtools.Api.carried(p, junk) >= cells) {
                plugAfter = w;
                wetInReach.clear();
                return false;   // WORK breaks it next
            }
        }
        for (BlockPos w : wetInReach) if ((!leftoverCleanupPass || close(eye, w)) && skipped.add(w)) { nearFluid++; wetSkipped.add(w); if (SEAL_DEBUG) System.out.println("[seal] skip " + w.toShortString()); }   // nothing sealable from here
        wetInReach.clear();
        return false;
    }

    /** Starts a junk block into a fluid cell beside the hole left by {@link #plugAfter}; false when none is left. */
    private boolean startPlug(LocalPlayer p, Level level) {
        net.minecraft.world.item.Item junk = dev.buildtools.Api.sealBlock(p);
        if (junk == null || !placementEnabled()) return false;
        Vec3 eye = p.getEyePosition();
        for (Direction d : Direction.values()) {
            if (d == Direction.DOWN) continue;
            BlockPos f = plugAfter.relative(d);
            if (SEAL_DEBUG && !level.getBlockState(f).getFluidState().isEmpty()) System.out.println("[seal] plug cand " + f.toShortString() + " feeds=" + feedsFrom(level, f) + " failed=" + sealFailed.contains(f) + " src=" + level.getBlockState(f).getFluidState().isSource());
            if (!feedsFrom(level, f) || sealFailed.contains(f)) continue;
            if (!dev.buildtools.Api.canFillFrom(level, p, eye, f)) { sealFailed.add(f); if (SEAL_DEBUG) System.out.println("[seal] plug face hidden " + f.toShortString()); continue; }
            filler.start(f, junk);
            sealCell = f;
            sealsHere++;
            return true;
        }
        // nothing (more) to plug: if fluid still runs into the hole from a cell that could not be plugged, put a
        // block back into the hole so the dig does not flood
        boolean open = false;
        for (Direction d : Direction.values())
            if (d != Direction.DOWN && feedsFrom(level, plugAfter.relative(d))) open = true;
        if (open && !refilling) {
            refilling = true;
            plugGaveUp.put(plugAfter, p.blockPosition());
            if (SEAL_DEBUG) System.out.println("[seal] refill " + plugAfter.toShortString() + " sealed=" + sealed);
            filler.start(plugAfter, junk);
            sealCell = plugAfter;
            return true;
        }
        return false;
    }

    /** The eye is right beside the block (at most a block away sideways): the cleanup pass's stop for it. */
    private static boolean close(Vec3 eye, BlockPos w) {
        return Math.abs(eye.x - (w.getX() + 0.5)) <= 1.6 && Math.abs(eye.z - (w.getZ() + 0.5)) <= 1.6;
    }

    /**
     * The source cells that feed the flowing fluid at {@code f}, followed upstream: up a falling column, sideways to a
     * neighbour of the same fluid that holds more. False when the search ran out (too far, an unloaded chunk): the
     * sources found are then not all of them, and an empty list does not mean the stream is running dry.
     */
    private static boolean upstreamSources(Level level, BlockPos f, List<BlockPos> out) {
        var type = level.getFluidState(f).getType();
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
        Set<BlockPos> seen = new HashSet<>();
        queue.add(f);
        seen.add(f);
        boolean complete = true;
        while (!queue.isEmpty()) {
            BlockPos c = queue.poll();
            var cs = level.getFluidState(c);
            if (cs.isSource()) { out.add(c); continue; }
            boolean falling = cs.hasProperty(net.minecraft.world.level.material.FlowingFluid.FALLING)
                    && cs.getValue(net.minecraft.world.level.material.FlowingFluid.FALLING);
            for (Direction d : Direction.values()) {
                if (d == Direction.DOWN || (falling && d != Direction.UP)) continue;   // a falling cell is fed from above
                BlockPos n = c.relative(d);
                if (seen.contains(n)) continue;
                if (!level.hasChunkAt(n)) { complete = false; continue; }
                var ns = level.getFluidState(n);
                if (ns.isEmpty() || !ns.getType().isSame(type)) continue;
                if (d != Direction.UP && !ns.isSource() && ns.getAmount() <= cs.getAmount()) continue;   // downstream or level
                if (seen.size() >= UPSTREAM_MAX || Math.abs(n.getX() - f.getX()) > 16 || Math.abs(n.getZ() - f.getZ()) > 16
                        || n.getY() - f.getY() > 48) { complete = false; continue; }
                seen.add(n);
                queue.add(n);
            }
        }
        return complete;
    }

    /** A fluid cell that keeps feeding the dig: a source, or flowing fluid from outside the selection. */
    private boolean feedsFrom(Level level, BlockPos f) {
        var fs = level.getBlockState(f).getFluidState();
        if (fs.isEmpty()) return false;
        return fs.isSource() || !inSelection(f);
    }

    private static double faceDistanceSq(Vec3 eye, BlockPos b) {
        double x = Math.max(0, Math.abs(eye.x - b.getX() - 0.5) - 0.5);
        double y = Math.max(0, Math.abs(eye.y - b.getY() - 0.5) - 0.5);
        double z = Math.max(0, Math.abs(eye.z - b.getZ() - 0.5) - 0.5);
        return x*x + y*y + z*z;
    }

    /** The aim at a block's outline if it can be seen from the eye, else null. */
    private static BlockHitResult clipTo(LocalPlayer p, Level level, BlockPos b) {
        Vec3 eye = p.getEyePosition();
        var shape = level.getBlockState(b).getShape(level, b);
        Vec3 to = shape.isEmpty() ? Vec3.atCenterOf(b) : shape.bounds().getCenter().add(b.getX(), b.getY(), b.getZ());
        double range = Math.min(4.4, p.blockInteractionRange() - 0.1);
        if (eye.distanceTo(to) > range) {
            if (faceDistanceSq(eye, b) > range * range) return null;
            BlockHitResult edge = clipAt(p, level, eye, to, b);
            if (edge != null && eye.distanceTo(edge.getLocation()) <= range) return edge;
            Vec3 near = new Vec3(Mth.clamp(eye.x, b.getX() + .01, b.getX() + .99),
                    Mth.clamp(eye.y, b.getY() + .01, b.getY() + .99),
                    Mth.clamp(eye.z, b.getZ() + .01, b.getZ() + .99));
            return eye.distanceTo(near) <= range ? clipAt(p, level, eye, near, b) : null;
        }
        BlockHitResult hit = clipAt(p, level, eye, to, b);
        if (hit != null || shape.isEmpty()) return hit;
        // the line to the middle can graze a block next to it (a wall block under stone, seen from below its top):
        // try points spread over the faces turned to the eye
        var bb = shape.bounds().move(b);
        double[] t = {0.5, 0.2, 0.8};
        for (Direction d : Direction.values()) {
            double fx = d.getStepX() > 0 ? bb.maxX : d.getStepX() < 0 ? bb.minX : 0;
            double fy = d.getStepY() > 0 ? bb.maxY : d.getStepY() < 0 ? bb.minY : 0;
            double fz = d.getStepZ() > 0 ? bb.maxZ : d.getStepZ() < 0 ? bb.minZ : 0;
            if (d.getStepX() != 0 && (eye.x - fx) * d.getStepX() <= 0) continue;   // face turned away
            if (d.getStepY() != 0 && (eye.y - fy) * d.getStepY() <= 0) continue;
            if (d.getStepZ() != 0 && (eye.z - fz) * d.getStepZ() <= 0) continue;
            for (double u : t) for (double v : t) {
                double x = d.getStepX() != 0 ? fx - d.getStepX() * 0.01 : bb.minX + (bb.maxX - bb.minX) * u;
                double y = d.getStepY() != 0 ? fy - d.getStepY() * 0.01 : bb.minY + (bb.maxY - bb.minY) * (d.getStepX() != 0 ? v : u);
                double z = d.getStepZ() != 0 ? fz - d.getStepZ() * 0.01 : bb.minZ + (bb.maxZ - bb.minZ) * v;
                Vec3 at = new Vec3(x, y, z);
                if (eye.distanceTo(at) > range) continue;
                hit = clipAt(p, level, eye, at, b);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static BlockHitResult clipAt(LocalPlayer p, Level level, Vec3 eye, Vec3 to, BlockPos b) {
        BlockHitResult hit = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(b) ? hit : null;
    }

    /** The nearest block in reach that can be seen, or null. */
    private BlockHitResult nextBlock(LocalPlayer p, Level level) {
        Vec3 eye = p.getEyePosition();
        double reach = reach(p);
        int r = (int) Math.ceil(reach);
        BlockPos base = BlockPos.containing(eye);
        List<BlockPos> cand = new ArrayList<>();
        boolean canSeal = canSeal(p);
        wetInReach.clear();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -r; dy <= r; dy++) {
                    BlockPos b = base.offset(dx, dy, dz);
                    if (faceDistanceSq(eye, b) > reach * reach) continue;
                    if (!wanted(level, b)) continue;
                    if (nextToFluid(level, b)) {
                        if (canSeal) wetInReach.add(b);   // sealed first (see startSeal), skipped only if that fails
                        // no junk block yet (the first stops of a dig carry none): left for now, not for good, so a
                        // later stop comes back once the bot has picked some up; skipped for good only if placing is off
                        else if (!placementEnabled() && skipped.add(b)) nearFluid++;
                        continue;
                    }
                    cand.add(b);
                }
            }
        }
        // highest first (nothing is left hanging); below feet break farthest-first so footing stays until last
        int playerY = p.getBlockY();
        // a tunnel: what lies below the feet last (on a pillar that is the pillar itself), then the nearest slice
        // first (the face comes off before what lies behind it), then as below
        if (tunnel != null) cand.sort(java.util.Comparator.comparingInt((BlockPos b) -> b.getY() < playerY ? 1 : 0)
                .thenComparingInt((BlockPos b) -> {
                    int sl = tunnel.slice(b.getX(), b.getY(), b.getZ());
                    return sl == TunnelPlan.NONE ? Integer.MAX_VALUE : sl;
                })
                .thenComparingInt(b -> -b.getY())
                .thenComparingDouble(b -> eye.distanceToSqr(Vec3.atCenterOf(b))));
        else cand.sort((a, b) -> a.getY() != b.getY()
                ? b.getY() - a.getY()
                : (a.getY() < playerY
                        ? Double.compare(eye.distanceToSqr(Vec3.atCenterOf(b)), eye.distanceToSqr(Vec3.atCenterOf(a)))
                        : Double.compare(eye.distanceToSqr(Vec3.atCenterOf(a)), eye.distanceToSqr(Vec3.atCenterOf(b)))));
        for (BlockPos b : cand) {
            if (eye.distanceTo(Vec3.atCenterOf(b)) > reach) {
                BlockHitResult edge = clipTo(p, level, b);
                if (edge != null) return edge;
                continue;
            }
            // aim at the middle of the block's outline, not of its cell: a thin layer (leaf litter, a carpet, snow)
            // lies at the bottom of its cell, and a ray to the cell's centre passes over it
            var shape = level.getBlockState(b).getShape(level, b);
            Vec3 to = shape.isEmpty() ? Vec3.atCenterOf(b) : shape.bounds().getCenter().add(b.getX(), b.getY(), b.getZ());
            BlockHitResult hit = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(b)) return hit;
            // the line to the middle runs into something else (grass or a slab on the cell above a block at the
            // feet): an open face of the block may still be in sight. B2 Los2, 2026-12-12: a row of stairs at the
            // feet along a trench's edge was left "could not get at" in every chunk, the bot standing right beside it.
            if (exposed(level, b)) {
                hit = clipTo(p, level, b);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** Has the block a face open to the air (a neighbour that is not a full block)? Buried blocks are skipped. */
    private static boolean exposed(Level level, BlockPos b) {
        for (Direction d : Direction.values()) {
            BlockPos n = b.relative(d);
            if (!net.minecraft.world.level.block.Block.isShapeFullBlock(level.getBlockState(n).getShape(level, n))) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ tools

    /** Puts the fastest tool for the block in the hand (sparing nearly-broken tools). */
    public static void equipFor(Minecraft mc, LocalPlayer p, BlockState s) {
        int saverThreshold = 5;
        var engine = EngineSelector.current();
        if ("true".equalsIgnoreCase(engine.getSetting("itemSaver"))) {
            String raw = engine.getSetting("itemSaverThreshold");
            if (raw != null) {
                try {
                    saverThreshold = Math.max(saverThreshold, Integer.parseInt(raw.trim()));
                } catch (NumberFormatException ignored) { }
            }
        }
        HotbarController.selectBestTool(mc, p, s, saverThreshold);
    }

    private static java.lang.reflect.Field delayField;
    private static boolean delayLooked;

    /** The game's own pause before the next block can be started (5 ticks after each block in survival), or 0. */
    private static int destroyDelay(Minecraft mc) {
        try {
            if (!delayLooked) {
                delayLooked = true;
                delayField = mc.gameMode.getClass().getDeclaredField("destroyDelay");
                delayField.setAccessible(true);
            }
            return delayField == null ? 0 : delayField.getInt(mc.gameMode);
        } catch (ReflectiveOperationException | RuntimeException e) {
            delayField = null;
            return 0;
        }
    }

    // ------------------------------------------------------------------ steering (routed through BodyController)

    private void hold(boolean forward) {
        Minecraft mc = Minecraft.getInstance();
        if (!BodyController.INSTANCE.acquire(mc, MOTOR_OWNER)) return;
        BodyController.INSTANCE.setMovementKeys(mc, forward, false, false, false, false, false, false);
        keysHeld = forward;
    }

    private void releaseKeys() {
        Minecraft mc = Minecraft.getInstance();
        if (!keysHeld && !BodyController.INSTANCE.isOwnedBy(MOTOR_OWNER)) return;
        BodyController.INSTANCE.releaseIfOwner(mc, MOTOR_OWNER);
        keysHeld = false;
    }

    /** Every client tick: drives clear_area when active, or releases keys if paused. */
    private WorkBoundary boundary;
    private final Set<BlockPos> released = new HashSet<>();
    /**
     * This run built a pillar, let travel place or dig, or dropped sand or gravel: blocks may have landed in a
     * finished chunk stacked under or over this one (trench run 17). Said in the chunk's DONE report, so the fleet
     * gives those chunks another look.
     */
    static volatile boolean disturbedRun;
    public static final String DISTURBED = "placed or dropped blocks around it";
    private int settleWait, settleRescans;
    private boolean settling;

    /** A falling sand or gravel entity over (or in) the area. */
    private boolean fallingOverBoxes(Level level) {
        for (int[] b : boxes) {
            var box = new net.minecraft.world.phys.AABB(b[0], b[1], b[2], b[3] + 1, b[4] + 9, b[5] + 1);
            if (!level.getEntitiesOfClass(net.minecraft.world.entity.item.FallingBlockEntity.class, box).isEmpty()) return true;
        }
        return false;
    }
    /** A wanted block at the top of the area that holds up a short stack of sand or gravel outside it: the
     *  stack is let fall into the area (where it is mined like the rest) instead of leaving the block behind. */
    private boolean releaseFalling(Level level, BlockPos b) {
        if (filter != null || !mayMine(b) || !released.add(b.immutable())) return false;
        int n = 0;
        BlockPos q = b.above();
        while (n < 7 && level.getBlockState(q).getBlock() instanceof net.minecraft.world.level.block.FallingBlock
                && !mayMine(q)) { n++; q = q.above(); }
        if (n == 0 || n > 6) return false;
        for (int i = 1; i <= n; i++) if (dev.buildtools.Api.protectedAt(b.above(i))) return false;
        List<int[]> wider = new ArrayList<>(boxes);
        wider.add(new int[]{b.getX(), b.getY() + 1, b.getZ(), b.getX(), b.getY() + n, b.getZ()});
        boundary = new WorkBoundary(wider, pos -> true, Action.BREAK, Action.PLACE);
        disturbedRun = true;
        System.out.println("[Queue] clear_area lets " + n + " falling block(s) above " + b.toShortString()
                + " drop into the area");
        return true;
    }

    private boolean mayMine(BlockPos target) {
        if (!working || target == null || dev.buildtools.Api.protectedAt(target)) return false;
        for (int[] b : boxes) {
            if (dev.manhattan.jobs.Work.Box.of(b).covers(target.getX(), target.getY(), target.getZ())) return true;
        }
        return false;
    }

    void tick() {
        tickCount++;
        Shaft.tick();
        if (working && (Minecraft.getInstance().player == null || PauseWatch.isPaused())) {
            if (Minecraft.getInstance().player == null) cancel();
            releaseKeys();
            return;
        }
        if ((working || paused) && tickCount % 20 == 0 && fallenUnder() != deepGrant) grantWrites();
        if (working && (pillarChosen || deepGrant)) disturbedRun = true;
        if (working) {
            stepTick = tickCount;
            try {
                (state == State.SEAL && sealBoundary != null ? sealBoundary : boundary).run(this::step);
            } catch (Throwable t) {
                t.printStackTrace();
                failure = "clear_area hit an error (" + t + "). Details are in the game log.";
                releaseShaft();
                working = false;
                activeClear = false;
                end();
            }
        } else if (keysHeld && stepTick < tickCount - 1) {
            releaseKeys();
        }
    }

    private static boolean aim(LocalPlayer p, Vec3 at) {
        Vec3 eye = p.getEyePosition();
        double dx = at.x - eye.x, dy = at.y - eye.y, dz = at.z - eye.z;
        float yaw = BodyController.yawTo(dx, dz);
        float pitch = BodyController.pitchTo(dx, dy, dz);
        float dYaw = Mth.wrapDegrees(yaw - p.getYRot()), dPitch = pitch - p.getXRot();
        BodyController.INSTANCE.aimSmooth(p, yaw, pitch, 60f, 45f);
        return Math.abs(dYaw) < 12f && Math.abs(dPitch) < 12f;
    }

    private static double faceTowards(LocalPlayer p, double x, double z) {
        double dx = x - p.getX(), dz = z - p.getZ();
        float yaw = BodyController.yawTo(dx, dz);
        float err = Mth.wrapDegrees(yaw - p.getYRot());
        BodyController.INSTANCE.aimYawSmooth(p, yaw, 45f);
        double dist = Math.sqrt(dx * dx + dz * dz);
        aligned = Math.abs(err) < 30 || dist >= 2.0;   // close by: turn first, then walk (else it circles the spot)
        return dist;
    }

    private static boolean aligned = true;

    private static boolean passable(Level level, BlockPos c) {
        BlockState s = level.getBlockState(c);
        return s.getCollisionShape(level, c).isEmpty() && s.getFluidState().isEmpty();
    }

    /** A straight walk on level ground: every cell on the line has room and a floor. */
    private static boolean straight(Level level, BlockPos from, BlockPos to) {
        if (from.getY() != to.getY()) return false;
        int n = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
        if (n > 6) return false;
        for (int i = 1; i <= n; i++) {
            double f = i / (double) n;
            BlockPos c = BlockPos.containing(from.getX() + 0.5 + (to.getX() - from.getX()) * f, from.getY(), from.getZ() + 0.5 + (to.getZ() - from.getZ()) * f);
            if (!passable(level, c) || !passable(level, c.above()) || !dev.buildtools.Api.solid(level, c.below())) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ step

    // A tall solid selection has no walkable route to its first pass.
    // Carve a temporary spiral from the outside, leaving the steps for
    // the normal top-down passes. No placement or outside digging.
    private void planAscent(Level level, LocalPlayer player) {
        ascent.clear();
        if (filter != null || shaft != null || tunnel != null || boxes.size() != 1
                || player.getBlockY() != yBottom || yTop - yBottom < 5) return;
        int[] box = boxes.get(0);
        if (box[3] <= box[0] || box[5] <= box[2]) return;
        int x = box[0], z = box[2];
        BlockPos approach = new BlockPos(x - 1, yBottom, z);
        if (!passable(level, approach) || !passable(level, approach.above())
                || !dev.buildtools.Api.solid(level, approach.below())) return;
        ascent.add(approach);
        for (int i = 0; i <= yTop - yBottom; i++) {
            BlockPos floor = new BlockPos(x + ((i + 1) / 2 % 2), yBottom + i, z + (i / 2 % 2));
            if (!level.hasChunkAt(floor) || !dev.buildtools.Api.solid(level, floor)
                    || nextToFluid(level, floor) || dev.buildtools.Api.protectedAt(floor)) {
                ascent.clear();
                return;
            }
            ascent.add(floor.above());
        }
    }

    private void ascend(Minecraft mc, LocalPlayer player, Level level) {
        BlockPos next = ascent.getFirst();
        if (player.blockPosition().equals(next) && player.onGround()) {
            if (midtownTraveling) EngineSelector.current().cancel();
            midtownTraveling = false;
            ascent.removeFirst();
            stateTicks = 0;
            if (ascent.isEmpty()) planPass(level);
            return;
        }
        if (stateTicks > TRAVEL_TIMEOUT || (midtownTraveling && EngineSelector.current().status() == EngineStatus.FAILED)) {
            if (midtownTraveling) EngineSelector.current().cancel();
            midtownTraveling = false;
            needWrites();
            ascent.clear();
            stateTicks = 0;
            return;
        }
        if (midtownTraveling) return;
        if (next.getY() > yBottom) {
            for (BlockPos b : List.of(player.blockPosition().above(2), next, next.above())) {
                if (passable(level, b)) continue;
                BlockHitResult hit = clipTo(player, level, b);
                if (hit == null || !mayMine(b) || !wanted(level, b) || nextToFluid(level, b)
                        || !WorkBoundary.permits(b, Action.BREAK)) {
                    ascent.clear();
                    return;
                }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                equipFor(mc, player, level.getBlockState(b));
                if (aim(player, hit.getLocation())) {
                    breaking = b;
                    breakTicks = 0;
                    fallResets = 0;
                    BodyController.INSTANCE.breakBlockTick(mc, b);
                }
                return;
            }
        }
        releaseKeys();
        EngineSelector.current().goTo(GoalSpec.exact(next));
        midtownTraveling = true;
    }

    /** A falling block (sand, gravel) dropping into {@code pos}. */
    private static boolean fallingInto(Level level, BlockPos pos) {
        return !level.getEntitiesOfClass(net.minecraft.world.entity.item.FallingBlockEntity.class,
                new net.minecraft.world.phys.AABB(pos).expandTowards(0, 3, 0)).isEmpty();
    }

    private int breakLimit(LocalPlayer p, Level level, BlockPos pos) {
        if (!swimmingUp) return BREAK_TIMEOUT;
        // Glass takes 225 ticks and dirt 375 when submerged and floating.
        // Derive the bound from the actual tool and mining penalties.
        float progress = level.getBlockState(pos).getDestroyProgress(p, level, pos);
        if (!(progress > 0)) return BREAK_TIMEOUT;
        return Math.max(BREAK_TIMEOUT, (int) Math.min(20 * 30, Math.ceil(1.0 / progress) + 10));
    }

    private void step() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        Level level = mc.level;
        if (p == null || level == null || mc.gameMode == null) return;
        stateTicks++;
        if (++workTicks % REPORT_EVERY == 0) report("progress");

        // Swim into reach of an explicitly selected overhead column. The
        // escape helper alone has no authority to open the lid.
        if (swimmingUp) {
            BlockPos lid = new BlockPos(p.getBlockX(), yBottom, p.getBlockZ());
            if (!p.isInWater() || !inSelection(lid) || workTicks > 20 * 30) {
                swimmingUp = false;
                releaseKeys();
            } else if (BodyController.INSTANCE.acquire(mc, MOTOR_OWNER)) {
                // Mining while floating is five times slower. Keep ground
                // contact while the ceiling is reachable from the bottom.
                BodyController.INSTANCE.setMovementKeys(mc, false, false, false, false,
                        !p.onGround() || clipTo(p, level, lid) == null, false, false);
                keysHeld = true;
                if (breaking == null) {
                    while (lid.getY() <= yTop && level.getBlockState(lid).isAir()) lid = lid.above();
                    if (lid.getY() > yTop || !level.getFluidState(lid).isEmpty()) {
                        swimmingUp = false;
                        releaseKeys();
                        return;
                    }
                    if (!wanted(level, lid) || nextToFluid(level, lid) || !WorkBoundary.permits(lid, Action.BREAK)) {
                        swimmingUp = false;
                        releaseKeys();
                        return;
                    }
                    BlockHitResult hit = clipTo(p, level, lid);
                    if (hit == null) return;
                    equipFor(mc, p, level.getBlockState(lid));
                    if (!aim(p, hit.getLocation())) return;
                    breaking = lid;
                    breakTicks = 0;
                    fallResets = 0;
                }
            } else return;
        }

        // a block being broken that takes several ticks
        if (breaking != null) {
            tBreak++;
            if (dev.midtown.plan.PeerTraffic.protectsBreakHere(mc, breaking)) {
                BodyController.INSTANCE.stopBreaking(mc); // another bot stepped on it: pick another block
                breaking = null;
                return;
            }
            if (!wanted(level, breaking)) {
                BodyController.INSTANCE.stopBreaking(mc);
                dev.buildtools.Api.forgetScaffold(breaking);
                breaking = null;
                broken++;
            } else if (fallingInto(level, breaking) && fallResets++ < 20 * 60) {
                // sand or gravel from above refills the cell as it is mined (trench r13: a gravel column outside
                // the job over the last block; each fall counted against one block's break timeout)
                breakTicks = 0;
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                aim(p, Vec3.atCenterOf(breaking));
                BodyController.INSTANCE.breakBlockTick(mc, breaking);
                return;
            } else if (++breakTicks > breakLimit(p, level, breaking)) {
                System.out.println("[Queue] clear_area skip " + breaking.toShortString() + ": no progress in " + breakTicks + " ticks ("
                        + level.getBlockState(breaking).getBlock() + ", progress " + level.getBlockState(breaking).getDestroyProgress(p, level, breaking)
                        + ", on ground " + p.onGround() + ", in water " + p.isInWater() + ")");
                skipped.add(breaking);
                BodyController.INSTANCE.stopBreaking(mc);
                breaking = null;
            } else {
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                aim(p, Vec3.atCenterOf(breaking));
                if (!mayMine(breaking) || !WorkBoundary.permits(breaking, Action.BREAK)) {
                    if (releaseFalling(level, breaking)) return;
                    System.out.println("[Queue] clear_area skip " + breaking.toShortString() + ": mayMine " + mayMine(breaking));
                    skipped.add(breaking);
                    BodyController.INSTANCE.stopBreaking(mc);
                    breaking = null;
                    return;
                }
                BodyController.INSTANCE.breakBlockTick(mc, breaking);
                return;
            }
        }

        if (!ascent.isEmpty()) {
            ascend(mc, p, level);
            return;
        }
        switch (state) {
            case WORK -> {
                if (keysHeld) {
                    BodyController.INSTANCE.clearMovementKeys(mc);
                    keysHeld = false;
                }
                BlockHitResult hit;
                if (plugAfter != null) {
                    BlockState ps = level.getBlockState(plugAfter);
                    if (refilling && !ps.isAir() && ps.getFluidState().isEmpty()) {   // the hole has its block back
                        if (skipped.add(plugAfter)) nearFluid++;
                        refilling = false;
                        plugAfter = null;
                        return;
                    }
                    if (!ps.isAir() && ps.getFluidState().isEmpty()) {   // still there: break it
                        hit = clipTo(p, level, plugAfter);
                        if (hit == null) {
                            if (SEAL_DEBUG) System.out.println("[seal] plug target hidden " + plugAfter.toShortString());
                            // Sealed but out of sight from this stand: the cleanup pass tries again from beside it.
                            plugGaveUp.putIfAbsent(plugAfter.immutable(), p.blockPosition());
                            if (skipped.add(plugAfter)) nearFluid++;
                            plugAfter = null;
                            return;
                        }
                    } else {   // gone: plug each fluid cell beside the hole
                        if (startPlug(p, level)) { state = State.SEAL; stateTicks = 0; return; }
                        if (refilling && skipped.add(plugAfter)) nearFluid++;
                        refilling = false;
                        plugAfter = null;
                        return;
                    }
                } else {
                    hit = nextBlock(p, level);
                }
                if (hit == null) {
                    if (startSeal(p, level)) { state = State.SEAL; stateTicks = 0; return; }
                    if (plugAfter != null) return;   // a wall block to mine and plug: next tick
                    if (draining) { drainWait++; return; }   // a stream running dry: mined once it is gone
                    state = State.PICK; stateTicks = 0; item = null; return;
                }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                tBreak++;
                BlockPos b = hit.getBlockPos();
                BlockState s = level.getBlockState(b);
                equipFor(mc, p, s);
                if (!mayMine(b) || !WorkBoundary.permits(b, Action.BREAK)) {
                    if (releaseFalling(level, b)) return;
                    System.out.println("[Queue] clear_area skip " + b.toShortString() + ": mayMine " + mayMine(b));
                    skipped.add(b);
                    BodyController.INSTANCE.stopBreaking(mc);
                    return;
                }
                if (!aim(p, hit.getLocation())) {
                    // still turning: the game's pause between two blocks counts down meanwhile, as it does for a
                    // player who keeps the button held while moving the mouse (nothing is sent while it counts)
                    if (destroyDelay(mc) > 0) mc.gameMode.continueDestroyBlock(b, hit.getDirection());
                    return;
                }
                if (s.getDestroyProgress(p, level, b) >= 1.0f) {   // breaks at once: one per tick
                    mc.gameMode.startDestroyBlock(b, hit.getDirection());
                    p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
                    if (level.getBlockState(b).isAir()) dev.buildtools.Api.forgetScaffold(b);
                    broken++;
                } else {
                    breaking = b;
                    breakTicks = 0;
                    fallResets = 0;
                    BodyController.INSTANCE.breakBlockTick(mc, b);
                }
                return;
            }
            case SEAL -> {   // a junk block into the water or lava beside a block, then back to mining
                tBreak++;
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                int r = filler.tick(mc, p);
                if (r == 0 && stateTicks < 20 * 12) return;
                if (r == 1) {
                    sealed++;
                    // a block that could not be sealed from its own stop may be dry now (this seal closed the
                    // fluid it touched): worth another look
                    for (BlockPos w : wetSkipped) if (!nextToFluid(level, w) && skipped.remove(w)) nearFluid--;
                    wetSkipped.removeIf(w -> !skipped.contains(w));
                } else {
                    filler.cancel();
                    if (SEAL_DEBUG) System.out.println("[seal] filler failed " + sealCell.toShortString() + " r=" + r);
                    sealFailed.add(sealCell);
                }
                sealCell = null;
                state = State.WORK;
                stateTicks = 0;
                return;
            }
            case PICK -> {   // the drops close by, then on
                tPick++;
                if (item == null || !item.isAlive() || stateTicks > PICK_TIMEOUT) {
                    if (item != null && item.isAlive()) ignoredItems.add(item.getId());
                    item = nearestDrop(p, level);
                    stateTicks = 0;
                    if (item == null) {
                        releaseKeys();
                        if (startTorch(level, p)) return;   // a dark tunnel floor: a torch first (state TORCH or CRAFT)
                        state = State.NEXT;
                        stop++;
                        return;
                    }
                }
                double d = faceTowards(p, item.getX(), item.getZ());
                hold(d > 0.3 && aligned);
                return;
            }
            case TORCH -> {   // a wall torch at head height, then on to the next stop
                tOther++;
                BlockPos at = torchWall.relative(torchFace);
                if (level.getBlockState(at).getBlock() instanceof net.minecraft.world.level.block.WallTorchBlock) {
                    torches.add(at.immutable());
                    guardFace = Integer.MIN_VALUE;   // the guard takes the new torch in
                    updateGuard();
                    System.out.println("[Queue] clear_area torch at " + at.toShortString() + " (slice " + tunnel.slice(at.getX(), at.getY(), at.getZ()) + ")");
                    state = State.NEXT;
                    stop++;
                    return;
                }
                if (torchWait > 0) { torchWait--; return; }
                BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
                if (torchClicks >= 3 || stateTicks > 20 * 6 || !level.getBlockState(at).isAir()
                        || !HotbarController.selectItem(mc, p, st -> st.is(net.minecraft.world.item.Items.TORCH))) {
                    torchBad.add(at.immutable());
                    state = State.NEXT;
                    stop++;
                    return;
                }
                if (!aim(p, torchAim)) return;
                if (!WorkBoundary.permits(torchWall.relative(torchFace),Action.PLACE)) return;
                mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(torchAim, torchFace, torchWall, false));
                p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
                torchClicks++;
                torchWait = 4;   // the server's answer before the next try
                return;
            }
            case CRAFT -> {   // the crafting helper makes sticks, then torches; then the torch goes up
                tOther++;
                if (QueueMod.craft.working() && stateTicks < 20 * 90) return;
                if (QueueMod.craft.working()) QueueMod.craft.cancel();
                if (QueueMod.craft.failure() != null) System.out.println("[Queue] clear_area crafting failed: " + QueueMod.craft.failure());
                if (craftStep == 1 && dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.STICK) > 0) {
                    craftStep = 2;
                    if (beginCraftStep(p)) { stateTicks = 0; return; }
                }
                if (dev.buildtools.Api.carried(p, net.minecraft.world.item.Items.TORCH) == 0) {
                    noCraft = true;   // it did not work out: not again for this dig
                    startCraft(p);    // says so, once
                } else if (startTorch(level, p)) {
                    return;
                }
                state = State.NEXT;
                stop++;
                return;
            }
            case WALK -> {
                tWalk++;
                double d = faceTowards(p, target.getX() + 0.5, target.getZ() + 0.5);
                if (d < 0.35) { releaseKeys(); state = State.WORK; stateTicks = 0; return; }
                if (d < lastDist - 0.03) { lastDist = d; stuck = 0; }
                else if (++stuck > WALK_STUCK) {
                    releaseKeys();
                    state = State.TRAVEL;
                    stateTicks = 0;
                    EngineSelector.current().goTo(travelGoal());
                    midtownTraveling = true;
                    return;
                }
                hold(aligned);
                return;
            }
            case EXIT -> {
                tTravel++;
                releaseKeys();
                if (!midtownTraveling) {
                    EngineSelector.current().goTo(GoalSpec.near(exitStand, 1));
                    midtownTraveling = true;
                }
                EngineStatus es = EngineSelector.current().status();
                boolean out = !inFootprint(p.blockPosition()) || p.getBlockY() >= exitStand.getY();
                if (out || es == EngineStatus.DONE || es == EngineStatus.FAILED || es == EngineStatus.IDLE
                        || stateTicks > TRAVEL_TIMEOUT) {
                    EngineSelector.current().cancel();
                    midtownTraveling = false;
                    EngineSelector.current().setNoPlaceArea(KEEP_CLEAR, null);
                    if (!out) System.out.println("[Queue] clear_area could not climb out by digging a step (" + es + ")");
                    finish(level);
                }
                return;
            }
            case TRAVEL -> {
                tTravel++;
                releaseKeys();
                if (!midtownTraveling) {
                    EngineSelector.current().goTo(travelGoal());
                    midtownTraveling = true;
                }
                EngineStatus engStatus = EngineSelector.current().status();
                if (engStatus == EngineStatus.IDLE) {
                    EngineSelector.current().goTo(travelGoal());
                    engStatus = EngineSelector.current().status();
                }
                if (footLeg != null && ((p.blockPosition().equals(footLeg) && p.onGround()) || engStatus == EngineStatus.DONE
                        || engStatus == EngineStatus.FAILED || stateTicks > TRAVEL_TIMEOUT)) {
                    // at the foot (or no way there: straight for the top then): now up the pillar
                    footLeg = null;
                    EngineSelector.current().cancel();
                    grantWrites();   // standing under the job's floor now: the strip the pillar climbs is granted
                    EngineSelector.current().goTo(travelGoal());
                    stateTicks = 0;
                    travelBest = Double.MAX_VALUE;
                    return;
                }
                // a pillar-beside stand is only worth it at its height: climb all the way
                boolean closeWithWork = !exactTarget && p.blockPosition().distSqr(target) <= 4 && workAt(level, p.blockPosition(), reach(p));
                // a pillar-beside stand counts once standing on it, not at the top of the last jump
                boolean arrived = p.blockPosition().equals(target) && (!exactTarget || p.onGround());
                if (arrived || engStatus == EngineStatus.DONE || closeWithWork) {
                    EngineSelector.current().cancel();
                    midtownTraveling = false;
                    state = State.WORK;
                    stateTicks = 0;
                    return;
                }
                double d = Math.sqrt(p.blockPosition().distSqr(target));
                if (d < travelBest - 1) { travelBest = d; stateTicks = 0; }
                if (engStatus == EngineStatus.FAILED || stateTicks > TRAVEL_TIMEOUT) {
                    EngineSelector.current().cancel();
                    midtownTraveling = false;
                    if (workAt(level, p.blockPosition(), reach(p))) {
                        state = State.WORK;
                        stateTicks = 0;
                        return;
                    }
                    travelFails++;
                    needWrites();
                    state = State.NEXT;
                    if (boxedIn(p.blockPosition(), stateTicks)) return;   // retry this stop once we can move again
                    stop++;
                    return;
                }
                return;
            }
            default -> { }
        }

        // NEXT: the next stop that has something to do
        tOther++;
        if (boxedWait > 0) { boxedWait--; return; }
        if (teardownTop != null && tearDown(mc, p, level)) return;
        exactTarget = false;
        pillarChosen = false;
        releaseKeys();
        double reach = reach(p);
        int checked = 0;
        while (true) {
            if (stop >= stops.size()) {
                if (!deferred.isEmpty()) {
                    if (!retryingDeferred) {   // the digging may have opened a way meanwhile
                        retryingDeferred = true;
                        stops.clear();
                        stops.addAll(deferred);
                        deferred.clear();
                        stop = 0;
                        continue;
                    }
                    if (!scaffoldCleanupPass && !allowBridge && deferred.size() >= BRIDGE_WORTH) {
                        // spots only reachable over a gap: bridge to them before moving down a pass so upper blocks aren't stranded
                        allowBridge = true;
                        Util.msg("Part of the area lies behind a gap; bridging to it once, now that everything else is done.");
                        stops.clear();
                        stops.addAll(deferred);
                        deferred.clear();
                        stop = 0;
                        continue;
                    }
                    gapSkipped += deferred.size();
                    deferred.clear();
                }
                if (lastPass && settleWait < 20 * 15 && fallingOverBoxes(level)) {
                    settleWait++;   // sand or gravel still falling into the area: it is mined once it lands
                    if (!settling) { settling = true; System.out.println("[Queue] clear_area waits for falling blocks to land"); }
                    return;
                }
                if (settling && settleRescans < 2) {   // landed: look for leftovers once more
                    settling = false;
                    settleRescans++;
                    leftoverCleanupPass = false;
                    scaffoldCleanupPass = false;
                    cleanupRound = 0;
                }
                if (!nextPass(level)) {
                    if (tunnel != null || !startExit(level, p)) finish(level);   // a tunnel is walked out of, not climbed
                    return;
                }
                sortByTunnel();
                continue;
            }
            BlockPos s = stops.get(stop);
            if (++checked > 400) return;   // carry on next tick
            if (tunnel != null) {
                face = faceOf(s);
                updateGuard();   // before workAt: our own guard must not hide this stop's face from it
            }
            if (tunnel != null && tallStops.contains(s)) {
                // the top rows of a high tunnel: from a pillar up to the stop itself, only while some are out of
                // the floor's reach (else the floor stop of the next face takes the rest)
                if (!topWork(level, s, reach) || !pillarUp(level, s)) { stop++; continue; }
                target = s;
                exactTarget = true;
                pillarChosen = true;
                break;
            }
            if (tunnel != null && !dev.buildtools.Api.solid(level, s.below()) && pillarUp(level, s) && workAt(level, s, reach)) {
                target = s;   // a leftover high up in the tunnel: pillar straight up to it
                exactTarget = true;
                pillarChosen = true;
                break;
            }
            if (!workAt(level, s, reach)) { stop++; continue; }
            if (s.equals(p.blockPosition()) && p.onGround()
                    && (filter != null || shaft == null && tunnel == null)) {
                target = s;
                break;
            }
            if (!dev.buildtools.Api.solid(level, s.below())) {
                BlockPos lower = lowerFloorStop(level, s, reach);
                if (lower == null) lower = groundStop(level, s, reach);
                if (lower != null) {
                    target = lower;
                    break;
                }
                // Floating block high above the trench floor: pillar up beside it rather than abandoning it.
                BlockPos beside = pillarStand(level, s, reach);
                if (beside != null) {
                    target = beside;
                    exactTarget = true;
                    pillarChosen = true;
                    break;
                }
                stop++;
                continue;
            }
            if (precarious(level, s.below())) {
                // the stop stands on a lone pillar top or a floating block that is itself to be cleared:
                // climbing up there means pillaring next to it, mining its own footing and dropping off again
                BlockPos ground = groundStop(level, s, reach);
                if (ground != null) { target = ground; break; }
                // too high to reach from the ground: pillar up beside it rather than standing on it, so the last
                // block broken under the feet is our own column (a one block drop) instead of a long fall
                BlockPos beside = pillarStand(level, s, reach);
                if (beside != null) { target = beside; exactTarget = true; pillarChosen = true; break; }
            }
            target = s;
            break;
        }
        if (filter != null || (leftoverCleanupPass && wanted(level, target.above(6)))) exactTarget = true;
        if ((shaftStops.contains(stops.get(stop)) || plugStops.contains(stops.get(stop)))
                && target.equals(stops.get(stop))) exactTarget = true;   // on the step itself
        // no bridging over gaps just to build it and tear it down again: a stop that can only be reached by placing
        // blocks in mid-air waits (the digging may open a way) and is only bridged at the end, if it is worth it
        if (!allowBridge && !exactTarget && !p.blockPosition().equals(target)
                && !straight(level, p.blockPosition(), target) && !reachableDry(level, p.blockPosition(), target)) {
            deferred.add(stops.get(stop));
            stop++;
            return;
        }
        stateTicks = 0;
        updateGuard();   // a tunnel: the path engine stays out of what lies beyond this stop's face
        System.out.println("[Queue] clear_area stop " + (stop + 1) + "/" + stops.size() + (tunnel != null ? " face=" + face : " y=" + feetY) + ": "
                + stops.get(stop).toShortString() + " -> stand " + target.toShortString() + (exactTarget ? " (pillar beside)" : ""));
        armTeardown(level);
        if (p.blockPosition().equals(target)) { state = State.WORK; return; }
        // a stand on top of a pillar is reached only by building that pillar: no failed route first (trench r10:
        // one-stop leftover runs began afresh each retry and never got the grant)
        if (exactTarget) needWrites();
        if (footLeg == null && straight(level, p.blockPosition(), target)) {
            state = State.WALK;
            lastDist = Double.MAX_VALUE;
            stuck = 0;
            return;
        }
        state = State.TRAVEL;
        travelBest = Double.MAX_VALUE;
        EngineSelector.current().goTo(travelGoal());
        midtownTraveling = true;
    }

    private static final int BRIDGE_WORTH = 1;

    /** Instant path failures in a row from one spot before it counts as boxed in, and how long to wait each time. */
    private static final int BOXED_FAILS = 6, BOXED_WAIT_TICKS = 20 * 5, BOXED_MAX_WAITS = 24;
    private BlockPos boxedAt;
    private int boxedFails, boxedWait, boxedWaits;

    /**
     * Is the bot boxed in rather than this stop out of reach? A path that fails within a few ticks, again and again
     * from the same block, means nothing can be reached from here (stuck halfway up its own pillar, say), not that
     * the stops are unreachable: writing them all off would end the clear with most of it left. Then it waits and
     * tries the same stop again, up to about two minutes, before it goes on as before.
     */
    private boolean boxedIn(BlockPos at, int ticksTried) {
        if (ticksTried > 10 || !at.equals(boxedAt)) {
            boxedAt = at;
            boxedFails = ticksTried > 10 ? 0 : 1;
            boxedWaits = 0;
            return false;
        }
        needWrites();
        if (++boxedFails < BOXED_FAILS || boxedWaits >= BOXED_MAX_WAITS) return false;
        if (boxedWaits == 0) {
            Util.msg("No way anywhere from " + at.toShortString() + " right now; waiting and trying again instead of giving up on the area.");
        }
        boxedWaits++;
        boxedFails = 0;
        boxedWait = BOXED_WAIT_TICKS;
        EngineSelector.current().cancel();
        return true;
    }

    /** Can a block in the way be dug or walked through, i.e. is the cell no fluid, no bedrock and not protected? */
    private boolean openCell(Level level, BlockPos c) {
        BlockState s = level.getBlockState(c);
        if (!s.getFluidState().isEmpty()) return false;
        if (s.getCollisionShape(level, c).isEmpty()) return true;
        return s.getDestroySpeed(level, c) >= 0 && !protectedOrForbidden(s, c);
    }

    /**
     * Is {@code to} reachable from {@code from} without placing a single block: walking, jumping up one, dropping
     * down three, digging through walls? (Only a gap with no floor stops it.) A search of at most 20000 cells.
     */
    private boolean reachableDry(Level level, BlockPos from, BlockPos to) {
        final int pad = 12;
        int minX = Math.min(from.getX(), to.getX()) - pad, maxX = Math.max(from.getX(), to.getX()) + pad;
        int minY = Math.min(from.getY(), to.getY()) - pad, maxY = Math.max(from.getY(), to.getY()) + pad;
        int minZ = Math.min(from.getZ(), to.getZ()) - pad, maxZ = Math.max(from.getZ(), to.getZ()) + pad;
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        queue.add(from);
        seen.add(from.asLong());
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int[] drops = {0, 1, -1, -2, -3};
        int visited = 0;
        while (!queue.isEmpty() && visited++ < 20000) {
            BlockPos n = queue.poll();
            if (n.distSqr(to) <= 2) return true;
            for (int[] d : dirs) {
                BlockPos side = n.offset(d[0], 0, d[1]);
                if (!level.hasChunkAt(side)) continue;
                boolean sideOpen = openCell(level, side) && openCell(level, side.above());
                for (int dy : drops) {
                    if (dy <= 0 && !sideOpen) continue;   // walking or dropping off needs the cell beside; stepping up does not
                    BlockPos m = n.offset(d[0], dy, d[1]);
                    if (m.getX() < minX || m.getX() > maxX || m.getY() < minY || m.getY() > maxY
                            || m.getZ() < minZ || m.getZ() > maxZ) continue;
                    if (seen.contains(m.asLong()) || !level.hasChunkAt(m)) continue;
                    if (!openCell(level, m) || !openCell(level, m.above())) continue;
                    if (dy > 0 && !openCell(level, n.above(2))) continue;
                    boolean column = true;
                    for (int k = 1; k < -dy && column; k++) column = openCell(level, side.below(k));
                    if (!column || !dev.buildtools.Api.solid(level, m.below())) continue;
                    seen.add(m.asLong());
                    queue.add(m);
                }
            }
        }
        return false;
    }

    /** A support block that is itself to be cleared (now or in a later pass) and has at most one solid block beside it (a 1x1 pillar top or a floating block). */
    private boolean precarious(Level level, BlockPos support) {
        // to be cleared in this pass or a later one (wanted() only looks at this pass)
        if (!inSelection(support) || skipped.contains(support)) return false;
        if (shaft != null && Shaft.inFootprint(shaft, support)) return false;   // a step of the shaft is a steady floor
        BlockState st = level.getBlockState(support);
        if (st.isAir() || !st.getFluidState().isEmpty() || st.getDestroySpeed(level, support) < 0) return false;
        // at most one solid side: a lone pillar, a floating block, or such a pillar with our own scaffold column
        // beside it (solid terrain to stand on has more)
        int sides = 0;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (dev.buildtools.Api.solid(level, support.relative(d))) sides++;
        }
        return sides <= 1;
    }

    /**
     * A stand on steady ground near {@code s} (up to 7 below, 3 to the side) from where {@link #workAt}
     * still finds blocks to break; the nearest, highest one. Null if there is none.
     */
    private BlockPos groundStop(Level level, BlockPos s, double reach) {
        BlockPos best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int dy = 0; dy <= 7; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    int score = (dx * dx + dz * dz) * 4 + dy;
                    if (score >= bestScore) continue;
                    BlockPos c = s.offset(dx, -dy, dz);
                    if (!level.hasChunkAt(c) || underFloor(c, s)) continue;
                    if (!passable(level, c) || !passable(level, c.above())) continue;
                    if (!dev.buildtools.Api.solid(level, c.below()) || precarious(level, c.below())) continue;
                    if (!workAt(level, c, reach)) continue;
                    best = c;
                    bestScore = score;
                }
            }
        }
        return best;
    }

    private GoalSpec travelGoal() {
        if (footLeg != null) return GoalSpec.exact(footLeg);
        return exactTarget ? GoalSpec.exact(target) : GoalSpec.near(target, 2);
    }

    /**
     * A spot in the air next to {@code s} (same level or up to two lower) above a clear column down to steady ground
     * (at most 19 deep), from where {@link #workAt} finds blocks to break: Midtown pillars straight up to it.
     * The lowest such column wins. Null if there is none.
     */
    private BlockPos pillarStand(Level level, BlockPos s, double reach) {
        // straight under the block too (stand 2 below it): an overhang at the top of a sloped wall has only
        // columns outside the job's boxes beside it, where travel may not place (trench r9: 65 blocks at y 80-81)
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}, {0, 0}};
        BlockPos best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int dy = -2; dy <= 0; dy++) {
            for (int[] d : dirs) {
                if (d[0] == 0 && d[1] == 0 && dy != -2) continue;
                BlockPos c = s.offset(d[0], dy, d[1]);
                if (!level.hasChunkAt(c) || !passable(level, c) || !passable(level, c.above())) continue;
                int h = 0;
                BlockPos q = c.below();
                while (h < 20 && level.hasChunkAt(q) && passable(level, q) && level.getBlockState(q).getFluidState().isEmpty()) {
                    q = q.below();
                    h++;
                }
                // the floor here is this section's: a wide cleared floor further down is an earlier section of the
                // same dig, not a pit (trench r11: every overhang over the cleared trench had "no stand")
                if (h == 0 || h >= 20 || (underFloor(q.above(), s) && !openFloor(level, q.above()))) continue;
                if (!dev.buildtools.Api.solid(level, q) || precarious(level, q)) continue;
                if (!workAt(level, c, reach)) continue;
                int score = h * 4 + Math.abs(d[0]) + Math.abs(d[1]) + (inFootprint(c) ? 0 : 200);   // its pillar needs a write grant
                if (score < bestScore) { best = c; bestScore = score; }
            }
        }
        return best;
    }

    /** Remembers this stop's pillar for {@link #tearDown} when its foot lies below the job's floor. */
    private void armTeardown(Level level) {
        teardownTop = null;
        footLeg = null;
        if (!pillarChosen || !exactTarget) return;
        BlockPos q = target.below();
        int h = 0;
        while (h < 24 && level.hasChunkAt(q) && passable(level, q)) { q = q.below(); h++; }
        int footY = q.getY() + 1;
        LocalPlayer pl = Minecraft.getInstance().player;
        if (h >= 3 && dev.buildtools.Api.solid(level, q) && pl != null
                && !(pl.getBlockX() == target.getX() && pl.getBlockZ() == target.getZ() && pl.getBlockY() >= footY))
            footLeg = new BlockPos(target.getX(), footY, target.getZ());
        if (h == 0 || footY >= floorAt(stops.get(stop)) - 1) return;   // inside the job: cleared with the rest
        teardownTop = target.below().immutable();
        teardownFootY = footY;
        teardownBlock = null;
        teardownTicks = 0;
    }

    /**
     * Digs the pillar under the player back down to its foot, one block under the feet at a time. False once there
     * is nothing (more) to dig: the player is off the column or stands on its foot.
     */
    private boolean tearDown(Minecraft mc, LocalPlayer p, Level level) {
        BlockPos under = p.blockPosition().below();
        boolean onColumn = p.getBlockX() == teardownTop.getX() && p.getBlockZ() == teardownTop.getZ()
                && under.getY() >= teardownFootY && under.getY() <= teardownTop.getY();
        BlockPos next = null;   // highest block of the column still standing
        int left = 0;
        for (int y = teardownTop.getY(); y >= teardownFootY; y--) {
            BlockPos c = new BlockPos(teardownTop.getX(), y, teardownTop.getZ());
            if (level.hasChunkAt(c) && !passable(level, c)) { left++; if (next == null) next = c; }
        }
        BlockPos aimAt = onColumn ? under : next;
        // off the column (knocked off, or the last blocks under a drop): mined from beside it while in reach
        boolean reachable = aimAt != null && (onColumn || (faceDistanceSq(p.getEyePosition(), aimAt) <= 4.4 * 4.4
                && clipAt(p, level, p.getEyePosition(), Vec3.atCenterOf(aimAt), aimAt) != null));
        if (left == 0 || !reachable || teardownTicks > 20 * 60) {
            System.out.println("[Queue] clear_area pillar at " + teardownTop.getX() + ", " + teardownTop.getZ()
                    + (left == 0 ? " taken down" : ": " + left + " blocks left (" + (teardownTicks > 20 * 60 ? "timed out" : "out of reach") + ")"));
            BodyController.INSTANCE.stopBreaking(mc);
            teardownTop = null;
            return false;
        }
        teardownTicks++;
        releaseKeys();
        if (onColumn && !p.onGround()) return true;   // dropping onto the next block
        BlockState s = level.getBlockState(aimAt);
        if (s.isAir() || passable(level, aimAt)) return true;
        BodyController.INSTANCE.acquire(mc, MOTOR_OWNER);
        if (!aimAt.equals(teardownBlock)) { teardownBlock = aimAt.immutable(); BodyController.INSTANCE.stopBreaking(mc); }
        equipFor(mc, p, s);
        if (aim(p, Vec3.atCenterOf(aimAt))) BodyController.INSTANCE.breakBlockTick(mc, aimAt, true);
        return true;
    }

    /** A cleared floor around {@code foot}: most of the 5x5 around it is standable, unlike a pit or a cave. */
    private static boolean openFloor(Level level, BlockPos foot) {
        int open = 0;
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++) {
                BlockPos c = foot.offset(dx, 0, dz);
                if (level.hasChunkAt(c) && passable(level, c) && passable(level, c.above())
                        && dev.buildtools.Api.solid(level, c.below())) open++;
            }
        return open >= 15;
    }

    /** Looks 1..3 blocks below {@code s} for a solid floor where {@link #workAt} still finds blocks to break. */
    private BlockPos lowerFloorStop(Level level, BlockPos s, double reach) {
        for (int d = 1; d <= 3; d++) {
            BlockPos lowerStop = s.below(d);
            if (underFloor(lowerStop, s)) break;
            if (!dev.buildtools.Api.solid(level, lowerStop.below())) continue;
            if (precarious(level, lowerStop.below())) continue;
            if (!passable(level, lowerStop)) continue;
            if (!passable(level, lowerStop.above()) && !wanted(level, lowerStop.above())) continue;
            if (workAt(level, lowerStop, reach)) return lowerStop;
        }
        return null;
    }

    private ItemEntity nearestDrop(LocalPlayer p, Level level) {
        // A pitch toward a drop cannot tell whether there is a safe floor.
        // Leave loose items until the descending column reaches the bottom.
        if (tunnel == null && p.getBlockY() > yBottom + 1 && inSelection(p.blockPosition().below())) return null;
        ItemEntity best = null;
        double bestD = 36;
        for (ItemEntity e : level.getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(6, 2, 6))) {
            if (!e.isAlive() || ignoredItems.contains(e.getId()) || e.tickCount < 8) continue;
            if (Math.abs(e.getY() - p.getY()) > 1.2) continue;
            if (!straight(level, p.blockPosition(), BlockPos.containing(e.getX(), p.getY(), e.getZ()))) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD) { bestD = d; best = e; }
        }
        return best;
    }

    /** Remembers the boxes just cleared: Midtown keeps them free of pillar blocks while it has another way. */
    private void rememberCleared(Level level) {
        if (clearedWorld != level) {
            cleared.clear();
            clearedWorld = level;
        }
        for (int[] b : boxes) {
            cleared.addLast(new Area(b[0], b[1], b[2], b[3], b[4], b[5]));
            while (cleared.size() > CLEARED_MAX) cleared.removeFirst();
        }
        EngineSelector.current().setSoftNoPlaceArea(CLEARED, new ArrayList<>(cleared));
    }

    /** This jar's version, on the "done" line so a failure record shows which build the bot ran. */
    private static final String VERSION = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("manhattan")
            .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");

    private void finish(Level level) {
        if (filter == null) rememberCleared(level);
        int left = 0, wet = 0, guarded = 0;
        outer:
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!level.hasChunkAt(pos)) continue;
                        if (shaft != null && Shaft.inFootprint(shaft, pos) && !Shaft.isCarve(shaft, pos, yBottom)) continue;   // the shaft is meant to stay
                        BlockState s = level.getBlockState(pos);
                        if (s.isAir() || !s.getFluidState().isEmpty() || s.getDestroySpeed(level, pos) < 0) continue;
                        if (filter != null && !filter.matches(s)) continue;
                        if (filter == null && tunnel != null && isTorch(s)) continue;   // the tunnel's own lights
                        left++;
                        if (protectedOrForbidden(s, pos)) guarded++;
                        else if (nextToFluid(level, pos)) wet++;
                        else if (left - wet - guarded <= 10) System.out.println("[Queue] clear_area left: " + pos.toShortString() + " "
                                + net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath()
                                + (skipped.contains(pos) ? " skipped" : "") + (pos.getY() < feetY ? " below feet " + feetY : "")
                                + whyLeft(level, pos));
                        if (left > 200_000) break outer;
                    }
                }
            }
        }
        int open = left - wet - guarded;
        if (sealed > 0) Util.msg("Sealed off water or lava with " + sealed + " block" + (sealed == 1 ? "" : "s") + " so the blocks beside it could be mined.");
        if (gapSkipped > 0) Util.msg(gapSkipped + " spot" + (gapSkipped == 1 ? "" : "s") + " across a gap were left rather than bridged and torn down again.");
        result = open;   // what is still worth another go; the wet and protected ones never are
        releaseShaft();
        working = false;
        activeClear = false;
        end();
        int total = Math.max(1, tBreak + tWalk + tTravel + tPick + tOther);
        long secs = (System.currentTimeMillis() - started) / 1000;
        Util.msg("clear_area done: " + broken + " blocks broken in " + Estimate.duration(secs * 20) + ", " + left + " left"
                + (left == 0 ? "." : ": " + wet + " next to water or lava (left alone so nothing floods" + (wet > 0 ? whyUnsealed(placementEnabled()) : "") + ")"
                + (guarded > 0 ? ", " + guarded + " protected" : "") + ", " + open + " it could not get at."));
        Util.msg("Time: breaking " + pct(tBreak, total) + ", walking " + pct(tWalk, total) + ", Midtown paths " + pct(tTravel, total)
                + ", picking up " + pct(tPick, total) + ", planning " + pct(tOther, total) + "."
                + (resumes > 0 ? " Paused " + resumes + " times for other things (eating, fights, bed, chests): "
                        + Estimate.duration(Math.max(0, secs * 20 - workTicks)) + " of it." : ""));
        report("done, left=" + left + " wet=" + wet + " protected=" + guarded + " open=" + open + " v=" + VERSION);
    }

    /**
     * Why a block was left "it could not get at", for the game log: whether the dig still wanted it, how far the bot
     * ended from it and what its eye saw, and the best stand within reach and what lies on the line from there to it.
     * B2 Los2, 2026-12-12: rows of stairs beside the bot were left with 0 blocks broken and nothing in the log to say why.
     */
    private String whyLeft(Level level, BlockPos pos) {
        StringBuilder r = new StringBuilder(" |");
        try {
            if (!wanted(level, pos)) {
                r.append(" not wanted");
                if (dev.midtown.plan.PeerTraffic.protectsBreakHere(Minecraft.getInstance(), pos)) r.append(" (a bot stands on it)");
                else if (tunnel != null && tunnel.slice(pos.getX(), pos.getY(), pos.getZ()) == TunnelPlan.NONE) r.append(" (outside the tunnel)");
                else if (shaft != null && Shaft.inFootprint(shaft, pos)) r.append(" (shaft)");
            }
            LocalPlayer p = Minecraft.getInstance().player;
            if (p != null) {
                Vec3 eye = p.getEyePosition();
                double d = eye.distanceTo(Vec3.atCenterOf(pos));
                r.append(String.format(java.util.Locale.ROOT, " bot %.1f away", d));
                if (d <= reach(p)) r.append(clipTo(p, level, pos) != null ? " in sight" : " hidden by " + lineTo(level, p, eye, pos));
            }
            BlockPos stand = findStand(level, pos, 4.4 * 4.4);
            if (stand == null) {
                BlockPos pillar = pillarStand(level, pos, 4.4);
                r.append(pillar == null ? " no stand" : " pillar " + pillar.toShortString());
            } else {
                r.append(" stand ").append(stand.toShortString());
                if (p != null) r.append(" line ").append(lineTo(level, p, new Vec3(stand.getX() + 0.5, stand.getY() + 1.62, stand.getZ() + 0.5), pos));
            }
            r.append(" nbr ");
            for (Direction dir : Direction.values()) {
                BlockState n = level.getBlockState(pos.relative(dir));
                r.append(dir.getName().charAt(0)).append('=').append(n.isAir() ? "air"
                        : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(n.getBlock()).getPath()).append(dir == Direction.EAST ? "" : ",");
            }
        } catch (RuntimeException e) {
            r.append(" (").append(e.getClass().getSimpleName()).append(')');
        }
        return r.toString();
    }

    /** What the line from {@code eye} to the middle of {@code b}'s outline runs into: "clear", "nothing" or the block. */
    private static String lineTo(Level level, LocalPlayer p, Vec3 eye, BlockPos b) {
        var shape = level.getBlockState(b).getShape(level, b);
        Vec3 to = shape.isEmpty() ? Vec3.atCenterOf(b) : shape.bounds().getCenter().add(b.getX(), b.getY(), b.getZ());
        BlockHitResult hit = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (hit.getType() != HitResult.Type.BLOCK) return "nothing";
        if (hit.getBlockPos().equals(b)) return "clear";
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(level.getBlockState(hit.getBlockPos()).getBlock()).getPath()
                + "@" + hit.getBlockPos().toShortString();
    }

    /** One line in the game log: what it has done so far and where the time went (ticks it was in control). */
    private void report(String what) {
        long secs = (System.currentTimeMillis() - started) / 1000;
        System.out.println("[Queue] clear_area " + what + ": broken=" + broken + " stop=" + Math.min(stop + 1, stops.size()) + "/" + stops.size()
                + " y=" + feetY + " ticks break=" + tBreak + " walk=" + tWalk + " travel=" + tTravel + " pick=" + tPick + " other=" + tOther
                + " working=" + workTicks / 20 + "s total=" + secs + "s resumes=" + resumes + " travelFails=" + travelFails);
    }

    private static String pct(int part, int total) {
        return Math.round(100.0 * part / total) + "%";
    }

    /** Counts remaining breakable blocks inside {@code boxes} using ClearProcess's block filter. */
    /** Blocks of the boxes clear_area leaves because they touch water or lava (0 when none; unloaded parts skipped). */
    public static int countWet(Level level, List<int[]> boxes) {
        if (level == null || boxes == null || boxes.isEmpty()) return 0;
        int count = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int[] b : boxes) {
            if (b == null || b.length < 6) continue;
            for (int x = Math.min(b[0], b[3]); x <= Math.max(b[0], b[3]); x++) {
                for (int z = Math.min(b[2], b[5]); z <= Math.max(b[2], b[5]); z++) {
                    for (int y = Math.min(b[1], b[4]); y <= Math.max(b[1], b[4]); y++) {
                        pos.set(x, y, z);
                        if (!level.hasChunkAt(pos)) continue;
                        if (Shaft.inFootprint(Shaft.current, pos) && !Shaft.isCarve(Shaft.current, pos, Math.min(b[1], b[4]))) continue;
                        BlockState s = level.getBlockState(pos);
                        if (s.isAir() || !s.getFluidState().isEmpty() || s.getDestroySpeed(level, pos) < 0 || isTorch(s)) continue;
                        if (protectedOrForbidden(s, pos)) continue;
                        if (nextToFluid(level, pos)) count++;
                    }
                }
            }
        }
        return count;
    }

    /** The fleet's reason for a chunk whose only leftovers touch water or lava, or null when there are none. */
    public static String wetReason(Level level, List<int[]> boxes) {
        int wet = countWet(level, boxes);
        return wet == 0 ? null : wet + " left next to water or lava" + whyUnsealed(dev.buildtools.Api.placeAllowed()) + " (fill the water, then retry the failed chunks)";
    }

    /** Why the bot could not seal water itself, as ", ..." for a message, or "" when it could have tried. */
    private static String whyUnsealed(boolean enabled) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return "";
        if (!enabled) return ", placing blocks is off so it could not seal the water";
        if (dev.buildtools.Api.sealBlock(p) == null) return ", no junk block (cobblestone, dirt, ...) carried to seal the water with";
        return "";
    }

    public static int countSolid(Level level, List<int[]> boxes) {
        return countSolid(level,boxes,null);
    }

    static int countSolid(Level level, List<int[]> boxes, dev.midtown.api.BlockFilter filter) {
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
                        if (Shaft.inFootprint(Shaft.current, pos) && !Shaft.isCarve(Shaft.current, pos, y0)) continue;   // the stair shaft is meant to stay
                        BlockState s = level.getBlockState(pos);
                        if (filter != null && !filter.matches(s)) continue;
                        if (s.isAir() || !s.getFluidState().isEmpty() || isTorch(s)) continue;   // a torch is no block left to dig (tunnels keep theirs)
                        if (s.is(net.minecraft.world.level.block.Blocks.BEDROCK)
                                || s.is(net.minecraft.world.level.block.Blocks.END_PORTAL_FRAME)) continue;
                        if (s.getDestroySpeed(level, pos) < 0) continue;
                        if (protectedOrForbidden(s, pos) || nextToFluid(level, pos)) continue;
                        count++;
                    }
                }
            }
        }
        return count;
    }
}

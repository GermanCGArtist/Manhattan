package dev.buildtools;
import dev.manhattan.WorkBoundary;
import dev.manhattan.jobs.Work.Action;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

/**
 * Does one action the way a player would: look at the right spot (smooth turn), then click.
 *   BLOCK  - put a throwaway block into the cell (replaces water, air, ...)
 *   WATER  - empty a water bucket into the cell (makes a source block)
 *   PICKUP - scoop the water source in the cell with an empty bucket
 *   BREAK  - break the block in the cell (with the fastest tool)
 * Buckets are used along the player's real line of sight (the server traces it again), so a bucket is only emptied
 * or filled once that line really ends on the intended face. Before, a turn that was still 6 degrees off could empty
 * the bucket on the top of a trench wall, outside the area.
 * The caller keeps the player within reach (see canReach) and calls tick() every game tick.
 */
final class Placer {
    enum Mode { BLOCK, WATER, PICKUP, BREAK }

    enum Status { WORKING, DONE, FAILED }

    private record Click(BlockPos against, Direction face, Vec3 aim) {}

    static final double REACH = 4.4;
    private static final int MAX_ACTIONS = 4;
    private static final int WALK_TIMEOUT = 20 * 30;
    private static final int ACT_TIMEOUT = 20 * 8;
    private static final int RAY_TRIES = 12;   // ticks of fine aiming at one face before another face is tried

    /** When set, BLOCK mode places this item (if carried) instead of any throwaway block. */
    static Item preferred;

    private Mode mode = Mode.BLOCK;
    private int waterBefore;     // PICKUP: water buckets carried when the scoop started (done = one more)
    private BlockPos target;
    private int walkTicks, actTicks, cooldown, actions, rayMiss;
    private boolean breaking;
    private final Set<String> badFaces = new HashSet<>();   // faces whose line of sight kept ending elsewhere
    private String failure = "";

    BlockPos target() {
        return target;
    }

    Mode mode() {
        return mode;
    }

    String failure() {
        return failure;
    }

    void start(BlockPos target, Mode mode) {
        start(target, mode, -1);
    }

    /** waterBuckets: for a scoop, the water buckets carried before it (-1 = not counted: the source must vanish). */
    void start(BlockPos target, Mode mode, int waterBuckets) {
        this.target = target;
        this.mode = mode;
        this.waterBefore = waterBuckets;
        walkTicks = 0;
        actTicks = 0;
        cooldown = 0;
        actions = 0;
        rayMiss = 0;
        breaking = false;
        badFaces.clear();
        failure = "";
    }

    /** Whether a click on the target is possible from where the player stands right now. */
    boolean canReach(Minecraft mc, LocalPlayer p) {
        return findClick(mc, p) != null;
    }

    /** Whether the cell has a solid neighbour to click against (so it can be placed into at all). */
    static boolean hasClickable(Level level, BlockPos cell) {
        for (Direction d : Direction.values()) {
            if (Util.isSolid(level, cell.relative(d))) return true;
        }
        return false;
    }

    /** Could a block be put into the cell from an eye at this point (a solid face of a neighbour visible and in reach)? */
    static boolean placeableFrom(Level level, LocalPlayer p, Vec3 eye, BlockPos cell) {
        return placeableFrom(level, p, eye, cell, null);
    }

    /** As above, as if the block at {@code gone} were already broken (it does not hide a face and is no support). */
    static boolean placeableFrom(Level level, LocalPlayer p, Vec3 eye, BlockPos cell, BlockPos gone) {
        for (Direction d : Direction.values()) {
            BlockPos n = cell.relative(d);
            if (n.equals(gone) || !Util.isSolid(level, n)) continue;
            Direction face = d.getOpposite();
            if (findFaceAim(level, p, eye, n, face, REACH - 0.15, gone) != null) return true;
        }
        return false;
    }

    /** Could the block in the cell be broken from an eye at this point? */
    static boolean breakableFrom(Level level, LocalPlayer p, Vec3 eye, BlockPos cell) {
        return breakAim(level, p, eye, cell, REACH - 0.15) != null;
    }

    /**
     * A point of the block to aim at for breaking it: its middle, or else any visible point of a face (U1 East Airport,
     * 2026-12-11: the pit's rim over water under the floor, at the feet of a bot on the floor, shows only the lower part
     * of its side; its middle is behind the block over it).
     */
    static Vec3 breakAim(Level level, LocalPlayer p, Vec3 eye, BlockPos cell, double maxReach) {
        Vec3 aim = Vec3.atCenterOf(cell);
        if (eye.distanceTo(aim) <= maxReach) {
            BlockHitResult hit = level.clip(new ClipContext(eye, aim, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(cell)) return aim;
        }
        for (Direction face : Direction.values()) {
            Vec3 c = Vec3.atCenterOf(cell).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
            if (c.subtract(eye).dot(new Vec3(face.getStepX(), face.getStepY(), face.getStepZ())) >= 0) continue;   // its back
            Vec3 a = findFaceAim(level, p, eye, cell, face, maxReach);
            if (a != null) return a;
        }
        return null;
    }

    /** Returns a visible aim point on {@code face} of {@code n} within {@code maxReach}, or null. */
    private static Vec3 findFaceAim(Level level, LocalPlayer p, Vec3 eye, BlockPos n, Direction face, double maxReach) {
        return findFaceAim(level, p, eye, n, face, maxReach, null);
    }

    private static Vec3 findFaceAim(Level level, LocalPlayer p, Vec3 eye, BlockPos n, Direction face, double maxReach,
                                    BlockPos gone) {
        Vec3 center = Vec3.atCenterOf(n).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
        if (eye.distanceTo(center) <= maxReach && faceVisible(level, p, eye, n, face, center, gone)) return center;
        if (face.getAxis().isHorizontal()) {
            for (double dy : new double[]{0.28, -0.28}) {
                Vec3 cand = center.add(0, dy, 0);
                if (eye.distanceTo(cand) <= maxReach && faceVisible(level, p, eye, n, face, cand, gone)) return cand;
            }
        } else {
            for (double[] off : new double[][]{{0.25, 0}, {-0.25, 0}, {0, 0.25}, {0, -0.25}}) {
                Vec3 cand = center.add(off[0], 0, off[1]);
                if (eye.distanceTo(cand) <= maxReach && faceVisible(level, p, eye, n, face, cand, gone)) return cand;
            }
        }
        // down (or along) a narrow hole the middle of the face is hidden by the hole's rim; its far edge is not
        // (U1 East Airport, 2026-12-11: 1x1 water shafts under the pit floor ended "0 cells filled")
        for (double[] off : edgeOffsets(face)) {
            Vec3 cand = center.add(off[0], off[1], off[2]);
            if (eye.distanceTo(cand) <= maxReach && faceVisible(level, p, eye, n, face, cand, gone)) return cand;
        }
        return null;
    }

    private static final double EDGE = 0.43;

    /** Offsets from a face's middle to points near its edges and corners. */
    private static double[][] edgeOffsets(Direction face) {
        double e = EDGE;
        return switch (face.getAxis()) {
            case Y -> new double[][]{{e, 0, 0}, {-e, 0, 0}, {0, 0, e}, {0, 0, -e}, {e, 0, e}, {e, 0, -e}, {-e, 0, e}, {-e, 0, -e}};
            case X -> new double[][]{{0, 0, e}, {0, 0, -e}, {0, e, 0}, {0, -e, 0}, {0, -e, e}, {0, -e, -e}, {0, e, e}, {0, e, -e}};
            case Z -> new double[][]{{e, 0, 0}, {-e, 0, 0}, {0, e, 0}, {0, -e, 0}, {e, -e, 0}, {-e, -e, 0}, {e, e, 0}, {-e, e, 0}};
        };
    }

    /** The straight line from the eye to the aim point ends on exactly that face. */
    private static boolean faceVisible(Level level, LocalPlayer p, Vec3 eye, BlockPos n, Direction face, Vec3 aim) {
        return faceVisible(level, p, eye, n, face, aim, null);
    }

    private static boolean faceVisible(Level level, LocalPlayer p, Vec3 eye, BlockPos n, Direction face, Vec3 aim,
                                       BlockPos gone) {
        Vec3 end = aim.subtract(face.getStepX() * 0.02, face.getStepY() * 0.02, face.getStepZ() * 0.02);
        BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        if (gone != null && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(gone)) {
            // look on past the block that will be broken first: from just behind where the line leaves it
            Vec3 dir = end.subtract(eye).normalize();
            Vec3 from = hit.getLocation().add(dir.scale(0.001));   // a hit on a +x/+y/+z face lies on the cell outside
            for (int i = 0; i < 40 && net.minecraft.core.BlockPos.containing(from).equals(gone); i++) from = from.add(dir.scale(0.05));
            hit = level.clip(new ClipContext(from, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        }
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(n) && hit.getDirection() == face;
    }

    private Click findClick(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        Vec3 eye = p.getEyePosition();

        if (mode == Mode.PICKUP) {
            Vec3 aim = Vec3.atCenterOf(target);
            if (eye.distanceTo(aim) > REACH) return null;
            BlockHitResult hit = level.clip(new ClipContext(eye, aim, ClipContext.Block.COLLIDER, ClipContext.Fluid.SOURCE_ONLY, p));
            return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target) ? new Click(target, null, aim) : null;
        }
        if (mode == Mode.BREAK) {
            Vec3 aim = breakAim(level, p, eye, target, REACH - 0.15);
            return aim != null ? new Click(target, null, aim) : null;
        }

        Click best = null;
        double bestDist = Double.MAX_VALUE;
        for (Direction d : Direction.values()) {
            BlockPos n = target.relative(d);
            if (!Util.isSolid(level, n)) continue;
            Direction face = d.getOpposite();   // the face of n that looks at the target cell
            if (badFaces.contains(n.toShortString() + face)) continue;
            Vec3 aim = findFaceAim(level, p, eye, n, face, REACH);
            if (aim == null) continue;
            double dist = eye.distanceTo(aim);
            if (dist < bestDist) {
                best = new Click(n, face, aim);
                bestDist = dist;
            }
        }
        return best;
    }

    private boolean done(Level level, LocalPlayer p) {
        BlockState s = level.getBlockState(target);
        return switch (mode) {
            case BLOCK -> Util.isSolid(level, target);
            case WATER -> Util.isSourceWater(s);
            // a scoop is done when a water bucket is really in the inventory (a source that merely vanished is not)
            case PICKUP -> waterBefore < 0 ? !Util.isSourceWater(s) : Util.countItem(p, Items.WATER_BUCKET) > waterBefore;
            case BREAK -> !Util.isSolid(level, target) && (s.isAir() || !s.getFluidState().isEmpty() || s.canBeReplaced());
        };
    }

    /** Where the player's real line of sight ends (what the server will trace for a bucket). */
    private static BlockHitResult lookHit(Level level, LocalPlayer p, ClipContext.Fluid fluid) {
        Vec3 eye = p.getEyePosition();
        Vec3 end = eye.add(p.getViewVector(1.0f).scale(REACH + 0.6));
        return level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, fluid, p));
    }

    Status tick(Minecraft mc, LocalPlayer p) {
        if (done(mc.level, p)) {
            if (breaking) { mc.gameMode.stopDestroyBlock(); breaking = false; }
            return Status.DONE;
        }

        Click click = findClick(mc, p);
        if (click == null) {
            if (breaking) { mc.gameMode.stopDestroyBlock(); breaking = false; }
            if (++walkTicks > WALK_TIMEOUT) return fail("could not get into reach of " + target.toShortString());
            return Status.WORKING;
        }
        if (++actTicks > ACT_TIMEOUT + (mode == Mode.BREAK ? 20 * 10 : 0)) return fail("nothing happened at " + target.toShortString());

        Action requested = mode==Mode.BREAK || mode==Mode.PICKUP ? Action.BREAK
                : mode==Mode.WATER ? Action.FLUID : Action.PLACE;
        if (!WorkBoundary.permits(target,requested)) {
            if (breaking) mc.gameMode.stopDestroyBlock();
            return fail(WorkBoundary.lastDenial());
        }
        if (mode == Mode.BREAK) {
            if (!breaking) selectBestTool(mc, p, mc.level.getBlockState(target));
            if (!Util.aimAt(p, click.aim())) return Status.WORKING;
            Direction f = Direction.getApproximateNearest(p.getEyePosition().subtract(click.aim()));
            if (!breaking) { mc.gameMode.startDestroyBlock(target, f); breaking = true; }
            else mc.gameMode.continueDestroyBlock(target, f);
            p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
            return Status.WORKING;
        }

        // the right item in hand
        Item item = mode == Mode.WATER ? Items.WATER_BUCKET : Items.BUCKET;
        int slot = mode == Mode.BLOCK ? blockSlot(p) : Util.slotOf(p, item);
        if (slot < 0) {
            return fail(mode == Mode.BLOCK ? "no throwaway blocks (cobblestone, dirt, ...) in the inventory"
                    : mode == Mode.WATER ? "no water bucket in the inventory" : "no empty bucket in the inventory");
        }
        Util.equip(mc, p, slot);

        boolean aimed = Util.aimAt(p, click.aim());
        if (cooldown > 0) cooldown--;
        if (!aimed || cooldown > 0) return Status.WORKING;
        if (mode != Mode.BLOCK) {
            // a bucket goes where the line of sight ends: wait until it ends on the intended face (or the source)
            BlockHitResult real = lookHit(mc.level, p, mode == Mode.PICKUP ? ClipContext.Fluid.SOURCE_ONLY : ClipContext.Fluid.NONE);
            boolean ok = real.getType() == HitResult.Type.BLOCK && (mode == Mode.PICKUP
                    ? real.getBlockPos().equals(target)
                    : real.getBlockPos().equals(click.against()) && real.getDirection() == click.face());
            if (!ok) {
                if (++rayMiss > RAY_TRIES) {   // this face does not work from here: try another one
                    if (mode == Mode.WATER) badFaces.add(click.against().toShortString() + click.face());
                    rayMiss = 0;
                }
                return Status.WORKING;
            }
            rayMiss = 0;
        }
        if (actions >= MAX_ACTIONS) return fail("clicking at " + target.toShortString() + " had no effect");
        if (mode == Mode.BLOCK) {
            mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(click.aim(), click.face(), click.against(), false));
        } else {
            mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);   // buckets aim with the look ray (checked above)
        }
        p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
        actions++;
        cooldown = 6;   // like a player: no more than a click every few ticks
        return Status.WORKING;
    }

    /** The fastest tool for the block into the hand (from anywhere in the inventory). */
    private static void selectBestTool(Minecraft mc, LocalPlayer p, BlockState state) {
        dev.midtown.body.HotbarController.selectBestTool(mc, p, state, 0);
    }

    private static int blockSlot(LocalPlayer p) {
        if (preferred != null) {
            int s = Util.slotOf(p, preferred);
            if (s >= 0) return s;
        }
        return Util.throwawaySlot(p);
    }

    private Status fail(String why) {
        failure = why;
        return Status.FAILED;
    }
}

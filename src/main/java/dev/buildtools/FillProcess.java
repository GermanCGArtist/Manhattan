package dev.buildtools;
import dev.manhattan.WorkBoundary;
import dev.manhattan.jobs.Work.Action;

import dev.midtown.api.EngineSelector;
import dev.midtown.api.GoalSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Replaces the air in the selection with water source blocks, using buckets.
 * Layer by layer from the bottom: put a source on every second cell, wait for that to spread, then place the remaining gaps directly.
 */
public final class FillProcess extends Feature {
    private enum State { IDLE, SEALING, FILLING }

    private static final int MAX_CELLS = 30_000;

    private State state = State.IDLE;
    private State suspendedIn = State.IDLE;
    private Boolean breakBefore;   // allowBreak while a fill runs (restored afterwards)

    private void setState(State next) {
        if (state == State.IDLE && next != State.IDLE) {
            breakBefore = RegionRules.setOwnBreak(false);
        } else if (state != State.IDLE && next == State.IDLE && breakBefore != null) {
            RegionRules.setOwnBreak(breakBefore);
            breakBefore = null;
        }
        if (next == State.IDLE) {
            placeHigh(false);
            stopWalking();
            EngineSelector.current().cancel();
            badStands.clear();
            lastStandGoal = null;
            noStandDoneTicks = 0;
        }
        state = next;
    }

    private void placeHigh(boolean high) {
        if (high && placeBefore == null) {
            placeBefore = RegionRules.setOwnPlace(false);
        } else if (!high && placeBefore != null) {
            RegionRules.setOwnPlace(placeBefore);
            placeBefore = null;
        }
    }
    private Boolean placeBefore;   // allowPlace while it is switched off up high (restored afterwards)
    private int topY;              // the highest cell to fill
    private final Set<BlockPos> targets = new HashSet<>();     // cells that must become water sources
    private final Set<BlockPos> skipped = new HashSet<>();     // cells we could not reach
    private final Set<BlockPos> seal = new HashSet<>();        // open side/bottom cells to seal before flooding
    private final Set<BlockPos> sealSkipped = new HashSet<>();
    private final Set<BlockPos> badStands = new HashSet<>();
    private BlockPos lastStandGoal = null;
    private int noStandDoneTicks = 0;
    private String failure;     // why the last fill stopped (null while it runs or after a success)

    private final Placer placer = new Placer();
    private BlockPos cur;
    private Placer.Mode curMode;

    private void setCur(BlockPos next, Placer.Mode mode) {
        if (!Objects.equals(cur, next)) {
            badStands.clear();
            lastStandGoal = null;
            noStandDoneTicks = 0;
        }
        cur = next;
        curMode = mode;
    }

    private void handleActionFailed(String reason) {
        if (cur == null) return;
        if (state == State.SEALING) {
            sealSkipped.add(cur);
            Util.warn("fill-seal", "Could not seal " + cur.toShortString() + ": " + reason);
            setCur(null, null);
            return;
        }
        if (stiltStage > 0) {
            Util.warn("fill-stilt", "Stilt step failed: " + reason);
            setCur(null, null);
            stiltNext(false);
            return;
        }
        if (curMode == Placer.Mode.PICKUP) {
            badSources.add(cur);
            Util.warn("fill-scoop", "Could not scoop at " + cur.toShortString() + ": " + reason + "; trying another source.");
        } else {
            skipped.add(cur);
            Util.warn("fill-fail", "Skipping a cell: " + reason);
        }
        setCur(null, null);
    }
    private int waitTicks, pass, layerY, noPlaceable, budget, placed, scooped, minX, minZ;
    private boolean refilling;   // empty-handed: scooping up buckets at a source before walking back to the cells
    private int flowWaits;       // ticks spent waiting for a new source to form between two placed sources

    private BlockPos stilt, stiltTop;
    private int stiltStage;            // 0 none, 1 placing the stilt, 2 water on top, 3 breaking the stilt
    private boolean stiltLayer;        // this layer has cells that only stilts can reach: no more waiting between them
    private int stiltY = Integer.MIN_VALUE;   // the layer stiltLayer belongs to
    private final List<BlockPos> stiltsLeft = new ArrayList<>();   // stilts that could not be broken (reported)
    private final Set<BlockPos> badSources = new HashSet<>();      // sources a scoop could not reach: not tried again

    FillProcess() {
        super("BuildTools water fill", 8);
    }

    private List<int[]> boxes(LocalPlayer p, List<int[]> explicitBoxes) {
        if (explicitBoxes != null && !explicitBoxes.isEmpty()) {
            List<int[]> copy = new ArrayList<>(explicitBoxes.size());
            for (int[] b : explicitBoxes) {
                if (b != null && b.length >= 6) {
                    copy.add(new int[]{
                            Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                            Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
                    });
                }
            }
            if (!copy.isEmpty()) return copy;
        }
        List<int[]> boxes = new ArrayList<>(dev.manhattan.Areas.read());
        if (boxes.isEmpty() && Config.cfg.corner1 != null && Config.cfg.corner2 != null) {
            boxes.add(new int[]{
                    Math.min(Config.cfg.corner1[0], Config.cfg.corner2[0]), Math.min(Config.cfg.corner1[1], Config.cfg.corner2[1]), Math.min(Config.cfg.corner1[2], Config.cfg.corner2[2]),
                    Math.max(Config.cfg.corner1[0], Config.cfg.corner2[0]), Math.max(Config.cfg.corner1[1], Config.cfg.corner2[1]), Math.max(Config.cfg.corner1[2], Config.cfg.corner2[2])});
        }
        if (boxes.isEmpty()) {
            BlockPos b = p.blockPosition();
            boxes.add(new int[]{b.getX() - 8, b.getY() - 4, b.getZ() - 8, b.getX() + 8, b.getY() + 4, b.getZ() + 8});
        }
        return boxes;
    }

    // ------------------------------------------------------------------ start

    void startNow() {
        startNow(null);
    }

    public void startNow(List<int[]> explicitBoxes) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return;
        if (state != State.IDLE) { Util.msg("Already busy with a fill."); return; }
        suspended = false;
        failure = null;
        Level level = mc.level;

        List<int[]> boxes = boxes(p, explicitBoxes);
        boundary = new WorkBoundary(boxes,pos -> true,Action.BREAK,Action.PLACE,Action.FLUID);
        if (level.dimension() == Level.NETHER) { Util.msg("Water evaporates in the Nether."); return; }

        targets.clear();
        skipped.clear();
        minX = Integer.MAX_VALUE;
        minZ = Integer.MAX_VALUE;
        int scanned = 0;
        for (int[] b : boxes) {
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        if (++scanned > MAX_CELLS) { Util.msg("The selection is too big (more than " + MAX_CELLS + " cells). Fill it in parts."); return; }
                        BlockPos pos = new BlockPos(x, y, z);
                        BlockState st = level.getBlockState(pos);
                        if (Util.isSolid(level, pos) || Util.isSourceWater(st)) continue;   // stays as it is
                        if (!Util.isOpen(level, pos) && !Util.isWater(st)) continue;        // some other block: leave it
                        targets.add(pos);
                        minX = Math.min(minX, x);
                        minZ = Math.min(minZ, z);
                    }
                }
            }
        }
        if (targets.isEmpty()) { Util.msg("Nothing to fill: the selection has no air or flowing water in it."); return; }
        if (Util.slotOf(p, Items.WATER_BUCKET) < 0 && Util.slotOf(p, Items.BUCKET) < 0) {
            Util.msg("You need a bucket (empty or with water) in the inventory.");
            return;
        }

        List<BlockPos> sealList = computeSeal(level);
        if (!sealList.isEmpty()) {
            int have = Util.countThrowaway(p);
            if (sealList.size() > have) {
                Util.msg("Sealing the open sides needs " + sealList.size() + " throwaway blocks, you have " + have + ".");
                return;
            }
            seal.clear();
            seal.addAll(sealList);
            sealSkipped.clear();
            setCur(null, null);
            topY = Integer.MIN_VALUE;
            for (BlockPos t : targets) topY = Math.max(topY, t.getY());
            setState(State.SEALING);
            Util.msg("Sealing " + seal.size() + " open side" + (seal.size() == 1 ? "" : "s") + " before filling " + targets.size() + " cells...");
            return;
        }

        Util.msg("Filling " + targets.size() + " cells with water...");
        beginFilling();
    }

    private List<BlockPos> computeSeal(Level level) {
        Set<BlockPos> seen = new HashSet<>();
        List<BlockPos> out = new ArrayList<>();
        Direction[] dirs = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (BlockPos t : targets) {
            for (Direction d : dirs) {
                BlockPos n = t.relative(d);
                if (targets.contains(n) || !seen.add(n)) continue;
                if (!level.hasChunkAt(n)) continue;
                if (Util.isOpen(level, n)) out.add(n);
            }
        }
        return out;
    }

    void cancel() {
        setState(State.IDLE);
        setCur(null, null);
        suspended = false;
        suspendedIn = State.IDLE;
    }

    private boolean suspended;      // paused by an "on" block: carry on, do not start over

    /** An "on" block takes over: stop, keep the cells, the skipped ones and the counts. */
    void suspendRun() {
        if (state == State.IDLE) return;
        suspended = true;
        suspendedIn = state;
        setState(State.IDLE);
    }

    /** After the "on" block: carry on. */
    String carryOn() {
        if (!suspended) return "";
        suspended = false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return "Not in a world.";
        failure = null;
        State resumeState = suspendedIn == State.SEALING ? State.SEALING : State.FILLING;
        suspendedIn = State.IDLE;
        setState(resumeState);
        waitTicks = 0;
        noPlaceable = 0;
        flowWaits = 0;
        setCur(null, null);
        if (resumeState == State.SEALING) {
            Util.msg("Carrying on sealing " + seal.size() + " open side(s) before filling.");
            return null;
        }
        if (stiltStage > 0 && stilt != null) {   // a temporary block may be standing: take it away first
            stiltStage = 3;
            setCur(stilt, Placer.Mode.BREAK);
            placer.start(stilt, Placer.Mode.BREAK);
        }
        int left = 0;
        for (BlockPos t : targets) if (!skipped.contains(t) && !Util.isSourceWater(mc.level.getBlockState(t))) left++;
        Util.msg("Carrying on with the water fill: " + left + " cells left" + (skipped.isEmpty() ? "." : ", " + skipped.size() + " skipped."));
        return null;
    }

    private WorkBoundary boundary;

    @Override
    void tick() {
        if (state == State.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) { setState(State.IDLE); return; }
        boundary.run(() -> stepInternal(mc,p));
    }

    // ------------------------------------------------------------------ filling

    private void beginFilling() {
        setState(State.FILLING);
        topY = Integer.MIN_VALUE;
        for (BlockPos t : targets) topY = Math.max(topY, t.getY());
        setCur(null, null);
        waitTicks = 0;
        pass = 0;
        layerY = Integer.MIN_VALUE;
        noPlaceable = 0;
        placed = 0;
        scooped = 0;
        refilling = false;
        stilt = null;
        stiltTop = null;
        stiltStage = 0;
        stiltLayer = false;
        stiltY = Integer.MIN_VALUE;
        stiltsLeft.clear();
        badSources.clear();
        flowWaits = 0;
        budget = targets.size() * 8 + 400;
    }

    @Override
    boolean active() {
        if (state != State.IDLE && Minecraft.getInstance().player == null) setState(State.IDLE);
        return state != State.IDLE;
    }

    @Override
    boolean busy() {
        return state != State.IDLE;
    }

    private void stepInternal(Minecraft mc, LocalPlayer p) {
        if (state == State.IDLE || p == null || mc.level == null || mc.gameMode == null) return;
        Level level = mc.level;

        if (state == State.SEALING) {
            stepSealing(mc, p, level);
            return;
        }

        if (waitTicks > 0) {
            waitTicks--;
            return;
        }

        placeHigh(p.getY() >= topY);

        // never drown: with the head under water and half the air gone, come up first
        if (p.isUnderWater() && p.getAirSupply() < p.getMaxAirSupply() / 2) {
            BlockPos up = breathSpot(level, p);
            EngineSelector.current().goTo(up != null ? GoalSpec.exact(up) : GoalSpec.near(p.blockPosition().above(2), 1));
            return;
        }

        // a source picked for a scoop that is gone meanwhile
        if (cur != null && curMode == Placer.Mode.PICKUP && stiltStage == 0 && !Util.isSourceWater(level.getBlockState(cur))) {
            setCur(null, null);
            return;
        }

        // an action is in progress
        if (cur != null) {
            switch (placer.tick(mc, p)) {
                case DONE -> {
                    if (curMode == Placer.Mode.WATER) placed++;
                    if (curMode == Placer.Mode.PICKUP) scooped++;
                    setCur(null, null);
                    if (stiltStage > 0) {
                        stiltNext(true);
                    }
                    return;
                }
                case FAILED -> {
                    handleActionFailed(placer.failure());
                    return;
                }
                default -> {
                    if (placer.canReach(mc, p)) {
                        stopWalking();
                        return;
                    }
                    walkTo(cur);
                    return;
                }
            }
        }

        if (--budget < 0) {
            abort("Gave up after too many attempts.");
            return;
        }

        // what is still dry, and which layer is the lowest
        List<BlockPos> remaining = new ArrayList<>();
        int lowest = Integer.MAX_VALUE;
        for (BlockPos t : targets) {
            if (skipped.contains(t) || Util.isSourceWater(level.getBlockState(t))) continue;
            remaining.add(t);
            lowest = Math.min(lowest, t.getY());
        }
        if (remaining.isEmpty()) {
            finish();
            return;
        }
        if (lowest != layerY) {
            layerY = lowest;
            pass = 0;
            noPlaceable = 0;
            stiltLayer = lowest == stiltY;
        }
        final int y = lowest;

        BlockPos plug = null;
        double plugD = Double.MAX_VALUE;
        for (BlockPos c : remaining) {
            if (c.getY() != y || !Util.isSolid(level, c) || !Util.isThrowaway(level.getBlockState(c).getBlock().asItem().getDefaultInstance())) continue;
            double d = c.distSqr(p.blockPosition());
            if (d < plugD) { plugD = d; plug = c; }
        }
        if (plug != null) {
            setCur(plug, Placer.Mode.BREAK);
            placer.start(plug, Placer.Mode.BREAK);
            return;
        }
        List<BlockPos> placeable = new ArrayList<>();
        for (BlockPos c : remaining) {
            if (c.getY() == y && !Util.isSolid(level, c) && Placer.hasClickable(level, c)) placeable.add(c);
        }

        if (placeable.isEmpty()) {
            if (!stiltLayer && ++noPlaceable <= 3) {
                waitTicks = 40;
                return;
            }
            BlockPos top = chooseStilt(level, p, remaining, y);
            if (top != null && Util.countThrowaway(p) > 0) {
                if (!stiltLayer) Util.msg("Cells at y=" + y + " have nothing to click against: placing water on temporary blocks.");
                stiltLayer = true;
                stiltY = y;
                if (refill(level, p, remaining)) return;
                stiltTop = top;
                stilt = top.below();
                stiltStage = 1;
                setCur(stilt, Placer.Mode.BLOCK);
                placer.start(stilt, Placer.Mode.BLOCK);
                return;
            }
            if (stiltLayer && ++noPlaceable <= 3) {
                waitTicks = 40;
                return;
            }
            int n = 0;
            for (BlockPos c : remaining) {
                if (c.getY() == y) { skipped.add(c); n++; }
            }
            Util.warn("fill-unreach", n + " cells at y=" + y + " cannot be placed (nothing to click against) and did not fill by themselves.");
            return;
        }
        noPlaceable = 0;

        List<BlockPos> choices = placeable;
        if (pass == 0) {
            List<BlockPos> lattice = new ArrayList<>();
            for (BlockPos c : placeable) {
                if (((c.getX() - minX) & 1) == 0 && ((c.getZ() - minZ) & 1) == 0) lattice.add(c);
            }
            if (lattice.isEmpty()) {
                pass = 1;
                waitTicks = 60;
                return;
            }
            choices = lattice;
        }

        if (refill(level, p, remaining)) return;

        List<BlockPos> paired = new ArrayList<>();
        List<BlockPos> pairable = new ArrayList<>();
        Set<BlockPos> choiceSet = new HashSet<>(choices);
        for (BlockPos c : choices) {
            for (int[] d : new int[][] {{2, 0}, {-2, 0}, {0, 2}, {0, -2}}) {
                BlockPos other = c.offset(d[0], 0, d[1]);
                BlockPos gap = c.offset(d[0] / 2, 0, d[1] / 2);
                if (!targets.contains(gap) || Util.isSolid(level, gap) || Util.isSourceWater(level.getBlockState(gap))) continue;
                if (Util.isSourceWater(level.getBlockState(other))) { paired.add(c); break; }
                if (choiceSet.contains(other)) { pairable.add(c); break; }
            }
        }
        if (Util.countItem(p, Items.WATER_BUCKET) + Util.countItem(p, Items.BUCKET) > 0 && !hasRegeneratingSource(level, p)) {
            if (!paired.isEmpty()) choices = paired;
            else if (!pairable.isEmpty()) choices = pairable;
        }

        BlockPos next = null;
        double best = Double.MAX_VALUE;
        for (BlockPos c : choices) {
            double d = c.distSqr(p.blockPosition());
            if (d < best) { best = d; next = c; }
        }
        setCur(next, Placer.Mode.WATER);
        placer.start(next, Placer.Mode.WATER);
    }

    private void stepSealing(Minecraft mc, LocalPlayer p, Level level) {
        if (cur != null) {
            if (!Util.isOpen(level, cur)) {
                setCur(null, null);
                return;
            }
            if (p.getBoundingBox().intersects(new AABB(cur))) {
                if (standNear(level, p, cur) == null && !EngineSelector.current().isBusy()) {
                    sealSkipped.add(cur);
                    setCur(null, null);
                    return;
                }
                walkTo(cur);
                return;
            }
            switch (placer.tick(mc, p)) {
                case DONE -> {
                    setCur(null, null);
                    return;
                }
                case FAILED -> {
                    handleActionFailed(placer.failure());
                    return;
                }
                default -> {
                    if (placer.canReach(mc, p)) {
                        stopWalking();
                        return;
                    }
                    walkTo(cur);
                    return;
                }
            }
        }

        if (Util.countThrowaway(p) == 0) {
            Util.warn("fill-seal-blocks", "Ran out of throwaway blocks while sealing open sides.");
            beginFilling();
            return;
        }

        seal.removeIf(s -> !level.hasChunkAt(s) || !Util.isOpen(level, s) || sealSkipped.contains(s));
        if (seal.isEmpty()) {
            Util.msg("Sealed open sides; filling " + targets.size() + " cells with water...");
            beginFilling();
            return;
        }

        BlockPos next = null;
        int bestY = Integer.MAX_VALUE;
        boolean bestClickable = false;
        boolean bestClear = false;
        double bestDist = Double.MAX_VALUE;
        AABB pBox = p.getBoundingBox();
        for (BlockPos s : seal) {
            boolean clickable = Placer.hasClickable(level, s);
            boolean clear = !pBox.intersects(new AABB(s));
            int y = s.getY();
            double d = s.distSqr(p.blockPosition());
            if (next == null
                    || (clickable && !bestClickable)
                    || (clickable == bestClickable && (y < bestY
                    || (y == bestY && ((clear && !bestClear)
                    || (clear == bestClear && d < bestDist)))))) {
                next = s;
                bestY = y;
                bestClickable = clickable;
                bestClear = clear;
                bestDist = d;
            }
        }
        if (next == null || !bestClickable) {
            Util.msg("Finished sealing reachable open sides; filling " + targets.size() + " cells with water...");
            beginFilling();
            return;
        }
        setCur(next, Placer.Mode.BLOCK);
        placer.start(next, Placer.Mode.BLOCK);
    }

    /**
     * Refill buckets when empty-handed. Returns true when action started or aborted.
     */
    private boolean refill(Level level, LocalPlayer p, List<BlockPos> remaining) {
        int water = Util.countItem(p, Items.WATER_BUCKET), empty = Util.countItem(p, Items.BUCKET);
        if (water == 0 && empty == 0) {
            abort("No bucket left in the inventory.");
            return true;
        }
        if (water == 0) refilling = true;
        int want = Math.min(remaining.size(), water + empty);
        if (refilling && water < want && empty > 0) {
            BlockPos source = findSource(level, p);
            if (source != null) {
                flowWaits = 0;
                setCur(source, Placer.Mode.PICKUP);
                placer.start(source, Placer.Mode.PICKUP, water);
                return true;
            }
            if (water == 0 && flowWaits < 6) {
                flowWaits++;
                waitTicks = 30;
                return true;
            }
            if (water == 0) {
                abort("No water source to refill from within 16 blocks (carrying " + water + " water and " + empty + " empty buckets). Stand next to a pond or carry water buckets.");
                return true;
            }
        }
        refilling = false;
        return false;
    }

    private BlockPos chooseStilt(Level level, LocalPlayer p, List<BlockPos> remaining, int y) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        var box = p.getBoundingBox();
        for (BlockPos t : remaining) {
            if (t.getY() != y || Util.isSolid(level, t)) continue;
            BlockPos s = t.below();
            BlockState sb = level.getBlockState(s);
            if (!(sb.isAir() || Util.isWater(sb))) continue;
            if (!Placer.hasClickable(level, s)) continue;
            if (box.intersects(new net.minecraft.world.phys.AABB(s)) || box.intersects(new net.minecraft.world.phys.AABB(t))) continue;
            boolean lattice = ((t.getX() - minX) & 1) == 0 && ((t.getZ() - minZ) & 1) == 0;
            double score = t.distSqr(p.blockPosition()) + (lattice ? 0 : 10_000);
            if (score < bestScore) { bestScore = score; best = t; }
        }
        return best;
    }

    private void stiltNext(boolean ok) {
        switch (stiltStage) {
            case 1 -> {
                if (!ok) { skipped.add(stiltTop); stiltStage = 0; return; }
                stiltStage = 2;
                setCur(stiltTop, Placer.Mode.WATER);
                placer.start(stiltTop, Placer.Mode.WATER);
            }
            case 2 -> {
                if (!ok) skipped.add(stiltTop);
                stiltStage = 3;
                setCur(stilt, Placer.Mode.BREAK);
                placer.start(stilt, Placer.Mode.BREAK);
            }
            default -> {
                if (!ok) stiltsLeft.add(stilt);
                stiltStage = 0;
                waitTicks = 12;
                stilt = null;
                stiltTop = null;
            }
        }
    }

    private boolean hasRegeneratingSource(Level level, LocalPlayer p) {
        BlockPos o = p.blockPosition();
        for (int dx = -16; dx <= 16; dx++) {
            for (int dy = -8; dy <= 8; dy++) {
                for (int dz = -16; dz <= 16; dz++) {
                    BlockPos pos = o.offset(dx, dy, dz);
                    if (Util.isSourceWater(level.getBlockState(pos)) && Util.regenerates(level, pos)) return true;
                }
            }
        }
        return false;
    }

    private BlockPos findSource(Level level, LocalPlayer p) {
        BlockPos origin = p.blockPosition();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -16; dx <= 16; dx++) {
            for (int dy = -8; dy <= 8; dy++) {
                for (int dz = -16; dz <= 16; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!Util.isSourceWater(level.getBlockState(pos)) || badSources.contains(pos)) continue;
                    if (!level.getFluidState(pos.above()).isEmpty()) continue;
                    boolean regen = Util.regenerates(level, pos);
                    if (targets.contains(pos) && !regen) continue;
                    double score = pos.distSqr(origin) - (regen ? 1000 : 0);
                    if (score < bestScore) { bestScore = score; best = pos; }
                }
            }
        }
        return best;
    }

    private void walkTo(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (lastStandGoal != null && p != null && !EngineSelector.current().isBusy() && !placer.canReach(mc, p)) {
            badStands.add(lastStandGoal);
            badStands.add(p.blockPosition());
            lastStandGoal = null;
        }
        BlockPos stand = mc.level == null || p == null ? null : standNear(mc.level, p, pos);
        if (stand != null && p != null && manualTicks > 0 && Vec3.atBottomCenterOf(stand).distanceTo(p.position()) < 8) {
            manualTicks--;
            Vec3 to = Vec3.atBottomCenterOf(stand);
            double hd = Math.hypot(to.x - p.getX(), to.z - p.getZ());
            boolean there = hd < 0.35 && Math.abs(p.getY() - stand.getY()) < 1.0;
            if (there || manualTicks <= 0) {
                stopWalking();
                return;
            }
            Util.aimAt(p, new Vec3(to.x, p.getEyeY(), to.z));
            mc.options.keyUp.setDown(true);
            mc.options.keyJump.setDown(p.isInWater() ? stand.getY() >= p.getBlockY() : stand.getY() > p.getBlockY());
            walkingByHand = true;
            return;
        }
        if (walkingByHand) stopWalking();
        if (stand != null) {
            noStandDoneTicks = 0;
            if (!EngineSelector.current().isBusy()) {
                lastStandGoal = stand;
                EngineSelector.current().goTo(GoalSpec.exact(stand));
            }
        } else {
            if (!EngineSelector.current().isBusy()) {
                lastStandGoal = null;
                if (noStandDoneTicks == 0) {
                    EngineSelector.current().goTo(GoalSpec.lineOfSight(pos, Placer.REACH - 0.4));
                }
                if (++noStandDoneTicks > 60) {
                    handleActionFailed("no reachable stand spot");
                }
            }
        }
    }

    private boolean walkingByHand;
    private int manualTicks;

    private void stopWalking() {
        manualTicks = 0;
        if (!walkingByHand) return;
        walkingByHand = false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null) {
            mc.options.keyUp.setDown(false);
            mc.options.keyJump.setDown(false);
        }
    }

    private BlockPos standNear(Level level, LocalPlayer p, BlockPos cell) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -5; dx <= 5; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -5; dz <= 5; dz++) {
                    BlockPos feet = cell.offset(dx, dy, dz);
                    if (badStands.contains(feet)) continue;
                    if (Util.isSolid(level, feet) || Util.isSolid(level, feet.above())) continue;
                    if (!level.getFluidState(feet.above()).isEmpty()) continue;
                    boolean feetWet = !level.getFluidState(feet).isEmpty();
                    boolean swim = feetWet && !Util.isSolid(level, feet.below());
                    if (!Util.isSolid(level, feet.below()) && !swim) continue;
                    if (feet.equals(cell) || feet.above().equals(cell) || feet.equals(stilt) || feet.above().equals(stilt)) continue;
                    if (stiltTop != null && (feet.equals(stiltTop) || feet.above().equals(stiltTop))) continue;
                    Vec3 eye = new Vec3(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
                    boolean ok = switch (curMode) {
                        case PICKUP -> sourceVisibleFrom(level, p, eye, cell);
                        case BREAK -> Placer.breakableFrom(level, p, eye, cell);
                        default -> Placer.placeableFrom(level, p, eye, cell);
                    };
                    if (!ok) continue;
                    double d = feet.distSqr(p.blockPosition());
                    if (feetWet) d += swim ? 20 : 6;
                    if (state == State.SEALING) {
                        if (targets.contains(feet) || targets.contains(feet.above()) || feet.getY() <= topY) d += 250.0;
                    } else if (targets.contains(feet) && level.getFluidState(feet).isEmpty()) {
                        d += 250.0;
                    }
                    if (d < bestD) { bestD = d; best = feet; }
                }
            }
        }
        return best;
    }

    private static BlockPos breathSpot(Level level, LocalPlayer p) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        BlockPos o = p.blockPosition();
        for (int dx = -6; dx <= 6; dx++) {
            for (int dy = -1; dy <= 4; dy++) {
                for (int dz = -6; dz <= 6; dz++) {
                    BlockPos feet = o.offset(dx, dy, dz);
                    if (Util.isSolid(level, feet) || Util.isSolid(level, feet.above())) continue;
                    if (!level.getFluidState(feet.above()).isEmpty()) continue;
                    if (!Util.isSolid(level, feet.below()) && level.getFluidState(feet).isEmpty()) continue;
                    double d = feet.distSqr(o);
                    if (d < bestD) { bestD = d; best = feet; }
                }
            }
        }
        return best;
    }

    private static boolean sourceVisibleFrom(Level level, LocalPlayer p, Vec3 eye, BlockPos cell) {
        Vec3 aim = Vec3.atCenterOf(cell);
        if (eye.distanceTo(aim) > 4.2) return false;
        BlockHitResult hit = level.clip(new ClipContext(eye, aim, ClipContext.Block.COLLIDER, ClipContext.Fluid.SOURCE_ONLY, p));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(cell);
    }

    private void finish() {
        setState(State.IDLE);
        setCur(null, null);
        Level level = Minecraft.getInstance().level;
        int dry = 0;
        BlockPos firstDry = null;
        for (BlockPos c : skipped) {
            if (level != null && Util.isSourceWater(level.getBlockState(c))) continue;
            dry++;
            if (firstDry == null) firstDry = c;
        }
        Util.msg("Done: " + placed + " buckets placed" + (dry == 0 ? "." : ", " + dry + " cells still without water, e.g. at " + firstDry.toShortString() + " (see the warnings above)."));
        if (!stiltsLeft.isEmpty()) Util.msg("Temporary blocks that could not be broken again: " + stiltsLeft.size() + ", e.g. at " + stiltsLeft.get(0).toShortString() + ".");
    }

    private void abort(String why) {
        setState(State.IDLE);
        setCur(null, null);
        failure = why;
        Util.msg("Fill stopped: " + why);
    }

    String failure() {
        return failure;
    }

    @Override
    public void onLostControl() {
        if (state != State.IDLE) {
            setState(State.IDLE);
            setCur(null, null);
        }
    }

    /** Counts cells inside {@code boxes} that FillProcess targets (air/open or non-source water). */
    public static int countUnflooded(Level level, List<int[]> boxes) {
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
                        BlockState st = level.getBlockState(pos);
                        if (Util.isSolid(level, pos) || Util.isSourceWater(st)) continue;
                        if (!Util.isOpen(level, pos) && !Util.isWater(st)) continue;
                        count++;
                    }
                }
            }
        }
        return count;
    }
}

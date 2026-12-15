package dev.manhattan;
import dev.manhattan.WorkBoundary;
import dev.manhattan.jobs.Work.Action;

import dev.manhattan.Schem.Mode;
import dev.manhattan.Schem.Phase;
import dev.manhattan.Schem.Plan;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds a Litematica placement with Midtown's own builder, one phase at a time: the plan is wrapped in an ISchematic
 * that only "contains" the blocks of the current phase (see Schem.Wrapper), the builder runs on it layer by layer
 * (bottom-up; the clear phase top-down) and when it is done the next phase starts. Never goes through the Litematica
 * printer.
 */
public final class SchemProcess {
    private static final int FIRST_CHECK = 20;      // ticks before "builder idle" counts as finished
    private static final int STALL_STEP = 40;       // how often progress is looked at
    private static final int STALL_TICKS = 20 * 60; // no new correct block for this long ends the phase

    private boolean working, paused;
    private Plan plan;
    private WorkBoundary boundary;
    private Mode mode;
    private ChunkGrid.ColumnBox activeChunkBounds;
    private static List<SchemSource.Placement> preparedPlacements;
    private static Mode preparedMode = Mode.ADD;
    private static Plan preparedPlan;
    private final List<Phase> phases = new ArrayList<>();
    private final SchemPlacer placer = new SchemPlacer();
    private int pi, since, noProgress, lastTodo;
    private String failure;
    private double result;
    private long startedAt;
    private final Map<Phase, String> phaseResult = new LinkedHashMap<>();
    private final List<String> stuck = new ArrayList<>();

    private boolean changed;
    private Object planWorld;   // the level the plan was made in
    private Boolean breakBefore;

    {
        // throwaway blocks Midtown places where the schematic wants something else are scaffolding: let buildtools
        // record them, so collect_scaffold() can take them down after the build
        dev.buildtools.Api.scaffoldOutsideSchematic = (pos, block) -> {
            // true = the block is OUTSIDE the schematic (scaffolding, if Midtown placed it). With no plan for this
            // world nothing is wanted, so everything counts as outside.
            Plan p = plan;   // the last build's plan stays: its blocks are never scaffolding, even after the build
            if (p == null || planWorld != Minecraft.getInstance().level) return true;
            var want = p.at(pos.getX() - p.min.getX(), pos.getY() - p.min.getY(), pos.getZ() - p.min.getZ());
            return want == null || want.getBlock() != block;
        };
    }

    boolean working() { return working; }

    String failure() { return failure; }

    double result() { return result; }

    Plan plan() { return plan; }

    public void setChunkBounds(ChunkGrid.ColumnBox bounds) {
        this.activeChunkBounds = bounds;
    }

    static void prepare(List<SchemSource.Placement> pls, Mode mode) {
        preparedPlacements = pls;
        preparedMode = mode != null ? mode : Mode.ADD;
        if (pls != null && !pls.isEmpty()) {
            preparedPlan = Schem.plan(pls, new String[1]);
        } else {
            preparedPlan = null;
        }
    }

    public static List<int[]> placementBounds() {
        return placementBounds(SchemCmd.select(null, new String[1]));
    }

    static List<int[]> placementBounds(List<SchemSource.Placement> pls) {
        return placementBounds(pls, new String[1]);
    }

    static List<int[]> placementBounds(List<SchemSource.Placement> pls, String[] err) {
        if (pls == null || pls.isEmpty()) return List.of();
        return Schem.bounds(pls, err);
    }

    private static Plan resolveActivePlan() {
        if (QueueMod.schem.plan != null) return QueueMod.schem.plan;
        if (preparedPlan != null) return preparedPlan;
        List<SchemSource.Placement> pls = SchemCmd.select(null, new String[1]);
        if (pls == null || pls.isEmpty()) return null;
        preparedPlacements = pls;
        preparedPlan = Schem.plan(pls, new String[1]);
        return preparedPlan;
    }

    private static Mode resolveActiveMode() {
        if (QueueMod.schem.mode != null) return QueueMod.schem.mode;
        return preparedMode != null ? preparedMode : Mode.ADD;
    }

    public static int countRemainingIn(Level level, ChunkGrid.ColumnBox box) {
        if (level == null || box == null) return 0;
        Plan p = resolveActivePlan();
        if (p == null) return 0;
        return Schem.count(p, resolveActiveMode(), level, box).todoTotal();
    }

    private static volatile boolean waitingForMaterials;
    private int mtMaterialWaitTicks;

    static void markWaitingForMaterials() {
        waitingForMaterials = true;
    }

    static boolean consumeWaitingForMaterials() {
        if (!waitingForMaterials) return false;
        waitingForMaterials = false;
        return true;
    }

    /**
     * True when a running project has material/scaffold storage configured and can currently launch a
     * {@code FETCH_MATERIALS} base trip (i.e. not in post-empty-trip cooldown).
     */
    static boolean shouldYieldForMaterialFetch() {
        try {
            var rt = dev.manhattan.project.GameProjectRuntime.instance();
            if (rt == null || !rt.running() || !rt.canStartBaseTrip()) return false;
            var proj = rt.runningProject();
            if (proj == null || proj.places == null) return false;
            return proj.places.hasAnyMaterialStorage() || proj.places.hasAnyScaffoldStorage();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns item path -> needed count for the active schematic build (used by {@link ChestProcess#keepPlan}
     * so dump trips never throw away building materials fetched for the current schematic).
     */
    public static Map<String, Integer> activeProtectedMaterials() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) return Map.of();
        boolean active = QueueMod.schem != null && QueueMod.schem.working();
        if (!active) {
            try {
                var rt = dev.manhattan.project.GameProjectRuntime.instance();
                var running = rt != null ? rt.runningProject() : null;
                if (running != null && running.tasks != null) {
                    for (var t : running.tasks) {
                        if (t != null && t.enabled && t.kind == dev.manhattan.project.ProjectTask.Kind.SCHEM_BUILD) {
                            active = true;
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (!active) return Map.of();
        Plan p = resolveActivePlan();
        if (p == null) return Map.of();
        return requiredItemsIn(mc.level, null);
    }

    public static Map<String, Integer> requiredItemsIn(Level level, ChunkGrid.ColumnBox box) {
        if (level == null) return Map.of();
        Plan p = resolveActivePlan();
        if (p == null) return Map.of();
        Schem.Counts c = Schem.count(p, resolveActiveMode(), level, box);
        if (c.items.isEmpty()) return Map.of();
        Map<String, Integer> out = new LinkedHashMap<>();
        // Prioritize items needed by the currently active phase so an out-of-stock earlier phase
        // (e.g. stone_bricks in FULL) never starves Phase 2/3 items (chests, hoppers, beds, torches).
        Phase curPhase = (QueueMod.schem != null && QueueMod.schem.working
                && QueueMod.schem.pi >= 0 && QueueMod.schem.pi < QueueMod.schem.phases.size())
                ? QueueMod.schem.phases.get(QueueMod.schem.pi)
                : null;
        if (curPhase != null) {
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            int x0 = box == null ? 0 : Math.max(0, box.minX() - p.min.getX());
            int x1 = box == null ? p.sx - 1 : Math.min(p.sx - 1, box.maxX() - p.min.getX());
            int y0 = box == null ? 0 : Math.max(0, box.minY() - p.min.getY());
            int y1 = box == null ? p.sy - 1 : Math.min(p.sy - 1, box.maxY() - p.min.getY());
            int z0 = box == null ? 0 : Math.max(0, box.minZ() - p.min.getZ());
            int z1 = box == null ? p.sz - 1 : Math.min(p.sz - 1, box.maxZ() - p.min.getZ());
            Mode m = resolveActiveMode();
            for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                int i = p.idx(x, y, z);
                BlockState d = p.st[i];
                if (d == null || d.isAir() || p.excluded.get(i)) continue;
                mp.set(p.min.getX() + x, p.min.getY() + y, p.min.getZ() + z);
                if (!level.hasChunkAt(mp)) continue;
                BlockState cur = Schem.norm(level.getBlockState(mp));
                if (cur.equals(d) || Schem.phaseAt(p, i, d, cur) != curPhase || !Schem.todo(p, i, m, d, cur)) continue;
                Object[] cost = Schem.cost(d);
                if (cost != null) {
                    String name = Schem.itemName((Item) cost[0]);
                    out.merge(name, (Integer) cost[1], Integer::sum);
                }
            }
            // While actively building a phase, only report that phase's items so skipped earlier phases
            // (e.g. out-of-stock stone_bricks from Phase 1) never interrupt Phase 2/3 with base-trip resets.
            return out;
        }
        c.items.forEach((it, n) -> out.putIfAbsent(Schem.itemName(it), n));
        return out;
    }

    /** Starts building; returns an error text, "" when there is nothing to do, or null when it started. */
    String begin(List<SchemSource.Placement> pls, Mode mode) {
        return begin(pls, mode, false);
    }

    private boolean allowPillars;
    private boolean roofedInterior;
    private Actions.Pillar pillar;
    private BlockPos pillarBase;
    private int roofAttemptY;
    private BlockPos accessColumn;
    private int accessTicks;
    private final Set<BlockPos> ownPillars = new HashSet<>();
    private final Map<BlockPos, Set<BlockPos>> rejectedColumns = new HashMap<>();
    private BlockPos descendFrom;
    private int descendTicks;
    private WorkBoundary descentGrant;

    String begin(List<SchemSource.Placement> pls, Mode mode, boolean scaffold) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return "Not in a world.";
        if (working) return "A schematic is already being built. /schem stop ends it.";
        if (scaffold && dev.manhattan.fleet.FleetClient.instance().isWorkerActive()) return "Scaffold columns require a local build.";
        allowPillars = scaffold;
        ownPillars.clear();
        String[] err = new String[1];
        Plan p = (pls.equals(preparedPlacements) && preparedPlan != null) ? preparedPlan : Schem.plan(pls, err);
        if (p == null) return err[0];
        preparedPlacements = pls;
        preparedMode = mode;
        preparedPlan = p;
        p.markOpen(mc.level, activeChunkBounds);
        Schem.Counts c = Schem.count(p, mode, mc.level, activeChunkBounds);
        choosePhases(c, mode);
        round = 0;
        settleUntil = 0;
        todoAtRoundStart = c.todoTotal();
        plan = p;
        int x0=p.min.getX(), y0=p.min.getY(), z0=p.min.getZ();
        boundary = new WorkBoundary(List.of(new int[]{x0,y0,z0,x0+p.sx-1,y0+p.sy-1,z0+p.sz-1}), pos -> {
            int x=pos.getX()-x0, y=pos.getY()-y0, z=pos.getZ()-z0;
            return x>=0 && x<p.sx && y>=0 && y<p.sy && z>=0 && z<p.sz
                    && !p.excluded.get(p.idx(x,y,z)) && (activeChunkBounds==null || activeChunkBounds.contains(pos));
        }, Action.PLACE,Action.BREAK);
        planWorld = Minecraft.getInstance().level;
        this.mode = mode;
        for (String n : p.notes) Util.msg("Note: " + n);
        if (!p.fluids.isEmpty()) Util.msg("Fluids are not built yet (" + p.fluids + "); they are left out.");
        if (c.unloaded > 0) Util.msg("Note: " + c.unloaded + " blocks are in unloaded chunks; they are built when you get there (run it again then).");
        if (phases.isEmpty()) {
            Util.msg(p.name + " (" + mode.label() + "): nothing to do, everything that counts is already right.");
            result = 0;
            return "";
        }
        Util.msg("Building " + p.name + " (" + mode.label() + "), " + c.todoTotal() + " blocks to do in " + phases.size() + " phase" + (phases.size() == 1 ? "" : "s") + ".");
        pi = 0;
        giveUp = java.util.Set.of();
        stallsInRow = 0;
        phaseResult.clear();
        stuck.clear();
        failure = null;
        paused = false;
        startedAt = System.currentTimeMillis();
        apply();
        working = true;
        startPhase();
        return null;
    }

    private int round;   // 0: the first time through the phases, 1: once more for what the later phases left (scaffolding ...)
    private int settleUntil;   // > 0: all phases ended; wait until since reaches it, then count again before finishing
    private int leftAtEnd;     // blocks still to do when the last phase ended (before the settle wait)
    private int todoAtRoundStart;   // blocks to do when this round started: a round that got any done earns another
    private static final int SETTLE_TICKS = 40;   // the server's answer to the last placements arrives within this under lag

    private void choosePhases(Schem.Counts c, Mode mode) {
        phases.clear();
        for (Phase ph : new Phase[]{Phase.CLEAR, Phase.FULL, Phase.SHAPED, Phase.ORIENTED, Phase.ATTACHED, Phase.REDSTONE, Phase.POWER}) {
            if (c.todoByPhase.getOrDefault(ph, 0) > 0 && (ph != Phase.CLEAR || mode != Mode.ADD)) phases.add(ph);
        }
    }

    private int lastPlaced;

    private void apply() {
        if (mode != Mode.ADD) breakBefore = dev.buildtools.Api.setOwnBreak(true);
        // Midtown's pillars and bridges must not use up blocks the build still needs (only the surplus).
        dev.midtown.plan.CalculationContext.reservedBlocks = it -> mtNeededCounts.getOrDefault(it, 0);
        // ... and must not dig through blocks already built (a path that breaks one puts dirt back in its place).
        final Plan pl = plan;
        dev.midtown.plan.CalculationContext.noBreakCell = (x, y, z, now) -> {
            int lx = x - pl.min.getX(), ly = y - pl.min.getY(), lz = z - pl.min.getZ();
            if (lx < 0 || ly < 0 || lz < 0 || lx >= pl.sx || ly >= pl.sy || lz >= pl.sz) return false;
            int i = pl.idx(lx, ly, lz);
            BlockState d = pl.st[i];
            if (d == null || d.isAir() || pl.excluded.get(i) || now == null) return false;
            return Schem.norm(now).equals(d);
        };
        changed = true;
    }

    private void restore() {
        if (!changed) return;
        dev.midtown.plan.CalculationContext.reservedBlocks = null;
        dev.midtown.plan.CalculationContext.noBreakCell = null;
        if (breakBefore != null) dev.buildtools.Api.setOwnBreak(breakBefore);
        breakBefore = null;
        changed = false;
    }

    private static boolean isMidtown() {
        return EngineSelector.ENGINE_MIDTOWN.equals(EngineSelector.selectedName());
    }

    // Midtown-native builder state (Phase.FULL, SHAPED, ATTACHED, REDSTONE, POWER)
    private static final double MT_REACH = 4.3;
    private static final int MT_MOVE_TIMEOUT = 20 * 20;
    private static final int MT_NO_PROGRESS = 20 * 8;
    private static final int MT_BREAK_TIMEOUT = 20 * 8;
    private final List<BlockPos> mtQueue = new ArrayList<>();
    private final Set<BlockPos> mtDeferred = new HashSet<>();
    /** Stand locations that failed for a particular target; another schematic cell can still use the same stand. */
    private final Map<BlockPos, Set<BlockPos>> mtBadSpots = new HashMap<>();
    /** Cells taken off mtQueue because they looked done; one can turn empty again (a placement the server turned
     *  down under lag, a block the builder broke or that fell), and is put back when nothing else is left. */
    private final List<BlockPos> mtTaken = new ArrayList<>();
    private int mtRequeues;
    private static final int MT_MAX_REQUEUES = 3;
    private final Set<Integer> mtRetriedLayers = new HashSet<>();
    /** Layers whose set-aside cells already had their extra try before blocks that wall them in (see mtPickNext). */
    private final Set<Integer> mtSealRetryLayers = new HashSet<>();
    private BlockPos mtCur, mtStand, mtBreakPos;
    private BlockState mtWant;
    private Item mtItem;
    private boolean mtMoving, mtBreaking;
    private int mtMoveTicks, mtNoProgress, mtBreakTicks, mtPlaceTicks, mtPlaced, mtStallPass, mtSpotRetries;
    private double mtBestDist;
    private Map<Item, Integer> mtNeededCounts = Map.of();

    private void startPhase() {
        Phase ph = phases.get(pi);
        Schem.Counts c = Schem.count(plan, mode, Minecraft.getInstance().level, activeChunkBounds);
        int todo = c.todoByPhase.getOrDefault(ph, 0);
        lastTodo = todo;
        attemptTodo = todo;
        lastPlaced = 0;
        since = 0;
        noProgress = 0;
        Util.msg("Phase " + (pi + 1) + "/" + phases.size() + ": " + ph.label + ", " + todo + " blocks" + (ph == Phase.CLEAR ? " (top-down, our own digging)" : " (bottom-up)") + ".");
        if (ph == Phase.ORIENTED || ph == Phase.CLEAR) {
            EngineSelector.current().cancel();
            placer.begin(activeChunkBounds != null ? plan.maskedTo(activeChunkBounds) : plan, mode, ph);
            return;
        }
        neededItems.clear();
        neededItems.addAll(c.items.keySet());
        mtNeededCounts = new HashMap<>(c.items);
        refreshMissing();
        restarts = 0;
        EngineSelector.current().cancel();
        mtStartPhase(ph);
    }

    // ------------------------------------------------------------------ skip blocks without items

    /** true: blocks whose item is not in the inventory are left out and the rest is built; false: all or nothing. */
    private boolean skipMissing = true;
    private final java.util.Set<net.minecraft.world.item.Item> neededItems = new java.util.HashSet<>();
    private volatile java.util.Set<net.minecraft.world.item.Item> missingNow = java.util.Set.of();
    private int restarts;
    private int attemptTodo;   // blocks to do when the builder was last started for this phase
    /** Cells (plan indices) the builder is told to ignore: it stalled on them. Read by Midtown's path thread: replaced, never changed. */
    private volatile java.util.Set<Integer> giveUp = java.util.Set.of();
    private int stallsInRow;

    /**
     * Midtown finishes a layer before it starts the next. A cell in it that it cannot reach (boxed in, no spot to stand
     * on, no side to click) keeps it pathing for ever and nothing above is built: on the canal run thousands of blocks
     * "stalled" behind a few cells of the bottom row. After a stall the cells of the lowest unfinished layer are given
     * up (the builder ignores them, the layers above get built) and tried once more at the end. Returns false when
     * there is nothing to give up or it keeps stalling without any progress.
     */
    private boolean giveUpLayer(Phase ph, int todo) {
        if (todo < attemptTodo) stallsInRow = 0;
        else if (++stallsInRow > 3) return false;
        Minecraft mc = Minecraft.getInstance();
        int low = Integer.MAX_VALUE;
        List<Integer> cells = new ArrayList<>();
        var miss = missingNow;
        net.minecraft.core.BlockPos.MutableBlockPos mp = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int y = 0; y < plan.sy; y++) for (int z = 0; z < plan.sz; z++) for (int x = 0; x < plan.sx; x++) {
            int i = plan.idx(x, y, z);
            var d = plan.st[i];
            if (d == null || d.isAir() || plan.excluded.get(i) || giveUp.contains(i)) continue;
            mp.set(plan.min.getX() + x, plan.min.getY() + y, plan.min.getZ() + z);
            if (activeChunkBounds != null && !activeChunkBounds.contains(mp)) continue;
            if (!mc.level.hasChunkAt(mp)) continue;
            var cur = Schem.norm(mc.level.getBlockState(mp));
            if (cur.equals(d) || Schem.phaseAt(plan, i, d, cur) != ph || !Schem.todo(plan, i, mode, d, cur)) continue;
            Object[] cost = Schem.cost(d);
            if (skipMissing && cost != null && miss.contains((net.minecraft.world.item.Item) cost[0])) continue;   // left out for want of items, not stuck
            if (y < low) { low = y; cells.clear(); }
            if (y == low) cells.add(i);
        }
        if (cells.isEmpty()) return false;
        var next = new java.util.HashSet<>(giveUp);
        next.addAll(cells);
        giveUp = next;
        Util.msg("Phase " + ph.label + ": " + todo + " left, no progress for " + STALL_TICKS / 20 + " s: giving up on " + cells.size() + " blocks of the layer at y " + (plan.min.getY() + low) + " for now, building the rest.");
        return true;
    }

    void skipMissing(boolean v) { skipMissing = v; }

    /** Cheap: only the items this phase needs are looked up in the inventory. Returns true when the set changed. */
    private boolean refreshMissing() {
        java.util.Set<net.minecraft.world.item.Item> m = new java.util.HashSet<>();
        for (var it : neededItems) if (Schem.have(it) == 0) m.add(it);
        if (m.equals(missingNow)) return false;
        missingNow = m;
        return true;
    }

    /** "stone x5, gravel x3" for the blocks of this phase left out for want of items. */
    private String skippedText(Phase ph) {
        if (!skipMissing) return "";
        Schem.Counts c = Schem.count(plan, mode, Minecraft.getInstance().level, activeChunkBounds);
        StringBuilder sb = new StringBuilder();
        for (var e : c.items.entrySet()) {
            if (Schem.have(e.getKey()) > 0) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(Schem.itemName(e.getKey())).append(" x").append(e.getValue());
        }
        return sb.toString();
    }

    void tick() {
        if (working) boundary.run(this::stepAuthorized);
    }

    private void stepAuthorized() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        if (settleUntil > 0) {
            if (++since < settleUntil) return;
            settleUntil = 0;
            afterLastPhase();
            return;
        }
        if (++since < FIRST_CHECK) return;
        Phase ph = phases.get(pi);
        if (ph == Phase.ORIENTED || ph == Phase.CLEAR) {
            if (since % STALL_STEP == 0) {
                int pl = placer.placed() + placer.failures.size();
                if (pl > lastPlaced) { lastPlaced = pl; noProgress = 0; } else noProgress += STALL_STEP;
                if (noProgress >= STALL_TICKS * 2) { placer.failures.add("no progress for " + noProgress / 20 + " s"); placer.stop(); endPhase(ph, "no progress"); return; }
            }
            if (placer.tick()) {
                for (String f : placer.failures) Util.msg("  oriented: " + f);
                endPhase(ph, placer.failures.isEmpty() ? null : placer.failures.size() + " could not be placed");
            }
            return;
        }
        boolean itemsChanged = skipMissing && refreshMissing();
        mtTickPhase(mc, ph, itemsChanged);
    }

    private void endPhase(Phase ph, String why) {
        Schem.Counts c = Schem.count(plan, mode, Minecraft.getInstance().level, activeChunkBounds);
        int left = c.todoByPhase.getOrDefault(ph, 0);
        if (left > 0 && why == null && skipMissing) {
            String sk = skippedText(ph);
            if (!sk.isEmpty()) why = "skipped, no items: " + sk;
        }
        phaseResult.put(ph, left == 0 ? "done" : left + " left" + (why != null ? " (" + why + ")" : ""));
        if (left > 0) stuck.add(ph.label + ": " + left + " left" + (why != null ? " - " + why : ""));
        Util.msg("Phase " + ph.label + ": " + phaseResult.get(ph) + ".");
        // Removing the wrong material turns an oriented replacement into
        // an ordinary empty cell. Reclassify before skipping its build phase.
        if (ph == Phase.CLEAR) {
            choosePhases(c, mode);
            phases.remove(Phase.CLEAR);
            phases.add(0, Phase.CLEAR);
            pi = 0;
        }
        if (++pi >= phases.size()) {
            // The client shows a placed block at once, but under lag the server may still turn it down and send the
            // old block back a moment later; counting right now would call such a cell done. So wait, then count.
            leftAtEnd = c.todoTotal();
            settleUntil = since + SETTLE_TICKS;
        } else {
            since = 0;
            startPhase();
        }
    }

    /** All phases ended and the world had time to settle: count again, then go once more or finish. */
    private void afterLastPhase() {
        Schem.Counts c = Schem.count(plan, mode, Minecraft.getInstance().level, activeChunkBounds);
        {
            // Once more: a block a later phase was in the way of (water, scaffolding Midtown put into a cell of the
            // schematic) can be done now. Only when the first round got something done, so a hopeless rest ends quickly.
            // Also when blocks came back while settling (placements the server turned down): those are not hopeless.
            int done = 0;
            for (var e : phaseResult.entrySet()) if ("done".equals(e.getValue())) done++;
            boolean reverted = c.todoTotal() > leftAtEnd;
            if (reverted) Util.msg((c.todoTotal() - leftAtEnd) + " blocks the server did not take (lag): building them again.");
            boolean progress = c.todoTotal() < todoAtRoundStart;
            if (c.todoTotal() > 0 && ((round == 0 && (done > 0 || !giveUp.isEmpty() || progress)) || (reverted && round < 3))) {
                List<Phase> before = new ArrayList<>(phases);
                choosePhases(c, mode);
                if (!phases.isEmpty()) {
                    round++;
                    todoAtRoundStart = c.todoTotal();
                    giveUp = java.util.Set.of();   // the cells given up on get one more try
                    stallsInRow = 0;
                    pi = 0;
                    stuck.clear();
                    phaseResult.clear();
                    Util.msg("Once more for " + c.todoTotal() + " blocks left after round " + round + ".");
                    since = 0;
                    startPhase();
                    return;
                }
                phases.clear();
                phases.addAll(before);
            }
            finish(c);
        }
    }

    private void finish(Schem.Counts c) {
        working = false;
        restore();
        result = c.todoTotal();
        long secs = (System.currentTimeMillis() - startedAt) / 1000;
        Util.msg("Finished " + plan.name + " (" + mode.label() + ") in " + secs + " s: " + (c.todoTotal() == 0 ? "everything is as it should be." : c.todoTotal() + " blocks still wrong."));
        for (String s : stuck) Util.msg("  stuck - " + s);
        refreshLedger();
        if (c.todoTotal() > 0) Util.msg("  " + breakdown(Schem.leftCells(plan, mode, Minecraft.getInstance().level), "of this build not built"));
        for (String e : c.examples) Util.msg("  " + e);
        if (c.todoTotal() > 0) Util.msg("/schem check shows what is left.");
    }

    // ------------------------------------------------------------------ what is left, over all builds

    /**
     * Blocks that were left unbuilt, with the reason, over all builds of the same schematic (a canal is built in
     * sections: the count of one build only sees what is loaded around it, the rest is remembered here).
     */
    private final Map<Long, Schem.Why> ledger = new LinkedHashMap<>();
    private String ledgerKey;

    private String keyOf(Plan p) { return p.name + "@" + p.min + "+" + p.sx + "x" + p.sy + "x" + p.sz + "/" + mode; }

    /** Looks at the loaded blocks again; blocks in unloaded chunks keep what was recorded last. */
    private void refreshLedger() {
        Minecraft mc = Minecraft.getInstance();
        if (plan == null || mc.level == null) return;
        String key = keyOf(plan);
        if (!key.equals(ledgerKey)) { ledger.clear(); ledgerKey = key; }
        net.minecraft.core.BlockPos.MutableBlockPos mp = new net.minecraft.core.BlockPos.MutableBlockPos();
        ledger.keySet().removeIf(k -> mc.level.hasChunkAt(mp.set(k)));
        ledger.putAll(Schem.leftCells(plan, mode, mc.level));
    }

    /**
     * A fresh plan (schem_check, schem_materials) does not know which cells were open when the last build started, so in
     * add mode it called a block that Midtown's scaffolding left in a cell "foreign, leave alone" and counted fewer
     * blocks than the build did. The same placements as the last build take that memory over.
     */
    void inheritOpen(Plan fresh) {
        Plan last = plan;
        if (last != null && last.open != null && planWorld == Minecraft.getInstance().level && last.min.equals(fresh.min)
                && last.sx == fresh.sx && last.sy == fresh.sy && last.sz == fresh.sz) fresh.open = last.open;
    }

    private Map<Long, Schem.Why> ledgerOfPlan() { return ledger; }

    /** "120 blocks not built: 100 no material with you (stone x80, gravel x20), 20 nothing to place against". */
    static String breakdown(Map<Long, Schem.Why> cells, String what) {
        Map<Schem.Reason, Integer> n = new java.util.EnumMap<>(Schem.Reason.class);
        Map<String, Integer> items = new LinkedHashMap<>();
        for (Schem.Why w : cells.values()) {
            n.merge(w.reason(), 1, Integer::sum);
            if (w.item() != null) items.merge(w.item(), 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder(cells.size() + " blocks " + what);
        String sep = ": ";
        for (var e : n.entrySet()) {
            sb.append(sep).append(e.getValue()).append(' ').append(e.getKey().label);
            if (e.getKey() == Schem.Reason.NO_ITEM) sb.append(" (").append(items.entrySet().stream().map(i -> i.getKey() + " x" + i.getValue()).collect(java.util.stream.Collectors.joining(", "))).append(')');
            sep = "; ";
        }
        return sb.toString();
    }

    /** schem_left(): prints and returns how many blocks of the last built schematic are still not there, over all builds, and why. */
    int reportLeft(boolean reset) {
        if (reset) { ledger.clear(); ledgerKey = null; Util.msg("The list of unbuilt blocks is cleared."); return 0; }
        if (plan == null) { Util.msg("Nothing has been built yet."); return 0; }
        refreshLedger();
        if (ledger.isEmpty()) { Util.msg("Nothing is left: every block that was built (or seen) is there."); return 0; }
        Util.msg(breakdown(ledger, "are NOT built") + ".");
        int shown = 0;
        for (var e : ledger.entrySet()) {
            if (shown++ >= 6) break;
            net.minecraft.core.BlockPos q = net.minecraft.core.BlockPos.of(e.getKey());
            var want = plan.at(q.getX() - plan.min.getX(), q.getY() - plan.min.getY(), q.getZ() - plan.min.getZ());
            Util.msg("  " + q.getX() + " " + q.getY() + " " + q.getZ() + ": " + (want == null ? "?" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(want.getBlock()).getPath()) + " - " + e.getValue().reason().label);
        }
        return ledger.size();
    }

    void cancel() {
        paused = false;
        if (!working) return;
        working = false;
        placer.stop();
        mtStop();
        EngineSelector.current().cancel();
        restore();
        Util.msg("Schematic building stopped.");
    }

    /** An "on" block takes over: stop, keep the plan. */
    void suspendRun() {
        if (!working) return;
        working = false;
        paused = true;
        placer.stop();
        mtStop();
        EngineSelector.current().cancel();
        restore();
    }

    /** After the "on" block: the same phase again (the builder looks at the world afresh). */
    String carryOn() {
        if (!paused || plan == null) return "";
        paused = false;
        apply();
        working = true;
        Util.msg("Carrying on with " + plan.name + ".");
        // An interrupt can occur during the server acknowledgement window,
        // when pi is already one past the last phase.
        if (pi >= phases.size()) {
            settleUntil = since + SETTLE_TICKS;
            return null;
        }
        startPhase();
        return null;
    }

    String status() {
        if (!working) return "No schematic is being built.";
        return "Building " + plan.name + " (" + mode.label() + "), phase " + (pi + 1) + "/" + phases.size() + ": " + phases.get(pi).label + ".";
    }

    // ------------------------------------------------------------------ Midtown native builder

    private void mtStartPhase(Phase ph) {
        roofAttemptY = Integer.MIN_VALUE;
        accessColumn = null;
        accessTarget = null;
        rejectedColumns.clear();
        jumpPlaceAttempts.clear();
        roofedInterior = planHasRoofedInterior();
        accessTicks = 0;
        mtQueue.clear();
        mtTaken.clear();
        mtRequeues = 0;
        mtDeferred.clear();
        mtBadSpots.clear();
        mtRetriedLayers.clear();
        mtSealRetryLayers.clear();
        mtCur = null;
        mtStand = null;
        mtBreakPos = null;
        mtMoving = false;
        mtBreaking = false;
        mtPlaced = 0;
        mtStallPass = 0;
        mtSpotRetries = 0;
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        if (allowPillars && ph == Phase.FULL && activeChunkBounds == null && plan.sy > 2
                && plan.sx <= 5 && plan.sz <= 5 && plan.sx >= 3 && plan.sz >= 3) {
            // A clear central shaft gives one safe stand per layer for a
            // narrow hollow structure. Enter before the bottom ring closes.
            BlockPos centre = plan.min.offset(plan.sx / 2, 0, plan.sz / 2);
            int height = mtPillarHeight(level, centre.above(plan.sy), null);
            if (enclosedByPlan(centre) && height > 0 && height >= plan.sy - 1)
                accessColumn = centre.above(plan.sy - height);
        }
        int x0 = activeChunkBounds == null ? 0 : Math.max(0, activeChunkBounds.minX() - plan.min.getX());
        int x1 = activeChunkBounds == null ? plan.sx - 1 : Math.min(plan.sx - 1, activeChunkBounds.maxX() - plan.min.getX());
        int y0 = activeChunkBounds == null ? 0 : Math.max(0, activeChunkBounds.minY() - plan.min.getY());
        int y1 = activeChunkBounds == null ? plan.sy - 1 : Math.min(plan.sy - 1, activeChunkBounds.maxY() - plan.min.getY());
        int z0 = activeChunkBounds == null ? 0 : Math.max(0, activeChunkBounds.minZ() - plan.min.getZ());
        int z1 = activeChunkBounds == null ? plan.sz - 1 : Math.min(plan.sz - 1, activeChunkBounds.maxZ() - plan.min.getZ());
        for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    int idx = plan.idx(x, y, z);
                    BlockState d = plan.st[idx];
                    if (d == null || d.isAir() || plan.excluded.get(idx)) continue;
                    BlockPos w = plan.world(x, y, z);
                    if (activeChunkBounds != null && !activeChunkBounds.contains(w)) continue;
                    if (!level.hasChunkAt(w)) continue;
                    BlockState cur = Schem.norm(level.getBlockState(w));
                    if (Schem.phaseAt(plan, idx, d, cur) == ph
                            && Schem.todo(plan, idx, mode, d, cur)
                            && Schem.cost(d) != null) {
                        mtQueue.add(w);
                    }
                }
            }
        }
    }

    private static final String MOTOR_OWNER = "schem";

    /** Sets a cell aside for later in this phase; the reason goes to the log, so stuck builds can be read back. */
    private void mtDefer(BlockPos pos, String why) {
        if (pos == null) return;
        if (mtDeferred.add(pos)) {
            Minecraft mc = Minecraft.getInstance();
            System.out.println("[Queue] schem: set aside " + pos.toShortString() + ": " + why
                    + " feet=" + mc.player.position() + " grounded=" + mc.player.onGround()
                    + " belowTarget=" + mc.level.getBlockState(pos.below())
                    + " support=" + mc.level.getBlockState(mc.player.blockPosition().below()));
        }
    }

    private void mtMarkBadSpot(BlockPos target, BlockPos stand) {
        if (target == null || stand == null) return;
        mtBadSpots.computeIfAbsent(target.immutable(), ignored -> new HashSet<>()).add(stand.immutable());
    }

    private boolean mtIsBadSpot(BlockPos target, BlockPos stand) {
        Set<BlockPos> bad = target == null ? null : mtBadSpots.get(target);
        return bad != null && bad.contains(stand);
    }

    private void mtStop() {
        mtEndJumpPlace(Minecraft.getInstance());
        jumpingIntoPlace = false;
        descendFrom = null;
        descentGrant = null;
        if (pillar != null) {
            pillar.cancel();
            pillar = null;
        }
        if (mtMoving || isMidtown()) {
            EngineSelector.current().cancel();
            mtMoving = false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mtBreaking) {
            dev.midtown.body.BodyController.INSTANCE.stopBreaking(mc);
        }
        dev.midtown.body.BodyController.INSTANCE.releaseIfOwner(mc, MOTOR_OWNER);
        mtBreaking = false;
        mtBreakPos = null;
        mtCur = null;
        mtStand = null;
        mtSpotRetries = 0;
        mtPlaceTicks = 0;
    }

    private boolean jumpingIntoPlace;
    private int landingTicks;
    private BlockPos accessTarget;
    // A support face just above eye level (the top of a wall's second row)
    // is only visible near the top of a jump. Bounded per target cell.
    // Not from inside a roofed hollow when scaffolding is allowed: closing its
    // walls from within shuts the builder in below the roof; from pillars or
    // outside the roof stays reachable.
    private int jumpPlaceTicks, jumpAimTicks;
    private BlockPos jumpPlaceTarget;
    private final Map<BlockPos, Integer> jumpPlaceAttempts = new HashMap<>();

    private void mtEndJumpPlace(Minecraft mc) {
        if (jumpPlaceTicks == 0) return;
        jumpPlaceTicks = 0;
        var body = dev.midtown.body.BodyController.INSTANCE;
        body.clearMovementKeys(mc);
        body.releaseIfOwner(mc, MOTOR_OWNER);
    }

    private void mtTickPhase(Minecraft mc, Phase ph, boolean itemsChanged) {
        LocalPlayer p = mc.player;
        Level level = mc.level;
        if (p == null || level == null || mc.gameMode == null) return;
        if (jumpingIntoPlace && (mtCur == null || !level.getBlockState(mtCur).isAir()
                || !p.blockPosition().equals(mtCur) && p.getY() < mtCur.getY())) {
            dev.midtown.body.BodyController.INSTANCE.releaseIfOwner(mc, MOTOR_OWNER);
            jumpingIntoPlace = false;
        }
        if (descendFrom != null) {
            var body = dev.midtown.body.BodyController.INSTANCE;
            if (!dev.buildtools.Api.isScaffold(level, descendFrom) || ++descendTicks > MT_BREAK_TIMEOUT
                    || !p.blockPosition().below().equals(descendFrom) || !dev.buildtools.Api.solid(level, descendFrom.below())) {
                body.stopBreaking(mc);
                body.releaseIfOwner(mc, MOTOR_OWNER);
                if (level.getBlockState(descendFrom).isAir()) dev.buildtools.Api.forgetScaffold(descendFrom);
                ownPillars.remove(descendFrom);
                descendFrom = null;
                descentGrant = null;
            } else if (body.acquire(mc, MOTOR_OWNER)) {
                ClearProcess.equipFor(mc, p, level.getBlockState(descendFrom));
                if (mtAim(p, Vec3.atCenterOf(descendFrom)))
                    descentGrant.run(() -> body.breakBlockTick(mc, descendFrom));
            }
            return;
        }
        if (pillar != null) {
            if (!pillar.done) pillar.tick();
            if (pillar.done) {
                if (pillar.error != null) {
                    mtMarkBadSpot(mtCur, mtStand);
                    mtStand = null;
                } else {
                    dev.buildtools.Api.addScaffold(pillarBase, level.getBlockState(pillarBase).getBlock());
                    ownPillars.add(pillarBase);
                }
                pillar = null;
            }
            return;
        }

        if (accessColumn != null) {
            if (p.blockPosition().equals(accessColumn) || ++accessTicks > MT_MOVE_TIMEOUT
                    || (accessTicks > 1 && EngineSelector.current().status() == EngineStatus.FAILED)) {
                EngineSelector.current().cancel();
                accessColumn = null;
            } else {
                if (accessTicks == 1) EngineSelector.current().goTo(GoalSpec.exact(accessColumn));
                return;
            }
        }
        if (mtBreaking && mtBreakPos != null) {
            BlockState bs = level.getBlockState(mtBreakPos);
            if (bs.isAir() || Schem.replaceable(bs)) {
                mtBreaking = false;
                mtBreakPos = null;
            } else if (++mtBreakTicks > MT_BREAK_TIMEOUT) {
                mc.gameMode.stopDestroyBlock();
                mtBreaking = false;
                mtBreakPos = null;
                if (mtCur != null) mtDefer(mtCur, "could not break what is in the way");
                mtCur = null;
                return;
            } else {
                mtAim(p, Vec3.atCenterOf(mtBreakPos));
                ClearProcess.equipFor(mc, p, bs);
                if (WorkBoundary.permits(mtBreakPos,Action.BREAK)) mc.gameMode.continueDestroyBlock(mtBreakPos, Direction.UP);
                p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
                return;
            }
        }

        if (mtCur != null) {
            int idx = plan.idx(mtCur.getX() - plan.min.getX(), mtCur.getY() - plan.min.getY(), mtCur.getZ() - plan.min.getZ());
            BlockState now = Schem.norm(level.getBlockState(mtCur));
            if (!Schem.todo(plan, idx, mode, mtWant, now)) {
                mtPlaced++;
                if (mtItem != null) {
                    mtNeededCounts.merge(mtItem, -1, (a, b) -> Math.max(0, a + b));
                }
                mtRetriedLayers.remove(mtCur.getY());
                noProgress = 0;
                mtCur = null;
                mtStand = null;
                mtSpotRetries = 0;
                mtPlaceTicks = 0;
                if (mtMoving) {
                    EngineSelector.current().cancel();
                    mtMoving = false;
                }
            } else if (skipMissing && mtItem != null && Schem.have(mtItem) == 0) {
                mtCur = null;
                mtStand = null;
                mtSpotRetries = 0;
                mtPlaceTicks = 0;
                if (mtMoving) {
                    EngineSelector.current().cancel();
                    mtMoving = false;
                }
            }
        }

        if (mtCur == null) {
            if (!mtPickNext(level, p, ph)) {
                if (!mtDeferred.isEmpty() && mtStallPass == 0 && mtPlaced > 0) {
                    mtDeferred.clear();
                    mtStallPass++;
                    if (!mtPickNext(level, p, ph)) {
                        if (skipMissing && !missingNow.isEmpty() && shouldYieldForMaterialFetch() && mtMaterialWaitTicks < 40) {
                            mtMaterialWaitTicks++;
                            markWaitingForMaterials();
                            return;
                        }
                        mtStop();
                        endPhase(ph, null);
                        return;
                    }
                } else {
                    if (skipMissing && !missingNow.isEmpty() && shouldYieldForMaterialFetch() && mtMaterialWaitTicks < 40) {
                        mtMaterialWaitTicks++;
                        markWaitingForMaterials();
                        return;
                    }
                    mtStop();
                    endPhase(ph, mtDeferred.isEmpty() ? null : mtDeferred.size() + " blocks unreachable");
                    return;
                }
            }
            mtMaterialWaitTicks = 0;
        }

        if (jumpPlaceTicks > 0 && (mtCur == null || !mtCur.equals(jumpPlaceTarget))) mtEndJumpPlace(mc);
        if (mtCur == null) return;
        // A newly completed movement can still be in the air. Let the
        // player land before evaluating whether a support can be placed.
        if (!p.onGround() && !p.isInWater() && !mtMoving && !jumpingIntoPlace && jumpPlaceTicks == 0) {
            if (++landingTicks <= 20) return;
        } else landingTicks = 0;
        if (allowPillars && !mtMoving && p.onGround() && !mtCur.equals(accessTarget)
                && Schem.uprightPillar(mtWant) && !mtHasSupportNeighbor(level, mtCur, mtWant)
                && lateralSupport(level, mtCur) == null) {
            int h = mtPillarHeight(level, mtCur, mtCur);
            if (h > 0) {
                accessTarget = mtCur;
                BlockPos foot = mtCur.below(h);
                if (!p.blockPosition().equals(foot)) {
                    mtStand = mtCur;
                    EngineSelector.current().goTo(GoalSpec.exact(foot));
                    mtMoving = true;
                    mtMoveTicks = mtNoProgress = 0;
                    mtBestDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(mtCur));
                    return;
                }
            }
        }
        if (mtMoving && mtCur.equals(mtStand) && mtCur.equals(accessTarget)) {
            if (p.getBlockX() == mtCur.getX() && p.getBlockZ() == mtCur.getZ() && p.onGround()) {
                EngineSelector.current().cancel();
                mtMoving = false;
            } else {
                mtPollMove(level, p, mtCur, mtWant);
                return;
            }
        }
        if (allowPillars && !mtMoving && !jumpingIntoPlace && p.onGround()
                && p.getBlockX() == mtCur.getX() && p.getBlockZ() == mtCur.getZ()
                && p.getBlockY() < mtCur.getY() && Schem.uprightPillar(mtWant)
                && level.getBlockState(mtCur).isAir() && !mtIsBadSpot(mtCur, mtCur)) {
            // A vertical block needs a horizontal support face; the
            // temporary column may also be the only available stand.
            mtStand = mtCur;
            if (mtStartPillar(level, p)) return;
        }
        if (allowPillars && !mtMoving && p.onGround() && mtCur.getY() > p.getBlockY()
                && ownPillars.contains(p.blockPosition().below())
                && mtHasSupportNeighbor(level, mtCur, mtWant)
                && level.getBlockState(p.blockPosition().above(2)).isAir()
                && !mtIsBadSpot(mtCur, p.blockPosition().above())
                && Math.abs(p.getBlockX() - mtCur.getX()) <= 4 && Math.abs(p.getBlockZ() - mtCur.getZ()) <= 4
                && mtFindSupportHit(level, p, mtCur, mtWant) == null) {
            // Extend a working column before abandoning it for another
            // floor approach to the same high layer.
            mtStand = p.blockPosition().above();
            if (mtStartPillar(level, p)) return;
        }
        if (allowPillars && !mtMoving && p.onGround() && enclosedByPlan(p.blockPosition())
                && p.getBlockY() < mtCur.getY() && level.getBlockState(p.blockPosition().above(2)).isAir()
                && !mtIsBadSpot(mtCur, p.blockPosition().above())) {
            mtStand = p.blockPosition().above();
            if (mtStartPillar(level, p)) return;
        }
        if (allowPillars && !mtMoving && p.onGround() && mtCur.getY() > p.getBlockY()
                && mtCur.getY() == plan.min.getY() + plan.sy - 1 && roofAttemptY != mtCur.getY()
                && plan.sx >= 4 && plan.sz >= 4 && ph == Phase.FULL) {
            // Before roofing over the player, rise through a still-open
            // column. Otherwise the newly placed ceiling blocks access.
            BlockPos foot = p.blockPosition();
            BlockPos stand = foot.atY(mtCur.getY());
            if (Math.abs(foot.getX() - mtCur.getX()) <= 4 && Math.abs(foot.getZ() - mtCur.getZ()) <= 4
                    && level.getBlockState(stand).isAir() && level.getBlockState(stand.above()).isAir()
                    && !mtIsBadSpot(mtCur, stand) && mtPillarHeight(level, stand, mtCur) > 0) {
                mtStand = stand;
                if (mtStartPillar(level, p)) {
                    if (stand.getY() - foot.getY() == 1) roofAttemptY = stand.getY();
                    return;
                }
            }
        }
        BlockState now = level.getBlockState(mtCur);

        // Wrong block in the way (REPLACE / EXACT mode, or scaffold/open cell in ADD mode): break it first
        int curIdx = plan.idx(mtCur.getX() - plan.min.getX(), mtCur.getY() - plan.min.getY(), mtCur.getZ() - plan.min.getZ());
        if ((mode != Mode.ADD || plan.wasOpen(curIdx) || dev.buildtools.Api.isScaffold(level, mtCur))
                && !now.isAir() && !Schem.replaceable(now) && !Schem.norm(now).equals(mtWant)) {
            if (p.getEyePosition().distanceTo(Vec3.atCenterOf(mtCur)) <= MT_REACH) {
                if (mtMoving) {
                    EngineSelector.current().cancel();
                    mtMoving = false;
                }
                mtBreakPos = mtCur;
                mtBreaking = true;
                mtBreakTicks = 0;
                mtAim(p, Vec3.atCenterOf(mtCur));
                ClearProcess.equipFor(mc, p, now);
                if (WorkBoundary.permits(mtCur,Action.BREAK)) mc.gameMode.startDestroyBlock(mtCur, Direction.UP);
                p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
                return;
            }
        }

        // Complete the supporting cell underfoot when there is no adjacent
        // stand, e.g. a one-block-wide elevated walkway.
        if (jumpingIntoPlace || (ph == Phase.FULL && p.onGround() && p.blockPosition().equals(mtCur)
                && now.isAir() && dev.buildtools.Api.solid(level, mtCur.below())
                && level.getBlockState(mtCur.above()).isAir() && level.getBlockState(mtCur.above(2)).isAir()
                && level.getBlockState(mtCur.above(3)).isAir())) {
            var body = dev.midtown.body.BodyController.INSTANCE;
            if (mtMoving) { EngineSelector.current().cancel(); mtMoving = false; }
            if (++mtPlaceTicks <= 30 && p.getBlockX() == mtCur.getX() && p.getBlockZ() == mtCur.getZ()
                    && body.acquire(mc, MOTOR_OWNER) && mtEquip(mc, p, mtItem)) {
                jumpingIntoPlace = true;
                body.setMovementKeys(mc, false, false, false, false, true, false, false);
                if (p.getY() >= mtCur.getY() + 1 && WorkBoundary.permits(mtCur, Action.PLACE))
                    body.placePillarBlock(mc, p, mtCur);
                return;
            }
            body.releaseIfOwner(mc, MOTOR_OWNER);
            jumpingIntoPlace = false;
        }
        // Avoid self-trapping: if standing inside target cell, step out first
        if (mtInTheWay(level, p, mtCur, mtWant)) {
            if (!mtMoving) {
                mtStand = mtFindStandSpot(level, p, mtCur, mtWant);
                if (mtStand != null) {
                    EngineSelector.current().goTo(GoalSpec.exact(mtClimbStep(mtStand)));
                    mtMoving = true;
                    mtMoveTicks = 0;
                    mtNoProgress = 0;
                    mtBestDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(mtCur));
                } else {
                    mtDefer(mtCur, "standing in it, no spot to step out to");
                    mtCur = null;
                }
            } else {
                mtPollMove(level, p, mtCur, mtWant);
            }
            return;
        }

        BlockPos workPos = mtHasSupportNeighbor(level, mtCur, mtWant) ? mtCur : mtFindScaffoldStep(level, mtCur);
        if (workPos == null) {
            mtDefer(mtCur, "nothing to place against, no scaffold step");
            mtCur = null;
            mtStand = null;
            return;
        }
        if (!workPos.equals(mtCur)) {
            if (p.getBoundingBox().intersects(new AABB(workPos))) {
                if (!mtMoving) {
                    mtStand = mtFindStandSpot(level, p, workPos, null);
                    if (mtStand != null) {
                        EngineSelector.current().goTo(GoalSpec.exact(mtClimbStep(mtStand)));
                        mtMoving = true;
                        mtMoveTicks = 0;
                        mtNoProgress = 0;
                        mtBestDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(workPos));
                    } else {
                        mtDefer(mtCur, "standing in the scaffold step, no spot to step out to");
                        mtCur = null;
                    }
                } else {
                    mtPollMove(level, p, workPos, null);
                }
                return;
            }
            BlockHitResult scaffoldHit = mtFindSupportHit(level, p, workPos, null);
            if (scaffoldHit != null && p.getEyePosition().distanceTo(scaffoldHit.getLocation()) <= MT_REACH) {
                if (mtPlaceScaffold(mc, p, level, workPos)) {
                    mtNoProgress = 0;
                    noProgress = 0;
                    return;
                }
                // In reach of scaffold step, but cannot place (no surplus scaffold item or protected): defer target
                mtDefer(mtCur, "no scaffold block to place");
                mtCur = null;
                mtStand = null;
                return;
            }
            if (!mtMoving) {
                mtStand = mtFindStandSpot(level, p, workPos, null);
                BlockPos supportTarget = mtFindSupportNeighbor(level, workPos);
                GoalSpec goal = mtStand != null
                        ? GoalSpec.exact(mtClimbStep(mtStand))
                        : GoalSpec.lineOfSight(supportTarget != null ? supportTarget : workPos, MT_REACH - 0.3);
                EngineSelector.current().goTo(goal);
                mtMoving = true;
                mtMoveTicks = 0;
                mtNoProgress = 0;
                mtBestDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(workPos));
            } else {
                mtPollMove(level, p, workPos, null);
            }
            return;
        }

        BlockHitResult hit = mtFindSupportHit(level, p, mtCur, mtWant);
        if (hit != null && p.getEyePosition().distanceTo(hit.getLocation()) > MT_REACH) hit = null;
        if (jumpPlaceTicks > 0) {
            if (hit == null) {
                // Waiting for the face to come into view on the way up.
                jumpPlaceTicks++;
                if (jumpPlaceTicks <= 14 && !(p.onGround() && jumpPlaceTicks > 4)) {
                    BlockHitResult apex = mtFindSupportHitFrom(level, p, p.getEyePosition().add(0, 0.9, 0), mtCur, mtWant);
                    if (apex != null) mtAim(p, apex.getLocation());
                    return;
                }
                mtEndJumpPlace(mc);
            } else {
                dev.midtown.body.BodyController.INSTANCE.clearMovementKeys(mc);
            }
        } else if (hit == null && !(allowPillars && roofedInterior) && p.onGround() && !p.isInWater() && !jumpingIntoPlace
                && jumpPlaceAttempts.getOrDefault(mtCur, 0) < 3
                && level.getBlockState(p.blockPosition().above(2)).isAir()
                && !p.getBoundingBox().move(0, 1.3, 0).intersects(new AABB(mtCur))) {
            Vec3 apexEye = p.getEyePosition().add(0, 1.15, 0);
            BlockHitResult apex = mtFindSupportHitFrom(level, p, apexEye, mtCur, mtWant);
            var body = dev.midtown.body.BodyController.INSTANCE;
            if (apex != null && apexEye.distanceTo(apex.getLocation()) <= MT_REACH - 0.2
                    && WorkBoundary.permits(mtCur, Action.PLACE) && body.acquire(mc, MOTOR_OWNER)) {
                if (mtMoving) {
                    EngineSelector.current().cancel();
                    mtMoving = false;
                }
                // Face the target first, then jump and place near the apex.
                if (!mtEquip(mc, p, mtItem) || !mtAim(p, apex.getLocation())
                        || p.getDeltaMovement().horizontalDistanceSqr() > 0.0009) {
                    if (++jumpAimTicks > 20) jumpPlaceAttempts.merge(mtCur.immutable(), 3, Integer::sum);
                    body.clearMovementKeys(mc);
                    return;
                }
                jumpPlaceAttempts.merge(mtCur.immutable(), 1, Integer::sum);
                jumpPlaceTicks = 1;
                jumpAimTicks = 0;
                jumpPlaceTarget = mtCur.immutable();
                body.setMovementKeys(mc, false, false, false, false, true, false, false);
                return;
            }
        }
        if (hit != null) {
            if (mtMoving) {
                EngineSelector.current().cancel();
                mtMoving = false;
            }
            if (++mtPlaceTicks > 20) {
                mtMarkBadSpot(mtCur, p.blockPosition());
                mtDefer(mtCur, "clicks did not place it");
                mtCur = null;
                mtStand = null;
                mtPlaceTicks = 0;
                return;
            }
            if (!mtEquip(mc, p, mtItem)) {
                mtDefer(mtCur, "could not hold the item");
                mtCur = null;
                mtPlaceTicks = 0;
                return;
            }
            if (mtAim(p, hit.getLocation())) {
                if (p.containerMenu != p.inventoryMenu) {
                    p.closeContainer();
                    return;
                }
                boolean sneak = SchemPlacer.isInteractive(level.getBlockState(hit.getBlockPos()).getBlock());
                if (sneak && !p.isShiftKeyDown()) {
                    if (mc.options != null) mc.options.keyShift.setDown(true);
                    p.setShiftKeyDown(true);
                    return; // let shift=true sync to server before useItemOn
                }
                if (!WorkBoundary.permits(mtCur,Action.PLACE) ||
                        !WorkBoundary.permits(hit.getBlockPos().relative(hit.getDirection()),Action.PLACE)) return;
                mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
                p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
                if (sneak) {
                    if (mc.options != null) mc.options.keyShift.setDown(false);
                    p.setShiftKeyDown(false);
                }
            }
            return;
        }

        if (!mtMoving) {
            mtStand = mtFindStandSpot(level, p, mtCur, mtWant);
            if (mtStartPillar(level, p)) return;
            BlockPos supportTarget = mtFloorOnly(mtWant) ? mtCur.below() : mtFindSupportNeighbor(level, mtCur);
            GoalSpec goal = mtStand != null
                    ? GoalSpec.exact(mtClimbStep(mtStand))
                    : GoalSpec.lineOfSight(supportTarget != null ? supportTarget : mtCur, MT_REACH - 0.3);
            EngineSelector.current().goTo(goal);
            mtMoving = true;
            mtMoveTicks = 0;
            mtNoProgress = 0;
            mtBestDist = p.getEyePosition().distanceTo(Vec3.atCenterOf(mtCur));
        } else {
            mtPollMove(level, p, mtCur, mtWant);
        }
    }

    private void mtPollMove(Level level, LocalPlayer p, BlockPos targetPos, BlockState want) {
        double dist = p.getEyePosition().distanceTo(Vec3.atCenterOf(targetPos));
        if (dist < mtBestDist - 0.5) {
            mtBestDist = dist;
            mtNoProgress = 0;
        } else {
            mtNoProgress++;
        }
        EngineStatus st = EngineSelector.current().status();
        if (++mtMoveTicks > MT_MOVE_TIMEOUT || mtNoProgress > MT_NO_PROGRESS || st == EngineStatus.FAILED) {
            EngineSelector.current().cancel();
            mtMoving = false;
            BlockPos foot = p.blockPosition().below();
            if (allowPillars && p.onGround() && ownPillars.contains(foot) && dev.buildtools.Api.isScaffold(level, foot)
                    && dev.buildtools.Api.solid(level, foot.below()) && mtStand != null && mtStand.getY() < p.getBlockY()) {
                // Retract just our own footing when a lower task has no
                // walking route. Replan after the one-block descent.
                descendFrom = foot;
                rejectedColumns.computeIfAbsent(mtCur, unused -> new HashSet<>()).add(foot);
                mtMarkBadSpot(targetPos, mtStand);
                descendTicks = 0;
                int x = foot.getX(), y = foot.getY(), z = foot.getZ();
                descentGrant = new WorkBoundary(List.of(new int[]{x,y,z,x,y,z}), foot::equals, Action.BREAK);
                mtStand = null;
                return;
            }
            if (mtFindSupportHit(level, p, targetPos, want) == null) {
                mtMarkBadSpot(targetPos, p.blockPosition());
                mtMarkBadSpot(targetPos, mtStand);
                mtStand = null;
                if (++mtSpotRetries < 4 && mtFindStandSpot(level, p, targetPos, want) != null) {
                    return;
                }
            }
            mtMarkBadSpot(targetPos, mtStand);
            if (mtCur != null) mtDefer(mtCur, "no way to a spot in reach (" + st + ", stand " + mtStand + ")");
            mtCur = null;
            mtStand = null;
            mtSpotRetries = 0;
            mtPlaceTicks = 0;
        } else if (st == EngineStatus.DONE) {
            EngineSelector.current().cancel();
            mtMoving = false;
            // climbing a pillar to a stand spot in the air: one block per goal
            if (mtStand != null && mtCur != null && mtFindSupportHit(level, p, targetPos, want) == null) {
                if (mtStartPillar(level, p)) return;
                BlockPos step = mtClimbStep(mtStand);
                if (!step.equals(p.blockPosition()) && step.getX() == p.blockPosition().getX()
                        && step.getZ() == p.blockPosition().getZ() && step.getY() > p.blockPosition().getY()) {
                    EngineSelector.current().goTo(GoalSpec.exact(step));
                    mtMoving = true;
                    mtMoveTicks = 0;
                    mtNoProgress = 0;
                    return;
                }
            }
            if (mtCur != null && (mtFindSupportHit(level, p, targetPos, want) == null || mtInTheWay(level, p, targetPos, want))) {
                mtMarkBadSpot(targetPos, p.blockPosition());
                mtMarkBadSpot(targetPos, mtStand);
                mtStand = null;
                if (++mtSpotRetries < 4 && mtFindStandSpot(level, p, targetPos, want) != null) {
                    return;
                }
                mtDefer(mtCur, "arrived, still nothing to click (stand " + mtStand + ")");
                mtCur = null;
                mtSpotRetries = 0;
                mtPlaceTicks = 0;
            }
        }
    }

    /**
     * The next goal on the way to a stand spot. A spot with ground under it is the goal itself. A spot in the air (a
     * pillar spot, see mtFindStandSpot) is reached one block at a time: first the foot of its column, then one block up
     * per goal. Planning a 5-block pillar in one go runs the planner out of nodes in a wide tunnel; a single step never.
     */
    private BlockPos mtClimbStep(BlockPos stand) {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (stand == null || level == null || mc.player == null) return stand;
        if (dev.buildtools.Api.solid(level, stand.below())) return stand;
        BlockPos base = stand;
        for (int i = 0; i <= MT_MAX_PILLAR && !dev.buildtools.Api.solid(level, base.below()); i++) base = base.below();
        if (!dev.buildtools.Api.solid(level, base.below())) return stand;
        BlockPos at = mc.player.blockPosition();
        if (at.getX() == stand.getX() && at.getZ() == stand.getZ() && at.getY() >= base.getY() && at.getY() < stand.getY()) {
            return at.above();
        }
        return base;
    }

    private BlockPos mtRoofAccess(Level level, LocalPlayer player, BlockPos stand) {
        BlockPos best = null;
        double score = Double.MAX_VALUE;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            for (int i = 1; i <= 4; i++) {
                BlockPos edge = stand.relative(side, i);
                if (Math.abs(edge.getX() - mtCur.getX()) > 4 || Math.abs(edge.getZ() - mtCur.getZ()) > 4
                        || dev.buildtools.Api.solid(level, edge) || dev.buildtools.Api.solid(level, edge.above())) break;
                if (dev.buildtools.Api.solid(level, edge.below())) continue;
                int height = mtPillarHeight(level, edge, mtCur);
                if (height <= 0 || edge.getY() - height > player.getBlockY() + 1 || mtIsBadSpot(mtCur, edge)) break;
                BlockPos foot = edge.below(height);
                double cost = player.blockPosition().distSqr(foot) + i;
                if (cost < score) { best = edge; score = cost; }
                break;
            }
        }
        return best;
    }

    private boolean mtStartPillar(Level level, LocalPlayer p) {
        if (!allowPillars || mtStand == null || mtCur == null || !p.onGround()) return false;
        BlockPos at = p.blockPosition();
        if (rejectedColumns.getOrDefault(mtCur, Set.of()).contains(at)) return false;
        if (!mtClimbStep(mtStand).equals(at.above()) || !level.getBlockState(at).isAir()
                || !dev.buildtools.Api.solid(level, at.below()) || mtPillarHeight(level, mtStand, mtCur) <= 0
                || (activeChunkBounds != null && !activeChunkBounds.contains(at))) return false;
        dev.midtown.body.BodyController.INSTANCE.releaseIfOwner(Minecraft.getInstance(), MOTOR_OWNER);
        pillarBase = at;
        // Prefer stock not present in the bill of materials, even when a
        // pending client placement briefly makes a required stack look spare.
        boolean separateStock = false;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = p.getInventory().getItem(i);
            if (!neededItems.contains(stack.getItem())
                    && dev.midtown.plan.CalculationContext.isSpareExpendable(p.getInventory(), stack)) {
                separateStock = true;
                break;
            }
        }
        pillar = new Actions.Pillar(at.above(), separateStock ? stack -> !neededItems.contains(stack.getItem())
                && dev.midtown.plan.CalculationContext.isSpareExpendable(p.getInventory(), stack) : null);
        pillar.start();
        return true;
    }

    // Extend support horizontally from an existing wall before raising a
    // separate column. Only use open, unprotected cells of this assignment.
    private BlockPos lateralSupport(Level level, BlockPos target) {
        if (!allowPillars) return null;
        BlockPos first = target.below();
        for (Direction side : Direction.Plane.HORIZONTAL) {
            for (int i = 0; i <= 4; i++) {
                BlockPos step = first.relative(side, i);
                int x = step.getX() - plan.min.getX(), y = step.getY() - plan.min.getY(), z = step.getZ() - plan.min.getZ();
                if (x < 0 || y < 0 || z < 0 || x >= plan.sx || y >= plan.sy || z >= plan.sz
                        || plan.excluded.get(plan.idx(x, y, z)) || (activeChunkBounds != null && !activeChunkBounds.contains(step))
                        || !level.hasChunkAt(step) || !level.getBlockState(step).isAir()
                        || dev.buildtools.Api.protectedAt(step)) break;
                BlockState wanted = plan.at(x, y, z);
                if (wanted != null && !wanted.isAir()) break;
                if (inWallOpening(step)) break;
                if (mtHasSupportNeighbor(level, step, null)) return step;
            }
        }
        return null;
    }

    private BlockPos mtFindScaffoldStep(Level level, BlockPos target) {
        BlockPos lateral = lateralSupport(level, target);
        if (lateral != null) return lateral;
        BlockPos lowestAir = null;
        int minY = Math.max(level.getMinY(), target.getY() - 16);
        for (int y = target.getY() - 1; y >= minY; y--) {
            BlockPos pos = new BlockPos(target.getX(), y, target.getZ());
            if (!level.hasChunkAt(pos)) return null;
            BlockState bs = level.getBlockState(pos);
            if (bs.isAir() || Schem.replaceable(bs)) {
                BlockState planned = plan.at(pos.getX() - plan.min.getX(), y - plan.min.getY(), pos.getZ() - plan.min.getZ());
                if (planned != null && !planned.isAir()) return null;
                if (inWallOpening(pos)) return null;
                // Hang one support off the wall when possible. A full
                // column from the ground can block the only doorway.
                if (mtHasSupportNeighbor(level, pos, null)) return pos;
                lowestAir = pos;
            } else {
                break;
            }
        }
        if (lowestAir != null && mtHasSupportNeighbor(level, lowestAir, null)) {
            return lowestAir;
        }
        return null;
    }

    /**
     * An air cell of the plan's outer ring with planned blocks beside it along the ring: a doorway or window.
     * A temporary support there blocks the way in, so the block above waits for its neighbours instead.
     */
    private boolean inWallOpening(BlockPos pos) {
        if (plan == null || plan.sx < 3 || plan.sz < 3) return false;
        int x = pos.getX() - plan.min.getX(), y = pos.getY() - plan.min.getY(), z = pos.getZ() - plan.min.getZ();
        if (x < 0 || y < 0 || z < 0 || x >= plan.sx || y >= plan.sy || z >= plan.sz) return false;
        boolean ringX = x == 0 || x == plan.sx - 1, ringZ = z == 0 || z == plan.sz - 1;
        if (!ringX && !ringZ) return false;
        BlockState here = plan.at(x, y, z);
        if (here != null && !here.isAir()) return false;
        int dx = ringZ ? 1 : 0, dz = ringZ ? 0 : 1;
        BlockState a = plan.at(x - dx, y, z - dz), b = plan.at(x + dx, y, z + dz);
        return a != null && !a.isAir() && b != null && !b.isAir();
    }

    private static BlockPos mtFindSupportNeighbor(Level level, BlockPos target) {
        for (Direction d : Direction.values()) {
            BlockPos n = target.relative(d);
            BlockState ns = level.getBlockState(n);
            if (!ns.isAir() && !Schem.replaceable(ns)) return n;
        }
        return null;
    }

    private boolean mtPickNext(Level level, LocalPlayer p, Phase ph) {
        Vec3 eye = p.getEyePosition();
        BlockPos best = null;
        BlockState bestWant = null;
        Item bestItem = null;
        double bestScore = Double.MAX_VALUE;
        int minLayerY = Integer.MAX_VALUE;
        int minDeferredY = Integer.MAX_VALUE;

        // First pass: find the lowest unfinished Y layer
        List<BlockPos> candidates = new ArrayList<>();
        var it = mtQueue.iterator();
        while (it.hasNext()) {
            BlockPos w = it.next();
            if (activeChunkBounds != null && !activeChunkBounds.contains(w)) {
                it.remove();
                continue;
            }
            if (!level.hasChunkAt(w)) continue;
            int idx = plan.idx(w.getX() - plan.min.getX(), w.getY() - plan.min.getY(), w.getZ() - plan.min.getZ());
            BlockState d = plan.st[idx];
            BlockState cur = Schem.norm(level.getBlockState(w));
            if (!Schem.todo(plan, idx, mode, d, cur) || Schem.phaseAt(plan, idx, d, cur) != ph) {
                mtTaken.add(w);
                it.remove();
                continue;
            }
            Object[] cost = Schem.cost(d);
            if (cost == null) { it.remove(); continue; }
            Item item = (Item) cost[0];
            if (skipMissing && Schem.have(item) == 0) continue;
            if (mtDeferred.contains(w)) {
                if (w.getY() < minDeferredY) minDeferredY = w.getY();
                continue;
            }
            if (w.getY() < minLayerY) {
                minLayerY = w.getY();
                candidates.clear();
            }
            if (w.getY() == minLayerY) candidates.add(w);
        }

        // Retry deferred cells on a lower Y layer before advancing to higher Y layers that could enclose them
        if (minDeferredY < minLayerY && !mtRetriedLayers.contains(minDeferredY)) {
            mtRetriedLayers.add(minDeferredY);
            final int retryY = minDeferredY;
            mtDeferred.removeIf(pos -> pos.getY() == retryY);
            mtBadSpots.clear();
            candidates.clear();
            minLayerY = retryY;
            for (BlockPos w : mtQueue) {
                if (w.getY() != retryY) continue;
                if (activeChunkBounds != null && !activeChunkBounds.contains(w)) continue;
                int idx = plan.idx(w.getX() - plan.min.getX(), w.getY() - plan.min.getY(), w.getZ() - plan.min.getZ());
                BlockState d = plan.st[idx];
                Object[] cost = Schem.cost(d);
                if (cost == null) continue;
                Item item = (Item) cost[0];
                if (skipMissing && Schem.have(item) == 0) continue;
                candidates.add(w);
            }
        }

        // A cell of a higher layer that a block of this layer would wall in (a ceiling row against the rock above an
        // arch): if it already has something to be placed against, it goes first, out of the bottom-up order.
        java.util.Set<BlockPos> rescued = new HashSet<>();
        for (BlockPos w : new ArrayList<>(candidates)) {
            BlockPos n = mtSealedBy(level, w, ph);
            if (n == null || candidates.contains(n) || mtDeferred.contains(n) || !mtQueue.contains(n)) continue;
            int nIdx = plan.idx(n.getX() - plan.min.getX(), n.getY() - plan.min.getY(), n.getZ() - plan.min.getZ());
            Object[] nCost = Schem.cost(plan.st[nIdx]);
            if (nCost == null || (skipMissing && Schem.have((Item) nCost[0]) == 0)) continue;
            if (mtHasSupportNeighbor(level, n, plan.st[nIdx])) {
                candidates.add(n);
                rescued.add(n);
            }
        }

        int sealers = 0;
        for (BlockPos w : candidates) {
            int idx = plan.idx(w.getX() - plan.min.getX(), w.getY() - plan.min.getY(), w.getZ() - plan.min.getZ());
            BlockState d = plan.st[idx];
            Item item = (Item) Schem.cost(d)[0];
            boolean supported = mtHasSupportNeighbor(level, w, d);
            boolean overlaps = p.getBoundingBox().intersects(new AABB(w));
            double dist = eye.distanceTo(Vec3.atCenterOf(w));
            boolean inReach = dist <= MT_REACH && !overlaps && mtFindSupportHit(level, p, w, d) != null;

            double score = dist;
            // Upright blocks need a vertical support face. Build them
            // before closing the layer around their temporary supports.
            if (allowPillars && Schem.uprightPillar(d)) score -= 165;
            if (allowPillars && enclosedByPlan(p.blockPosition()) && w.getY() == p.getBlockY()
                    && w.getX() != p.getBlockX() && w.getZ() != p.getBlockZ()) score -= 200;
            // A wall's top row against the rock, an arch corner: placing the inner block first walls the outer one in
            // (rock behind, rock above, wall below, the new block in front), and it can never be placed. Outer first:
            // such a block waits until nothing else is left and the cells set aside have had their second try.
            // (a rescued cell does not count: the cells of a ceiling row under the rock all wall each other in, and it
            // is out of order precisely so it gets placed while it still can be)
            boolean seals = !rescued.contains(w) && mtSealsTodoNeighbor(level, w, ph);
            if (seals) {
                sealers++;
                score += 1000.0;
            }
            if (!inReach) score += 100.0;
            if (!supported) score += 50.0;
            if (overlaps) score += 200.0;
            // Prefer slightly farther in-reach blocks first so we don't box ourselves in
            if (inReach && dist < 1.6) score += 5.0;

            if (score < bestScore) {
                bestScore = score;
                best = w;
                bestWant = d;
                bestItem = item;
            }
        }

        if (best == null) return mtRequeueTaken(level, ph) && mtPickNext(level, p, ph);
        // Only blocks that would wall something in are left: first give the cells set aside their second try
        // (the caller clears mtDeferred once), only then close them in.
        if (bestScore >= 1000.0 && sealers > 0 && mtSealRetryLayers.add(best.getY())) {
            final int layerY = best.getY();
            boolean any = mtDeferred.removeIf(q -> q.getY() >= layerY && q.getY() <= layerY + 1);
            if (any) {
                mtBadSpots.clear();
                return mtPickNext(level, p, ph);
            }
        }
        mtCur = best;
        mtWant = bestWant;
        mtItem = bestItem;
        mtSpotRetries = 0;
        mtPlaceTicks = 0;
        return true;
    }

    /** Puts the cells taken off the queue that are to do again back on it; false when there are none (or too often). */
    private boolean mtRequeueTaken(Level level, Phase ph) {
        if (mtRequeues >= MT_MAX_REQUEUES || mtTaken.isEmpty()) return false;
        List<BlockPos> back = new ArrayList<>();
        for (BlockPos w : mtTaken) {
            if (!level.hasChunkAt(w)) continue;
            int idx = plan.idx(w.getX() - plan.min.getX(), w.getY() - plan.min.getY(), w.getZ() - plan.min.getZ());
            BlockState cur = Schem.norm(level.getBlockState(w));
            if (Schem.todo(plan, idx, mode, plan.st[idx], cur) && Schem.phaseAt(plan, idx, plan.st[idx], cur) == ph) back.add(w);
        }
        if (back.isEmpty()) return false;
        mtRequeues++;
        mtTaken.removeAll(back);
        mtQueue.addAll(back);
        System.out.println("[Queue] schem: " + back.size() + " blocks that looked done are missing again (first "
                + back.get(0).toShortString() + "): back in the queue");
        return true;
    }

    /** Whether a block at {@code w} would wall in a cell this phase still has to fill (see {@link #mtSealedBy}). */
    private boolean mtSealsTodoNeighbor(Level level, BlockPos w, Phase ph) {
        return mtSealedBy(level, w, ph) != null;
    }

    /**
     * The neighbouring cell, still to be filled in this phase, whose last open side a block at {@code w} would close,
     * or null. "Open" means air there now and either wanted as air (or outside the schematic), above the cell (bottom-up
     * order fills it only later) or filled by a later phase; a side neighbour that this phase still has to fill does not
     * count, it gets closed too. A cell walled in like that can never be placed: nothing of it can be clicked any more.
     */
    private BlockPos mtSealedBy(Level level, BlockPos w, Phase ph) {
        for (Direction d : Direction.values()) {
            BlockPos n = w.relative(d);
            int rx = n.getX() - plan.min.getX(), ry = n.getY() - plan.min.getY(), rz = n.getZ() - plan.min.getZ();
            BlockState nd = plan.at(rx, ry, rz);
            if (nd == null || nd.isAir() || plan.excluded.get(plan.idx(rx, ry, rz))) continue;
            BlockState nowN = level.getBlockState(n);
            if (!nowN.isAir() && !Schem.replaceable(nowN)) continue;   // already filled
            BlockState normN = Schem.norm(nowN);
            if (Schem.phaseAt(plan, plan.idx(rx, ry, rz), nd, normN) != ph || !Schem.todo(plan, plan.idx(rx, ry, rz), mode, nd, normN)) continue;
            boolean open = false;
            for (Direction e : Direction.values()) {
                BlockPos o = n.relative(e);
                if (o.equals(w)) continue;
                if (mtStaysOpen(level, o, n, ph)) { open = true; break; }
                // a cell of this phase that is still air beside it is a way in too, as long as that one has a side that
                // stays open at the same height (the inner block of a wall's top row, in front of the outer one); a way
                // in from below such a neighbour is not: a ceiling cell would need a pillar up to the ceiling itself
                if (!e.getAxis().isHorizontal()) continue;
                BlockState os = level.getBlockState(o);
                if (!os.isAir() && !Schem.replaceable(os)) continue;
                for (Direction f : Direction.values()) {
                    if (!f.getAxis().isHorizontal()) continue;
                    BlockPos q = o.relative(f);
                    if (q.equals(n) || q.equals(w)) continue;
                    // inside the schematic only: the open end of a row (a tunnel mouth) is no way in for the cells
                    // further along it
                    if (plan.at(q.getX() - plan.min.getX(), q.getY() - plan.min.getY(), q.getZ() - plan.min.getZ()) == null) continue;
                    if (mtStaysOpen(level, q, o, ph)) { open = true; break; }
                }
                if (open) break;
            }
            if (!open) return n;
        }
        return null;
    }

    /**
     * Whether cell {@code o} next to {@code cell} is air now and stays open while this phase fills {@code cell}: wanted
     * as air (or outside the schematic), above it (bottom-up order fills it only later: a solid fill stays open on top),
     * or filled by a later phase (the stairs under a ceiling row stay air until phase 2).
     */
    private boolean mtStaysOpen(Level level, BlockPos o, BlockPos cell, Phase ph) {
        BlockState os = level.getBlockState(o);
        if (!os.isAir() && !Schem.replaceable(os)) return false;
        BlockState ow = plan.at(o.getX() - plan.min.getX(), o.getY() - plan.min.getY(), o.getZ() - plan.min.getZ());
        return ow == null || ow.isAir() || o.getY() > cell.getY()
                || Schem.phaseAt(ow, Schem.norm(os)).ordinal() > ph.ordinal();
    }

    private static boolean mtFloorOnly(BlockState want) {
        if (want == null) return false;
        Block b = want.getBlock();
        String path = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
        return b == net.minecraft.world.level.block.Blocks.TORCH
                || b == net.minecraft.world.level.block.Blocks.SOUL_TORCH
                || b == net.minecraft.world.level.block.Blocks.REDSTONE_TORCH
                || path.endsWith("_carpet") || path.endsWith("_pressure_plate")
                || path.endsWith("_rail") || path.equals("rail")
                || path.equals("redstone_wire") || path.equals("repeater") || path.equals("comparator")
                || path.equals("snow") || path.endsWith("_sapling")
                || (path.endsWith("_sign") && !path.contains("wall_") && !path.contains("hanging_"));
    }

    private static boolean mtHasSupportNeighbor(Level level, BlockPos pos, BlockState want) {
        if (Schem.uprightPillar(want)) {
            return !Schem.replaceable(level.getBlockState(pos.below())) && !level.getBlockState(pos.below()).isAir()
                    || !Schem.replaceable(level.getBlockState(pos.above())) && !level.getBlockState(pos.above()).isAir();
        }
        if (mtFloorOnly(want)) {
            BlockState ns = level.getBlockState(pos.below());
            return !ns.isAir() && !Schem.replaceable(ns);
        }
        for (Direction d : Direction.values()) {
            BlockState ns = level.getBlockState(pos.relative(d));
            if (!ns.isAir() && !Schem.replaceable(ns)) return true;
        }
        return false;
    }

    private static BlockHitResult mtFindSupportHit(Level level, LocalPlayer p, BlockPos target, BlockState want) {
        return mtFindSupportHitFrom(level, p, p.getEyePosition(), target, want);
    }

    /**
     * The player's body stops the block from going in: it overlaps the cell and the block has a collision shape.
     * A block without one (redstone dust, a torch, a button) is placed with the player in its
     * cell, as the game allows: stepping off first sent the bot back and forth beside it for ever.
     */
    private static boolean mtInTheWay(Level level, LocalPlayer p, BlockPos pos, BlockState want) {
        if (!p.getBoundingBox().intersects(new AABB(pos))) return false;
        return want == null || !want.getCollisionShape(level, pos).isEmpty();
    }

    private static BlockHitResult mtFindSupportHitFrom(Level level, LocalPlayer p, Vec3 eye, BlockPos target, BlockState want) {
        Direction[] dirs = mtFloorOnly(want) ? new Direction[]{Direction.DOWN} : Direction.values();
        for (Direction d : dirs) {
            if (Schem.uprightPillar(want) && d.getAxis() != Direction.Axis.Y) continue;
            BlockPos n = target.relative(d);
            BlockState ns = level.getBlockState(n);
            if (ns.isAir() || Schem.replaceable(ns)) continue;
            Direction face = d.getOpposite();
            var shape = ns.getShape(level, n);
            AABB bb = shape.isEmpty() ? new AABB(0, 0, 0, 1, 1, 1) : shape.bounds();
            double hx = n.getX() + (face == Direction.WEST ? bb.minX : face == Direction.EAST ? bb.maxX : (bb.minX + bb.maxX) * 0.5);
            double hy = n.getY() + (face == Direction.DOWN ? bb.minY : face == Direction.UP ? bb.maxY : (bb.minY + bb.maxY) * 0.5);
            double hz = n.getZ() + (face == Direction.NORTH ? bb.minZ : face == Direction.SOUTH ? bb.maxZ : (bb.minZ + bb.maxZ) * 0.5);
            // Corners and adjacent walls often hide only the middle of
            // a face. Check visible inset points on that very same face.
            if ((eye.x - hx) * face.getStepX() + (eye.y - hy) * face.getStepY()
                    + (eye.z - hz) * face.getStepZ() <= 0) continue;
            for (int k = 0; k < 5; k++) {
                double u = k == 0 ? 0 : (k % 2 == 0 ? 0.38 : -0.38);
                double v = k == 0 ? 0 : (k <= 2 ? 0.38 : -0.38);
                Vec3 hit = new Vec3(hx + (face.getStepX() == 0 ? u * bb.getXsize() : 0),
                        hy + (face.getStepY() == 0 ? v * bb.getYsize() : 0),
                        hz + (face.getStepZ() == 0 ? (face.getStepX() == 0 ? v : u) * bb.getZsize() : 0));
                if (eye.distanceTo(hit) > MT_REACH) continue;
                Vec3 end = hit.subtract(face.getStepX() * 0.02, face.getStepY() * 0.02, face.getStepZ() * 0.02);
                BlockHitResult r = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
                if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(n) && r.getDirection() == face) {
                    return new BlockHitResult(hit, face, n, false);
                }
            }
        }
        return null;
    }

    private BlockPos mtFindStandSpot(Level level, LocalPlayer p, BlockPos target, BlockState want) {
        BlockPos stand = mtChooseStand(level, p, target, want);
        if (allowPillars && mtCur != null && stand != null && stand.getY() > p.getBlockY() + 1
                && dev.buildtools.Api.solid(level, stand.below())) {
            BlockPos approach = mtRoofAccess(level, p, stand);
            if (approach != null) return approach;
        }
        return stand;
    }

    // A hollow with walls and a roof: with scaffolding its upper layers are
    // finished from pillars, so jumping to place from the ground is not used.
    private boolean planHasRoofedInterior() {
        if (plan == null) return false;
        for (int x = 1; x < plan.sx - 1; x++)
            for (int z = 1; z < plan.sz - 1; z++)
                for (int y = 0; y < plan.sy - 2; y++) {
                    BlockState here = plan.at(x, y, z);
                    if (here != null && !here.isAir()) continue;
                    if (!walledInPlan(x, y + 1, z)) continue;
                    for (int y2 = y + 2; y2 < plan.sy; y2++) {
                        BlockState roof = plan.at(x, y2, z);
                        if (roof != null && !roof.isAir() && !Schem.replaceable(roof)) return true;
                    }
                }
        return false;
    }

    /** True when a solid plan block lies at layer y in each horizontal direction from (x, z). */
    private boolean walledInPlan(int x, int y, int z) {
        for (Direction side : Direction.Plane.HORIZONTAL) {
            boolean wall = false;
            for (int cx = x + side.getStepX(), cz = z + side.getStepZ();
                 cx >= 0 && cz >= 0 && cx < plan.sx && cz < plan.sz; cx += side.getStepX(), cz += side.getStepZ()) {
                BlockState b = plan.at(cx, y, cz);
                if (b != null && !b.isAir() && !Schem.replaceable(b)) { wall = true; break; }
            }
            if (!wall) return false;
        }
        return true;
    }

    /**
     * True when a spot inside the plan's footprint is walled off at its level from both the builder and the
     * outside, e.g. the floor of a hut whose walls are already up: no walking route leads there.
     */
    private boolean shutInPlan(Level level, LocalPlayer p, BlockPos at, Map<BlockPos, Boolean> cache) {
        if (plan == null) return false;
        int x0 = plan.min.getX(), z0 = plan.min.getZ(), x1 = x0 + plan.sx - 1, z1 = z0 + plan.sz - 1;
        if (at.getX() < x0 || at.getX() > x1 || at.getZ() < z0 || at.getZ() > z1) return false;
        Boolean known = cache.get(at);
        if (known != null) return known;
        BlockPos me = p.blockPosition();
        java.util.ArrayDeque<BlockPos> open = new java.util.ArrayDeque<>();
        Set<BlockPos> seen = new HashSet<>();
        open.add(at.immutable());
        seen.add(at.immutable());
        boolean shutIn = true;
        while (!open.isEmpty() && shutIn) {
            BlockPos c = open.poll();
            if (c.equals(me)) { shutIn = false; break; }
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos n = c.relative(d);
                if (seen.contains(n) || !level.hasChunkAt(n)) continue;
                if (dev.buildtools.Api.solid(level, n) || dev.buildtools.Api.solid(level, n.above())) continue;
                if (n.getX() < x0 || n.getX() > x1 || n.getZ() < z0 || n.getZ() > z1 || n.equals(me)) { shutIn = false; break; }
                seen.add(n);
                open.add(n);
            }
        }
        for (BlockPos c : seen) cache.put(c, shutIn);
        return shutIn;
    }

    private boolean enclosedByPlan(BlockPos at) {
        int x = at.getX() - plan.min.getX(), y = at.getY() - plan.min.getY(), z = at.getZ() - plan.min.getZ();
        if (x <= 0 || z <= 0 || x >= plan.sx - 1 || z >= plan.sz - 1) return false;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            BlockState wall = plan.at(x + side.getStepX(), y + 1, z + side.getStepZ());
            if (wall == null || wall.isAir() || Schem.replaceable(wall)) return false;
        }
        return true;
    }

    private BlockPos mtChooseStand(Level level, LocalPlayer p, BlockPos target, BlockState want) {
        Map<BlockPos, Boolean> shut = new HashMap<>();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = -4; dy <= 2; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    BlockPos s = target.offset(dx, dy, dz);
                    if (s.equals(target) || s.equals(target.below()) || mtIsBadSpot(target, s) || enclosedByPlan(s)) continue;
                    if (!level.hasChunkAt(s)) continue;
                    if (!dev.buildtools.Api.solid(level, s.below())) continue;
                    if (dev.buildtools.Api.solid(level, s) || dev.buildtools.Api.solid(level, s.above())) continue;
                    if (shutInPlan(level, p, s, shut)) continue;
                    Vec3 eye = new Vec3(s.getX() + 0.5, s.getY() + 1.62, s.getZ() + 0.5);
                    double eyeDist = Vec3.atCenterOf(target).distanceTo(eye);
                    if (eyeDist > MT_REACH - 0.2 || eyeDist < 1.2) continue;
                    if (mtFindSupportHitFrom(level, p, eye, target, want) == null) continue;
                    double d = p.blockPosition().distSqr(s) + Math.abs(dy) * 4.0;
                    // Finish the perimeter from outside before the walls
                    // enclose the builder or cut off the remaining corners.
                    if (allowPillars && s.getY() < plan.min.getY() + plan.sy
                            && s.getX() >= plan.min.getX() && s.getX() < plan.min.getX() + plan.sx
                            && s.getZ() >= plan.min.getZ() && s.getZ() < plan.min.getZ() + plan.sz)
                        d += 96;
                    if (d < bestDist) {
                        bestDist = d;
                        best = s;
                    }
                }
            }
        }
        if (best != null && (!allowPillars || best.getY() <= p.getBlockY() + 1 && bestDist < 96)) return best;
        if (allowPillars && best != null && best.getY() > p.getBlockY() + 1) bestDist = Double.MAX_VALUE;
        // Nothing to stand on in reach (a tall wall or a ceiling over a wide floor): a spot in the air that a short
        // pillar from the floor below gets to. Midtown pillars up to it; the throwaway blocks are recorded as
        // scaffolding and taken down after the build.
        int[] why = STAND_DEBUG ? new int[6] : null;
        for (int dy = -4; dy <= 2; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    BlockPos s = target.offset(dx, dy, dz);
                    if (s.equals(target) || s.equals(target.below()) || mtIsBadSpot(target, s) || enclosedByPlan(s)) { if (why != null) why[0]++; continue; }
                    if (!level.hasChunkAt(s)) continue;
                    if (dev.buildtools.Api.solid(level, s) || dev.buildtools.Api.solid(level, s.above())) { if (why != null) why[1]++; continue; }
                    int h = mtPillarHeight(level, s, target);
                    if (h <= 0) { if (why != null) why[2]++; continue; }
                    if (s.getY() - h > p.getBlockY() + 1) { if (why != null) why[3]++; continue; }
                    if (shutInPlan(level, p, s.below(h), shut)) { if (why != null) why[0]++; continue; }
                    Vec3 eye = new Vec3(s.getX() + 0.5, s.getY() + 1.62, s.getZ() + 0.5);
                    double eyeDist = Vec3.atCenterOf(target).distanceTo(eye);
                    if (eyeDist > MT_REACH - 0.2 || eyeDist < 1.2) { if (why != null) why[4]++; continue; }
                    if (mtFindSupportHitFrom(level, p, eye, target, want) == null) { if (why != null) why[5]++; continue; }
                    double d = p.blockPosition().distSqr(s) + h * 12.0;
                    if (allowPillars && s.getY() < target.getY()) d += 24 * (target.getY() - s.getY());
                    if (allowPillars && s.getX() >= plan.min.getX() && s.getX() < plan.min.getX() + plan.sx
                            && s.getZ() >= plan.min.getZ() && s.getZ() < plan.min.getZ() + plan.sz) d += 96;
                    if (d < bestDist) {
                        bestDist = d;
                        best = s;
                    }
                }
            }
        }
        if (why != null && best == null)
            System.out.println("[stand] none for " + target.toShortString() + " from " + p.blockPosition().toShortString()
                    + " bad/encl=" + why[0] + " blocked=" + why[1] + " noPillar=" + why[2] + " tooHigh=" + why[3]
                    + " reach=" + why[4] + " noFace=" + why[5] + " bad=" + mtBadSpots.getOrDefault(target, Set.of()).size());
        return best;
    }

    private static final boolean STAND_DEBUG = System.getenv("MANHATTAN_STAND_DEBUG") != null;

    /**
     * How many blocks a pillar under {@code s} needs (1..MT_MAX_PILLAR) to stand there, or 0 when it can't be done: the column
     * below has to be open down to a solid floor, not protected, not the target and not a cell the schematic wants
     * filled (a pillar there would be in the way of the build).
     */
    private int mtPillarHeight(Level level, BlockPos s, BlockPos target) {
        for (int h = 1; h <= MT_MAX_PILLAR + 1; h++) {
            BlockPos c = s.below(h);
            if (c.equals(target) || !level.hasChunkAt(c)) return 0;
            BlockState cs = level.getBlockState(c);
            if (dev.buildtools.Api.solid(level, c)) return h == 1 ? 0 : h - 1;
            if (!cs.isAir() && !Schem.replaceable(cs)) return 0;
            if (!level.getFluidState(c).isEmpty()) return 0;
            if (dev.buildtools.Api.protectedAt(c)) return 0;
            if (plan != null) {
                BlockState w = plan.at(c.getX() - plan.min.getX(), c.getY() - plan.min.getY(), c.getZ() - plan.min.getZ());
                if (w != null && !w.isAir()) return 0;
            }
        }
        return 0;
    }

    /** The highest pillar the builder stands on: a ceiling 9 or 10 blocks over a tunnel floor needs about 6. */
    private static final int MT_MAX_PILLAR = 16;

    private static boolean isScaffoldBlockItem(BlockItem bi) {
        Block b = bi.getBlock();
        if (b instanceof net.minecraft.world.level.block.FallingBlock
                || b instanceof net.minecraft.world.level.block.EntityBlock) return false;
        BlockState s = b.defaultBlockState();
        return s.isSolid() && !s.hasBlockEntity() && s.canOcclude();
    }

    private boolean mtPlaceScaffold(Minecraft mc, LocalPlayer p, Level level, BlockPos pos) {
        if (dev.buildtools.Api.protectedAt(pos)) return false;
        BlockHitResult hit = mtFindSupportHit(level, p, pos, null);
        if (hit == null || p.getEyePosition().distanceTo(hit.getLocation()) > MT_REACH) return false;
        Item scaffoldItem = null;
        // Prefer non-schematic solid block items (hotbar first), then fallback to surplus schematic items
        for (int pass = 0; pass < 2 && scaffoldItem == null; pass++) {
            for (int i = 0; i < 36; i++) {
                ItemStack st = p.getInventory().getItem(i);
                if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi) || !isScaffoldBlockItem(bi)) continue;
                if (pass == 0) {
                    if (!neededItems.contains(bi)) {
                        scaffoldItem = bi;
                        break;
                    }
                } else if (Schem.have(bi) > mtNeededCounts.getOrDefault(bi, 0)) {
                    scaffoldItem = bi;
                    break;
                }
            }
        }
        if (scaffoldItem == null || !mtEquip(mc, p, scaffoldItem)) return false;
        if (mtMoving) {
            EngineSelector.current().cancel();
            mtMoving = false;
        }
        if (mtAim(p, hit.getLocation())) {
            if (!WorkBoundary.permits(pos,Action.PLACE) || !WorkBoundary.permits(hit.getBlockPos().relative(hit.getDirection()),Action.PLACE)) return false;
            mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
            p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
            Block b = ((BlockItem) scaffoldItem).getBlock();
            if (dev.buildtools.Api.scaffoldOutsideSchematic == null || dev.buildtools.Api.scaffoldOutsideSchematic.test(pos, b)) {
                dev.buildtools.Api.addScaffold(pos, b);
            }
        }
        return true;
    }

    private static boolean mtEquip(Minecraft mc, LocalPlayer p, Item item) {
        if (item == null || item == Items.AIR) return false;
        return dev.midtown.body.HotbarController.selectItem(mc, p, st -> !st.isEmpty() && st.is(item));
    }

    private static boolean mtAim(LocalPlayer p, Vec3 at) {
        Vec3 eye = p.getEyePosition();
        double dx = at.x - eye.x, dy = at.y - eye.y, dz = at.z - eye.z;
        float yaw = dev.midtown.body.BodyController.yawTo(dx, dz);
        float pitch = dev.midtown.body.BodyController.pitchTo(dx, dy, dz);
        float dYaw = Mth.wrapDegrees(yaw - p.getYRot());
        float dPitch = pitch - p.getXRot();
        dev.midtown.body.BodyController.INSTANCE.aimSmooth(p, yaw, pitch, 60f, 45f);
        return Math.abs(dYaw) < 12f && Math.abs(dPitch) < 12f;
    }
}

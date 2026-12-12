package dev.manhattan.fleet;

import dev.manhattan.QueueMod;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The autonomous fleet worker as one small state machine (it used to live inside {@code GameProjectRuntime}).
 *
 * <pre>
 *   DISABLED  not connected, not a worker, or halted for safety
 *   IDLE      no lease: asks the server for one (throttled by FleetClient)
 *   STARTING  has a lease: unpacks the project and starts the queue on it
 *   WORKING   the project queue runs; ChunkRunner reports chunks and the hand-off brings the next lease
 *   COOLDOWN  after a start failure or a failed run, waits before trying again (never a tight loop)
 * </pre>
 *
 * {@code GameProjectRuntime} calls {@link #tick} every client tick and {@link #onQueueFinished} when a run
 * ends; {@link FleetClient} calls {@link #onStopCommand} when an editor stops this worker.
 */
public final class FleetWorker {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet");
    private static final FleetWorker INSTANCE = new FleetWorker();

    /** Ticks to wait after a run failed before claiming again. */
    static final int FAILURE_COOLDOWN_TICKS = 200;
    /** Ticks to wait after starting a project (or failing to) before the next start attempt. */
    static final int START_COOLDOWN_TICKS = 60;

    public enum State { DISABLED, IDLE, STARTING, WORKING, COOLDOWN }

    public static FleetWorker instance() {
        return INSTANCE;
    }

    private State state = State.DISABLED;
    private int cooldownTicks;
    /** Watchdog: the leased chunk the progress below belongs to. */
    private String watchedChunk;
    private long progressAtMs;
    private double anchorX, anchorY, anchorZ;
    private String lastStep = "";
    private long stalls;
    /** Where and when the last stall hand-back happened (to tell a stuck bot from a hard chunk). */
    private long lastStallMs;
    private double stallX, stallY, stallZ;
    /** A second stall this close in time and place means the bot is stuck: claim the next lease only after this. */
    static final long STUCK_WINDOW_MS = 30 * 60_000L;
    static final int STUCK_COOLDOWN_TICKS = 20 * 60 * 15;
    /** Where and when the last "could not reach the chunk" hand-back happened, and how many in a row from there. */
    private long lastUnreachMs;
    private int unreachX, unreachY, unreachZ, unreachStreak;
    /** This many chunks in a row out of reach from one spot: the bot is stuck there, stop claiming for a while. */
    static final int UNREACHABLE_STREAK = 2;
    private String lastError = "";
    private long starts;
    private long failures;

    private FleetWorker() {}

    public State state() {
        return state;
    }

    public String lastError() {
        return lastError;
    }

    public long starts() {
        return starts;
    }

    public long failures() {
        return failures;
    }

    /** Every client tick. {@code queueRunning} = the project queue (or a script) runs right now. */
    public void tick(GameProjectRuntime rt, boolean queueRunning) {
        if (cooldownTicks > 0) cooldownTicks--;
        FleetClient fc = FleetClient.instance();
        if (!fc.isWorkerActive() || rt.safetyHaltReason() != null) {
            state = State.DISABLED;
            return;
        }
        if (queueRunning) {
            state = State.WORKING;
            watchProgress(rt, fc);
            return;
        }
        watchedChunk = null;
        if (cooldownTicks > 0) {
            state = State.COOLDOWN;
            return;
        }
        FleetProtocol.WorkGrant grant = fc.activeGrant();
        if (grant == null || grant.idle) {
            state = State.IDLE;
            fc.requestWorkIfIdle();
            return;
        }
        String json = grant.projectJson != null ? grant.projectJson : fc.cachedProjectJson(grant.projectHash);
        if (json == null || json.isBlank()) {
            state = State.IDLE;
            fc.requestWorkIfIdle();
            return;
        }
        state = State.STARTING;
        cooldownTicks = START_COOLDOWN_TICKS;
        try {
            Project project = prepare(json, grant);
            if (project == null) {
                lastError = "lease " + grant.chunkKey + " carries no readable project";
                LOG.error("[Fleet] {}", lastError);
                return;
            }
            starts++;
            String err = rt.startFleetProject(project);
            if (err != null) {
                lastError = err;
                LOG.warn("[Fleet] Could not start fleet project for {}: {}", grant.chunkKey, err);
            }
        } catch (RuntimeException e) {
            lastError = e.toString();
            LOG.error("[Fleet] Starting the fleet project for {} failed: {}", grant.chunkKey, e.toString(), e);
        }
    }

    /** Unpacks a lease's project: imports areas and schematics, applies the assigned bed, scopes the task. */
    static Project prepare(String json, FleetProtocol.WorkGrant grant) {
        Project p = FleetProtocol.GSON.fromJson(json, Project.class);
        if (p == null) return null;
        p.ensureInitialized();
        for (ProjectTask task : p.tasks)
            if (task == null || task.kind == ProjectTask.Kind.SCRIPT)
                throw new IllegalArgumentException("Fleet accepts only structured jobs. Compile scripts locally.");
        // Fleet workers stay connected and return to IDLE to claim the next job/chunk instead of disconnecting.
        p.survival.logoffOnDone = false;
        p.survival.logoffOnError = false;
        if (p.places != null && p.places.areas != null && !p.places.areas.isEmpty()) {
            QueueMod.importFleetAreas(p.places.areas, p.places.areaRoles);
        }
        if (p.embeddedSchematics != null && !p.embeddedSchematics.isEmpty()) {
            QueueMod.importFleetSchematics(p.embeddedSchematics, p.embeddedSchematicFiles);
        }
        if (grant.assignedBed != null && grant.assignedBed.length == 3) {
            p.places.bed = grant.assignedBed.clone();
            dev.survivalkit.Api.setBedPos(grant.assignedBed);
        }
        scopeToLeasedTask(p, grant.chunkKey);
        return p;
    }

    /**
     * Runs only the task that owns the leased chunk ("<taskId>/<x>,<z>[,<y>]"), so the worker does not run
     * unrelated tasks or report another task's chunk key as unknown.
     */
    public static void scopeToLeasedTask(Project p, String chunkKey) {
        if (chunkKey == null || !chunkKey.contains("/")) return;
        String leasedTaskId = chunkKey.substring(0, chunkKey.indexOf('/'));
        boolean matched = false;
        for (ProjectTask t : p.tasks) {
            if (t != null && leasedTaskId.equals(t.id)) {
                matched = true;
                break;
            }
        }
        if (!matched) return;
        for (ProjectTask t : p.tasks) {
            if (t != null) {
                t.enabled = leasedTaskId.equals(t.id);
                // The server validated cross-worker prerequisites against the shared ledger.
                if (t.enabled) t.requiresDone = new java.util.ArrayList<>();
            }
        }
    }

    /**
     * A project run ended. A failed run hands its leased chunk back as DEFERRED (with the reason) and cools down before
     * claiming again: the server gives the chunk to a bot again later and only fails it for good after its retry limit.
     * (It used to report FAILED at once: one bad run, say materials short for a while, lost a whole schematic
     * placement, and a job could end "DONE" with most of its placements never built.)
     */
    public void onQueueFinished(boolean success, String summary) {
        if (success) return;
        FleetClient fc = FleetClient.instance();
        if (!fc.isWorkerActive()) return;
        failures++;
        lastError = summary == null ? "" : summary;
        FleetProtocol.WorkGrant grant = fc.activeGrant();
        if (grant != null && !grant.idle && grant.jobId != null && grant.chunkKey != null) {
            fc.reportChunk(grant.jobId, grant.chunkKey, dev.manhattan.fleet.wire.FleetWire.OUTCOME_DEFERRED, summary, false);
        }
        cooldownTicks = Math.max(cooldownTicks, FAILURE_COOLDOWN_TICKS); // 10 s, so a broken grant never tight-loops
        state = State.COOLDOWN;
    }

    /** An editor stopped this worker (or cancelled its job): stop the running queue. */
    public void onStopCommand(String reason) {
        GameProjectRuntime rt = GameProjectRuntime.instance();
        if (rt.running()) rt.stopQueue(reason);
        state = State.IDLE;
    }

    /** Forgets the last error, any cooldown and the stuck history, so the bot claims again at once. */
    public void clearErrors() {
        lastError = "";
        cooldownTicks = 0;
        lastStallMs = 0;
        lastUnreachMs = 0;
        unreachStreak = 0;
        if (state == State.COOLDOWN) state = State.IDLE;
    }

    /**
     * Hands a leased chunk back when the bot makes no progress on it for {@code cfg.fleetStallMinutes}: it has not
     * moved 3 blocks and the runner's step text has not changed (a bot that waits for a restock that never comes,
     * stuck in a hole, ...). Its heartbeat would otherwise keep the lease alive forever while nobody works the chunk.
     * Sleeping counts as progress, so a bot never gives up a chunk because of the night.
     */
    private void watchProgress(GameProjectRuntime rt, FleetClient fc) {
        FleetProtocol.WorkGrant grant = fc.activeGrant();
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (grant == null || grant.idle || grant.chunkKey == null || mc.player == null) {
            watchedChunk = null;
            return;
        }
        long now = System.currentTimeMillis();
        String key = grant.jobId + "|" + grant.chunkKey + "#" + grant.leaseEpoch;
        String step = dev.midtown.api.RuntimeBus.currentStep();
        step = step == null ? "" : step;
        var p = mc.player;
        boolean moved = Math.abs(p.getX() - anchorX) + Math.abs(p.getY() - anchorY) + Math.abs(p.getZ() - anchorZ) >= 3.0;
        if (!key.equals(watchedChunk) || moved || !step.equals(lastStep) || p.isSleeping()) {
            watchedChunk = key;
            progressAtMs = now;
            anchorX = p.getX();
            anchorY = p.getY();
            anchorZ = p.getZ();
            lastStep = step;
            return;
        }
        int minutes = dev.manhattan.QueueMod.fleetStallMinutes();
        if (minutes <= 0 || now - progressAtMs < minutes * 60_000L) return;
        stalls++;
        String reason = "no progress for " + minutes + " min" + (step.isBlank() ? "" : " (" + step + ")");
        // Stalled again where the last lease stalled: the bot is stuck, not the chunk (U1E, 2026-12-04: one bot
        // in a flooded hole burned 9 chunks, one every 10 min). Say so, and wait longer before the next claim.
        boolean sameSpot = lastStallMs > 0 && now - lastStallMs < STUCK_WINDOW_MS
                && Math.abs(p.getX() - stallX) + Math.abs(p.getY() - stallY) + Math.abs(p.getZ() - stallZ) < 16;
        if (sameSpot) {
            reason = "bot is stuck at " + p.getBlockX() + ", " + p.getBlockY() + ", " + p.getBlockZ()
                    + " (stalled twice here, not this chunk's fault): " + reason;
        }
        lastError = reason;
        LOG.warn("[Fleet] Handing {} back: {}", grant.chunkKey, reason);
        lastStallMs = now;
        stallX = p.getX();
        stallY = p.getY();
        stallZ = p.getZ();
        watchedChunk = null;
        // report first: that clears the lease, so the run's own end does not report the chunk a second time
        fc.reportChunk(grant.jobId, grant.chunkKey, dev.manhattan.fleet.wire.FleetWire.OUTCOME_DEFERRED, reason, false);
        rt.stopQueue("Fleet: " + reason);
        cooldownTicks = Math.max(cooldownTicks, sameSpot ? STUCK_COOLDOWN_TICKS : FAILURE_COOLDOWN_TICKS);
        if (sameSpot) {
            lastError = reason + "; next claim in " + STUCK_COOLDOWN_TICKS / 20 / 60 + " min";
            LOG.warn("[Fleet] {}", lastError);
        }
        state = State.COOLDOWN;
    }

    /**
     * A chunk was handed back because the bot could not get to it. A second one from the same spot means the bot is
     * stuck there, not the chunks out of reach: stop claiming for {@link #STUCK_COOLDOWN_TICKS} instead of handing
     * back (and using up) one chunk every few seconds.
     */
    public void noteUnreachable(String reason) {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc == null || mc.player == null) return;
        long now = System.currentTimeMillis();
        int x = mc.player.getBlockX(), y = mc.player.getBlockY(), z = mc.player.getBlockZ();
        boolean sameSpot = lastUnreachMs > 0 && now - lastUnreachMs < STUCK_WINDOW_MS
                && Math.abs(x - unreachX) + Math.abs(y - unreachY) + Math.abs(z - unreachZ) < 16;
        unreachStreak = sameSpot ? unreachStreak + 1 : 1;
        lastUnreachMs = now;
        unreachX = x;
        unreachY = y;
        unreachZ = z;
        if (unreachStreak < UNREACHABLE_STREAK) return;
        unreachStreak = 0;
        stalls++;
        cooldownTicks = Math.max(cooldownTicks, STUCK_COOLDOWN_TICKS);
        lastError = "bot is stuck at " + x + ", " + y + ", " + z + " (" + UNREACHABLE_STREAK
                + " chunks in a row out of reach); next claim in " + STUCK_COOLDOWN_TICKS / 20 / 60 + " min";
        LOG.warn("[Fleet] {}", lastError);
    }

    /** True while cooling down after the bot got stuck: no new lease (the running queue ends with no work). */
    public boolean holdingOff() {
        return cooldownTicks > FAILURE_COOLDOWN_TICKS;
    }

    public long stalls() {
        return stalls;
    }

    /** What this bot does right now, for the fleet roster (sent with every heartbeat). */
    public String stepForHeartbeat() {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.player != null && mc.player.isSleeping()) return "sleeping";
        return switch (state) {
            case DISABLED -> FleetClient.instance().isSafetyHalted() ? "halted: " + FleetClient.instance().safetyHaltReason() : "";
            case IDLE -> "waiting for work";
            case STARTING -> "starting the leased project";
            case COOLDOWN -> "cooling down" + (lastError.isBlank() ? "" : ": " + lastError);
            case WORKING -> {
                String step = dev.midtown.api.RuntimeBus.currentStep();
                yield step == null || step.isBlank() ? "working" : step;
            }
        };
    }

    /** Short status for the Fleet panel. */
    public String describe() {
        return switch (state) {
            case DISABLED -> "not working for the fleet";
            case IDLE -> "waiting for work";
            case STARTING -> "starting the leased project";
            case WORKING -> "working";
            case COOLDOWN -> "cooling down" + (lastError.isBlank() ? "" : " (" + lastError + ")");
        };
    }
}

package dev.midtown.api;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Typed in-process runtime state bus replacing stringly-typed {@code System.setProperty} IPC
 * ({@code baritonequeue.*}, {@code survivalkit.*}, {@code buildtools.*}, {@code loadchest.*})
 * and duplicate {@code PauseWatch} flags across modules.
 * <p>
 * Pure Java with zero Minecraft client dependencies so it can be unit-tested headlessly.
 */
public final class RuntimeBus {

    private RuntimeBus() {}

    private static volatile boolean scriptActive;
    private static volatile String currentStep;
    private static volatile boolean paused;

    private static volatile Set<String> helpersOn = Set.of();
    private static volatile Set<String> addonsOff = Set.of();

    private static final AtomicReference<String> HALT_REASON = new AtomicReference<>();

    private static volatile boolean recovering;
    private static final AtomicBoolean SAFE_AFTER_RESPAWN = new AtomicBoolean();
    private static final AtomicReference<String> RECOVERY_GAVE_UP_REASON = new AtomicReference<>();
    private static volatile String finishedSummary;

    private static volatile boolean survivalKitBusy;
    private static volatile boolean buildToolsBusy;
    private static volatile boolean loadChestBusy;

    private static final int MAX_EVENTS = 512;
    private static final Object TELEMETRY_LOCK = new Object();
    private static final ArrayDeque<RuntimeEvent> EVENT_RING = new ArrayDeque<>(MAX_EVENTS);
    private static final AtomicLong EVENT_SEQ = new AtomicLong(0L);
    private static final TelemetryProfiler PROFILER = new TelemetryProfiler();
    private static volatile String activeRunId;
    private static volatile Path activeTelemetryFile;
    private static BufferedWriter telemetryWriter;

    // ------------------------------------------------------------------ script & step state

    public static boolean isScriptActive() {
        return scriptActive;
    }

    public static void setScriptActive(boolean active) {
        scriptActive = active;
    }

    public static String currentStep() {
        return currentStep;
    }

    public static void setCurrentStep(String step) {
        currentStep = (step == null || step.isBlank()) ? null : step;
    }

    // ------------------------------------------------------------------ pause state

    public static boolean isPaused() {
        return paused;
    }

    public static void setPaused(boolean isPaused) {
        paused = isPaused;
    }

    /**
     * Handles a pause/resume/toggle command string (with or without a leading {@code #}).
     *
     * @param cmd command such as {@code "pause"}, {@code "p"}, {@code "pause toggle"}, {@code "toggle"},
     *            {@code "resume"}, {@code "r"}, {@code "unpause"}
     * @return {@code true} if the command was recognized and applied
     */
    public static boolean handlePauseCommand(String cmd) {
        if (cmd == null) {
            return false;
        }
        String m = cmd.trim();
        if (m.startsWith("#")) {
            m = m.substring(1).trim();
        }
        if (m.isEmpty()) {
            return false;
        }
        String[] words = m.toLowerCase(Locale.ROOT).split("\\s+");
        return switch (words[0]) {
            case "p", "pause", "paws" -> {
                paused = (words.length > 1 && "toggle".equals(words[1])) ? !paused : true;
                yield true;
            }
            case "toggle" -> {
                paused = !paused;
                yield true;
            }
            case "r", "resume", "unpause", "unp" -> {
                paused = false;
                yield true;
            }
            default -> false;
        };
    }

    // ------------------------------------------------------------------ helpers & addons overrides

    public static Set<String> helpersOn() {
        return helpersOn;
    }

    public static void setHelpersOn(Collection<String> features) {
        helpersOn = normalizeSet(features);
    }

    public static Set<String> addonsOff() {
        return addonsOff;
    }

    public static void setAddonsOff(Collection<String> features) {
        addonsOff = normalizeSet(features);
    }

    public static void clearHelpers() {
        helpersOn = Set.of();
        addonsOff = Set.of();
    }

    /**
     * Returns {@code true} if {@code feature} is force-enabled by the active script/project
     * (either explicitly or via {@code "all"}), otherwise falls back to {@code savedDefault}.
     */
    public static boolean isHelperOn(String feature, boolean savedDefault) {
        if (feature != null && !feature.isBlank()) {
            String key = feature.trim().toLowerCase(Locale.ROOT);
            Set<String> on = helpersOn;
            if (on.contains("all") || on.contains(key)) {
                return true;
            }
        }
        return savedDefault;
    }

    /**
     * Returns {@code true} if {@code feature} is disabled via {@link #addonsOff()}
     * (matching {@code "all"} or any substring key in {@code addonsOff}).
     */
    public static boolean isAddonOff(String feature) {
        if (feature == null || feature.isBlank()) {
            return false;
        }
        String f = feature.trim().toLowerCase(Locale.ROOT);
        Set<String> off = addonsOff;
        for (String k : off) {
            if ("all".equals(k) || (!k.isEmpty() && f.contains(k))) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ halt signaling (consume-once)

    public static void requestHalt(String reason) {
        if (reason != null && !reason.isBlank()) {
            HALT_REASON.set(reason);
            emit(RuntimeEvent.Type.HALT, RuntimeEvent.Category.SYSTEM, "RuntimeBus", reason);
        }
    }

    public static String peekHaltReason() {
        return HALT_REASON.get();
    }

    /** Returns the pending halt reason and clears it atomically, or {@code null} if none. */
    public static String consumeHaltReason() {
        return HALT_REASON.getAndSet(null);
    }

    // ------------------------------------------------------------------ recovery & completion state

    private static volatile long fightingSuppressedUntil;

    /**
     * Set by Harlem while the bot rides a road that does not allow fighting: defence keeps out of it. It is renewed
     * every tick and runs out by itself 2 s after the last renewal, so a trip that ends without cleaning up (a
     * disconnect) never leaves the bot unable to defend itself.
     */
    public static void setFightingSuppressed(boolean suppressed) {
        fightingSuppressedUntil = suppressed ? System.currentTimeMillis() + 2_000L : 0L;
    }

    private static volatile long onRoadUntil;

    /**
     * Set by Harlem every tick while the bot rides a road: eating then always runs, whatever the job or script says
     * (a bot on a road that may not fight must stay fed). Runs out 2 s after the last renewal.
     */
    public static void setOnRoad(boolean on) {
        onRoadUntil = on ? System.currentTimeMillis() + 2_000L : 0L;
    }

    public static boolean isOnRoad() {
        return System.currentTimeMillis() < onRoadUntil;
    }

    public static boolean isFightingSuppressed() {
        return System.currentTimeMillis() < fightingSuppressedUntil;
    }

    public static boolean isRecovering() {
        return recovering;
    }

    public static void setRecovering(boolean isRecovering) {
        recovering = isRecovering;
    }

    public static boolean isSafeAfterRespawn() {
        return SAFE_AFTER_RESPAWN.get();
    }

    public static void setSafeAfterRespawn(boolean safe) {
        SAFE_AFTER_RESPAWN.set(safe);
    }

    /** Atomically reads and clears {@code safeAfterRespawn}. */
    public static boolean consumeSafeAfterRespawn() {
        return SAFE_AFTER_RESPAWN.getAndSet(false);
    }

    public static String recoveryGaveUpReason() {
        return RECOVERY_GAVE_UP_REASON.get();
    }

    public static void setRecoveryGaveUpReason(String reason) {
        RECOVERY_GAVE_UP_REASON.set((reason == null || reason.isBlank()) ? null : reason);
    }

    /** Atomically reads and clears {@code recoveryGaveUpReason}. */
    public static String consumeRecoveryGaveUpReason() {
        return RECOVERY_GAVE_UP_REASON.getAndSet(null);
    }

    public static String finishedSummary() {
        return finishedSummary;
    }

    public static void setFinishedSummary(String summary) {
        finishedSummary = (summary == null || summary.isBlank()) ? null : summary;
    }

    // ------------------------------------------------------------------ auxiliary busy flags

    public static boolean isSurvivalKitBusy() {
        return survivalKitBusy;
    }

    public static void setSurvivalKitBusy(boolean busy) {
        survivalKitBusy = busy;
    }

    public static boolean isBuildToolsBusy() {
        return buildToolsBusy;
    }

    public static void setBuildToolsBusy(boolean busy) {
        buildToolsBusy = busy;
    }

    public static boolean isLoadChestBusy() {
        return loadChestBusy;
    }

    public static void setLoadChestBusy(boolean busy) {
        loadChestBusy = busy;
    }

    // ------------------------------------------------------------------ structured telemetry & JSONL stream

    /**
     * Begins a new telemetry run: clears prior run profiler counters, sets {@code runId}, and opens
     * {@code <telemetryDir>/<sanitizedRunId>.jsonl} if {@code telemetryDir} is non-null.
     */
    public static Path startRunTelemetry(Path telemetryDir, String runId) {
        synchronized (TELEMETRY_LOCK) {
            closeTelemetryWriterLocked();
            PROFILER.reset();
            String cleanId = sanitizeRunId(runId);
            activeRunId = cleanId;
            activeTelemetryFile = null;
            if (telemetryDir != null) {
                try {
                    Files.createDirectories(telemetryDir);
                    Path file = telemetryDir.resolve(cleanId + ".jsonl");
                    telemetryWriter = Files.newBufferedWriter(
                            file, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    activeTelemetryFile = file;
                } catch (IOException ignored) {
                    activeTelemetryFile = null;
                    telemetryWriter = null;
                }
            }
            return activeTelemetryFile;
        }
    }

    /** Flushes and closes the active JSONL telemetry stream, if any. */
    public static void stopRunTelemetry() {
        synchronized (TELEMETRY_LOCK) {
            closeTelemetryWriterLocked();
        }
    }

    public static String activeRunId() {
        return activeRunId;
    }

    public static Path activeTelemetryFile() {
        return activeTelemetryFile;
    }

    public static RuntimeEvent emit(RuntimeEvent.Type type, String source, String message) {
        return emit(type, RuntimeEvent.defaultCategory(type), source, message, 0, 0, 0, false, 0L, null);
    }

    public static RuntimeEvent emit(RuntimeEvent.Type type, RuntimeEvent.Category category, String source, String message) {
        return emit(type, category, source, message, 0, 0, 0, false, 0L, null);
    }

    public static RuntimeEvent emitAt(
            RuntimeEvent.Type type,
            RuntimeEvent.Category category,
            String source,
            String message,
            int x,
            int y,
            int z) {
        return emit(type, category, source, message, x, y, z, true, 0L, null);
    }

    public static RuntimeEvent emit(
            RuntimeEvent.Type type,
            RuntimeEvent.Category category,
            String source,
            String message,
            int x,
            int y,
            int z,
            boolean hasPos,
            long durationMs,
            Map<String, String> meta) {
        long seq = EVENT_SEQ.incrementAndGet();
        long ts = System.currentTimeMillis();
        RuntimeEvent event = new RuntimeEvent(seq, ts, type, category, source, message, x, y, z, hasPos, durationMs, meta);
        synchronized (TELEMETRY_LOCK) {
            if (EVENT_RING.size() >= MAX_EVENTS) {
                EVENT_RING.removeFirst();
            }
            EVENT_RING.addLast(event);
            if (durationMs > 0L) {
                PROFILER.addDuration(event.category(), durationMs);
            }
            if (telemetryWriter != null) {
                try {
                    telemetryWriter.write(event.toJsonLine());
                    telemetryWriter.newLine();
                    if (type == RuntimeEvent.Type.HALT
                            || type == RuntimeEvent.Type.DEATH
                            || type == RuntimeEvent.Type.RUN_END
                            || type == RuntimeEvent.Type.INCIDENT_DUMP
                            || type == RuntimeEvent.Type.RESTOCK_EXHAUSTED) {
                        telemetryWriter.flush();
                    }
                } catch (IOException ignored) {
                    closeTelemetryWriterLocked();
                }
            }
        }
        return event;
    }

    /** Samples the current tick's dominant work category into the live time-budget profiler. */
    public static void sampleCategory(RuntimeEvent.Category category) {
        PROFILER.sample(category, System.currentTimeMillis());
    }

    /** Deterministic overload for unit tests. */
    public static void sampleCategoryAt(RuntimeEvent.Category category, long nowMs) {
        PROFILER.sample(category, nowMs);
    }

    /** Returns up to {@code limit} most recent events in chronological order (oldest first). */
    public static List<RuntimeEvent> recentEvents(int limit) {
        if (limit <= 0) return List.of();
        synchronized (TELEMETRY_LOCK) {
            int size = EVENT_RING.size();
            if (size == 0) return List.of();
            int skip = Math.max(0, size - limit);
            List<RuntimeEvent> out = new ArrayList<>(Math.min(size, limit));
            int i = 0;
            for (RuntimeEvent e : EVENT_RING) {
                if (i++ >= skip) out.add(e);
            }
            return Collections.unmodifiableList(out);
        }
    }

    /** Returns all buffered events with {@code seq > afterSeq} in chronological order. */
    public static List<RuntimeEvent> eventsSince(long afterSeq) {
        synchronized (TELEMETRY_LOCK) {
            if (EVENT_RING.isEmpty()) return List.of();
            List<RuntimeEvent> out = new ArrayList<>();
            for (RuntimeEvent e : EVENT_RING) {
                if (e.seq() > afterSeq) out.add(e);
            }
            return Collections.unmodifiableList(out);
        }
    }

    /** Computes a live time-budget, bottleneck, and spatial hotspot snapshot from the current run. */
    public static TelemetryProfiler.Snapshot telemetrySnapshot() {
        List<RuntimeEvent> events;
        synchronized (TELEMETRY_LOCK) {
            events = new ArrayList<>(EVENT_RING);
        }
        return PROFILER.snapshot(events);
    }

    public static void clearEvents() {
        synchronized (TELEMETRY_LOCK) {
            EVENT_RING.clear();
            PROFILER.reset();
        }
    }

    private static void closeTelemetryWriterLocked() {
        if (telemetryWriter != null) {
            try {
                telemetryWriter.flush();
                telemetryWriter.close();
            } catch (IOException ignored) {
            } finally {
                telemetryWriter = null;
            }
        }
    }

    private static String sanitizeRunId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "run-" + System.currentTimeMillis();
        }
        String s = raw.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
        return s.isEmpty() ? ("run-" + System.currentTimeMillis()) : s;
    }

    // ------------------------------------------------------------------ reset

    /** Resets all runtime state to clean initial defaults. */
    public static void resetAll() {
        scriptActive = false;
        currentStep = null;
        paused = false;
        helpersOn = Set.of();
        addonsOff = Set.of();
        HALT_REASON.set(null);
        recovering = false;
        SAFE_AFTER_RESPAWN.set(false);
        RECOVERY_GAVE_UP_REASON.set(null);
        finishedSummary = null;
        survivalKitBusy = false;
        buildToolsBusy = false;
        loadChestBusy = false;
        synchronized (TELEMETRY_LOCK) {
            closeTelemetryWriterLocked();
            EVENT_RING.clear();
            PROFILER.reset();
            activeRunId = null;
            activeTelemetryFile = null;
        }
    }

    private static Set<String> normalizeSet(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) continue;
            String trimmed = item.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out.isEmpty() ? Set.of() : Collections.unmodifiableSet(out);
    }
}

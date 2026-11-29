package dev.manhattan.replay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.NativeImage;
import dev.manhattan.QueueMod;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetProtocol;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Manages headless Flashback replay segments coordinated by {@code manhattan-fleet-server}.
 *
 * <p>Handles {@code START}, {@code STOP}, and {@code ROTATE} orders, writes crash-recovery
 * {@code .inprogress.manhattan-clip.json} markers on segment start, samples path/chunk telemetry,
 * rotates segments automatically on timer expiration, and atomically writes
 * {@code .manhattan-clip.json} sidecars once async zip export finishes.
 */
public final class ReplayRecorderService {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-replay");
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_SEGMENT_SECONDS = 600;
    public static final int MIN_SEGMENT_SECONDS = 30;
    public static final int MAX_SEGMENT_SECONDS = 3600;
    public static final long PATH_SAMPLE_INTERVAL_MS = 3_000L;
    public static final int MAX_PATH_SAMPLES = 1000;
    private static final long DISCONNECT_FLUSH_TIMEOUT_MS = 10_000L;

    private static final ReplayRecorderService INSTANCE = new ReplayRecorderService(new LiveBridge());

    public static ReplayRecorderService instance() {
        return INSTANCE;
    }

    /** Abstraction over Flashback, FleetClient, clock, and runtime paths for offline testing. */
    public interface Bridge {
        boolean isAvailable();
        boolean isRecording();
        int currentWrittenTicks();
        Path currentTempFolder();
        boolean startRecording();
        void addMarker(int rgb, String description);
        void finishAndExportAsync(Path outZip, String displayName, Consumer<FlashbackBridge.ExportOutcome> callback);
        void shutdownFlush(long timeoutMs);
        void sendRecordingStatus(String jobId, String sessionId, String slotId, int segmentSeq,
                                 String state, int durationTicks, String error);
        long nowMs();
        Path gameDir();
        String mcVersion();
        String selfBotName();
        String selfBotUuid();
    }

    public record TickContext(
            long nowMs,
            String world,
            String dimension,
            boolean hasPlayer,
            int playerX,
            int playerY,
            int playerZ,
            boolean hasActiveChunk,
            int chunkCx,
            int chunkCz
    ) {}

    public static final class PathSample {
        public long tMs;
        public int x;
        public int y;
        public int z;

        public PathSample() {}

        public PathSample(long tMs, int x, int y, int z) {
            this.tMs = tMs;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public static final class InProgressSidecar {
        public int schemaVersion = SCHEMA_VERSION;
        public String jobId;
        public String projectName;
        public String sessionId;
        public String slotId;
        public int segmentSeq;
        public String botName;
        public String botUuid;
        public String profileId;
        public String world;
        public String dimension;
        public String mcVersion;
        public long startUtcMs;
        public String startReason;
        public long pid;
        public String flashbackTempDir;
    }

    public static final class ClipSidecar {
        public int schemaVersion = SCHEMA_VERSION;
        public String jobId;
        public String projectName;
        public String sessionId;
        public String slotId;
        public int segmentSeq;
        public String botName;
        public String botUuid;
        public String profileId;
        public String world;
        public String dimension;
        public String mcVersion;
        public String clipFile;
        public long startUtcMs;
        public long endUtcMs;
        public int durationTicks;
        public String startReason;
        public String endReason;
        public long fileSizeBytes;
        public List<int[]> chunksWorked = new ArrayList<>();
        public List<PathSample> pathSamples = new ArrayList<>();
    }

    private static final class ActiveSegment {
        final String jobId;
        final String projectName;
        final String sessionId;
        final String slotId;
        final int segmentSeq;
        final int segmentSeconds;
        final String botName;
        final String botUuid;
        final String profileId;
        final String world;
        final String dimension;
        final String mcVersion;
        final long startUtcMs;
        final String startReason;
        final Path rawDir;
        final String clipStem;
        final Path zipPath;
        final Path sidecarPath;
        final Path inProgressPath;
        final Path previewPath;
        final String flashbackTempDir;
        long lastSampleMs;
        int inWorldNoScreenTicks = 0;
        boolean previewRequested = false;
        final List<int[]> chunksWorked = new ArrayList<>();
        final Set<Long> seenChunks = new HashSet<>();
        final List<PathSample> pathSamples = new ArrayList<>();

        ActiveSegment(
                String jobId, String projectName, String sessionId, String slotId,
                int segmentSeq, int segmentSeconds, String botName, String botUuid,
                String profileId, String world, String dimension, String mcVersion,
                long startUtcMs, String startReason, Path rawDir, String clipStem,
                String flashbackTempDir
        ) {
            this.jobId = jobId;
            this.projectName = projectName;
            this.sessionId = sessionId;
            this.slotId = slotId;
            this.segmentSeq = segmentSeq;
            this.segmentSeconds = segmentSeconds;
            this.botName = botName;
            this.botUuid = botUuid;
            this.profileId = profileId;
            this.world = world;
            this.dimension = dimension;
            this.mcVersion = mcVersion;
            this.startUtcMs = startUtcMs;
            this.startReason = startReason;
            this.rawDir = rawDir;
            this.clipStem = clipStem;
            this.zipPath = rawDir.resolve(clipStem + ".zip");
            this.sidecarPath = rawDir.resolve(clipStem + ".manhattan-clip.json");
            this.inProgressPath = rawDir.resolve(clipStem + ".inprogress.manhattan-clip.json");
            this.previewPath = rawDir.resolve(clipStem + ".preview.png");
            this.flashbackTempDir = flashbackTempDir;
            this.lastSampleMs = startUtcMs - PATH_SAMPLE_INTERVAL_MS;
        }
    }

    private final Bridge bridge;
    private volatile ActiveSegment active;
    private TickContext lastContext;

    public ReplayRecorderService(Bridge bridge) {
        this.bridge = bridge;
    }

    // ------------------------------------------------------------------ Public Read-Only Getters

    public boolean isRecording() {
        return active != null;
    }

    public String activeJobId() {
        ActiveSegment s = active;
        return s != null ? s.jobId : null;
    }

    public String activeSlotId() {
        ActiveSegment s = active;
        return s != null ? s.slotId : null;
    }

    public String activeSessionId() {
        ActiveSegment s = active;
        return s != null ? s.sessionId : null;
    }

    public int activeSegmentSeq() {
        ActiveSegment s = active;
        return s != null ? s.segmentSeq : 0;
    }

    public int elapsedSeconds() {
        ActiveSegment s = active;
        if (s == null) return 0;
        return (int) Math.max(0L, (bridge.nowMs() - s.startUtcMs) / 1000L);
    }

    // ------------------------------------------------------------------ Order & Lifecycle Handling

    public synchronized void handleOrder(FleetProtocol.RecordingOrder order) {
        if (order == null || order.action == null) return;
        String action = order.action.trim().toUpperCase(Locale.ROOT);
        switch (action) {
            case "START" -> handleStartOrder(order);
            case "ROTATE" -> handleRotateOrder(order);
            case "STOP" -> handleStopOrder(order);
            default -> LOG.warn("[Replay] Unknown recording order action '{}'", order.action);
        }
    }

    private static final int PREVIEW_MAX_WIDTH = 384;
    private static final int PREVIEW_SETTLE_TICKS = 60;

    public synchronized void tick(Minecraft mc) {
        TickContext ctx = buildTickContext(mc);
        tickState(ctx);
        maybeCapturePreview(mc, false);
    }

    private void maybeCapturePreview(Minecraft mc, boolean forceIfReady) {
        ActiveSegment seg = active;
        if (seg == null || seg.previewRequested || mc == null || mc.level == null
                || mc.player == null || mc.gui == null || mc.gameRenderer == null) {
            return;
        }
        if (mc.gui.screen() != null) {
            seg.inWorldNoScreenTicks = 0;
            return;
        }
        seg.inWorldNoScreenTicks++;
        if (!forceIfReady && seg.inWorldNoScreenTicks < PREVIEW_SETTLE_TICKS) {
            return;
        }
        seg.previewRequested = true;
        final Path outPath = seg.previewPath;
        try {
            var rt = mc.gameRenderer.mainRenderTarget();
            if (rt != null) {
                Screenshot.takeScreenshot(rt, img -> writeScaledPreviewAsync(img, outPath));
            }
        } catch (Throwable t) {
            LOG.debug("[Replay] Failed to capture clip preview screenshot: {}", t.toString());
        }
    }

    private static void writeScaledPreviewAsync(NativeImage src, Path outPath) {
        if (src == null) return;
        CompletableFuture.runAsync(() -> {
            NativeImage scaled = null;
            try {
                int srcW = src.getWidth();
                int srcH = src.getHeight();
                if (srcW <= 0 || srcH <= 0) return;
                int dstW = Math.min(PREVIEW_MAX_WIDTH, srcW);
                int dstH = Math.max(1, (int) Math.round(srcH * (dstW / (double) srcW)));
                NativeImage target;
                if (dstW == srcW && dstH == srcH) {
                    target = src;
                } else {
                    scaled = new NativeImage(dstW, dstH, false);
                    for (int y = 0; y < dstH; y++) {
                        int sy = Math.min(srcH - 1, (int) ((y * (long) srcH) / dstH));
                        for (int x = 0; x < dstW; x++) {
                            int sx = Math.min(srcW - 1, (int) ((x * (long) srcW) / dstW));
                            scaled.setPixel(x, y, src.getPixel(sx, sy));
                        }
                    }
                    target = scaled;
                }
                if (outPath.getParent() != null) {
                    Files.createDirectories(outPath.getParent());
                }
                Path tmp = outPath.resolveSibling(outPath.getFileName().toString() + ".tmp");
                target.writeToFile(tmp);
                try {
                    Files.move(tmp, outPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, outPath, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable t) {
                LOG.debug("[Replay] Failed to write preview PNG {}: {}", outPath, t.toString());
            } finally {
                if (scaled != null) {
                    try { scaled.close(); } catch (Throwable ignored) {}
                }
                try { src.close(); } catch (Throwable ignored) {}
            }
        });
    }

    public synchronized void tickState(TickContext ctx) {
        if (ctx != null) {
            this.lastContext = ctx;
        }
        ActiveSegment seg = active;
        if (seg == null) return;

        if (!bridge.isRecording()) {
            LOG.warn("[Replay] Flashback stopped unexpectedly during segment {} of session {}",
                    seg.segmentSeq, seg.sessionId);
            active = null;
            bridge.sendRecordingStatus(seg.jobId, seg.sessionId, seg.slotId, seg.segmentSeq,
                    "FAILED", 0, "Flashback recorder stopped unexpectedly");
            return;
        }

        if (ctx != null) {
            recordTelemetry(seg, ctx);
        }

        long now = ctx != null ? ctx.nowMs() : bridge.nowMs();
        long elapsedMs = now - seg.startUtcMs;
        if (seg.segmentSeconds > 0 && elapsedMs >= seg.segmentSeconds * 1000L) {
            rotateActiveSegment(seg, seg.segmentSeq + 1, seg.segmentSeconds, "rotation", "rotation");
        }
    }

    public synchronized void onDisconnect() {
        ActiveSegment seg = active;
        if (seg != null) {
            finishActiveSegment(seg, "kick", true);
        }
        bridge.shutdownFlush(DISCONNECT_FLUSH_TIMEOUT_MS);
    }

    private void handleStartOrder(FleetProtocol.RecordingOrder order) {
        String jobId = nonBlank(order.jobId, "unknown_job");
        String sessionId = nonBlank(order.sessionId, jobId);
        String slotId = nonBlank(order.slotId, "main");
        int seq = Math.max(1, order.segmentSeq);
        int segSec = clampSegmentSeconds(order.segmentSeconds);
        String reason = nonBlank(order.reason, "assigned");

        if (!bridge.isAvailable()) {
            bridge.sendRecordingStatus(jobId, sessionId, slotId, seq, "FAILED", 0, "Flashback mod is not loaded");
            return;
        }

        ActiveSegment cur = active;
        if (cur != null) {
            if (cur.jobId.equals(jobId) && cur.sessionId.equals(sessionId)
                    && cur.slotId.equals(slotId) && cur.segmentSeq == seq) {
                return; // idempotent duplicate START
            }
            finishActiveSegment(cur, nonBlank(order.reason, "job_switch"), false);
        }

        String botName = nonBlank(order.botName, bridge.selfBotName());
        String botUuid = nonBlank(order.botUuid, bridge.selfBotUuid());
        startSegment(jobId, nonBlank(order.projectName, jobId), sessionId, slotId, seq, segSec,
                botName, botUuid, reason);
    }

    private void handleRotateOrder(FleetProtocol.RecordingOrder order) {
        ActiveSegment seg = active;
        if (seg == null) return;
        if (order.jobId != null && !order.jobId.isBlank() && !order.jobId.equals(seg.jobId)) {
            return;
        }
        int nextSeq = order.segmentSeq > seg.segmentSeq ? order.segmentSeq : seg.segmentSeq + 1;
        int segSec = order.segmentSeconds > 0 ? clampSegmentSeconds(order.segmentSeconds) : seg.segmentSeconds;
        String endReason = nonBlank(order.reason, "rotation");
        rotateActiveSegment(seg, nextSeq, segSec, endReason, "rotation");
    }

    private void handleStopOrder(FleetProtocol.RecordingOrder order) {
        ActiveSegment seg = active;
        if (seg == null) return;
        if (order.jobId != null && !order.jobId.isBlank() && !order.jobId.equals(seg.jobId)) {
            return;
        }
        finishActiveSegment(seg, nonBlank(order.reason, "stop"), true);
    }

    private void rotateActiveSegment(ActiveSegment seg, int nextSeq, int nextSegSec,
                                     String endReason, String nextStartReason) {
        finishActiveSegment(seg, endReason, false);
        startSegment(seg.jobId, seg.projectName, seg.sessionId, seg.slotId, nextSeq, nextSegSec,
                seg.botName, seg.botUuid, nextStartReason);
    }

    private boolean startSegment(
            String jobId, String projectName, String sessionId, String slotId,
            int segmentSeq, int segmentSeconds, String botName, String botUuid, String startReason
    ) {
        if (!bridge.startRecording()) {
            bridge.sendRecordingStatus(jobId, sessionId, slotId, segmentSeq, "FAILED", 0,
                    "Failed to start Flashback recording");
            return false;
        }

        long now = bridge.nowMs();
        Path rawDir = resolveRawDir(sessionId, bridge.gameDir());
        try {
            Files.createDirectories(rawDir);
        } catch (IOException e) {
            LOG.error("[Replay] Failed to create replay dir {}: {}", rawDir, e.toString());
        }

        String stem = clipStem(segmentSeq, slotId, botName);
        Path tempDir = bridge.currentTempFolder();
        TickContext ctx = lastContext;
        String world = ctx != null ? nonBlank(ctx.world(), "default") : safeProjectWorld();
        String dim = ctx != null ? nonBlank(ctx.dimension(), "minecraft:overworld") : "minecraft:overworld";
        String profileId = nonBlank(System.getProperty("modsundbots.profileId"), "");
        String mcVersion = nonBlank(bridge.mcVersion(), "26.3");

        ActiveSegment seg = new ActiveSegment(
                jobId, projectName, sessionId, slotId, segmentSeq, segmentSeconds,
                botName, botUuid, profileId, world, dim, mcVersion, now, startReason,
                rawDir, stem, tempDir != null ? tempDir.toString() : null
        );
        if (ctx != null) {
            recordTelemetry(seg, ctx);
        }
        this.active = seg;

        writeInProgressMarker(seg);
        bridge.sendRecordingStatus(jobId, sessionId, slotId, segmentSeq, "RECORDING", 0, null);
        return true;
    }

    private void finishActiveSegment(ActiveSegment seg, String endReason, boolean notifyStop) {
        if (this.active == seg) {
            this.active = null;
        }
        long endUtcMs = bridge.nowMs();
        ClipSidecar sidecar = buildClipSidecar(seg, endUtcMs, endReason);
        String displayName = seg.projectName + " [" + seg.botName + " #" + seg.segmentSeq + "]";

        bridge.finishAndExportAsync(seg.zipPath, displayName, outcome -> {
            if (outcome != null && outcome.ok()) {
                sidecar.durationTicks = outcome.ticks();
                try {
                    sidecar.fileSizeBytes = Files.exists(seg.zipPath) ? Files.size(seg.zipPath) : 0L;
                } catch (IOException ignored) {
                    sidecar.fileSizeBytes = 0L;
                }
                writeSidecarAtomic(seg.sidecarPath, sidecar);
                deleteQuietly(seg.inProgressPath);
                if (notifyStop) {
                    bridge.sendRecordingStatus(seg.jobId, seg.sessionId, seg.slotId, seg.segmentSeq,
                            "STOPPED", outcome.ticks(), null);
                }
            } else {
                String err = outcome != null && outcome.error() != null ? outcome.error() : "Export failed";
                LOG.error("[Replay] Failed exporting {}: {}", seg.zipPath, err);
                bridge.sendRecordingStatus(seg.jobId, seg.sessionId, seg.slotId, seg.segmentSeq,
                        "FAILED", outcome != null ? outcome.ticks() : 0, err);
            }
        });
    }

    private static void recordTelemetry(ActiveSegment seg, TickContext ctx) {
        if (ctx.hasActiveChunk()) {
            long key = (((long) ctx.chunkCx()) << 32) | (ctx.chunkCz() & 0xFFFFFFFFL);
            if (seg.seenChunks.add(key)) {
                seg.chunksWorked.add(new int[]{ctx.chunkCx(), ctx.chunkCz()});
            }
        }
        if (ctx.hasPlayer() && seg.pathSamples.size() < MAX_PATH_SAMPLES
                && ctx.nowMs() - seg.lastSampleMs >= PATH_SAMPLE_INTERVAL_MS) {
            seg.lastSampleMs = ctx.nowMs();
            long tMs = Math.max(0L, ctx.nowMs() - seg.startUtcMs);
            seg.pathSamples.add(new PathSample(tMs, ctx.playerX(), ctx.playerY(), ctx.playerZ()));
        }
    }

    private static ClipSidecar buildClipSidecar(ActiveSegment seg, long endUtcMs, String endReason) {
        ClipSidecar sc = new ClipSidecar();
        sc.schemaVersion = SCHEMA_VERSION;
        sc.jobId = seg.jobId;
        sc.projectName = seg.projectName;
        sc.sessionId = seg.sessionId;
        sc.slotId = seg.slotId;
        sc.segmentSeq = seg.segmentSeq;
        sc.botName = seg.botName;
        sc.botUuid = seg.botUuid;
        sc.profileId = seg.profileId;
        sc.world = seg.world;
        sc.dimension = seg.dimension;
        sc.mcVersion = seg.mcVersion;
        sc.clipFile = seg.zipPath.getFileName().toString();
        sc.startUtcMs = seg.startUtcMs;
        sc.endUtcMs = Math.max(seg.startUtcMs, endUtcMs);
        sc.startReason = seg.startReason;
        sc.endReason = nonBlank(endReason, "stop");
        sc.chunksWorked = new ArrayList<>(seg.chunksWorked);
        sc.pathSamples = new ArrayList<>(seg.pathSamples);
        return sc;
    }

    private static void writeInProgressMarker(ActiveSegment seg) {
        InProgressSidecar marker = new InProgressSidecar();
        marker.schemaVersion = SCHEMA_VERSION;
        marker.jobId = seg.jobId;
        marker.projectName = seg.projectName;
        marker.sessionId = seg.sessionId;
        marker.slotId = seg.slotId;
        marker.segmentSeq = seg.segmentSeq;
        marker.botName = seg.botName;
        marker.botUuid = seg.botUuid;
        marker.profileId = seg.profileId;
        marker.world = seg.world;
        marker.dimension = seg.dimension;
        marker.mcVersion = seg.mcVersion;
        marker.startUtcMs = seg.startUtcMs;
        marker.startReason = seg.startReason;
        marker.pid = ProcessHandle.current().pid();
        marker.flashbackTempDir = seg.flashbackTempDir;
        writeJsonAtomic(seg.inProgressPath, marker);
    }

    public static void writeSidecarAtomic(Path target, ClipSidecar sidecar) {
        writeJsonAtomic(target, sidecar);
    }

    private static void writeJsonAtomic(Path target, Object payload) {
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, PRETTY_GSON.toJson(payload), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOG.error("[Replay] Failed writing {}: {}", target, e.toString());
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.warn("[Replay] Failed deleting {}: {}", path, e.toString());
        }
    }

    // ------------------------------------------------------------------ Path & Filename Helpers

    public static Path resolveRawDir(String sessionId, Path gameDir) {
        return resolveRawDir(sessionId, gameDir, System.getProperty("modsundbots.replaysDir"));
    }

    public static Path resolveRawDir(String sessionId, Path gameDir, String replaysDirProp) {
        String safeSession = sanitize(nonBlank(sessionId, "session"));
        if (replaysDirProp != null && !replaysDirProp.isBlank()) {
            return Path.of(replaysDirProp.trim()).resolve("raw").resolve(safeSession);
        }
        Path base = gameDir != null ? gameDir : Path.of(".");
        return base.resolve("flashback").resolve("replays").resolve("manhattan").resolve(safeSession);
    }

    public static String clipFilename(int segmentSeq, String slotId, String botName) {
        return clipStem(segmentSeq, slotId, botName) + ".zip";
    }

    public static String clipStem(int segmentSeq, String slotId, String botName) {
        return String.format(Locale.ROOT, "seg_%04d_%s_%s",
                Math.max(1, segmentSeq), sanitize(slotId), sanitize(botName));
    }

    public static String sanitize(String raw) {
        if (raw == null || raw.isBlank()) return "unknown";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
            if (sb.length() >= 64) break;
        }
        String out = sb.toString().replaceAll("^\\.+|\\.+$", "");
        return out.isBlank() ? "unknown" : out;
    }

    public static int clampSegmentSeconds(int sec) {
        if (sec <= 0) return DEFAULT_SEGMENT_SECONDS;
        return Math.max(MIN_SEGMENT_SECONDS, Math.min(MAX_SEGMENT_SECONDS, sec));
    }

    private static String nonBlank(String s, String fallback) {
        return (s != null && !s.isBlank()) ? s.trim() : fallback;
    }

    private static String safeProjectWorld() {
        try {
            return QueueMod.projectWorld();
        } catch (Throwable t) {
            return "default";
        }
    }

    private TickContext buildTickContext(Minecraft mc) {
        long now = bridge.nowMs();
        String world = safeProjectWorld();
        String dim = (mc != null && mc.level != null)
                ? mc.level.dimension().identifier().toString()
                : "minecraft:overworld";
        boolean hasPlayer = mc != null && mc.player != null;
        int px = hasPlayer ? mc.player.getBlockX() : 0;
        int py = hasPlayer ? mc.player.getBlockY() : 0;
        int pz = hasPlayer ? mc.player.getBlockZ() : 0;

        FleetProtocol.WorkGrant grant = null;
        try {
            grant = FleetClient.instance().activeGrant();
        } catch (Throwable ignored) {
        }
        boolean hasChunk = grant != null && !grant.idle && grant.chunkKey != null;
        int cx = hasChunk ? grant.cx : 0;
        int cz = hasChunk ? grant.cz : 0;
        return new TickContext(now, world, dim, hasPlayer, px, py, pz, hasChunk, cx, cz);
    }

    private static final class LiveBridge implements Bridge {
        @Override public boolean isAvailable() { return FlashbackBridge.isAvailable(); }
        @Override public boolean isRecording() { return FlashbackBridge.isRecording(); }
        @Override public int currentWrittenTicks() { return FlashbackBridge.currentWrittenTicks(); }
        @Override public Path currentTempFolder() { return FlashbackBridge.currentTempFolder(); }
        @Override public boolean startRecording() { return FlashbackBridge.startRecording(); }
        @Override public void addMarker(int rgb, String description) { FlashbackBridge.addMarker(rgb, description); }

        @Override
        public void finishAndExportAsync(Path outZip, String displayName,
                                         Consumer<FlashbackBridge.ExportOutcome> callback) {
            FlashbackBridge.finishAndExportAsync(outZip, displayName, callback);
        }

        @Override public void shutdownFlush(long timeoutMs) { FlashbackBridge.shutdownFlush(timeoutMs); }

        @Override
        public void sendRecordingStatus(String jobId, String sessionId, String slotId, int segmentSeq,
                                        String state, int durationTicks, String error) {
            FleetClient.instance().sendRecordingStatus(jobId, sessionId, slotId, segmentSeq,
                    state, durationTicks, error);
        }

        @Override public long nowMs() { return System.currentTimeMillis(); }

        @Override
        public Path gameDir() {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.gameDirectory != null) return mc.gameDirectory.toPath();
            } catch (Throwable ignored) {
            }
            try {
                return FabricLoader.getInstance().getGameDir();
            } catch (Throwable ignored) {
                return Path.of(".");
            }
        }

        @Override
        public String mcVersion() {
            try {
                return FabricLoader.getInstance().getModContainer("minecraft")
                        .map(c -> c.getMetadata().getVersion().getFriendlyString())
                        .orElse("26.3");
            } catch (Throwable ignored) {
                return "26.3";
            }
        }

        @Override
        public String selfBotName() {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.player != null) return mc.player.getName().getString();
                if (mc != null && mc.getUser() != null) return mc.getUser().getName();
            } catch (Throwable ignored) {
            }
            return "bot";
        }

        @Override
        public String selfBotUuid() {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.player != null) return mc.player.getUUID().toString();
                if (mc != null && mc.getUser() != null && mc.getUser().getProfileId() != null) {
                    return mc.getUser().getProfileId().toString();
                }
            } catch (Throwable ignored) {
            }
            return "";
        }
    }
}

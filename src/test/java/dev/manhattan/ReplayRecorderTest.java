package dev.manhattan;

import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.replay.FlashbackBridge;
import dev.manhattan.replay.ReplayRecorderService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Offline unit tests for {@link FlashbackBridge}, {@link ReplayRecorderService},
 * and Fleet v3 recording DTOs in {@link FleetProtocol}.
 */
public final class ReplayRecorderTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testFlashbackBridgeOfflineNoOp();
        testSanitizeAndPathResolution();
        testSegmentLifecycleAndAutoRotation();
        testPathSampleCapAndChunkDedup();
        testDisconnectExportsWithKickReason();
        testStartFailsWhenBridgeUnavailable();
        testFleetProtocolRecordingDtos();
        System.out.println("ReplayRecorderTest: ALL " + passed + " tests passed.");
    }

    private static void testFlashbackBridgeOfflineNoOp() {
        assertTrue(!FlashbackBridge.isAvailable(), "FlashbackBridge.isAvailable() must be false off-game");
        assertTrue("".equals(FlashbackBridge.flashbackVersion()), "flashbackVersion empty off-game");
        assertTrue(!FlashbackBridge.isRecording(), "isRecording false off-game");
        assertTrue(FlashbackBridge.currentWrittenTicks() == 0, "writtenTicks 0 off-game");
        assertTrue(FlashbackBridge.currentTempFolder() == null, "tempFolder null off-game");
        assertTrue(!FlashbackBridge.startRecording(), "startRecording false off-game");
        FlashbackBridge.addMarker(0x38BDF8, "noop");

        AtomicReference<FlashbackBridge.ExportOutcome> outRef = new AtomicReference<>();
        FlashbackBridge.finishAndExportAsync(Path.of("ignored.zip"), "test", outRef::set);
        assertTrue(outRef.get() != null && !outRef.get().ok(), "export outcome fails cleanly off-game");
        FlashbackBridge.shutdownFlush(50L);
        passed++;
    }

    private static void testSanitizeAndPathResolution() throws IOException {
        assertTrue("unknown".equals(ReplayRecorderService.sanitize(null)), "null sanitizes to unknown");
        assertTrue("unknown".equals(ReplayRecorderService.sanitize("   ")), "blank sanitizes to unknown");
        assertTrue("Bot_01".equals(ReplayRecorderService.sanitize("Bot/01")), "slash replaced");
        assertTrue("zone_1_a".equals(ReplayRecorderService.sanitize("zone 1:a")), "space and colon replaced");
        assertTrue("seg_0007_main_Bot_01.zip".equals(
                ReplayRecorderService.clipFilename(7, "main", "Bot/01")), "clip filename format");

        Path gameDir = TestDirs.create("mc-game");
        Path replaysDir = TestDirs.create("mub-replays");

        Path fallback = ReplayRecorderService.resolveRawDir("20261129_140000_job1", gameDir, null);
        assertTrue(fallback.equals(gameDir.resolve("flashback/replays/manhattan/20261129_140000_job1")),
                "fallback raw dir under gameDir");

        Path override = ReplayRecorderService.resolveRawDir("20261129_140000_job1", gameDir, replaysDir.toString());
        assertTrue(override.equals(replaysDir.resolve("raw/20261129_140000_job1")),
                "modsundbots.replaysDir override resolves under raw/<sessionId>");

        assertTrue(ReplayRecorderService.clampSegmentSeconds(0) == 600, "0 defaults to 600");
        assertTrue(ReplayRecorderService.clampSegmentSeconds(5) == 30, "clamps min 30");
        assertTrue(ReplayRecorderService.clampSegmentSeconds(99999) == 3600, "clamps max 3600");
        passed++;
    }

    private static void testSegmentLifecycleAndAutoRotation() throws IOException {
        Path root = TestDirs.create("replay-lifecycle");
        Path replaysRoot = root.resolve("replays");
        String prevProp = System.getProperty("modsundbots.replaysDir");
        String prevProf = System.getProperty("modsundbots.profileId");
        System.setProperty("modsundbots.replaysDir", replaysRoot.toString());
        System.setProperty("modsundbots.profileId", "prof_bot1");
        try {
            FakeBridge bridge = new FakeBridge(root.resolve("game"));
            ReplayRecorderService svc = new ReplayRecorderService(bridge);

            FleetProtocol.RecordingOrder start = new FleetProtocol.RecordingOrder();
            start.action = "START";
            start.jobId = "job_1";
            start.projectName = "Castle Wall";
            start.sessionId = "sess_1";
            start.slotId = "main";
            start.segmentSeq = 1;
            start.segmentSeconds = 30;
            start.botName = "BotOne";
            start.botUuid = "uuid-1";
            start.reason = "assigned";

            svc.handleOrder(start);
            assertTrue(svc.isRecording(), "recording active after START");
            assertTrue("job_1".equals(svc.activeJobId()), "activeJobId");
            assertTrue("main".equals(svc.activeSlotId()), "activeSlotId");
            assertTrue("sess_1".equals(svc.activeSessionId()), "activeSessionId");
            assertTrue(svc.activeSegmentSeq() == 1, "segmentSeq 1");

            Path sessionDir = replaysRoot.resolve("raw").resolve("sess_1");
            Path inProgress1 = sessionDir.resolve("seg_0001_main_BotOne.inprogress.manhattan-clip.json");
            assertTrue(Files.exists(inProgress1), ".inprogress written immediately on START");

            ReplayRecorderService.InProgressSidecar ip = FleetProtocol.GSON.fromJson(
                    Files.readString(inProgress1), ReplayRecorderService.InProgressSidecar.class);
            assertTrue(ip.schemaVersion == 1 && "prof_bot1".equals(ip.profileId) && ip.pid > 0,
                    "inprogress fields populated");

            // Tick at 10s -> no rotation yet, elapsed = 10
            bridge.nowMs += 10_000L;
            svc.tickState(new ReplayRecorderService.TickContext(
                    bridge.nowMs, "overworld", "minecraft:overworld", true, 10, 64, 20, true, 1, 2));
            assertTrue(svc.activeSegmentSeq() == 1 && svc.elapsedSeconds() == 10, "elapsed 10s");

            // Tick at 30s -> auto rotation to segment 2!
            bridge.nowMs += 20_000L;
            bridge.nextExportTicks = 600;
            svc.tickState(new ReplayRecorderService.TickContext(
                    bridge.nowMs, "overworld", "minecraft:overworld", true, 15, 64, 25, true, 1, 2));

            assertTrue(svc.isRecording() && svc.activeSegmentSeq() == 2, "auto-rotated to segment 2");
            Path sidecar1 = sessionDir.resolve("seg_0001_main_BotOne.manhattan-clip.json");
            assertTrue(Files.exists(sidecar1), "clip 1 sidecar written after rotation");
            assertTrue(!Files.exists(inProgress1), "clip 1 .inprogress deleted after export");

            ReplayRecorderService.ClipSidecar sc1 = FleetProtocol.GSON.fromJson(
                    Files.readString(sidecar1), ReplayRecorderService.ClipSidecar.class);
            assertTrue("rotation".equals(sc1.endReason) && sc1.durationTicks == 600, "clip 1 endReason & ticks");
            assertTrue("seg_0001_main_BotOne.zip".equals(sc1.clipFile), "clip 1 filename");
            assertTrue(sc1.chunksWorked.size() == 1 && sc1.chunksWorked.get(0)[0] == 1 && sc1.chunksWorked.get(0)[1] == 2,
                    "clip 1 chunksWorked recorded");
            assertTrue(sc1.pathSamples.size() >= 2, "clip 1 pathSamples recorded");

            Path inProgress2 = sessionDir.resolve("seg_0002_main_BotOne.inprogress.manhattan-clip.json");
            assertTrue(Files.exists(inProgress2), "clip 2 .inprogress created");

            // Explicit STOP
            bridge.nowMs += 5_000L;
            bridge.nextExportTicks = 100;
            FleetProtocol.RecordingOrder stop = new FleetProtocol.RecordingOrder();
            stop.action = "STOP";
            stop.jobId = "job_1";
            stop.reason = "job_done";
            svc.handleOrder(stop);

            assertTrue(!svc.isRecording(), "recording stopped");
            assertTrue(!Files.exists(inProgress2), "clip 2 .inprogress deleted");
            Path sidecar2 = sessionDir.resolve("seg_0002_main_BotOne.manhattan-clip.json");
            assertTrue(Files.exists(sidecar2), "clip 2 sidecar written");
            ReplayRecorderService.ClipSidecar sc2 = FleetProtocol.GSON.fromJson(
                    Files.readString(sidecar2), ReplayRecorderService.ClipSidecar.class);
            assertTrue("rotation".equals(sc2.startReason) && "job_done".equals(sc2.endReason),
                    "clip 2 start/end reasons");
            assertTrue(bridge.statuses.stream().anyMatch(s -> s.contains("STOPPED")),
                    "STOPPED status sent to fleet");
        } finally {
            restoreProp("modsundbots.replaysDir", prevProp);
            restoreProp("modsundbots.profileId", prevProf);
        }
        passed++;
    }

    private static void testPathSampleCapAndChunkDedup() throws IOException {
        Path root = TestDirs.create("replay-cap");
        String prevProp = System.getProperty("modsundbots.replaysDir");
        System.setProperty("modsundbots.replaysDir", root.resolve("replays").toString());
        try {
            FakeBridge bridge = new FakeBridge(root.resolve("game"));
            ReplayRecorderService svc = new ReplayRecorderService(bridge);

            FleetProtocol.RecordingOrder start = new FleetProtocol.RecordingOrder();
            start.action = "START";
            start.jobId = "job_cap";
            start.sessionId = "sess_cap";
            start.slotId = "main";
            start.segmentSeq = 1;
            start.segmentSeconds = 3600;
            start.botName = "BotCap";
            svc.handleOrder(start);

            for (int i = 0; i < 1200; i++) {
                bridge.nowMs += 3_000L;
                svc.tickState(new ReplayRecorderService.TickContext(
                        bridge.nowMs, "w", "minecraft:overworld", true, i, 64, 0,
                        true, i % 5, 0));
            }
            // Wait: 1200 * 3s = 3600s which hits auto-rotation at i=1199!
            // Check clip 1 sidecar after rotation:
            Path sidecar1 = root.resolve("replays/raw/sess_cap/seg_0001_main_BotCap.manhattan-clip.json");
            assertTrue(Files.exists(sidecar1), "sidecar1 exists after 3600s");
            ReplayRecorderService.ClipSidecar sc = FleetProtocol.GSON.fromJson(
                    Files.readString(sidecar1), ReplayRecorderService.ClipSidecar.class);
            assertTrue(sc.pathSamples.size() == ReplayRecorderService.MAX_PATH_SAMPLES,
                    "pathSamples capped at 1000, got " + sc.pathSamples.size());
            assertTrue(sc.chunksWorked.size() == 5, "chunksWorked deduplicated to 5, got " + sc.chunksWorked.size());
        } finally {
            restoreProp("modsundbots.replaysDir", prevProp);
        }
        passed++;
    }

    private static void testDisconnectExportsWithKickReason() throws IOException {
        Path root = TestDirs.create("replay-kick");
        String prevProp = System.getProperty("modsundbots.replaysDir");
        System.setProperty("modsundbots.replaysDir", root.resolve("replays").toString());
        try {
            FakeBridge bridge = new FakeBridge(root.resolve("game"));
            ReplayRecorderService svc = new ReplayRecorderService(bridge);

            FleetProtocol.RecordingOrder start = new FleetProtocol.RecordingOrder();
            start.action = "START";
            start.jobId = "job_kick";
            start.sessionId = "sess_kick";
            start.slotId = "main";
            start.segmentSeq = 1;
            start.segmentSeconds = 600;
            start.botName = "BotKick";
            svc.handleOrder(start);

            bridge.nowMs += 4_000L;
            bridge.nextExportTicks = 80;
            svc.onDisconnect();

            assertTrue(!svc.isRecording(), "recording cleared on disconnect");
            assertTrue(bridge.flushed, "shutdownFlush called on disconnect");
            Path sidecar = root.resolve("replays/raw/sess_kick/seg_0001_main_BotKick.manhattan-clip.json");
            assertTrue(Files.exists(sidecar), "sidecar written on disconnect");
            ReplayRecorderService.ClipSidecar sc = FleetProtocol.GSON.fromJson(
                    Files.readString(sidecar), ReplayRecorderService.ClipSidecar.class);
            assertTrue("kick".equals(sc.endReason), "disconnect endReason is kick");
        } finally {
            restoreProp("modsundbots.replaysDir", prevProp);
        }
        passed++;
    }

    private static void testStartFailsWhenBridgeUnavailable() throws IOException {
        Path root = TestDirs.create("replay-unavail");
        FakeBridge bridge = new FakeBridge(root.resolve("game"));
        bridge.available = false;
        ReplayRecorderService svc = new ReplayRecorderService(bridge);

        FleetProtocol.RecordingOrder start = new FleetProtocol.RecordingOrder();
        start.action = "START";
        start.jobId = "job_x";
        start.sessionId = "sess_x";
        start.slotId = "main";
        start.segmentSeq = 1;
        svc.handleOrder(start);

        assertTrue(!svc.isRecording(), "not recording when Flashback unavailable");
        assertTrue(bridge.statuses.stream().anyMatch(s -> s.contains("FAILED")), "FAILED status reported");
        passed++;
    }

    private static void testFleetProtocolRecordingDtos() {
        String snapJson = """
                {
                  "serverTimeMs": 1000,
                  "bots": [{
                    "uuid": "u1",
                    "name": "Bot1",
                    "hasFlashback": true,
                    "recordingJobId": "job_1",
                    "recordingElapsedSec": 42
                  }],
                  "jobs": [{
                    "jobId": "job_1",
                    "recordingEnabled": true,
                    "segmentSeconds": 600,
                    "recordingSessionId": "sess_1",
                    "activeRecorders": [{
                      "slotId": "main",
                      "botUuid": "u1",
                      "botName": "Bot1",
                      "segmentSeq": 2,
                      "elapsedSec": 42,
                      "state": "RECORDING"
                    }]
                  }]
                }
                """;
        FleetProtocol.FleetSnapshot snap = FleetProtocol.GSON.fromJson(snapJson, FleetProtocol.FleetSnapshot.class);
        assertTrue(snap.bots.size() == 1 && snap.bots.get(0).hasFlashback, "BotInfo.hasFlashback parsed");
        assertTrue("job_1".equals(snap.bots.get(0).recordingJobId), "BotInfo.recordingJobId parsed");
        assertTrue(snap.bots.get(0).recordingElapsedSec == 42, "BotInfo.recordingElapsedSec parsed");
        assertTrue(snap.jobs.get(0).recordingEnabled, "JobSummary.recordingEnabled parsed");
        assertTrue(snap.jobs.get(0).segmentSeconds == 600, "JobSummary.segmentSeconds parsed");
        assertTrue("sess_1".equals(snap.jobs.get(0).recordingSessionId), "JobSummary.recordingSessionId parsed");
        assertTrue(snap.jobs.get(0).activeRecorders.size() == 1
                && snap.jobs.get(0).activeRecorders.get(0).segmentSeq == 2, "JobSummary.activeRecorders parsed");
        passed++;
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) System.clearProperty(key);
        else System.setProperty(key, prev);
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static final class FakeBridge implements ReplayRecorderService.Bridge {
        final Path gameDir;
        boolean available = true;
        boolean recording = false;
        long nowMs = 1_700_000_000_000L;
        int nextExportTicks = 200;
        boolean flushed = false;
        final List<String> statuses = new ArrayList<>();

        FakeBridge(Path gameDir) {
            this.gameDir = gameDir;
        }

        @Override public boolean isAvailable() { return available; }
        @Override public boolean isRecording() { return recording; }
        @Override public int currentWrittenTicks() { return nextExportTicks; }
        @Override public Path currentTempFolder() { return gameDir.resolve("flashback/temp/recording/rec_1"); }
        @Override public boolean startRecording() {
            if (!available) return false;
            recording = true;
            return true;
        }
        @Override public void addMarker(int rgb, String description) {}

        @Override
        public void finishAndExportAsync(Path outZip, String displayName,
                                         Consumer<FlashbackBridge.ExportOutcome> callback) {
            recording = false;
            try {
                if (outZip.getParent() != null) Files.createDirectories(outZip.getParent());
                Files.write(outZip, new byte[]{0x50, 0x4B, 0x05, 0x06});
                callback.accept(new FlashbackBridge.ExportOutcome(true, outZip, nextExportTicks, null));
            } catch (IOException e) {
                callback.accept(new FlashbackBridge.ExportOutcome(false, outZip, 0, e.getMessage()));
            }
        }

        @Override public void shutdownFlush(long timeoutMs) { flushed = true; }

        @Override
        public void sendRecordingStatus(String jobId, String sessionId, String slotId, int segmentSeq,
                                        String state, int durationTicks, String error) {
            statuses.add(jobId + ":" + slotId + "#" + segmentSeq + "=" + state);
        }

        @Override public long nowMs() { return nowMs; }
        @Override public Path gameDir() { return gameDir; }
        @Override public String mcVersion() { return "26.3"; }
        @Override public String selfBotName() { return "TestBot"; }
        @Override public String selfBotUuid() { return "test-uuid"; }
    }
}

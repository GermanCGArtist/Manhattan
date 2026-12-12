package dev.manhattan;

import com.google.gson.JsonObject;
import dev.manhattan.fleet.ChunkLeaseProvider;
import dev.manhattan.fleet.FleetMode;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.project.Project;
import dev.midtown.api.Area;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * Offline unit tests for Manhattan client Fleet integration:
 * {@link FleetProtocol}, {@link Project.BasePlaces#bedPool}, and {@link ChunkRunner} with {@link ChunkLeaseProvider}.
 */
public final class FleetClientTest {
    private static int passed = 0;

    public static void main(String[] args) {
        testFleetModeParsing();
        testProtocolEnvelopeRoundTrip();
        testProjectBedPoolBackwardCompat();
        testChunkRunnerWithLeaseProvider();
        testWireContractMatchesServer();
        testOutboxResendBackoffAckAndPersistence();
        testOutboxSurvivesCorruptFile();
        testWorkerScopesToLeasedTask();
        testChestStockUnreserved();
        testSupplyRank();
        testLargeJobCompressionAndChunking();
        testBotWindowGuard();
        testFailureContextFoldsAndFilters();
        testFailureReportFormat();
        testReportedLeasesLateCopyOnlyUntilAck();
        testFleetMirrorFilesAndRequests();
        System.out.println("FleetClientTest: ALL " + passed + " tests passed.");
    }

    /**
     * A lease for a chunk the bot just reported is dropped only until the server acknowledges that report, and only for
     * the same job (B2 Los2, 2026-12-05: a cancelled and re-added job reused the chunk keys and epochs, the bot dropped
     * its leases as "already reported" and stood still for good).
     */
    private static void testReportedLeasesLateCopyOnlyUntilAck() {
        dev.manhattan.fleet.ReportedLeases r = new dev.manhattan.fleet.ReportedLeases(3);
        r.reported("job_1", "t_001/0,0", 1, "m1");
        assertTrue(r.isLateCopy("job_1", "t_001/0,0", 1), "unacked report: a lease for it is a late copy");
        assertTrue(!r.isLateCopy("job_2", "t_001/0,0", 1), "same chunk key in another job is a real lease");
        assertTrue(!r.isLateCopy("job_1", "t_001/0,0", 2), "a newer epoch is a real lease");
        r.acked("m1");
        assertTrue(!r.isLateCopy("job_1", "t_001/0,0", 1), "after the ack the server's lease is real again");
        r.reported("job_1", "a", 1, "x1");
        r.reported("job_1", "b", 1, "x2");
        r.reported("job_1", "c", 1, "x3");
        r.reported("job_1", "d", 1, "x4");
        assertTrue(r.size() == 3 && !r.isLateCopy("job_1", "a", 1), "capped, oldest dropped");
        r.acked("");
        r.acked(null);
        assertTrue(r.size() == 3, "a blank ack clears nothing");
        passed++;
    }

    /** The failure context keeps helper chat, queue/fleet lines and deaths; folds repeats (numbers ignored); drops noise. */
    private static void testFailureContextFoldsAndFilters() {
        dev.manhattan.fleet.FailureContext.clearForTest();
        assertTrue(dev.manhattan.fleet.FailureContext.notable("INFO", "[System] [CHAT] manhat_02 joined the game") == null, "join is noise");
        assertTrue(dev.manhattan.fleet.FailureContext.notable("INFO", "[MidtownEngine] status transition: IDLE -> PLANNING") == null, "engine noise");
        assertTrue(dev.manhattan.fleet.FailureContext.notable("INFO", "[STDOUT]: [Queue] clear_area stop 3/30 y=94: 1, 2, 3") == null, "stops are noise");
        assertTrue("manhat_01 drowned".equals(dev.manhattan.fleet.FailureContext.notable("INFO", "[System] [CHAT] manhat_01 drowned")), "death kept");
        assertTrue("[Queue] B2 ended with partial".equals(dev.manhattan.fleet.FailureContext.notable("INFO", "[STDOUT]: [Queue] B2 ended with partial")), "stdout queue kept");
        assertTrue(dev.manhattan.fleet.FailureContext.notable("INFO", "[Harlem] 1 2 3 -> 4 5 6: direct") == null, "harlem info dropped");
        long t = 1_000_000L;
        for (int i = 0; i < 30; i++) {
            dev.manhattan.fleet.FailureContext.offer("INFO", "[System] [CHAT] [BuildTools] Running out of air - swimming up.", t + i * 1000);
            dev.manhattan.fleet.FailureContext.offer("INFO", "[System] [CHAT] [BuildTools] Breathing again - swimming to dry land at 949, 44, " + (1278 + i % 2) + ".", t + i * 1000 + 500);
            dev.manhattan.fleet.FailureContext.offer("INFO", "[MidtownCoordinator] replan #1: Timed out on edge 948, 46, 1279 -> 949, 45, 1279", t + i * 1000 + 700);
        }
        List<String> r = dev.manhattan.fleet.FailureContext.recent(t + 31_000);
        assertTrue(r.size() == 3, "three folded lines, got " + r);
        assertTrue(r.get(0).contains("30x [BuildTools] Running out of air"), "count shown: " + r.get(0));
        assertTrue(r.get(1).contains("949, 44, 1279."), "latest numbers kept: " + r.get(1));
        assertTrue(dev.manhattan.fleet.FailureContext.recent(t + 60 * 60_000L).isEmpty(), "old lines are not sent");
        for (int i = 0; i < 100; i++) dev.manhattan.fleet.FailureContext.offer("INFO", "[Fleet] line " + (char) ('a' + i % 26) + i, t + 40_000 + i);
        assertTrue(dev.manhattan.fleet.FailureContext.recent(t + 50_000).size() == 20, "capped at 20");
        dev.manhattan.fleet.FailureContext.clearForTest();

        // the log tap really sees what the mod logs (slf4j -> log4j, as in the game)
        dev.manhattan.fleet.FailureContext.install();
        org.slf4j.LoggerFactory.getLogger("manhattan-test").warn("[Fleet] Handing x/1,2 back: tap check");
        List<String> tapped = dev.manhattan.fleet.FailureContext.recent();
        assertTrue(tapped.size() == 1 && tapped.get(0).endsWith("[Fleet] Handing x/1,2 back: tap check"), "log tap: " + tapped);
        dev.manhattan.fleet.FailureContext.clearForTest();
        passed++;
    }

    private static void testFailureReportFormat() {
        FleetProtocol.FailureLog log = new FleetProtocol.FailureLog();
        log.jobId = "job_7";
        log.projectName = "U1E Tunnel";
        log.generatedAtMs = 1_796_000_000_000L;
        log.failedChunks = 1;
        log.retryingChunks = 1;
        FleetProtocol.ChunkFailure a = new FleetProtocol.ChunkFailure();
        a.chunkKey = "u1e/948,1269";
        a.state = "FAILED";
        a.tries = 3;
        a.category = "EMERGENCY";
        a.reason = "no progress for 10 min (Emergency escape) (max retries 3)";
        FleetProtocol.Attempt at = new FleetProtocol.Attempt();
        at.bot = "manhat_01";
        at.outcome = "FAILED";
        at.category = "EMERGENCY";
        at.reason = "no progress for 10 min (Emergency escape)";
        at.startMs = log.generatedAtMs - 600_000L;
        at.endMs = log.generatedAtMs;
        at.pos = new int[] {948, 46, 1279};
        at.step = "Emergency escape";
        at.events.add("04:58:42 23x [BuildTools] Breathing again");
        a.attempts.add(at);
        FleetProtocol.ChunkFailure b = new FleetProtocol.ChunkFailure();
        b.chunkKey = "u1e/948,1301";
        b.state = "PENDING";
        b.tries = 1;
        b.category = "QUEUE_PAUSED";
        log.chunks.add(a);
        log.chunks.add(b);
        var groups = dev.manhattan.fleet.FailureReport.byCategory(log);
        assertTrue(groups.size() == 2 && groups.containsKey("EMERGENCY"), "grouped: " + groups.keySet());
        String text = dev.manhattan.fleet.FailureReport.format(log);
        assertTrue(text.contains("# Failure record: U1E Tunnel (job_7)"), "title: " + text);
        assertTrue(text.contains("manhat_01 FAILED [EMERGENCY] no progress for 10 min (Emergency escape) · 10 min · at 948, 46, 1279 · step: Emergency escape"),
                "attempt line: " + text);
        assertTrue(text.contains("    04:58:42 23x [BuildTools] Breathing again"), "events: " + text);
        assertTrue(text.contains("(no attempts recorded"), "old chunks say so");
        // a failure_log as the server sends it parses into the client models
        FleetProtocol.FailureLog parsed = FleetProtocol.GSON.fromJson(
                "{\"jobId\":\"j\",\"chunks\":[{\"chunkKey\":\"k\",\"state\":\"FAILED\",\"attempts\":[{\"bot\":\"x\",\"pos\":[1,2,3],\"events\":[\"e\"]}]}]}",
                FleetProtocol.FailureLog.class);
        assertTrue(parsed.chunks.get(0).attempts.get(0).pos[2] == 3, "parses server json");
        passed++;
    }

    /** The wire contract must be byte-identical with manhattan-fleet-server's copy (when that checkout exists). */
    private static void testWireContractMatchesServer() {
        try {
            java.nio.file.Path mine = java.nio.file.Path.of("src/main/java/dev/manhattan/fleet/wire/FleetWire.java");
            java.nio.file.Path theirs = java.nio.file.Path.of(
                    "../manhattan-fleet-server/src/main/java/dev/manhattan/fleet/wire/FleetWire.java");
            assertTrue(java.nio.file.Files.exists(mine), "FleetWire.java exists");
            if (java.nio.file.Files.exists(theirs)) {
                String a = java.nio.file.Files.readString(mine).replace("\r\n", "\n");
                String b = java.nio.file.Files.readString(theirs).replace("\r\n", "\n");
                assertTrue(a.equals(b), "FleetWire.java differs between Manhattan and manhattan-fleet-server; copy it over");
            } else {
                System.out.println("  (no ../manhattan-fleet-server checkout: wire contract comparison skipped)");
            }
            assertTrue(FleetProtocol.PROTOCOL_VERSION == dev.manhattan.fleet.wire.FleetWire.PROTOCOL_VERSION,
                    "client protocol version comes from the wire contract");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        passed++;
    }

    private static java.nio.file.Path tmp(String prefix) {
        try {
            return TestDirs.create(prefix);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void testOutboxResendBackoffAckAndPersistence() {
        java.nio.file.Path dir = tmp("fleet-outbox");
        java.nio.file.Path file = dir.resolve("outbox.json");
        dev.manhattan.fleet.FleetOutbox box = new dev.manhattan.fleet.FleetOutbox(file);
        JsonObject body = new JsonObject();
        body.addProperty("jobId", "job_001");
        String id = box.add("srv", "chunk_report", body, 1_000L);
        assertTrue(body.get("msgId").getAsString().equals(id), "msgId is put into the body");
        assertTrue(box.due("other", 1_000L).isEmpty(), "entries belong to their server");
        assertTrue(box.due("srv", 1_000L).size() == 1, "due at once");
        assertTrue(box.due("srv", 2_000L).isEmpty(), "not again before the backoff");
        assertTrue(box.due("srv", 4_001L).size() == 1, "resent after 3 s");
        assertTrue(box.due("srv", 4_001L + 5_999L).isEmpty(), "second backoff is 6 s");
        assertTrue(box.due("srv", 4_001L + 6_000L).size() == 1, "resent after 6 s");

        dev.manhattan.fleet.FleetOutbox reloaded = new dev.manhattan.fleet.FleetOutbox(file);
        assertTrue(reloaded.pending("srv") == 1, "unacknowledged report survives a restart of the game");
        reloaded.rearm("srv", 50_000L);
        assertTrue(reloaded.due("srv", 50_000L).size() == 1, "rearm makes it due at once after reconnecting");
        assertTrue(reloaded.ack(id), "ack removes it");
        assertTrue(new dev.manhattan.fleet.FleetOutbox(file).size() == 0, "ack is saved");

        dev.manhattan.fleet.FleetOutbox old = new dev.manhattan.fleet.FleetOutbox(file);
        old.add("srv", "chunk_report", new JsonObject(), 0L);
        assertTrue(old.due("srv", dev.manhattan.fleet.FleetOutbox.MAX_AGE_MS + 1).isEmpty() && old.size() == 0,
                "very old reports are dropped");
        passed++;
    }

    private static void testOutboxSurvivesCorruptFile() {
        java.nio.file.Path dir = tmp("fleet-outbox-corrupt");
        java.nio.file.Path file = dir.resolve("outbox.json");
        try {
            java.nio.file.Files.writeString(file, "{ not json");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        dev.manhattan.fleet.FleetOutbox box = new dev.manhattan.fleet.FleetOutbox(file);
        assertTrue(box.size() == 0, "corrupt outbox starts empty");
        box.add("srv", "chunk_report", new JsonObject(), 1L);
        assertTrue(new dev.manhattan.fleet.FleetOutbox(file).size() == 1, "and works again");
        passed++;
    }

    private static void testWorkerScopesToLeasedTask() {
        Project p = new Project("p", "P", "w");
        p.ensureInitialized();
        dev.manhattan.project.ProjectTask a = new dev.manhattan.project.ProjectTask("t_a", "A",
                dev.manhattan.project.ProjectTask.Kind.CLEAR_AREA);
        dev.manhattan.project.ProjectTask b = new dev.manhattan.project.ProjectTask("t_b", "B",
                dev.manhattan.project.ProjectTask.Kind.CLEAR_AREA);
        p.tasks.add(a);
        p.tasks.add(b);
        dev.manhattan.fleet.FleetWorker.scopeToLeasedTask(p, "t_b/16,32");
        assertTrue(!a.enabled && b.enabled, "only the leased task runs");
        dev.manhattan.fleet.FleetWorker.scopeToLeasedTask(p, "t_unknown/0,0");
        assertTrue(!a.enabled && b.enabled, "an unknown task id changes nothing");
        passed++;
    }

    private static void testChestStockUnreserved() {
        FleetProtocol.ChestSync cs = new FleetProtocol.ChestSync();
        assertTrue(cs.unreserved("minecraft:dirt", "me") == -1, "never looked at: unknown");
        cs.stockAtMs = 1L;
        cs.stock.put("minecraft:dirt", 64);
        FleetProtocol.Reservation r = new FleetProtocol.Reservation();
        r.botUuid = "other";
        r.item = "minecraft:dirt";
        r.count = 40;
        r.expiresAtMs = System.currentTimeMillis() + 60_000L;
        cs.reservations.add(r);
        assertTrue(cs.unreserved("minecraft:dirt", "me") == 24, "others' reservations are subtracted");
        assertTrue(cs.unreserved("minecraft:dirt", "other") == 64, "own reservation is not");
        assertTrue(cs.reservedByOthers("minecraft:dirt", "me") == 40 && cs.reservedByOthers("minecraft:dirt", "other") == 0,
                "reservedByOthers counts only other bots");
        assertTrue(cs.reservedByOthers("minecraft:redstone_block", "me") == 0, "an item the fleet never saw has nothing reserved");
        r.expiresAtMs = 0L;
        assertTrue(cs.reservedByOthers("minecraft:dirt", "me") == 0, "lapsed reservations are not held");
        assertTrue(cs.unreserved("minecraft:dirt", "me") == 64, "lapsed reservations do not count");
        assertTrue(cs.seen("minecraft:dirt") == 64 && cs.seen("minecraft:stone") == 0, "seen ignores reservations");
        passed++;
    }

    private static void testSupplyRank() {
        double inf = Double.MAX_VALUE;
        // fleet saw none there 2 minutes ago: skip (this was opening every chest on every trip)
        assertTrue(FleetProtocol.supplyRank(-1, inf, 0, 2, 0, 10) == -1, "fleet saw none lately: skip");
        assertTrue(FleetProtocol.supplyRank(0, 1, -1, inf, -1, 10) == -1, "own index saw none lately: skip");
        assertTrue(FleetProtocol.supplyRank(0, 1, 0, 3, 0, 10) == -1, "both saw none: skip");
        // too old to trust: look again
        assertTrue(FleetProtocol.supplyRank(-1, inf, 0, 12, 0, 10) == 2, "old empty fleet look: last resort");
        assertTrue(FleetProtocol.supplyRank(0, 20, -1, inf, -1, 10) == 1, "old empty own look: unknown");
        // newest look wins
        assertTrue(FleetProtocol.supplyRank(0, 5, 8, 1, 8, 10) == 0, "fleet saw some after our empty look");
        assertTrue(FleetProtocol.supplyRank(8, 1, 0, 5, 0, 10) == 0, "we saw some after the fleet's empty look");
        // there, but all reserved by other bots
        assertTrue(FleetProtocol.supplyRank(-1, inf, 16, 1, 0, 10) == 2, "all reserved: last resort");
        assertTrue(FleetProtocol.supplyRank(-1, inf, -1, inf, -1, 10) == 1, "never looked: unknown");
        assertTrue(FleetProtocol.supplyRank(-1, inf, 16, 1, 16, 10) == 0, "fleet saw some: first");
        passed++;
    }

    private static void testFleetModeParsing() {
        assertTrue(FleetMode.parse(null) == FleetMode.LOCAL, "null defaults to LOCAL");
        assertTrue(FleetMode.parse("editor") == FleetMode.EDITOR, "editor parses");
        assertTrue(FleetMode.EDITOR.canEdit() && !FleetMode.EDITOR.canWork(), "EDITOR flags");
        assertTrue(!FleetMode.WORKER.canEdit() && FleetMode.WORKER.canWork(), "WORKER flags");
        assertTrue(FleetMode.BOTH.canEdit() && FleetMode.BOTH.canWork(), "BOTH flags");
        passed++;
    }

    private static void testProtocolEnvelopeRoundTrip() {
        JsonObject body = new JsonObject();
        body.addProperty("jobId", "job_001");
        body.addProperty("chunkCount", 12);
        String encoded = FleetProtocol.encodeEnvelope("job_ack", body);
        FleetProtocol.Envelope decoded = FleetProtocol.decodeEnvelope(encoded);
        assertTrue(decoded != null, "Envelope decoded");
        assertTrue(decoded.version() == FleetProtocol.PROTOCOL_VERSION, "Version matches");
        assertTrue("job_ack".equals(decoded.type()), "Type matches");
        assertTrue("job_001".equals(decoded.body().get("jobId").getAsString()), "Body field matches");
        passed++;
    }

    private static void testProjectBedPoolBackwardCompat() {
        String legacyJson = "{\"version\":1,\"id\":\"p1\",\"name\":\"Old\",\"places\":{\"bed\":[10,64,20]}}";
        Project legacy = FleetProtocol.GSON.fromJson(legacyJson, Project.class);
        legacy.ensureInitialized();
        assertTrue(legacy.places.bed != null && legacy.places.bed[0] == 10, "Legacy bed preserved");
        assertTrue(legacy.places.bedPool != null && legacy.places.bedPool.isEmpty(), "Missing bedPool initializes empty");

        legacy.places.bedPool.add(new int[]{10, 64, 20});
        legacy.places.bedPool.add(new int[]{12, 64, 20});
        String updatedJson = FleetProtocol.GSON.toJson(legacy);
        Project reloaded = FleetProtocol.GSON.fromJson(updatedJson, Project.class);
        reloaded.ensureInitialized();
        assertTrue(reloaded.places.bedPool.size() == 2 && reloaded.places.bedPool.get(1)[0] == 12,
                "bedPool round-trips cleanly");
        passed++;
    }

    private static void testChunkRunnerWithLeaseProvider() {
        List<int[]> bounds = List.of(new int[]{0, 64, 0, 63, 70, 31}); // 2 chunks of 32x32
        List<ChunkGrid.ColumnBox> split = ChunkGrid.split(bounds, 32, 0, -1);
        assertTrue(split.size() == 2, "Expected 2 chunks");
        String key0 = ChunkRunner.chunkKey("t_001", split.get(0));

        Queue<ChunkLeaseProvider.ClaimResult> script = new ArrayDeque<>();
        script.add(ChunkLeaseProvider.ClaimResult.waiting());
        script.add(ChunkLeaseProvider.ClaimResult.granted(key0));
        script.add(ChunkLeaseProvider.ClaimResult.noWork());

        List<String> reported = new ArrayList<>();
        ChunkLeaseProvider mockProvider = new ChunkLeaseProvider() {
            @Override
            public ClaimResult pollNextChunk() {
                return script.isEmpty() ? ClaimResult.noWork() : script.poll();
            }

            @Override
            public void reportChunk(String chunkKey, String outcome, String reason) {
                reported.add(chunkKey + ":" + outcome);
            }
        };

        int[] remaining = {1};
        ChunkRunner.ChunkWorkload workload = new ChunkRunner.ChunkWorkload() {
            @Override public String actionKind() { return "clear_area"; }
            @Override public boolean usesSelectionNarrowing() { return false; }
            @Override public List<int[]> fullBounds() { return bounds; }
            @Override public Actions.Action createChunkAction(ChunkGrid.ColumnBox chunk, List<int[]> clippedBoxes) {
                return new Actions.Now(() -> {
                    remaining[0] = 0;
                    return 0.0;
                });
            }
            @Override public int countRemaining(ChunkGrid.ColumnBox chunk, List<int[]> clippedBoxes) {
                return remaining[0];
            }
        };

        ChunkRunner.Env env = new ChunkRunner.Env() {
            @Override public BlockPos playerBlockPos() { return new BlockPos(16, 64, 16); }
            @Override public boolean hasChunk(int cx, int cz) { return true; }
            @Override public int countInventoryItem(String itemKey) { return 0; }
            @Override public void goTo(GoalSpec goal) {}
            @Override public EngineStatus pathStatus() { return EngineStatus.DONE; }
            @Override public boolean isPathBusy() { return false; }
            @Override public void cancelPath() {}
            @Override public void setProtectedArea(String name, List<Area> areas) {}
            @Override public void removeProtectedArea(String name) {}
            @Override public boolean triggerChunkNeeds(Map<String, Integer> deficit, ChunkGrid.ColumnBox chunk) { return false; }
            @Override public int runnerLine() { return 1; }
            @Override public boolean runnerRunning() { return true; }
        };

        ChunkRunner runner = new ChunkRunner(workload, 32, ChunkGrid.OrderStrategy.NEAREST, env)
                .withTaskPrefix("t_001")
                .withLeaseProvider(mockProvider);

        runner.start();
        for (int i = 0; i < 20 && !runner.done; i++) {
            runner.tick();
        }
        assertTrue(runner.done && runner.error == null, "ChunkRunner should finish cleanly on NO_WORK");
        assertTrue(reported.size() == 1 && reported.get(0).equals(key0 + ":DONE"),
                "Expected exact chunk DONE report, got: " + reported);

        // A chunk handed back unfinished ("3 left") goes back to the server, which leases it again (maybe to another
        // bot). The NO_WORK that follows must not count it as this run's leftover: with a PAUSE partial policy that
        // paused the queue on the bot's next lease until the stall watchdog failed it (B2 East, 2026-12-04).
        String key1 = ChunkRunner.chunkKey("t_001", split.get(1));
        script.clear();
        script.add(ChunkLeaseProvider.ClaimResult.granted(key1));
        script.add(ChunkLeaseProvider.ClaimResult.noWork());
        reported.clear();
        ChunkRunner.ChunkWorkload stubborn = new ChunkRunner.ChunkWorkload() {
            @Override public String actionKind() { return "clear_area"; }
            @Override public boolean usesSelectionNarrowing() { return false; }
            @Override public List<int[]> fullBounds() { return bounds; }
            @Override public Actions.Action createChunkAction(ChunkGrid.ColumnBox chunk, List<int[]> clippedBoxes) {
                return new Actions.Now(() -> 0.0);
            }
            @Override public int countRemaining(ChunkGrid.ColumnBox chunk, List<int[]> clippedBoxes) {
                return 3;
            }
        };
        ChunkRunner second = new ChunkRunner(stubborn, 32, ChunkGrid.OrderStrategy.NEAREST, env)
                .withTaskPrefix("t_001")
                .withLeaseProvider(mockProvider);
        second.start();
        for (int i = 0; i < 20 && !second.done; i++) {
            second.tick();
        }
        assertTrue(second.done && second.error == null, "Second run should finish cleanly on NO_WORK");
        assertTrue(reported.equals(List.of(key1 + ":DEFERRED")), "Expected the unfinished chunk handed back, got: " + reported);
        assertTrue(second.remainingWork() == 0, "NO_WORK leaves nothing remaining locally, got " + second.remainingWork());
        passed++;
    }

    private static void testLargeJobCompressionAndChunking() {
        final int mcC2sLimit = 32_767;
        try {
            // 1. Small envelopes pass through untouched as a single frame.
            String small = FleetProtocol.encodeEnvelope(dev.manhattan.fleet.wire.FleetWire.HEARTBEAT, new JsonObject());
            List<String> smallFrames = dev.manhattan.fleet.wire.FleetWire.frameForWire(small);
            assertTrue(smallFrames.size() == 1 && smallFrames.get(0).equals(small),
                    "Small envelope must not be wrapped");

            // 2. Large JSON project (~150 KB with 2000 chunks) compresses heavily and every frame stays < 32 KB.
            StringBuilder sb = new StringBuilder(160_000);
            sb.append("{\"v\":2,\"type\":\"submit_job\",\"body\":{\"projectId\":\"mega\",\"chunks\":[");
            for (int i = 0; i < 2000; i++) {
                if (i > 0) sb.append(',');
                sb.append("{\"chunkKey\":\"t_001/").append(i * 16).append(",0\",\"cx\":").append(i)
                        .append(",\"cz\":0,\"centerX\":").append(i * 16 + 8).append(",\"centerZ\":8}");
            }
            sb.append("]}}");
            String bigJson = sb.toString();
            assertTrue(bigJson.length() > 100_000, "Large project fixture should exceed 100 KB");

            List<String> bigFrames = dev.manhattan.fleet.wire.FleetWire.frameForWire(bigJson);
            assertTrue(bigFrames.size() <= 2, "150 KB repetitive JSON should compress into 1-2 frames, got " + bigFrames.size());
            dev.manhattan.fleet.wire.FleetWire.PacketReassembler reassembler =
                    new dev.manhattan.fleet.wire.FleetWire.PacketReassembler();
            String reassembled = null;
            for (String frame : bigFrames) {
                int wireBytes = frame.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                assertTrue(wireBytes < mcC2sLimit, "Every frame must be < 32,767 bytes, got " + wireBytes);
                FleetProtocol.Envelope env = FleetProtocol.decodeEnvelope(frame);
                assertTrue(env != null && dev.manhattan.fleet.wire.FleetWire.PACKET_CHUNK.equals(env.type()),
                        "Oversized envelope must be wrapped in packet_chunk");
                JsonObject b = env.body();
                reassembled = reassembler.accept("u1",
                        b.get("id").getAsString(), b.get("i").getAsInt(), b.get("n").getAsInt(),
                        b.get("gz").getAsBoolean(), b.get("d").getAsString());
            }
            assertTrue(bigJson.equals(reassembled), "Compressed JSON job must round-trip identically");

            // 3. Large incompressible payload (~120 KB binary schematic) splits into multiple < 32 KB frames
            //    and round-trips even when chunks arrive out of order.
            byte[] randomBytes = new byte[90_000];
            new java.util.Random(12345).nextBytes(randomBytes);
            String b64 = java.util.Base64.getEncoder().encodeToString(randomBytes);
            String hugeSchem = "{\"v\":2,\"type\":\"submit_job\",\"body\":{\"projectJson\":\"" + b64 + "\"}}";
            List<String> schemFrames = dev.manhattan.fleet.wire.FleetWire.frameForWire(hugeSchem);
            assertTrue(schemFrames.size() >= 5, "90 KB incompressible payload should span multiple frames");
            String schemOut = null;
            for (int i = schemFrames.size() - 1; i >= 0; i--) {
                String frame = schemFrames.get(i);
                int wireBytes = frame.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                assertTrue(wireBytes < mcC2sLimit, "Every schematic frame must be < 32,767 bytes, got " + wireBytes);
                FleetProtocol.Envelope env = FleetProtocol.decodeEnvelope(frame);
                JsonObject b = env.body();
                schemOut = reassembler.accept("u2",
                        b.get("id").getAsString(), b.get("i").getAsInt(), b.get("n").getAsInt(),
                        b.get("gz").getAsBoolean(), b.get("d").getAsString());
            }
            assertTrue(hugeSchem.equals(schemOut), "Out-of-order schematic frames must round-trip identically");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        passed++;
    }

    private static void testBotWindowGuard() {
        assertTrue(!BotWindowGuard.shouldBlockMouseGrab(false, false, false, false, true),
                "Normal focused player allows mouse grab");
        assertTrue(!BotWindowGuard.shouldBlockMouseGrab(false, false, true, false, true),
                "Visible player launched via ModsUndBots allows mouse grab when focused");
        assertTrue(BotWindowGuard.shouldBlockMouseGrab(false, false, false, false, false),
                "Unfocused window blocks mouse grab");
        assertTrue(BotWindowGuard.shouldBlockMouseGrab(false, true, true, false, true),
                "Hidden window blocks mouse grab even if Window reports focused");
        assertTrue(BotWindowGuard.shouldBlockMouseGrab(true, false, true, false, true),
                "Explicit noMouseGrab flag blocks mouse grab");
        assertTrue(BotWindowGuard.shouldBlockMouseGrab(false, false, true, true, true),
                "ModsUndBots Worker-mode bot blocks mouse grab");
        passed++;
    }

    /**
     * The MCP bridge reads the fleet through the client's mirror folder (the fleet server runs elsewhere): status and
     * failure records land as JSON, and its requests are read once, deleted, and answered.
     */
    private static void testFleetMirrorFilesAndRequests() {
        try {
            java.nio.file.Path dir = TestDirs.create("fleet-mirror").resolve("manhattan-fleet");
            dev.manhattan.fleet.FleetMirror m = new dev.manhattan.fleet.FleetMirror(dir);
            long now = 1_796_000_000_000L;
            assertTrue(m.statusDue(now), "status is due on the first tick");
            FleetProtocol.FleetSnapshot snap = new FleetProtocol.FleetSnapshot();
            FleetProtocol.JobSummary job = new FleetProtocol.JobSummary();
            job.jobId = "job_204";
            job.totalChunks = 300;
            snap.jobs.add(job);
            m.writeStatus(snap, new dev.manhattan.fleet.FleetMirror.ClientInfo("2.35.3", true, "EDITOR_WORKER", true,
                    "w", "", false, 0, "job_204", "b2/1,2"), now);
            assertTrue(!m.statusDue(now + 1_000L), "status waits after a write");
            assertTrue(m.statusDue(now + 15_000L), "status is due again after 15 s");
            com.google.gson.JsonObject status = com.google.gson.JsonParser.parseString(
                    java.nio.file.Files.readString(dir.resolve("status.json"))).getAsJsonObject();
            assertTrue(status.getAsJsonObject("client").get("manhattanVersion").getAsString().equals("2.35.3"),
                    "status names the client version");
            assertTrue(status.getAsJsonObject("snapshot").getAsJsonArray("jobs").size() == 1, "status holds the jobs");

            FleetProtocol.FailureLog log = new FleetProtocol.FailureLog();
            log.jobId = "job_204";
            log.failedChunks = 1;
            m.writeFailureLog(log, now);
            com.google.gson.JsonObject fl = com.google.gson.JsonParser.parseString(
                    java.nio.file.Files.readString(dir.resolve("failures/job_204.json"))).getAsJsonObject();
            assertTrue(fl.get("failedChunks").getAsInt() == 1 && fl.get("receivedAtMs").getAsLong() == now,
                    "failure record saved as JSON with its time");

            java.nio.file.Path req = dir.resolve("requests");
            java.nio.file.Files.createDirectories(req);
            java.nio.file.Files.writeString(req.resolve("r1.json"), "{\"action\":\"failures\",\"jobId\":\"job_204\"}");
            java.nio.file.Files.writeString(req.resolve("r2.json"), "not json");
            long t = System.currentTimeMillis();
            List<dev.manhattan.fleet.FleetMirror.Request> got = m.takeRequests(t);
            assertTrue(got.size() == 1 && got.get(0).action().equals("failures") && got.get(0).jobId().equals("job_204"),
                    "a request is read: " + got);
            assertTrue(!java.nio.file.Files.exists(req.resolve("r1.json")) && !java.nio.file.Files.exists(req.resolve("r2.json")),
                    "requests are deleted once read");
            assertTrue(java.nio.file.Files.exists(dir.resolve("responses/r2.json")), "a broken request is answered");
            java.nio.file.Files.writeString(req.resolve("r3.json"), "{\"action\":\"status\"}");
            assertTrue(m.takeRequests(t + 500L).isEmpty(), "polls at most every 2 s");
            assertTrue(m.takeRequests(t + 2_000L).size() == 1, "the next poll reads it");
            m.respond("r3", true, "ok");
            assertTrue(java.nio.file.Files.readString(dir.resolve("responses/r3.json")).contains("\"ok\":true"),
                    "responses are written");
            passed++;
        } catch (java.io.IOException e) {
            throw new AssertionError("fleet mirror test I/O: " + e, e);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }
}

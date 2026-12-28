package dev.manhattan.fleet.server;

import dev.manhattan.fleet.server.FleetModels.*;
import dev.manhattan.jobs.Tunnels;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Tunnels in a Fleet job: who gets which section, and how a job without a way in, or without torches, ends. */
final class TunnelJobsTest {
    private TunnelJobsTest() {}

    private static int passed;
    private static final String DIM = "minecraft:overworld";

    /** A hill of rock x 0..39, y 64..80 on flat ground; what is dug is open. */
    private static final class Hill implements Tunnels.Cells {
        final Set<Long> air = new HashSet<>();
        final int x0, x1;

        Hill(int x0, int x1) { this.x0 = x0; this.x1 = x1; }

        @Override public boolean solid(int x, int y, int z) {
            return !air.contains(Tunnels.key(x, y, z)) && (y <= 63 || y <= 80 && x >= x0 && x <= x1 && z > -30 && z < 30);
        }
        @Override public boolean fluid(int x, int y, int z) { return false; }
        @Override public boolean outdoors(int x, int y, int z) {
            for (int i = y; i <= 81; i++) if (solid(x, i, z)) return false;
            return true;
        }
        void dig(List<int[]> boxes) {
            for (int[] b : boxes) for (int x = b[0]; x <= b[3]; x++) for (int y = b[1]; y <= b[4]; y++) for (int z = b[2]; z <= b[5]; z++) air.add(Tunnels.key(x, y, z));
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        passed++;
    }

    static int runAll() {
        passed = 0;
        for (long seed = 1; seed <= 20; seed++) digsFromFacesOnly(seed);
        endsWithoutAnOpening();
        sharesTorches();
        waitsForTheOneWithTorches();
        floorFirstOverABigCave();
        oldWorkersGetNone();
        for (long seed = 1; seed <= 6; seed++) stripMine(seed);
        stripMineOnlyForBotsThatKnowIt();
        aFloodedBranchIsLeft();
        goesOnInItsOwnMine();
        System.out.println("TunnelJobsTest: " + passed + " checks passed.");
        return passed;
    }

    private static FleetManager fleet(AtomicLong clock, Hill hill, int bots, boolean know) {
        FleetManager fm = new FleetManager(new FleetConfig(), clock::get);
        fm.setTunnelWorlds(d -> hill);
        for (int i = 0; i < bots; i++) {
            fm.registerBot("u" + i, "B" + i, ClientMode.WORKER, List.of(), null, DIM, i % 2 * 50 - 5, 64, 0);
            fm.setTunnels("u" + i, know);
        }
        return fm;
    }

    /** A tunnel 40 long in four copies, each its own task, as an export comes. */
    private static FleetJob submit(FleetManager fm, int from) {
        StringBuilder areas = new StringBuilder(), tasks = new StringBuilder();
        List<ChunkSpec> chunks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String c = i == 0 ? "" : ",";
            areas.append(c).append("\"a%d\":[[%d,64,0,%d,68,8]]".formatted(i, from + 10 * i, from + 10 * i + 9));
            tasks.append(c).append("{\"id\":\"t%d\",\"kind\":\"CLEAR_AREA\",\"areaName\":\"a%d\"}".formatted(i, i));
            for (int x = Math.floorDiv(from + 10 * i, 16); x <= Math.floorDiv(from + 10 * i + 9, 16); x++) chunks.add(new ChunkSpec("t" + i + "/" + 16 * x + ",0", x, 0, 16 * x + 8, 8));
        }
        AssignmentPolicy policy = new AssignmentPolicy();
        policy.maxBots = 64;
        policy.maxDistance = 0;
        return fm.submitJob("p", "P", "{\"id\":\"p\",\"places\":{\"areas\":{" + areas + "}},\"tasks\":[" + tasks + "]}", DIM, policy, chunks, List.of(), "Ed");
    }

    private static void digsFromFacesOnly(long seed) {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(0, 39);
        FleetManager fm = fleet(clock, hill, 6, true);
        FleetJob job = submit(fm, 0);
        Random r = new Random(seed);
        Map<Integer, WorkGrant> held = new HashMap<>();
        int most = 0;
        for (int step = 0; step < 4000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            int b = r.nextInt(6);
            WorkGrant g = held.get(b);
            if (g == null) {
                g = fm.claimWork("u" + b, DIM, b % 2 * 50 - 5, 64, 0, null);
                if (g.idle) continue;
                check(g.tunnel != null && !g.tunnel.ways.isEmpty(), "a tunnel section with a way in");
                if (!g.tunnel.finish) {
                    // some cell of it lies beside open air a bot can stand by
                    boolean face = false;
                    for (int[] c : g.tunnel.boxes) for (int y = c[1]; y <= c[4]; y++) for (int z = c[2]; z <= c[5]; z++) {
                        face |= !hill.solid(c[0] - 1, y, z) || !hill.solid(c[3] + 1, y, z);
                    }
                    check(face, "dug from an open face: " + g.chunkKey);
                }
                held.put(b, g);
                most = Math.max(most, held.size());
                continue;
            }
            held.remove(b);
            boolean fails = r.nextInt(12) == 0;
            if (!fails) hill.dig(g.tunnel.boxes);
            check(fm.reportChunk("u" + b, g.jobId, g.chunkKey, fails ? ChunkState.DEFERRED : ChunkState.DONE, fails ? "could not reach the chunk" : "cleared", g.leaseEpoch, null).accepted(), "report");
        }
        check(job.status == JobStatus.DONE, "the tunnel gets done, seed " + seed + ": " + job.status + " " + job.statusReason);
        check(most >= 4, "several bots at once: " + most);
    }

    private static void endsWithoutAnOpening() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        FleetManager fm = fleet(clock, new Hill(-20, 70), 2, true);
        FleetJob job = submit(fm, 0);
        for (int i = 0; i < 10; i++) {
            clock.addAndGet(5000);
            check(fm.claimWork("u0", DIM, 0, 64, 0, null).idle, "nothing to start");
        }
        check(job.status == JobStatus.INCOMPLETE && job.statusReason.contains("no opening"), "says why: " + job.status + " " + job.statusReason);
    }

    /** A section dug by a bot without torches goes to one that has some; with none at all it is done in the dark. */
    private static void sharesTorches() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(0, 39);
        FleetManager fm = fleet(clock, hill, 2, true);
        FleetJob job = submit(fm, 0);
        int lit = 0, dark = 0;
        for (int step = 0; step < 2000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            String u = "u" + step % 2;
            WorkGrant g = fm.claimWork(u, DIM, 0, 64, 0, null);
            if (g.idle) continue;
            hill.dig(g.tunnel.boxes);
            boolean none = u.equals("u0") && !g.tunnel.torches.isEmpty();
            if (none) dark++;
            else if (!g.tunnel.torches.isEmpty()) lit++;
            fm.reportChunk(u, g.jobId, g.chunkKey, none ? ChunkState.DEFERRED : ChunkState.DONE, none ? "no torches: 1 missing" : "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE && lit > 0 && dark > 0 && job.statusReason.isEmpty(), "all lit: " + lit + " " + dark + " " + job.statusReason);

        hill = new Hill(0, 39);
        fm = fleet(clock, hill, 2, true);
        job = submit(fm, 0);
        for (int step = 0; step < 2000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            WorkGrant g = fm.claimWork("u" + step % 2, DIM, 0, 64, 0, null);
            if (g.idle) continue;
            hill.dig(g.tunnel.boxes);
            boolean none = !g.tunnel.torches.isEmpty();
            fm.reportChunk("u" + step % 2, g.jobId, g.chunkKey, none ? ChunkState.DEFERRED : ChunkState.DONE, none ? "no torches: 1 missing" : "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE && job.statusReason.contains("no torches"), "done in the dark, and says so: " + job.status + " " + job.statusReason);
    }

    /** One of twelve bots holds all torches: the others asking first does not leave the tunnel dark. */
    private static void waitsForTheOneWithTorches() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(0, 39);
        FleetManager fm = fleet(clock, hill, 12, true);
        fm.setTorches(u -> u.equals("u11") ? 64 : 0);
        FleetJob job = submit(fm, 0);
        for (int step = 0; step < 4000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            String u = "u" + step % 12;
            WorkGrant g = fm.claimWork(u, DIM, 0, 64, 0, null);
            if (g.idle) continue;
            hill.dig(g.tunnel.boxes);
            boolean none = !u.equals("u11") && !g.tunnel.torches.isEmpty();
            fm.reportChunk(u, g.jobId, g.chunkKey, none ? ChunkState.DEFERRED : ChunkState.DONE, none ? "no torches: 1 missing" : "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE && job.statusReason.isEmpty(), "lit by the one that has torches: " + job.status + " " + job.statusReason);
    }

    /** Over a big cave: the floor before the next section, walls and roof when the tunnel is dug, each once. */
    private static void floorFirstOverABigCave() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(0, 39);
        hill.dig(List.of(new int[]{12, 55, -5, 27, 75, 14}));
        FleetManager fm = fleet(clock, hill, 2, true);
        FleetJob job = submit(fm, 0);
        Set<Long> closed = new HashSet<>();
        boolean early = false, digging = true;
        int walls = 0;
        for (int step = 0; step < 4000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            WorkGrant g = fm.claimWork("u" + step % 2, DIM, 0, 64, 0, null);
            if (g.idle) continue;
            digging = job.chunks.values().stream().anyMatch(c -> !c.tunnel.finish && c.state != ChunkState.DONE);
            for (int[] c : g.tunnel.seal) {
                if (c[1] >= 64) { walls++; early |= digging; }
                check(closed.add(Tunnels.key(c[0], c[1], c[2])), "a hole is closed once");
                hill.air.remove(Tunnels.key(c[0], c[1], c[2]));
            }
            if (!g.tunnel.finish) for (int[] b : g.tunnel.boxes) {
                boolean over = b[0] > 16 && b[3] < 24;
                check(!over || hill.solid(b[0] - 1, 63, 4) || hill.solid(b[3] + 1, 63, 4), "a floor leads to where it digs");
            }
            hill.dig(g.tunnel.boxes);
            fm.reportChunk("u" + step % 2, g.jobId, g.chunkKey, ChunkState.DONE, "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE, "done: " + job.status + " " + job.statusReason);
        check(walls > 100 && !early, "walls and roof last: " + walls);
        for (int x = 0; x < 40; x++) for (int z = 0; z < 9; z++) check(hill.solid(x, 63, z) && hill.solid(x, 69, z), "closed all round");
    }

    private static void oldWorkersGetNone() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        FleetManager fm = fleet(clock, new Hill(0, 39), 2, false);
        FleetJob job = submit(fm, 0);
        check(fm.claimWork("u0", DIM, 0, 64, 0, null).idle && job.status == JobStatus.ACTIVE, "waits for bots that know tunnels");
        fm.setTunnels("u1", true);
        check(!fm.claimWork("u1", DIM, 0, 64, 0, null).idle, "which get it");
    }

    private static FleetJob submitMine(FleetManager fm) { return submitMine(fm, 64); }

    private static FleetJob submitMine(FleetManager fm, int reach) {
        AssignmentPolicy policy = new AssignmentPolicy();
        policy.maxBots = 64;
        policy.maxDistance = 0;
        List<ChunkSpec> chunks = new ArrayList<>();
        for (int x = 0; x < 5; x++) for (int z = 0; z < 5; z++) chunks.add(new ChunkSpec("m/" + 16 * x + "," + 16 * z, x, z, 16 * x + 8, 16 * z + 8));
        return fm.submitJob("p", "P", """
                {"id":"p","places":{"areas":{"a":[[0,40,0,79,49,79]]}},"tasks":[{"id":"m","kind":"STRIP_MINE","areaName":"a",
                 "mineBlocks":["minecraft:copper_ore"],"params":{"gap":4,"step":5,"reach":%d}}]}""".formatted(reach), DIM, policy, chunks, List.of(), "Ed");
    }

    private static void stripMine(long seed) {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(500, 510);   // (flat ground here)
        FleetManager fm = fleet(clock, hill, 8, true);
        for (int i = 0; i < 8; i++) fm.setStripMines("u" + i, true);
        FleetJob job = submitMine(fm);
        check(job.chunks.values().stream().allMatch(c -> c.tunnel != null && c.tunnel.strip), "planned as a mine: " + job.tunnelNote);
        Random r = new Random(seed);
        Map<Integer, WorkGrant> held = new HashMap<>();
        int most = 0;
        for (int step = 0; step < 30_000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(500);
            int b = r.nextInt(8);
            WorkGrant g = held.get(b);
            if (g == null) {
                g = fm.claimWork("u" + b, DIM, 40, 64, 40, null);
                if (g.idle) continue;
                var t = g.tunnel;
                check(t.ores.equals(List.of("minecraft:copper_ore")), "told which ore");
                check(!t.route.isEmpty() && t.route.get(0)[1] == 64, "in from the surface");
                boolean dug = true, near = true;
                for (int i = 0; i < t.route.size(); i++) {
                    int[] c = t.route.get(i);
                    if (i < t.route.size() - 1) dug &= !hill.solid(c[0], c[1], c[2]) && !hill.solid(c[0], c[1] + 1, c[2]) && hill.solid(c[0], c[1] - 1, c[2]);
                    if (i > 0) near &= Math.abs(c[0] - t.route.get(i - 1)[0]) + Math.abs(c[2] - t.route.get(i - 1)[2]) <= 40;
                }
                check(dug && near, "the way leads through the dug part, " + g.chunkKey);
                int[] last = t.route.get(t.route.size() - 1);
                check(t.boxes.stream().anyMatch(c -> Math.max(Math.max(c[0] - last[0], last[0] - c[3]), Math.max(c[2] - last[2], last[2] - c[5])) <= 1), "and ends at the section");
                held.put(b, g);
                most = Math.max(most, held.size());
                continue;
            }
            held.remove(b);
            boolean fails = r.nextInt(15) == 0;
            if (!fails) hill.dig(g.tunnel.boxes);
            fm.reportChunk("u" + b, g.jobId, g.chunkKey, fails ? ChunkState.DEFERRED : ChunkState.DONE, fails ? "could not reach the chunk" : "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE, "the mine gets done, seed " + seed + ": " + job.status + " " + job.statusReason);
        check(most >= 6, "many bots at once: " + most);
    }

    private static void stripMineOnlyForBotsThatKnowIt() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        FleetManager fm = fleet(clock, new Hill(500, 510), 2, true);
        submitMine(fm);
        check(fm.claimWork("u0", DIM, 40, 64, 40, null).idle, "not for a bot that knows tunnels only");
        fm.setStripMines("u1", true);
        check(!fm.claimWork("u1", DIM, 40, 64, 40, null).idle, "for one that knows strip mines");
    }

    /** One branch gives up at a lake, another fails for good: the rest of the mine is dug, and the job says so. */
    private static void aFloodedBranchIsLeft() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(500, 510);
        FleetManager fm = fleet(clock, hill, 2, true);
        for (int i = 0; i < 2; i++) fm.setStripMines("u" + i, true);
        FleetJob job = submitMine(fm);
        int lake = 0, bad = 0;
        for (int step = 0; step < 30_000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(2000);
            WorkGrant g = fm.claimWork("u" + step % 2, DIM, 40, 64, 40, null);
            if (g.idle) continue;
            var p = job.chunks.get(g.chunkKey).tunnel;
            if (p.branch > 0 && !p.finish) {
                if (lake == 0) lake = p.branch; else if (bad == 0 && p.branch != lake) bad = p.branch;
            }
            boolean wet = p.branch == lake && lake > 0 && !p.finish, fails = p.branch == bad && bad > 0 && !p.finish;
            if (!wet && !fails) hill.dig(g.tunnel.boxes);
            fm.reportChunk("u" + step % 2, g.jobId, g.chunkKey, wet || fails ? ChunkState.DEFERRED : ChunkState.DONE,
                    wet ? "branch left: water or a cave in the way (bot at 1, 2, 3)" : fails ? "1 left" : "cleared", g.leaseEpoch, null);
        }
        check(lake > 0 && bad > 0, "two branches in trouble");
        check(job.status == JobStatus.DONE && job.statusReason.contains("2 branch(es)"), "done but for two: " + job.status + " " + job.statusReason);
        for (ChunkEntry ce : job.chunks.values()) if (ce.tunnel.branch != lake && ce.tunnel.branch != bad && !ce.tunnel.finish) {
            for (int[] b : ce.tunnel.boxes) check(!hill.solid(b[0], b[1], b[2]) && !hill.solid(b[3], b[4], b[5]), "the rest is dug");
        }
    }

    /** Mines side by side: ten blocks through the rock are all the way up and down again on foot. */
    private static void goesOnInItsOwnMine() {
        AtomicLong clock = new AtomicLong(10_000_000L);
        Hill hill = new Hill(500, 510);
        FleetManager fm = fleet(clock, hill, 1, true);
        fm.setStripMines("u0", true);
        FleetJob job = submitMine(fm, 16);
        int[] at = {40, 64, 40};
        int in = -1, changes = 0;
        Set<Integer> mines = new HashSet<>();
        for (int step = 0; step < 30_000 && job.status == JobStatus.ACTIVE; step++) {
            clock.addAndGet(2000);
            WorkGrant g = fm.claimWork("u0", DIM, at[0], at[1], at[2], null);
            if (g.idle) continue;
            int piece = job.chunks.get(g.chunkKey).tunnel.piece;
            mines.add(piece);
            // (from the surface the next entrance may well be nearer than the end of the stairs)
            if (in != piece && at[1] < 60) changes++;
            in = piece;
            hill.dig(g.tunnel.boxes);
            int[] b = g.tunnel.boxes.get(g.tunnel.boxes.size() - 1);
            at = new int[]{b[0], b[1], b[2]};
            fm.reportChunk("u0", g.jobId, g.chunkKey, ChunkState.DONE, "cleared", g.leaseEpoch, null);
        }
        check(job.status == JobStatus.DONE && mines.size() >= 3, "several mines, all done: " + job.status + " " + mines);
        check(changes == mines.size() - 1, "from below only when its mine is done: " + changes + " changes for " + mines.size());
    }
}

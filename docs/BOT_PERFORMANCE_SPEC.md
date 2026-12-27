# Spec: more bots per server

Status: step 1 (A1, A2, A4, `/fleet perf`) and step 2 (A3, off by default) are built, tested and measured
(see "Results of step 1" and "Results of step 2"); the rest is not built. Written 2026-12-23 against `main` (05ecae4) and the Engine on `speed/512`.

## For the agent who builds this

This file is meant to be enough on its own. Read it all, then `CONTRIBUTING.md` and `docs/FLEET.md`.

**Scope (as it was for step 1).** Build step 1 of "Order of work", report its numbers, and stop. Step 2 (A3) needs the user's yes first, see
"Decision needed". Steps 3 and 4 are separate changes.

**Where.** Branch `feat/bot-performance`, worktree `F:\workflow\Manhattan\.worktrees\bot-performance`. It holds `main`
(05ecae4) plus this file. Do not work in the main checkout. `speed/512` contains all of `main` plus 32 Engine commits and
may be in use by another session: read it, never commit to it. Step 1 needs only a few lines of Rust, so it can start
from `main`.

**Rules from the user**
- One commit per change, pushed to this branch. Never push to `main`, and open no pull request unless asked.
- Never close or kill Minecraft. Stop only processes you started. Install no jars.
- TNT, carpet and rail dupers must keep working. That matters more than any speed gain.
- Keep commands short: run independent checks side by side, and long ones in the background. Skip no tests. Timed runs
  are the exception: they run alone, or the numbers are worthless.
- Report failures and skipped checks plainly. Percentages below are upper bounds, not promises.

**Where the code is** (Java paths under `fleet-server/src/main/java/dev/manhattan/fleet/`)

| What | Where |
|---|---|
| Handling of `hello`, `acceptedPeers`, disconnect | `server/FleetServerMod.java`, `case FleetWire.HELLO` |
| Snapshot and other broadcasts | `server/FleetServerMod.java`, `broadcastSnapshot`, `broadcastToConnected` |
| `/fleet` commands, reload | `server/FleetServerMod.java`, `registerCommands` |
| Settings | `server/FleetConfig.java` |
| Leases, `eligibleTasks`, `snapshot()` | `server/FleetManager.java` |
| Mixins | `mixin/` and `fleet-server/src/main/resources/manhattan-fleet.mixins.json` |
| Wire contract, twice | `FleetWire.java` in `common/` and `rust/core/src/fleet.rs` (`hello_msg`) |
| What the Engine reads | `rust/engine/src/worker/packets.rs` (`handle_server_packet`, `update_snapshot_active`), `entities.rs` |
| Tick-time metrics | `fleet-server/src/benchmark/java/dev/manhattan/fleet/bench/Metrics.java` |

**Commands**, from the worktree. The build needs JDK 25; the portable one is `F:\workflow\Manhattan\tools\jdk-25.0.5+8`.

```
./gradlew :common:workTest :fleet-server:fleetTest
./gradlew :fleet-server:build
cargo test --locked --manifest-path rust/Cargo.toml --workspace
cargo build --release --locked --manifest-path rust/Cargo.toml -p manhattan-engine
python tests/suite/job_check.py --run perf1
python tests/suite/experiments.py run --run perf1 --only "scale_(16|64)" --reps 5 --servers 1
python tests/suite/experiments.py report perf1
```

In Git Bash, set this first. Without the short temp path Gradle fails with "Unable to establish loopback connection":

```
mkdir -p tmp/jt
export JAVA_HOME="F:/workflow/Manhattan/tools/jdk-25.0.5+8" W="$(pwd -W)/tmp/jt"
export TMP="$W" TEMP="$W" JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=$W"
```

Baseline on 2026-12-23, before any change: the Fleet and shared-code tests pass (12 s), and so do the 69 Rust tests of
`core` and `engine`. The error line about an unreadable road database is part of a test. `job_check.py` and the timed
experiments were not run for this baseline.

F: is nearly full: set `CARGO_TARGET_DIR` to a folder on C:. Before a timed run, check that no other suite, dry run or
experiment is running.

## Goal

Run 256 bots on one server at 20 ticks a second, without changing the game for real players or for farms.
TNT, carpet and rail dupers must work exactly as before.

Target: `scale_64` at 15 ms per tick or less on average, and a 256-bot dry run at 45 ms or less.

## What the measurements say

**1. Item drops cost the most.** Tick time of existing 64-bot runs (`tests/suite/experiments.py`, averages of the
runs `sp2` to `ac24`, on a flat world):

| Case | Mean tick | 95th percentile |
|---|---|---|
| `scale_64` | 32-87 ms | 74-276 ms |
| `scale_64_no_drops` | 4-11 ms | 6-20 ms |

**2. At 256 bots, tracking and items take about half of the server thread.** Java Flight Recorder samples of the
supersmelter dry run (`dryruns/supersmelter/run4-mine`, `q.jfr` and `q2.jfr`), with Lithium, VMP and Krypton installed:

| Work | Share of server-thread samples |
|---|---|
| Entity tracking (who sees what) | 27-32 % |
| Item entities ticking | 19-21 % |
| Mob AI | 10-11 % |
| Chunk ticks, including mob spawning | 8-9 % |
| Incoming bot packets | 6-10 % |
| Fleet mod itself | 3-5 % |

Rows are parts of the whole tick and do not add up to 100 %.

**3. The bots themselves are cheap.** In that run a process with 32 bots spent about 10-14 s of tick time per minute,
so all 256 bots needed roughly two CPU cores. Each bot received about 500-600 packets a second.

**4. One path search can take longer than a tick.** In the `nw1` experiments a search averaged 28-32 ms, and 45 ms in
one `tr1` run. Path searches were 73-94 % of the bots' tick time there.

**5. Memory is not a problem yet.** 64 bots used 202-227 MB on a flat world. Real terrain has not been measured.

## Already in place

- Bots run on several threads (tokio) and can be split over several processes.
- Compression is off in dry runs, and logins are staggered.
- Bots share their positions inside one process (`BOT_POSITIONS`), so they do not need the server for that.
- The Engine keeps only items, hostile mobs and falling blocks. It throws every other entity away.

## Part A: Fleet server

### A1. Recognise Engine bots

The Engine adds `"client": "engine"` to the body of its `hello` (`hello_msg` in `rust/core/src/fleet.rs`). The server remembers it for that connection and forgets it on
disconnect. `BotLogin.isBot` is not enough: it only covers `+bot` accounts on online-mode servers.

- A Java client running the Manhattan mod is **not** an Engine bot. A person may be watching its screen.
- The field is optional, so the protocol version stays the same. Document it in `FleetWire.java` too.
- Without the field, everything stays as it is today, so older Engines keep working.
- A player who fakes the field only hides things from themselves. A3 needs more than this field, see there.

### A2. Send bots only the entities they use

Inject into `Entity.broadcastToPlayer(ServerPlayer)` and `ServerPlayer.broadcastToPlayer(ServerPlayer)` (it has its own
override, which handles spectators and must keep doing so). For an Engine bot, return false unless the entity is an item, a hostile mob or a falling block.

- Vanilla's `TrackedEntity.updatePlayer` calls this method. VMP calls `updatePlayer`, so one hook covers both.
- Entities the bot already sees before `hello` must be re-checked once, or they stay visible until something moves.
- The hostile list must match the Engine's `mc26_3_entities.tsv`. Generate it from that file; do not copy it by hand.
- Real players see everything, including all bots. Collisions, mob targeting and farms use the server's own entities
  and do not change.

Upper bound: the 27-32 % tracking share. The real gain is smaller, because items and hostile mobs stay tracked.

**A2b, second step: only nearby items.** Hide items further than 48 blocks from the bot. The Engine goes for drops up to
28 blocks away. Vanilla re-checks visibility only when the entity or the player enters another 16-block section, so the
limit needs that much slack on top. Refuse values from 1 to 47.

### A3. Put bot drops straight into the bot's inventory

When an Engine bot breaks a block of the section it has leased, compute the normal drops and add them to its inventory.
Whatever does not fit drops on the ground as usual.

- Hook the `dropResources` call inside `Block.playerDestroy`, for this one player and position only. Never hook
  `popResource`: pistons, explosions, farms and dupers use it.
- `dropResources` also triggers the block's after-break effects, such as ore experience. Keep those.
- Some blocks override `playerDestroy`. If an override does not reach the hook, that block just drops as today.
- Use `Block.getDrops` with the bot's real tool, so Fortune, Silk Touch and loot tables stay correct.
- Tool wear, hunger, statistics and experience stay vanilla.
- Requires all three: an Engine bot, mode `WORKER`, and a live lease that contains the block.
- Check that the Engine's `Pickup` step ends at once when no item appears, instead of waiting for one.
- Blocks that pop off by themselves (torches, falling sand) still drop on the ground.

This is **not vanilla for bots**: they collect without walking to the item. So it has its own switch, off by default.

Upper bound: the gap between the two `scale_64` rows above. Full inventories bring the drops back, so the gain on a
long job depends on how the bots unload.

### A4. Small Fleet messages for bots

The full fleet snapshot goes to every client every 0.5 to 2 s and grows with the number of bots. The Engine reads only
`jobs[].status` from it.

- Send Engine bots `{"jobs":[{"jobId","status"}]}`, only when it changes and every 10 s as a safety net.
- Do not send them chest, stock, road or hazard updates; the Engine ignores those.
- Cache `eligibleTasks` per job until a lease, section or job changes. It shows up in the 256-bot profile.

Upper bound on the server thread: the Fleet mod's 3-5 %, plus less network traffic.

### Settings

In `config/manhattan-fleet.json`, applied by `/fleet reload`:

```json
{
  "botEntityFilter": true,
  "botItemRange": 0,
  "botDropsToInventory": false,
  "botLeanSnapshots": true
}
```

`botItemRange: 0` means no limit. `/fleet perf` shows the number of Engine bots, tick time, item count and which
switches are on. It is for operators and Fleet editors, like the other `/fleet` commands. Turning a switch off must restore today's behaviour without a restart.

## Part B: Rust Engine

### B1. Path searches off the bot's tick

1. **Now:** run long searches in `tokio::task::block_in_place`, at most `cores - 2` at once. Other bots on that thread
   are no longer held up. The searching bot still waits.
2. **Then:** search on a snapshot in a worker pool while the bot keeps ticking (keepalive, eating, fighting). Store
   sections as `Arc<[u32; 4096]>` and copy one only when it changes, so a snapshot is cheap.
3. Drop a result if its target changed. Check each step against the current world before walking it.

This makes bots react faster. It does not relieve the server.

### B2. Fewer searches

Remember a failed search (start area, target, budget) until a block near it changes or 5 s pass. The profiles show
searches repeated for the same walk.

### B3. Discard packets early

Read the packet number first and return for unused ones before copying the rest. The gain is small: packets took about
1.5 s per minute for 32 bots.

### B4. View distance by task

Ask for 8 chunks while travelling and 5 while working. **Experiment only:** at 2 chunks, bots once stood still because
their section was never loaded.

### Not now

- **One shared world for all bots.** Each bot predicts its own digs and placements before the server confirms them, so
  a shared copy needs a private layer per bot. Memory use does not justify that yet. B1 step 2 is the groundwork.
- **One thread per bot.** 256 bots need about two cores, and tokio already spreads them.

## Order of work

| Step | Content | Continue when |
|---|---|---|
| 1 | A1, A2, A4 and `/fleet perf` | tests pass and the tracking share has dropped; then report and stop |
| 2 | A3 behind its switch, **after the user's yes** | `scale_64` is at 15 ms or less with it on |
| 3 | B1 step 1, B2 | no bot tick is held up by another bot's search |
| 4 | A2b, B1 step 2, B3, B4 | each only if a new profile shows it is worth it |

Part B should start from `speed/512`, or from `main` once that is merged. That branch changes the same Engine code.

## Tests

**Correctness**
- Unit tests: recognition on `hello` and disconnect, the entity filter, and the three conditions of A3.
- A normal player beside 16 bots sees all of them, and all animals and items.
- TNT, carpet and rail dupers give the same output per 1,000 ticks with the mod's switches on and off.
- A3: Fortune, Silk Touch, a full inventory, a chest with contents, and a block outside the lease.
  The items gained must equal what vanilla would have dropped.
- The full suite and `job_check.py` pass as before.

**Speed**
- `experiments.py run --category crowding --reps 5 --servers 1`, comparing each switch on and off. `--engine-b` compares
  Engines, so the runner needs a matching option for server settings.
- New case `scale_256`, and a real-terrain dry run with 64, 128 and 256 bots.
- Record tick time (mean and 95th percentile), blocks per minute, item count, packets per second and Engine memory.
- Do not run it beside a suite or another dry run.

## Done, for step 1

- All tests of the changed parts pass, and `job_check.py` passes as before.
- With all three switches off, `scale_64` is the same as on `main` within the run-to-run spread. That spread is wide
  (32-87 ms in old runs), so compare fresh runs from the same day.
- A table with each switch on and off: mean tick, 95th percentile, and the tracking share from a flight recording.
- Dupers and the "normal player beside 16 bots" case checked, or listed plainly as not checked.
- `docs/CHANGELOG.md`, `docs/FLEET.md` and `docs/COMMANDS.md` updated, and the status line of this file.

## Results of step 1

`scale_64`, 2026-12-24, Engine of this branch, five runs per row on fresh servers in rotating order, one server at a
time, without VMP or Lithium. Medians, with the lowest and highest run:

| Server | Mean tick ms | 95th percentile ms | Tracking share | Item share |
|---|---|---|---|---|
| `main` | 75.5 (71.5-96.8) | 139 (131-168) | 49 % | 31 % |
| both switches off | 79.2 (75.5-105.0) | 147 (131-186) | 51 % | 30 % |
| only `botEntityFilter` | 65.7 (62.8-83.4) | 126 (121-164) | 50 % | 28 % |
| only `botLeanSnapshots` | 74.5 (69.7-102.2) | 150 (129-202) | 51 % | 29 % |
| both on (default) | 66.3 (63.7-83.9) | 129 (125-160) | 51 % | 28 % |

- Both on against `main`, repeat by repeat: 8.3 ms less per tick (95 % interval 5.9 to 10.8), about a tenth. All of it
  comes from `botEntityFilter`; `botLeanSnapshots` shows no measurable gain with 64 bots.
- **The tracking share did not drop.** About 2,400 items lie about and stay tracked for every bot. In time, tracking
  went down by about 3 ms per tick.
- Both off is within the spread of `main`, but its median is 3.7 ms higher. In 7 of the 10 runs with
  `botEntityFilter` off, about 4-5 % of the samples stood in `BotView.hides`, which is asked for every pair of an entity
  and a player. Whether that is a real cost or only where the profiler puts the time is open.
- Other programs ran during the test: the user's Minecraft all the time, builds of another project during 21 of 25 runs.
- Not measured: 128 and 256 bots, real terrain, packets per second, and the Engine of `speed/512`.

## Results of step 2

`scale_64`, 2026-12-24, five runs per row in rotating order, one server at a time, without VMP or Lithium. Medians, with
the lowest and highest run:

| Server | Mean tick ms | 95th percentile ms | Tracking share | Item share | Items lying about | Job s |
|---|---|---|---|---|---|---|
| `main` | 69.1 (67.9-76.5) | 125.5 (124.3-140.0) | 49 % | 30 % | 2468 | 156 (149-159) |
| step 1 (default) | 63.1 (60.5-66.9) | 117.8 (112.9-130.4) | 48 % | 30 % | 2415 | 150 (142-167) |
| step 1 and `botDropsToInventory` | 9.6 (8.7-10.0) | 17.9 (17.0-18.4) | 7 % | 1 % | 1 | 109 (107-122) |

- **The target of 15 ms is met.** The server keeps 20 ticks a second with the switch on; `main` came to 9.5.
- No deaths and no block changed outside the job in any run; every block was broken once.
- `bot_view_check.py`: 52 of 52, with and without VMP, Lithium and Krypton. The same blocks give the same items, ore
  experience, tool wear and hunger with the switches on and off; TNT, carpet and rail dupers agree within 0.1 %.
  `job_check.py` with the switch on: 36 of 36. Fleet tests: 108 of 108.
- The user's Minecraft ran during all 15 runs.
- Not measured: 128 and 256 bots (the 256-bot dry run of the target is open), real terrain.

## Decision needed

**Decided 2026-12-24: the user said yes to building A3.** It stays off by default. The question was: may bots receive their drops directly (A3)? It is the largest expected gain, but bots then no longer collect items the
vanilla way. Real players and dupers are not affected.

# Spec: more bots per server

Status: proposed, nothing built yet. Written 2026-12-23 against `main` (05ecae4) and the Engine on `speed/512`.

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

The Engine adds `"client": "engine"` to its `hello`. The server remembers it for that connection and forgets it on
disconnect. `BotLogin.isBot` is not enough: it only covers `+bot` accounts on online-mode servers.

- A Java client running the Manhattan mod is **not** an Engine bot. A person may be watching its screen.
- Without the field, everything stays as it is today, so older Engines keep working.
- A player who fakes the field only hides things from themselves. A3 needs more than this field, see there.

### A2. Send bots only the entities they use

Inject into `Entity.broadcastToPlayer(ServerPlayer)` and `ServerPlayer.broadcastToPlayer(ServerPlayer)` (it has its own
override). For an Engine bot, return false unless the entity is an item, a hostile mob or a falling block.

- Vanilla's `TrackedEntity.updatePlayer` calls this method. VMP calls `updatePlayer`, so one hook covers both.
- Entities the bot already sees before `hello` must be re-checked once, or they stay visible until something moves.
- The hostile list must match the Engine's `mc26_3_entities.tsv`. Generate it from that file; do not copy it by hand.
- Real players see everything, including all bots. Collisions, mob targeting and farms use the server's own entities
  and do not change.

Upper bound: the 27-32 % tracking share. The real gain is smaller, because items and hostile mobs stay tracked.

**A2b, second step: only nearby items.** Hide items further than 48 blocks from the bot. Vanilla re-checks visibility
only when the entity or the player enters another 16-block section, so the limit needs that much slack. First confirm
the longest distance at which the Engine goes for a drop.

### A3. Put bot drops straight into the bot's inventory

When an Engine bot breaks a block of the section it has leased, compute the normal drops and add them to its inventory.
Whatever does not fit drops on the ground as usual.

- Hook the `dropResources` call inside `Block.playerDestroy`, for this one player and position only. Never hook
  `popResource`: pistons, explosions, farms and dupers use it.
- Use `Block.getDrops` with the bot's real tool, so Fortune, Silk Touch and loot tables stay correct.
- Tool wear, hunger, statistics and experience stay vanilla.
- Requires all three: an Engine bot, mode `WORKER`, and a live lease that contains the block.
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
switches are on. Turning a switch off must restore today's behaviour without a restart.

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
| 1 | A1, A2, A4 and `/fleet perf` | tests pass and the tracking share has dropped |
| 2 | A3 behind its switch | `scale_64` is at 15 ms or less with it on |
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

## Decision needed

May bots receive their drops directly (A3)? It is the largest expected gain, but bots then no longer collect items the
vanilla way. Real players and dupers are not affected.

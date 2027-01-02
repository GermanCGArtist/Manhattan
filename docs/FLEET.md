# Fleets: many bots, one job

A **fleet** is several Manhattan clients on one server that share the work of a project. The server runs the
companion mod [manhattan-fleet-server](https://github.com/GermanCGArtist/manhattan-fleet-server); without it,
Manhattan stays a solo bot and nothing here applies.

## Setting it up

1. Put `manhattan-fleet-server-<version>.jar` (and Fabric API) on the server. Fleet servers 0.2.0+ need
   Manhattan 2.15.0+ on every client, and the other way round (protocol v2; an older peer gets a clear message
   naming both versions).
2. On each bot, open the workspace (J) → Fleet, and choose its role under **This client**:
   - **Worker** claims chunks and works on them, also while no editor is online;
   - **Editor** submits and steers jobs (needs op level 2, or an entry in `editors` of `config/manhattan-fleet.json`);
   - **Editor + Worker** does both; **Local** ignores the fleet.
3. As editor, open **Jobs**, choose a job and press **Run on the fleet**, or tick several and press **Add to fleet
   queue**. Each goes to the end of the queue. The job is cut into chunks (16 x 16 by
   default, embedded in the job so every worker cuts the same way) and the workers start at once.

The Fleet page shows what each worker does, the chunks on the map, and on a worker how many reports are still
waiting for the server.

## Bots without a Minecraft account

On your own server with `online-mode=true`, the Fleet mod can let registered bots in without a paid account. People
still log in through Mojang as always. It is off until you turn it on. Only the console and owners (op level 4) can use
these commands:

| Command | What it does |
|---|---|
| `/fleet bots add <count>` | registers `+bot001`, `+bot002`, ... and writes the pairing file |
| `/fleet bots enable` / `disable` | turns bot login on or off; off kicks the bots |
| `/fleet bots cap <n>` | how many of them may be online at once (16 at first) |
| `/fleet bots status` | on or off, who is registered, how many are online |
| `/fleet bots remove <name>` | takes a bot off the list and kicks it |
| `/fleet bots rotate` | makes a new secret, kicks every bot; pair again afterwards |

Setup: `add`, `enable`, then copy `config/manhattan-fleet-bots-pairing.json` to the PC that runs the bots. In
Mods und Bots, enter the server's address under **04 ACCOUNTS → FLEET BOTS** and import the file (or run
`mub account import-fleet-bots <file> --server <address>`). Then delete the file on both sides. **It holds the secret: whoever has it can join as one of your bots.** If it may
have leaked, run `/fleet bots rotate`.

- `+` cannot be part of a Mojang name, so a bot never meets a real player's name, inventory or rights.
- The bots need no whitelist entry and take no player slot. Bans apply to them (a name can be banned once it has joined).
- A bot is never a Fleet editor or an operator. `/op +bot001` prints vanilla's success line, but the log says it was
  not done.
- A new bot starts at the world spawn with nothing.
- With `online-mode=false` bot login does nothing: such a server lets anyone in under any name.
- A broken `config/manhattan-fleet-bots.json` turns bot login off and is left as it is. After editing it: `/fleet reload`.

- The bots can only join the server they were imported for, and only with the launcher's built-in Engine. After
  `add` or `rotate`, import the new pairing file; the launcher keeps the accounts it has.

Checks: `python tests/suite/bot_login_check.py`, `bot_login_launcher_check.py` (the launcher's bots) and
`bot_walk_check.py` (16 bots with nothing walk from world spawn and do a real job).

## Many bots on one server

An Engine says in its hello that it is one, and the Fleet server then leaves out what an Engine would throw away. Every
other client is treated as before, also a Java client that works for the fleet and an Engine older than this. The
switches are in `config/manhattan-fleet.json`; the first two are on by default, the third is off:

| Switch | On |
|---|---|
| `botEntityFilter` | Engine bots are sent only items, hostile mobs and what those ride, fish and falling blocks: no players, other animals, arrows or minecarts. |
| `botLeanSnapshots` | Engine bots get the job states when they change (and every 10 s), not the full snapshot, chests, stock and hazards. Roads are sent once for each Engine, then only what changes. |
| `botDropsToInventory` | What an Engine bot breaks goes straight into its inventory, and what does not fit falls to the ground. |

After an edit run `/fleet reload`; a restart is not needed, and off is what the server did before. `/fleet perf` shows
the number of Engine bots, the tick time over the last 100 ticks, the items lying about and the switches.

The first two only change what is sent to an Engine bot. `botDropsToInventory` is **not vanilla for the bots**: they
need not walk to their items. It needs all three: an Engine bot, mode `WORKER`, and a live lease on the section with
the block. Fortune, Silk Touch, tool wear, hunger, statistics and ore experience stay as they are. The contents of a
chest, falling sand and torches that pop off still land on the ground. Pistons, explosions, farms and dupers do not go
through it.

Check: `python tests/suite/bot_view_check.py --old-engine EXE [--mods FOLDER]` (what 16 bots and a normal client are
sent, with the switches on and off; where the drops of the same blocks go; TNT, carpet and rail dupers both ways). Load: `experiments.py --arm`, see
[EXPERIMENTS.md](EXPERIMENTS.md).

## The queue (fleet server 0.3.0+, Manhattan 2.23.0+)

Jobs run **in order, top first**. The top job takes every bot it can use (up to its *max bots*, and only as long
as it has a free chunk for that bot); the bots left over go to the next job, and so on. When a chunk is done the bot
asks again and gets the topmost job that has work for it, so the queue moves down on its own as jobs finish.

- **Reorder** by dragging a job by its `#n` handle onto another job, or with `^` / `v` and *Move to top / bottom*
  in the job's `...` menu. New jobs go to the end.
- **Start only after the jobs above** (in `...`) makes a job wait until every job above it is finished, for steps
  that need the one before (clear the area, then build).
- **Pause** keeps a job in its place; its bots move on to the next job.
- **Range** (in `...`): the farthest a bot may be from the job to get a chunk. 0, the default, means any distance.
  Older jobs had a hidden 500-block limit, which kept far bots off them without saying so.
- A job no bot works on says why, for example `waiting for a free bot: 3 busy on jobs above`,
  `waits until job_168 (and every job above) is finished` or `manhat_02: too far (812 > 500 blocks)`.

### Assigning a bot

**Assign bot...** on a job (or the job picker on a bot in the Workers tab) pins the bot to that job. A pinned bot
works only on that job, whatever its place in the queue, its range, tags or *max bots*, and stays on it through
deaths, reconnects and server restarts. The pin ends when the job is finished, cancelled or cleared, or when you
pick **Queue (top job first)** for the bot again. Pinned bots show as *(assigned)* on the job and **ASSIGNED** on
the bot. A bot busy on another job finishes its chunk there first.
While its job is running but has nothing to hand out (its last chunks wait for a retry, or are all in work), a pinned
bot helps the queue and comes back after that chunk once its job has work again (fleet server 0.10.2+). A paused
pinned job keeps its bots waiting.

Before 0.3.0 assigning only moved the bot once: after its next death or reconnect it went back to its old job,
which is why an assigned bot could look like it ignored the assignment.

### Why a bot is idle

Every bot in the Workers tab shows what it is doing (`Doing: ...`) or why it is idle (`Why idle: ...`), for
example `pinned to job_170, which is paused` or `job_169: needs pool tag 'mine'; job_170: no chunk left to
hand out`.

A bot that makes no progress on a chunk (it moved less than 3 blocks and its step did not change) for
**Hand a chunk back after N min** (Settings tab, default 10, 0 = never) gives the chunk back to the queue so
another bot can take it. Sleeping counts as progress.

### Changing workers while a job runs

- **Max bots `-` / `+`** changes how many bots may work on a pool job at once. Lowering it is graceful: the extra
  bots finish the chunk they are on first. Assigned bots do not count against it.
- **Take a bot off this job** (in `...`) takes a bot off at once: its chunk goes back to the queue and its pin ends.
- **Hold / Resume** per bot takes it off all work until resumed; **Release chunk** hands its current chunk back.

Server admins can do the same from the console: `/fleet queue`, `/fleet move <jobId> <up|down|top|bottom>`,
`/fleet pin <bot> <jobId>`, `/fleet unpin <bot>`, `/fleet workers` (with pins and idle reasons),
`/fleet scale <jobId> <maxBots>`, `/fleet add <jobId> <bot>`, `/fleet remove <jobId> <bot>`,
`/fleet hold <bot>`, `/fleet unhold <bot>`.

## Keeping many jobs in order

The Jobs page has folders, an archive and a search ([WORKSPACE.md](WORKSPACE.md#jobs)). Archived jobs leave every
other list. Deleted jobs go to the Liskov trash (F8) and can be restored there. The folders are kept in `_library.json`
next to the job files; the job files stay where they are.

## Load of many Engine bots

These settings in `config/manhattan-fleet.json` spare the server work for bots of the Rust Engine; players are not affected:

- `botPacketFilter` (true): bots are not sent what they only could see or hear (particles, sounds, swings, light, ...).
  With 64 bots the network threads went from 25 cores to 2.
- `botTrackingTicks` (10): the pass over all entities that every move causes is done every 10 ticks for a bot.
- `botSimulationDistance` (4) and `botViewDistance` (6): how many chunks around a bot tick and stay loaded. Without them
  a bot counts like a player: at `view-distance=32` and `simulation-distance=16` one bot kept 4,489 chunks loaded and 1,089
  ticking, with them 225 and 81 (C2ME 0.4.2-alpha.0.134). They only make the server's distances shorter, 0 turns one off,
  and the view distance is never below the simulation distance. Where a player is near, the player's distances count.
  Farms and furnaces that only a bot keeps running stop beyond 4 chunks. `/fleet reload` applies a change at once.
  Checked by `tests/suite/bot_distance_check.py`.

## Tunnels

Bots of the Rust Engine dig a long, narrow, mostly covered dig as a **tunnel**: only from its open faces, never
straight down or sideways into the hill.

- **What counts.** The server joins digs of one phase that touch, so the copies of an exported tunnel are one tunnel.
  Trenches, pits and halls are dug as before. *Dig as a tunnel (fleet)* in the task editor (or `tunnel` on a script's
  task) is **automatic**, **always** or **never**.
- **Where it starts.** At every opening a bot reaches on foot without digging: the ends, a valley, a cave that leads
  outside. A tunnel **without an opening is not dug**; its sections fail with "no opening: dig an entrance to the
  tunnel, then retry the failed chunks". Bots never make a ramp of their own.
- **How the work is shared.** The tunnel is cut into slabs 4 blocks long, wide ones into lanes about 5 wide. A slab
  is handed out once an opening or a finished slab is next to it, so a road tunnel has work for 3 bots at every face.
  Behind the face other bots finish the slabs: close holes into caves, clear leftovers, set torches. Then they go on
  to the next job.
- **What a bot may dig:** its slab, the open tunnel, and blocks it placed itself. Without a way it waits, tries
  another opening and hands the section back; the reason names where it stood.
- **Mobs.** Torches are set so that no floor cell stays dark, and they stay when the job is done. Dark holes into
  caves are closed with cobblestone, or with another common block when there is none (that replaces air, water and lava
  just outside the profile). Bots fight what comes anyway and leave endermen alone. They use a shield if they have one
  (`MANHATTAN_SHIELD=0` turns that off).
- **Caves under the floor** are closed before anyone digs on behind them. Over a big cave only the floor is closed at
  first; walls and roof follow when the tunnel is dug, so the blocks last to the other side. A cave that is a way in is
  closed once the tunnel leads there from an entrance.
- **Water** from above, from the side or in at an opening is held back at the source. With a lake over the roof the whole
  roof is closed.
- **What to put in the chests:** torches (about one for every 20 blocks of a tunnel up to 5 wide, two for wider ones)
  and 64 cobblestone or so per bot. When the torches run out, digging goes on and the job shows a warning. The same goes
  for cobblestone; but where the floor over a cave cannot be closed, the tunnel behind it is not dug.
- Sand and gravel over the roof fall in; the bots clear what lands in the tunnel.

Java clients get no tunnel sections. Clients with an older version, and the solo client, dig as before.

## Strip mines

A **strip mine** step (`STRIP_MINE`) looks for ore the way a player does: a stair shaft from the surface, a corridor on
every level, and 1x2 branches to both sides. Only bots of the Rust Engine dig it, on a Fleet server.

- **The area** is the rock to look through, for copper for example Y 32 to 57. The shaft begins on the ground over it, where it is
  dry and leads down with the least water, lava and cave beside it. Without such a place the sections fail and say so. Keep the area
  out from under your builds: the shaft comes up somewhere over it. An area longer than 160 or wider than two branches gets several shafts.
- **Settings** (step editor, or `params` of the task): `gap` 3 blocks of rock between branches, `step` 4 blocks from level to
  level, `reach` 64 blocks a branch goes from the corridor. `mineBlocks` names the ores; list the deepslate kinds too.
- **Which ore is taken.** A bot takes an ore block only once a face of it is uncovered and in sight, then follows the vein up to 3
  blocks from the branch, one deep in the floor. The plan never looks at ore either: a branch through empty rock is dug to its end.
- **How the work is shared.** Every branch is a face of its own, so one shaft keeps dozens of bots busy once its corridors
  are open. The first minutes are slow: one bot can dig the shaft. Each bot lights and closes what it has dug.
- **Between two levels.** Ore that another level walks on is left, or a hole would cut its corridor. A hole that is there all the
  same gets a floor of cobblestone from the first bot that comes to it.
- **Several mines.** A bot goes on in the mine it is in until that one is done: the next one is all the way up and down again.
- **Water and caves.** Bots close water behind the face and lay the floor over a cave. A branch that takes them more than 45 seconds
  of that is left where it stands, like one that fails; the job ends as done and says how many branches end early.
  Water that only runs down the stairs does not stop the digging. Keep the area well under lakes all the same: bots get shut in
  below one. A bot that twice gets to no section from the same place rests for ten minutes, so nobody waits for its section.
- **Mobs.** A branch that killed a bot twice is left. There is often a spawner beside it.
- **Storage.** What is dug goes to the job's dump chests, cobblestone too: about 19 blocks for one ore. A bot goes to the nearest
  chest with room on the floor it is on, and all bots of an Engine know the full ones. At the end of the job each bot brings in what
  it still carries, but for its tools, food, torches and a stack of cobblestone.
- **Chests need** pickaxes (Fortune pays), food, and a torch for every 19 blocks of branch.
- With `botDropsToInventory` on, the drops of the branch and of the ore beside it go straight into the bot's inventory.

## Filling water

A task of the kind `FILL_WATER` turns the water in its area into blocks: a pond, a harbour, a piece of the ocean.

- **What is filled.** Every cell that holds water, from the bed to the surface, with seagrass, kelp and ice, and blocks that are
  waterlogged. Nothing outside the area is touched, and the shore and the bed are not dug.
- **With what.** The task's `block`, any full block; without one, what the bots have. Put it into the project's restock chests, and
  spread those round the area: on open water most of the time goes into the way to the chests. A bot carries about 2,000 blocks.
- **Other fluids.** `"params": {"fluids": ["lava"]}` fills lava and leaves water, `["water", "lava"]` fills both. Without it only
  water is filled. Lava is filled from the edge and through dry shafts, so it is several times slower.
- **Caves.** Where the area holds open water, water in caves under the bed stays. `"params": {"caves": true}` fills it too; the
  bots dig down to it for that. In an area without open water flooded caves are filled in any case.
- **How it goes.** A bot dives to the lowest open layer, fills all it can reach and rises with the fill. Its own column stays open to
  the surface until last: that is its way to air. No scaffold is built. One bot works in each 16x16 section, so up to one bot
  a section has work at a time.
- **Waterlogged fences, bars, ladders and stairs** come last, each through a dry shaft: about 5 seconds apiece.
- **Mobs.** Bots hit what comes close and do not swim after it. A fish or squid in the last cell is killed.
- **Sand and gravel** that hang over water may come down when the block beside them changes, also just outside the area.
- **Many bots.** Minecraft crushes players with 24 others in the same spot: spread more than that over several chests at the start.

`DRAIN` takes water away instead.

## When chunks fail

A job ends **DONE** once every chunk is done or failed. The Fleet page lists such a job under
**Finished** as not finished, with the reasons grouped (fleet server 0.2.3+), for example
`12x 40 left next to water or lava (fill the water, then retry the failed chunks)`.

- A chunk fails after 3 tries that did not finish it (`maxChunkRetries` in `config/manhattan-fleet.json`). A run
  that ends with an error only counts as one try (Manhattan 2.16.12+; before, it failed the chunk at once, so a
  schematic job could end "DONE" with most placements never built).
- `clear_area` seals water and lava next to the blocks it mines when it may place blocks and carries junk
  (cobblestone, dirt, ...); flowing water or lava is sealed at the source that feeds it, not cell by cell. A chunk whose leftovers all touch water or lava is no longer reported done.
- **Retry failed chunks** under the job (or `/fleet retry <jobId>` on the console) puts the failed chunks back in
  the queue with fresh tries; an INCOMPLETE job becomes active again. Fix what the reasons say first.
- A job whose chunks are all settled but some FAILED ends **INCOMPLETE**, not DONE (manhattan-fleet-server 0.8.0+):
  the Fleet panel shows "INCOMPLETE · done/total, N failed" in the warning colour. **Clear finished** keeps such a
  job; retry its failed chunks or cancel it.

## What the fleet guarantees

- **A chunk is finished once.** Every lease carries an *epoch*. When a worker's lease runs out (no heartbeat for
  30 s) and another worker takes the chunk, the first worker's late report is refused, so it can never overwrite
  the new owner's work. A lease that ran out while nobody took it can still be reported: the work counts.
- **No report gets lost.** Chunk reports go into an outbox (`config/manhattan-fleet-outbox.json`) and are resent
  with backoff until the server acknowledges them, also after a disconnect or a restart of the game. The server
  remembers the last message per chunk, so a resent report is answered, never applied twice.
- **A dropped bot gets its chunk back.** On a disconnect the chunk waits 60 s for its owner (rejoin grace); an idle
  worker may take it over when nothing else is left. A bot that dies loses its chunks at once (they go back to the
  queue) and its chest locks and reservations are released.
- **The server survives its own restart.** The state (`<world>/data/manhattan-fleet.json`) is written by a
  background thread; the previous good file is kept as `.bak`. A file that cannot be read is moved aside
  (`.corrupt-<time>`), the backup is used, and nothing is overwritten. Projects are stored once per hash in
  `manhattan-fleet-projects/`. Held workers, tags, shared hazards and chest stock come back after a restart.
- **No idling between chunks.** A finished chunk is answered with the next lease in the same round trip.
- **Finished chunks stay finished.** Every lease names the chunks of its task the fleet has done, and the bot keeps
  its blocks out of them, also those another bot finished (no bridges or pillars over a finished trench). When a
  water fill places blocks over a done `clear_area` chunk of the same job, that chunk opens again (at most twice) and
  the dirt is dug out (manhattan-fleet-server 0.10.0+, Manhattan 2.37.0+).

## Bots that see each other

Midtown knows where the other bots are: the players the client sees, plus the next steps of every nearby bot's
path, which the fleet server relays (path intents, at most 4 a second, within 160 blocks).

- Paths avoid cells another bot stands in (expensive) and cells on its intended path (a little more expensive),
  so bots spread out instead of queuing in one lane.
- A block another bot stands on, or a cell its body fills, is never broken or built into, also by `clear_area`.
- When another bot stands on the next step, a bot waits instead of walking into it. The bot whose id sorts first
  has the right of way and waits up to 2.5 s; the other gives way after 0.6 s and routes around. Detours around
  bots do not count as failed replans, and a bot that is blocked for good falls back to the normal stuck handling.

## Sharing what one bot learns

- **Deaths:** where a bot died is shared with the whole fleet; every planner avoids that place for three hours,
  exactly like the bot's own deaths.
- **Chest stock:** what a bot sees inside a chest, barrel or shulker box it opens is shared. Before a supply trip
  a bot reserves what it is going to take (90 s), and bots pick chests that still have unreserved stock first, so
  four bots do not all walk to the same last stack.
- **Chest state and locks:** empty/full chests are shared, and only one bot at a time uses a chest.

## For developers

- The wire contract is `dev.manhattan.fleet.wire.FleetWire`, kept byte-identical in both repositories; both test
  suites compare it with the sibling checkout. Change it in both places and raise `PROTOCOL_VERSION` when an older
  peer could misread a message.
- Client: `FleetClient` (connection, leases, outbox, relays), `FleetOutbox` (pure Java), `FleetWorker` (the worker
  state machine: DISABLED, IDLE, STARTING, WORKING, COOLDOWN), `FleetChestWatcher` (stock), `PeerTraffic`
  (`dev.midtown.plan`, what planners and the yield rule read).
- Server: `FleetManager` (jobs, leases, epochs, owner index, hazards), `ChestCoordinator` (locks, stock,
  reservations), `FleetStore` (persistence), `FleetServerMod` (networking).
- Tests: `FleetServerTest` / `FleetReliabilityTest` in the server repo (including a seeded chaos simulation of up
  to 32 bots with message loss, duplication, reordering, disconnects, deaths, stalls and server restarts),
  `FleetClientTest` and `MidtownPeerTest` here, and the Deming fleet scenarios (`tests/deming/bench-fleet-*.json`,
  see [DEMING_BENCHMARKS.md](DEMING_BENCHMARKS.md)).

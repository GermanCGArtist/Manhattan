# Manhattan test suite (design)

> **Status note (2026-12-21).** This page keeps the design and the first measurements. The suite has since grown to
> 32 families and 3,384 cases (fixed plus a fresh random sample per batch). The newest pass counts, failures and
> real-job results are in [VALIDATION.md](VALIDATION.md); open problems are in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

Speed, combat, recovery and other measurements on real jobs: [EXPERIMENTS.md](EXPERIMENTS.md).

Status: **design agreed 2026-11-26; first version built the same night; first full run 2026-11-27** (25 families,
generator, checker, runner and report in `tests/suite/`; fleet cases and the endurance suite are not built yet).
Results of the first run: [First run](#first-run-2026-11-27). This is the plan for a large generated test suite run through
Deming. The existing levels (`build.bat`, `tests\ingame\run.bat`, `tests\deming\waves.py`) stay as they are; see
[TESTING.md](TESTING.md) and [DEMING_BENCHMARKS.md](DEMING_BENCHMARKS.md).

Goal: find where Manhattan is slow, fragile or wrong across many situations, and see whether a change made it
better or worse. Not a per-commit gate.

## Running it

```
python tests/suite/generate.py --smoke                  # one case per family -> tmp/suite/cases
python tests/suite/run.py -j 25                         # smoke gate
python tests/suite/generate.py                          # about 2500 cases
python tests/suite/run.py -j 32                         # full run, 3-4 h
python tests/suite/report.py tmp/suite/runs/<run> tests/suite/baseline/summary.json   # compare
python tests/suite/merge.py --cases tmp/suite/cases tmp/suite/runs/<out> <run> <rerun>   # join a partial rerun
python tests/suite/generate.py --list                   # families and parameters
```

Build both jars first with `build.bat testBridgeJar`. Regenerate cases after changing the generator. Archived cases retain the exact scripts from their run. A matching case ID identifies the family, parameters and seed. Compare the saved scripts and setup when comparing runs across generator changes.

Travel by itself cannot change blocks. Generated cases grant specific work where needed. Climbing and tall clears use an explicit pillar, high descents clear a column, and the submerged player opens the lid before waiting for the escape helper. Exposed ore work has five dirt blocks for access and a bounded mining selection. Gravity loads are part of the dig selection. Sealing explicitly permits plugs beside the selection.

The runner stages local jars with per-case names and uses the Gradle cache for the configured Fabric API when available. The bridge saves `suite-result.txt` before printing its result so an immediate exit cannot lose the server checks.

A run folder `tmp/suite/runs/<time>/` holds `report.md`, `summary.json`,
`results.jsonl`, the cases it used, the logs of passing games and the whole game folder (world, log, telemetry) of
every failing one. Copy a run's `summary.json` to `tests/suite/baseline/` to make it the baseline.

How a case runs: `-Dmanhattan.benchmark=suite -Dmanhattan.suite.case=<case.json>` (and
`-Dmanhattan.suite.seed=N` for real terrain). The test bridge (`SuiteCase.java`) runs the setup commands on the
server, starts the script, and when it ends checks the world and logs
`SUITE_RESULT id=... pass=... script_pass=... checks=... elapsed_ms=... reason=...`.

## Overview

| | suite | endurance |
|---|---|---|
| size | about 2500 cases | a handful of runs |
| length of a case | under 10 min | the equivalent of about 24 h of play |
| started | on demand | on demand, on its own |
| where | `tests/suite/` in this repository | `tests/suite/endurance/` |

## Cases are generated, not written

About 25 **families**, each a parameterised scenario. A generator expands each family's parameters into cases.

- Areas covered: navigation and parkour, digging and clearing, schematic building, survival, fleet, and families
  that **combine** them (e.g. a schematic build with water in the way, hunger, a mob and a nearly empty inventory).
- Expansion: **pairwise** combinations of each family's parameters (every pair of values appears at least once),
  plus a hand-picked list of hard combinations. A full cross product would be millions of cases.
- A case is a family name + a parameter set + a case seed. Its id is stable (`family/hash`), so results can be
  compared across runs.
- The generator writes Deming wave files at run time; generated specs are not committed. What is committed: the
  family definitions, the generator, the checker and the baseline summary.

## Terrain

- **Flat built setups**: the current benchmark world (`manhattan-benchmark`, seed 20261109), with the family
  building its setup at 100 -60 100. Exact checks.
- **Real world seeds**: a fixed list of seeds with caves, mountains, oceans, rivers and villages, with fixed
  coordinates for each. Looser checks (reached the target, area cleared, nothing broken outside it).

## Pass check

One shared **checker** instead of a condition per case. Each family declares the end state it expects:

- blocks match the schematic / the area is empty / the cells are dry, compared block by block;
- the player is alive and at the target, items are in the named chest, the inventory holds what the want-list says;
- nothing outside the allowed region changed (where the family names one).

Every case also fails on a death (unless the family allows deaths), on being stuck longer than the family's limit,
or on running past its timeout. The result line extends today's `BENCHMARK_RESULT` with the case id and the
checker's verdict.

## Metrics

Per case: pass, elapsed, blocks moved, stuck count, interrupts handled, deaths, plus the checker's reason on a
failure. The **baseline** is a small per-case results JSON committed in `tests/suite/baseline/`. Raw logs,
screenshots and snapshots stay under `%LOCALAPPDATA%\deming` and only the last 5 runs are kept.

**Regressions** are judged per family, not per case (single cases are too noisy): a family's median elapsed or
its stuck rate moving by more than its usual spread across runs is flagged.

## Flaky cases

A failed case is rerun once. A fail followed by a pass is reported as **flaky**, in its own list, never as a pass.

## Reproducing failures

Minecraft is not fully deterministic (mob AI, random ticks, chunk load timing), so a rerun may pass. Therefore:

- world seed, case seed and game rules are fixed; random ticks, mob spawning, weather and the daylight cycle are off
  unless the family turns them on;
- on a failure the world is saved as a snapshot and the bot's trace (plans, steps, interrupts) is written next to
  the logs;
- the report gives a one-line command to rerun a case on its own.

## Report

After a run: an HTML/markdown report with pass, fail and flaky counts per family, regressions against the baseline,
and failures **grouped** by family, parameter values and log signature, each with its repro command. Nobody opens
issues automatically; the report is read and issues are opened by hand.

## Running

1. **Smoke gate**: one case per family (about 25 games, one wave, about 10 min). The full run starts only if every
   one of them passes. This catches generator and checker mistakes before they spoil a whole run.
2. **Full run**: all cases in waves. Throughput (games at once, rendering, tick rate) is set from the measurements
   below.
3. Report and, when wanted, update the baseline.

Only the current Minecraft release that Manhattan's main targets is tested. The version is a run parameter, so
another one can be added later.

### Fleet cases

Fleet cases need a dedicated server, and today each one has a server to itself in its own wave. The fleet bench
bridge will be extended so that **one server runs many fleet cases** in separate regions one after another. Fleet
should then be about 10 % of the suite without turning the run into a series of small waves.

## Endurance suite

Long runs catch slow memory leaks, state slowly going wrong and failures that only show after many jobs. Their
length is counted in **ticks and jobs**, not hours: "24 h" means about 1.7 million ticks or a fixed number of jobs
back to back.

To finish sooner than real time:

- a raised tick rate (`/tick rate`), as far as the client-side bot still keeps up (to be measured);
- no idle time: nights skipped, short walks between jobs, fast tools;
- a snapshot of the world and the bot's state every hour, so a failure is replayed from the last snapshot;
- several endurance runs side by side.

Planner and executor logic can also run for very long in the offline `midtownTest` harness without Minecraft.

## Throughput: measure first

Each game today needs 2.5 to 4 GB and runs both a client and its own built-in server. Before fixing the number of
games per wave:

1. one game with default and with lean settings (render distance 2, low fps cap, small window): RAM and CPU;
2. 32, 48 and 64 lean games at once: RAM, CPU, pass rate and how much elapsed times spread;
3. raised tick rates: does elapsed time drop and do results stay stable.

The chosen setting is the fastest one where timings stay stable. 128 games at once do not fit in 128 GB.
A fully headless client (graphics stubbed out) would also need Manhattan to skip Dear ImGui in test mode; the UI
tests stay in the rendered `tests\ingame` harness.

Results of the measurements go in the section below.

## Measurements

2026-11-26, `tests/suite/measure.py`, scenario `chunk_clear_2x2_easy`, other programs using about 50 GB at the time.

| run | physical RAM per game (peak) | committed per game | CPU per game while working | notes |
|---|---|---|---|---|
| 1 game, default settings | 1.63 GB | 2.6 GB | 0.5 core | |
| 1 game, lean (render distance 2, 10 fps, 320x240) | 1.35 GB | 2.3 GB | 0.5 core | heap 2 GB is enough |
| 32 lean games at once | 1.49 GB (45.6 GB total) | 2.25 GB | 0.67 core (21 of 32 busy) | CPU at 100 % while they boot |

- **Lean settings save about 17 % RAM**, not more: most of a game's memory is the JVM, the client and its own
  built-in server, not rendering.
- **32 at once costs 6–10 % speed** while working (a 4-chunk clear took 74–95 s instead of 71 s), but **start-up
  is the bottleneck**: 32 games started together took 2 min 14 s to reach the title screen (25 s alone).
  `run.py` therefore streams cases through one Deming job (a new game starts whenever one ends) instead of starting
  waves together.
- **48 or 64 at once would saturate the CPU** (0.67 core each while working, more while booting) and spoil the
  timings, and 128 do not fit in RAM. 32 is the setting.
- **`/tick rate` does not speed up the bot.** The benchmark world already runs at 50 ticks/s, but Manhattan's
  bot runs on the client's tick loop, which stays at 20/s (1429 action ticks in 71 s). Faster-than-real-time runs
  would need the client timer sped up in the test bridge; not done yet.

### Found while measuring

- **Benchmarks passed on timeout.** `timeout(n)` stops an action and the script goes on, and a script that
  finished counted as `pass=true`. `nav_flat_obstacle` and `chunk_clear_2x2_easy` both "passed" after exactly their
  timeout with the work unfinished (78 of 80 blocks walked; 3 of 4 chunks cleared). The runner now logs
  `pass=false` when any action was stopped by `timeout(...)`, so these benchmarks fail until they finish in time.
- **The benchmark world's ground is not classic flat** (and has village buildings); every scenario has to rebuild
  its ground, which the generated cases do.

## First run (2026-11-27)

2495 generated cases, 32 games at once, Manhattan 2.16.8. The full run took 4 h 15 min. The internet dropped at
about 04:00 and Deming could not fetch the Fabric loader profile, so 1019 games never started; they were rerun,
and every case the run's harness bugs had spoiled was rerun after the fix (`tests/suite/merge.py` joins the runs).
The merged result is in [`tests/suite/baseline/`](../tests/suite/baseline/) (`summary.json` is the baseline for
the next run, `report.md` the grouped failures).

**2477 cases: 2168 pass, 274 fail, 31 flaky, 4 broke in setup (88 % of the started ones pass)**, before the
schematic fix below. Twelve
families pass 99-100 %: walls, gaps, mazes, fluids, climbing, tall and tunnel clears, eating, chests,
combined navigation + work and job chains; `fill_water` on flowing water (drain_flowing) passes 95 %.

### What it found in Manhattan

Ordered by how much they cost. Each has repro commands in the baseline report.

1. **Schematic builds end with blocks missing** (first run: schem_build 45 % pass, combo_build 39 %). Usually 1-10
   of 50-239 cells. In about half the cases Manhattan said "N blocks still wrong"; in the other half it said
   **"everything is as it should be" while the cells were empty** on the server and the client.
   *Partly fixed (SchemProcess, after the run):* the build now waits 2 s after its last phase and counts again
   before it finishes (and goes up to 3 more rounds for blocks that came back); under the load of 32 games the last
   placements had not reached the server when the script ended. Rerun: **no false "everything is as it should be"
   left** (0 of 292), schem_build 73 %, combo_build 46 %. The dirt-clutter cases now build with `"fix"` (the
   default `"add"` leaves foreign blocks alone by design). *Still open:* 1-3 blocks per build that the builder
   reports as "not reached (no way to it or no progress)", mostly in huts and bridges; whole small builds (walls,
   bridges) not started in combo_build with hunger and mobs (the script never reached them in time).
2. **Descending a 30-block tower without a water bucket** (nav_descend, 20 of 21 with height 30 fail): the planner
   runs into its 4096-node limit, digs into the tower, bridges out at y=-41 straight over the target and then
   alternates between two 1-node partial paths until `goto` gives up, and **`goto` still reports success** 19
   blocks above the target.
3. **Large clears are slower than the estimate** (clear_box 83 %, clear_wet 65 %): 16x16x5 and 24x16x5 boxes of
   sand, gravel or mixed blocks with iron or diamond tools do not finish within 15 min (passing clears take a median
   1.5x the generator's estimate). clear_wet fails mostly with lava or water pockets inside a 12x12x3 box.
4. **Real terrain clears leave single blocks** (terrain_clear 73 %): leaf litter, grass, dirt or sand at the edge
   of the box, with "0 left" from Manhattan.
5. Smaller: deaths against 3 skeletons without armour while idle (defend_work), 2 drowning deaths in a 1-wide
   shaft (drown_escape), a corner cell left by combo_clear at size 14, and two 5x5 flowing-water pits
   (`drain_flowing/4838a38eaa`, `89f5c5f6a8`) where `fill_water` fills nothing ("nothing to build against") on
   every try.

### What it found in the harness (fixed)

- Deming counts its timeout from launch, and booting 32 games together takes over 2 minutes, so slow cases were
  killed before their own limit fired; the job timeout now adds 8 minutes.
- `spreadplayers` with a range of 1 fails silently over water or leaves, and with a larger range over oceans; the
  player then stayed underground at the bootstrap position. Real-seed cases now use `suite:surface X Z R` (dry
  ground nearest to X Z, generating the chunk first, see `SuiteCase.java`), the navigation target is relative to
  the real start, and a case whose player starts below `min_start_y` counts as a setup failure, not a Manhattan
  failure.
- **drain_flowing looked like "`fill_water` does nothing on flowing water" (83 of 83 failed), but the setup was
  wrong**: the stone ring meant to wall the pit in also laid a stone lid over it, so the water was sealed in and
  Manhattan's "cut off" was right. Without the lid, and with 3 s for the water to spread before the job starts,
  79 of 83 pass.
- clear_tunnel with mixed material: sand and gravel columns fell into the tunnel, so "roof untouched" could not
  hold; the roof is now solid stone. drown_escape without a tool in stone could not be escaped (about 37 s a
  block by hand under water) and is no longer generated. nav_climb's staircase met the tower only diagonally.
- Peaceful refills the food bar, so hunger cases never got hungry; cases run on easy (mob spawning stays off).
- The script started before the client had the setup's blocks; it now waits 2 s after setup, and the checker
  waits 1.5 s after the script so the last placements reach the server.

### Still open in the harness

- Deming downloads the Fabric loader profile for every game; without internet no game starts. A cached profile
  would make runs independent of the network.
- About 1 % of games fail before starting with Deming's "Mod error: I/O error" while copying mods; the retry
  covers them.
- Fleet cases (several cases per server) and the endurance suite are not built. Faster than real time needs the
  client timer sped up in the test bridge (`/tick rate` does not speed up the bot).
- `build/libs/manhattan-*-2.16.8.jar` were rebuilt from this branch for the run.

## Second round (2026-11-28 to 29)

Goal: every family at 95 % or more. New families since the first run: `clear_seal` (a water or lava wall or
pocket beside the selection that must be sealed, not left), `dump_overflow` (extra dump chests), and more
parameters for clear_wet, combo_clear and defend_work. The case pool is 2910 cases (`tmp/suite/cases_v10`).

| run | build | cases | pass % (started) | what it checked |
|---|---|---|---|---|
| weak1 | 2.16.9 | 541 | 86 | the weak families of the first run |
| r5 | 2.16.9 | 700 | 98 | after the thin-block, descent and setup-timing fixes |
| full2 | 2.16.9 | 2910 | 94 | everything (239 games never started: network) |
| full3 | 2.16.9 | 2910 | 93 | everything, after the tower-log and pickup fixes |
| r11 | 2.16.12 | 597 | 87 | failures of full3 after the sync fix (clear_seal new and at 22 %) |
| r14 | 2.16.12 | 582 | 93 | clear families after mine-then-plug (clear_seal 55 %) |
| r16 | 2.16.12 | 832 | 98 | all clearing families (clear_seal 93 %, the rest 98-100 %) |
| r17 | 2.16.12 | 166 | 96 | clear_seal and clear_wet after the corner refill guard (clear_seal 93 %) |
| r18 | 2.16.12 | 166 | 98 | the release build: clear_seal 96 %, clear_wet 99 % |

### What it found in Manhattan (fixed in 2.16.12)

- **`clear_area` left every block that touches water or lava.** It now seals the fluid with a junk block first.
  When the fluid hides behind the block (a wall along the selection's edge) it mines the block and plugs the fluid
  through the hole, or puts the block back if the plug fails. A last pass (up to 3 rounds while it makes headway)
  walks to a stand from which the fluid can be plugged, a block further back under a low ceiling.
- Line of sight: a block under a low ceiling counted as hidden when the line to its middle grazed the block above
  (now face points are tried too), and looking past a block that is about to be mined failed from its east, top or
  south side (the hit point lies on the boundary of the cell outside).
- Climbing out of a finished pit could dig its stair through the wall that holds the water back (r17: "0 left"
  but 28 cells of water); dry edges are used first now.
- Fleet: one bad run failed a chunk for good, so jobs ended "DONE" with most of the work left; see the changelog.

### What it found in the harness (fixed)

- `SuiteCase.synced()` used `hasChunkAt`, which is always true on the client (an unloaded chunk reads as
  void_air), so every case waited the full 10 s with the setup's mobs already attacking. That caused most
  combo_build, combo_clear and defend_work deaths in full3 (51-85 % there, 97-99 % after).

### Still open

- `clear_seal` with a 1-high area and fluid on two sides leaves the corner block: both fluid cells lie under a
  stone ceiling and only one can be seen from any stand at standing eye height. The block stays dry and counts
  as "1 left next to water or lava", so the dig never floods.
- drown_escape: a 1-wide shaft full of water still drowns the bot now and then.

`tests/suite/baseline/` is still the first run's; the next full run on 2.16.12 should replace it.

## Rust Engine on servers: every case passes (2026-12-21)

All 3076 cases pass in one run on Engine commit d8422c7, with no reruns (28 minutes, 8 servers of 32 slots at a
time, up to 256 bots). The first run that day had 116 failures. 17 servers with 496 bots at once also work when
nothing else needs the CPU.

    python tests/suite/server_run.py --cases <cases> --engine <exe> --servers 8 --slots 32 --parallel 8
    python tests/suite/server_run.py ... --replay RUN_DIR        # its failed cases, in the slots they had
    python tests/suite/server_run.py ... --rerun-infra RUN_DIR   # only cases it could not judge

- A terrain case depends on its slot: only `--replay` repeats it.
- The servers run below normal priority. When something else fills the CPU they stop for up to a minute and the
  bots time out ("went offline mid-case"). That is not an Engine failure: use `--rerun-infra`.
- `MANHATTAN_TRACE_CLICKS=1` logs every placement, the server's answer and every dig, cheap enough for a full run.

Faults that came up more than once in the Engine:

- **A target chosen again every tick.** Two about as far off took turns, the bot stood between them, and each turn
  restarted the give-up count (drops, logs). The one it is going to has to stay the target.
- **Work undone by its own step.** A bridge block in the area to clear was the nearest block to mine.
- **Counting ahead of the server.** A refused placement gave its block back although the server's own count had
  already replaced the local one; the bot then built with a block it did not have.
- **Tick counts against a slow server.** Wait for the acknowledgement, not for 15 ticks.

## Job checks: one small real job of every kind (`tests/suite/job_check.py`)

    python tests/suite/job_check.py --run NAME [--only REGEX] [--servers 15] [--engine EXE]

The suite drives the bots step by step and never sends them a real Fleet job. The job checks do: 40 small jobs through
the Fleet server, two bots per flat world, and a block-by-block check after each. They cover digging with locks,
`preserve` and `protectedAreas`, chest trips, fill, drain, flood, dump, restock, mine, strip mine, schematic builds (four rotations,
three modes) and jobs a worker must refuse. With 15 servers they take under 3 minutes. Results are in
`tmp/suite/job-checks/NAME/`.

What they found in the Engine (2026-12-22):

- **A wall it may not dig.** The bot kept starting to dig a locked wall; it now pillars over it.
- **A build that closed round the bot.** It digs its way out through the build and puts the blocks back from outside.
- **Water in the wrong cell.** The server aims from the position of the last tick's packet, so a bucket used while
  falling or walking pours elsewhere, and a line of sight that grazes an edge pours onto the edge. Pour standing still,
  with 0.08 blocks to spare around the line.
- **Clicks a stalled server never answered** counted a chest as full (also `dump_chest` in the suite).

- **A finished bot in its neighbour's wall.** Idle bots now move out of cells another bot of the same Engine wants.
- **A hole in the neighbour's section.** A bot that digs its way out of a build also closes what it opened there.

## Tunnel checks (`tests/suite/tunnel_check.py`)

    python tests/suite/tunnel_check.py list [--group hill]
    python tests/suite/tunnel_check.py run --run NAME [--smoke | --group a,b | --only REGEX | --failed RUN] [--engine EXE]
    python tests/suite/tunnel_check.py report NAME
    python tests/suite/tunnel_check.py status

500 Fleet jobs that dig a tunnel ([FLEET.md](FLEET.md#tunnels)) with 2 to 32 bots, plus two tunnels a project really has.

| Group | Cases | What |
|---|---|---|
| hill | 120 | straight tunnels of every profile and length (16 to 290) through built hills |
| terrain | 120 | generated ground: mountains, hills, desert, forest, under water; 120 fixed places in `tunnel_sites.json` |
| cave | 60 | caves and valleys across the tunnel |
| ground | 60 | water, lava, gravel and sand |
| mobs | 60 | night, dark caves, placed groups of monsters |
| bend | 30 | bends, slopes, crossings |
| trouble | 30 | deaths, disconnects, a server restart, empty chests, protected land |
| refuse | 20 | nothing may be dug (buried), or not as a tunnel (trench, pit) |
| real | 2 | the metro and the road tunnel, rebuilt from their Heavymatica exports (`tunnel_real.json`), 16 bots |

A case passes when nothing is left, no block outside was dug, no covered block was dug from above, no floor cell is
dark, no bot stood still for two minutes and no bot died (mob cases: at most one death per four bots, at least one).
A full round takes the same build for all cases; `status` counts clean rounds in a row. `tunnel_sites.py worlds` makes
the generated worlds once, from fixed seeds.

Two clean rounds in a row on 9cc4db3 (2026-12-26, 128 bots on 5 servers at once, `full3` and `full4`):

| | full3 | full4 |
|---|---|---|
| cases passed | 502 of 502 | 502 of 502 |
| blocks left, covered or outside blocks dug | 0 | 0 |
| cases with a dark floor | 4 | 4 |
| deaths in the 60 mob cases | 9 | 10 |
| deaths the trouble cases cause on purpose | 5 | 5 |
| metro tunnel, 16 bots | 273 s | 219 s |
| road tunnel, 16 bots | 358 s | 512 s |

The 4 dark cases are the trouble cases without torches in the chests: the job goes on and shows a warning.

Before tunnel mode 1 of 24 smoke cases passed: 5 dug outside the job (208 blocks), 23 left a dark floor and 2 bots
died (`base1`).

Mob cases depend on luck: a case with 4 bots fails at the second death. In the two rounds before, on an earlier build,
one mob case failed in each.

The existing suite on the same Engine and server jars: one clean round with 512 bots, 3,076 of 3,076 cases and 37 of 37
job checks (`t1`, 16 min).

## Water checks (`tests/suite/water_check.py`)

    python tests/suite/water_check.py list [--group sea]
    python tests/suite/water_check.py run --run NAME [--smoke | --group a,b | --only REGEX | --failed RUN] [--max-bots 512] [--engine EXE]
    python tests/suite/water_check.py report NAME
    python tests/suite/water_check.py compare OLD NEW
    python tests/suite/water_check.py status

100 Fleet jobs that fill water ([FLEET.md](FLEET.md#filling-water)) with 1 to 32 bots, up to 512 bots on 16 servers at once.

| Group | Cases | What |
|---|---|---|
| pool | 12 | basins from 8x8 to 64x64, 1 to 24 deep, 1 to 16 bots |
| ground | 12 | uneven beds: slope, trench, bowl, hills |
| edge | 12 | the area ends in open water on one, two, three or all sides |
| things | 16 | kelp, seagrass, coral, waterlogged blocks, bubble columns, ice, lily pads, a wreck |
| flow | 6 | waterfalls, springs in the wall |
| block | 8 | other blocks than dirt, with sand, gravel, concrete powder and "whatever the bot has" |
| lava | 5 | `fluids`: lava, water beside lava, both |
| mobs | 6 | drowned, guardians, cod, squid, at night |
| trouble | 12 | deaths, disconnects, an Engine and a server restart, empty chests, a protected building beside the area |
| sea | 10 | pieces of generated oceans, 64x64 and 128x128, up to 67 deep |
| ocean | 1 | 256x256 of a generated ocean, up to 44 deep, 32 bots: 843,791 cells |

A case passes when every cell of the fluid is a block of the right kind, no ground was dug, nothing was placed outside the
area, no bot crashed or stood still for two minutes and no bot died (mob cases: at most one). Gravel and sand that come down by themselves
do not count. In a sea, water in caves under the bed is not part of the job. The seas lie in worlds that
`tunnel_sites.py worlds` generates once, from fixed seeds.

Each server is told that the machine has 4 processors (`--cpus`). Without that, 16 servers on a PC with 32 threads kept each
other from running: the bots heard nothing for up to 26 s, were dropped by the server, and drowned in the deepest seas. On a
server that is overloaded for real that can still happen.

Results of 2026-12-29 (d9c43e4, 16 servers, 512 bots, 11 min a round):

| Engine | Cases | passed | drowning damage | crashes |
|---|---|---|---|---|
| 3.5.0 | short round | 6 of 24 | | |
| d9c43e4 | full round | 100 of 100 | 0 | 0 |
| d9c43e4 | full round again | 100 of 100 | 0 | 0 |
| d9c43e4 | ocean-01, three more times | 3 of 3 | | |

| Blocks a minute per bot | 3.5.0 | d9c43e4 (both rounds) |
|---|---|---|
| sea-02 | 267, 9,669 of 61,252 left | 4,554 and 4,807 |
| sea-03 | 167, 83,460 of 96,833 left when stopped | 4,126 and 4,719 |
| sea-06 | 574, 89,589 of 181,502 left when stopped | 4,143 and 2,583 |
| all seas | | 2,291 to 6,160 |
| ocean-01 (five runs) | | 4,745 to 6,419 |

Other jobs against 3.5.0: job checks 40 of 40 on both. Tunnels with mobs, three times 60 cases: 180 passed (3.5.0: 179), 31 deaths (36).

## Build checks (`tests/suite/build_check.py`)

    python tests/suite/build_check.py list [--set folder,redstone,made] [--only REGEX]
    python tests/suite/build_check.py run --run NAME [--smoke | --tricky | --only REGEX | --failed RUN] [--turn 0,1,2,3] [--max-bots 512] [--engine EXE] [--trace] [--patience N]
    python tests/suite/build_check.py report NAME
    python tests/suite/build_check.py compare OLD NEW
    python tests/suite/build_made.py
    python tests/suite/build_logic.py RUN [--only REGEX]

Builds whole Litematica schematics with Fleet bots, up to 512 on 16 servers at once, with all materials out of chests that are
kept full. Then every block of the saved world is compared with the schematic.

| Set | What |
|---|---|
| folder | the schematics of a real instance: buildings, roads, farms |
| redstone | circuits: adders, latches, an ALU, a register file |
| made | written by `build_made.py`: blocks the others do not have, in every direction and setting |

The schematics are not in git. They lie in `tmp/schem/<set>/`; files with the same blocks count once.

A case passes when every block, direction, setting and fluid source is right, no pillar is left in or round the build, no bot
died, none stood still for two minutes, and the job was finished in time. Not counted as wrong:

- what redstone, light or growth change by themselves (power, an extended piston, the age of a plant);
- flowing water and lava, inside the build or run out of it (the report lists it): only the sources count;
- cobblestone, stone and obsidian that a build with water and lava makes by itself. Only with `--trace`, as the log then shows that
  no bot put a block there; without it they count as left behind;
- how a block at the rim joins neighbours that are not part of the schematic;
- an iron trapdoor whose `open` follows its signal, as no hand opens it;
- a block that cannot stand as the schematic has it, such as half a double chest whose other half was cut off, or glass
  panes stored as loose beside other panes (the game always joins them).

What is in chests, text on signs and entities is not built. The job lists it.

`--patience N` gives a case N times as long. A server whose port another program took first is started once more on another port.

`build_logic.py` gives a circuit that bots built and a pasted copy the same inputs and compares both. Whether the pasted copy is a
fair measure for large circuits is not settled: a difference there does not yet show a fault of the build.

## Merged Engine: full runs (2026-12-22)

`suite/rust-merged` joins `suite/rust-server`, `sim/dryrun` and `feat/port-old-jar-to-rust`.

| Engine | passed | failed |
|---|---|---|
| ba23ed6, right after the merge | 3072 | 4 |
| 1dd033d | 3074 | 2 |
| 44ff9a4, with the flood fix | 2983, then 93 of 93 in a rerun | 0 |

29 of 29 job checks pass on 1dd033d, and the 48 trench job ends with 0 blocks left (16 bots, 1005 s).

Two checks came later: `clear_then_flood` and `clear_then_build` make sure the audit leaves finished work in a cleared
area alone. The Fleet server before that fix fails both; with it 31 of 31 pass.

At 44ff9a4 36 of 36 job checks and `dryrun_kinds.py` pass, and the 48 trench job ends with 0 blocks left (16 bots,
1235 s). In that full run several servers froze together for up to 47 s, cause unknown; three lost all their bots, which
failed the 93 cases going on there. They passed when rerun with `--replay` and `--parallel 3`.

Still open:

- `terrain_nav/d8f338f4e1` bridges a ravine with 64 blocks of dirt and runs out 8 short of the target in some runs. The
  bot has no way to go back for more blocks.
- `defend_work/7306a70eea` (five husks, no armor) is lost in some runs. Backing off between swings was tried: more hits
  taken (260-310 a run against 224-240), so it is not in.

Fixed on the way: no path from the water up a bank that is out of reach; a pillar is ridden down over a deeper drop; a
`goto` ends only when the server has confirmed the last steps; no bites between two suite cases (one cost the next
case a block).

Do not compile or run other checks beside a full run: servers fell up to 50 s behind and three cases failed for that.

## 512 bots, twice in a row (2026-12-23 to 24)

`tests/suite/round.py` runs one qualifying round: all 3,076 cases with 512 bots (at most 64 a server) and the 36 job
checks. A round is clean when everything passes on the first try; a new commit, a failure, a lost server or a rerun starts
the streak again. `round.py --status` shows the rounds. `--max-bots` of `server_run.py` limits the bots at once.

| Branch | commit | clean rounds in a row | a round |
|---|---|---|---|
| `reliability/512` | 5dbc9d2 | 2 | 18.5 min, 113 bot-hours |
| `speed/512` | b7bb8f5 | 2 | 13 min, 64 bot-hours |
| `merge/reliability-speed-512` | 6918856 | 2 | 13 min, 65 bot-hours |

38 rounds in all, 2,930 bot-hours. The trench job on the merged build ends with 0 blocks left and no deaths.

Both cases that were open after the full runs of 2026-12-22 are fixed: the bridge that ran out of blocks
(`terrain_nav/d8f338f4e1`) and the five husks (`defend_work/7306a70eea`).

One change to the cases: the 29 `eat_work` cases with hunger 20 empty a full saturation buffer first and wait longer.

Seen once or twice and not reproduced alone (128 runs of each chain passed twice): `chain_jobs` cases that place torches.

## Real job: a strip mine with 256 bots (2026-12-28)

A mine for copper beside a storage tower of 3,360 chests, on a copy of a real world: Y 16 to 61, four shafts, 10,108 sections.
256 Engine bots on one local server, `botDropsToInventory` on, no beds, no `MINE` command.

| | |
|---|---|
| Result | DONE, 0 failed sections, 0 Engine crashes, 19 deaths |
| Time | 51 min 40 s: about 6 min until the shafts are open, 98 % of the ore after 30 min, the rest walks and last checks |
| Dug | 229,733 blocks, 11,868 of them ore; 72,418 raw copper stored |
| Tick time | 25 to 33 ms while digging, one minute at 67 ms, 18 to 23 ms towards the end |
| Ore taken out of sight | 8 of 11,868 blocks; 6 of them the bot had seen seconds before |

The harness notes every block broken that the bot could not see from where it stood. That is how the test knows nobody digs for
ore behind rock. The job check `strip_mine` tests the same thing small: 15 ores that come to light are taken, 5 hidden ones stay.

Open after this run: about seven bots were shut in under a lake the mine ran into, and rested there.

## Real job: the autobahn trench (2026-12-19 to 20)

Two real dig jobs on a copy of a real world, Rust Engine bots on one server per run, with
`tests/suite/real_run.py`. A run passes when no block but bedrock is left in the job's boxes (fluids and
plants count), checked by the bridge's count and again by reading the region files.

- World: `world-base-1218`, the regions r.5..7 × -1..3 of the server archive, partly dug by earlier runs.
- `autobahn_trench_a_48_dig`: 432 sections, 2483 blocks at the start, including a lava pool in a 1-thick
  stone bowl over the dug floor.
- `autobahn_trench_a_97_dig`: 948 sections, 38283 blocks. Its boxes cover the 48 job's.

Results with engine 9838e55 (v20):

| job | bots | result | seconds |
|---|---|---|---|
| 48 | 4 | 0 left | 543 |
| 48 | 16 | 0 left | 311 |
| 48 | 64 | 0 left | 345 |
| 97 | 4 | 0 left | 6035 |
| 97 | 16 | 0 left | 1856 |
| 97 | 64 | 0 left | 1377 |
| 48 on the world after 97 | 64 | 0 at the start, 0 left | 178 |
| 97 on the world after 48 | 16 | 0 left | 1814 |

What it took, in the order the runs found it:

- Lava: a lease clear plugs fluid in and beside its boxes once no dry block is left, and never breaks a
  block that touches fluid on a side or the top (the plug, then the dig).
- The server audits a finished job: every section with blocks left, done or failed, is opened again with
  fresh retries, up to `auditRounds` (4) times. A `CLEAR_AREA` section where a later task of the job builds
  (`SCHEM_BUILD`, its whole columns) or floods (`FLOOD`, its boxes) is not counted or opened again: the bots would dig
  that work out. Blocks the dig missed there are not found by the audit.
- The reach walk: a target out of reach walks (or pillars, up to 12) to the nearest cell whose eye
  reaches a block of the section, and that block is the next target; the bot climbs at once there.
- Watchdogs: no movement for 10 s drops the path; 3 minutes of travel without getting 8 closer hands the
  section back; a bot more than 20 from every box of a section with work travels; a target held 60 s is
  skipped (mining the bot's own pillar block is not progress).
- A bot on its own pillar with nothing in reach rides it down (only blocks its pillar placed); a pillar
  breaks a plant in its cell first.
- Path time: no wide search toward a single block in lease clear (12.6 s to 1.3 s a minute, 4 bots).
- A break's stop is timed by the player's state when it is sent (off the ground or in water is 5x slower).

Bot deaths in these runs were mobs (pillagers, skeletons); the bots respawn and go on.

Final engine 2297054 (v27), every run checked again by reading the region files (0 left in each):

| job | bots | seconds |
|---|---|---|
| 48 | 4 | 901 |
| 48 | 16 | 614 |
| 48 | 64 | 469 |
| 97 | 4 | 5247 |
| 97 | 16 | 2073 |
| 97 | 64 | 1270 |

Times vary by about a third from run to run (where the bots spawn, mobs, which sections end last); the best
97-job runs were 822 s with 64 bots and 1382 s with 16. Per bot the rate is about the same at every count
(~95 blocks a minute), so 4 bots take about 4 times as long as 16.

Fixed after v20, from the runs that stalled: a margin between travel and work (12 in, 20 out) and a no-move
watchdog on net movement; a bot with 9 others in its cell steps aside (7 bots died of cramming on the
path from spawn); a swimming bot plugs water in reach, or steps out of a water pit on a block it places;
travel to a far section with work goes to its next block; 5 minutes of work with no block mined hands the
section back; no pillar ride-down with the target above.

## Dry runs: a job on a copy of the server's world (`/manhattan-dryrun`)

Before a job runs on the real server, `tests/suite/dryrun.py` runs it locally: the **whole** server world (a zip,
unpacked once into `F:/workflow/dryruns/_worlds/`, or a folder), a Fabric 26.3 server with the real-job bridge,
the real server's Fabric mods (Bukkit plugins, client mods and other Minecraft versions are listed and left out),
the world's own difficulty, keepInventory and block-drops rules, and N Rust Engine bots that **start with
nothing** (`--kit none`): they take tools, food and blocks from the project's chests as on the real server.

    python tests/suite/dryrun.py --world F:/backups/world.zip --job job.mproj --bots 16 --start "x y z" \
        [--mods F:/server/mods] [--minutes 120] --detach

CLEAR_AREA, CLEAR_TREES, FILL_WATER, DRAIN, FLOOD, MINE and SCHEM_BUILD tasks run. Others (DUMP, RESTOCK, SCRIPT), a
task whose area has no boxes and a build whose schematic is not in the project are logged as `REAL_SKIP` with the
reason. A run ends when the Fleet job ends (and leaves that decay by themselves are gone) or at the `--minutes` cap. It passes when no cell is left:

| kind | a cell is left when it |
|---|---|
| `CLEAR_AREA` | holds anything but air or bedrock (fluids and plants too) |
| `CLEAR_TREES` | holds a log or leaves |
| `MINE` | holds one of the task's `mineBlocks` |
| `FILL_WATER`, `DRAIN` | holds a fluid (a waterlogged block too) |
| `FLOOD` | has no solid block and is not source water |
| `SCHEM_BUILD` | does not hold the schematic's block (`exact` mode: or holds a block where it has air) |

- **Areas that tasks share.** The last task that has a say about a cell decides: a pit that is cleared and then flooded
  is not left for being full of water.
- **Builds.** What neighbours or use set (fence sides, stair shapes, open doors) is no difference. Two sorts of cells do
  not count as left but make the verdict "partial go": in `add` mode, cells that held another block before the job and
  that no earlier task clears (`foreign`), and cells no bot can place, such as fluids (`unbuildable`).
- **MINE without block names, or with an unknown one,** cannot pass (`REAL_INVALID`).

**Strip mines** have no cells to count. `REAL_MINE` tells how many blocks and ores were broken and how many of them the bot could not see
from where it stood (`blind`, `blind_ores`; checked by the server), `REAL_STORE` what is in the dump chests, on the bots and on the ground.
`tests/suite/strip_world.py` makes such a job beside a storage tower, `dryrun_chain.py --paste ... --setting botDropsToInventory=true --fast 0` runs it.

The log has a `REAL_TASK` line per task (start, left, foreign, unbuildable, pass) before `REAL_RESULT`. The end check
reads schematics with its own code (`SchemPlan.java`, and `schem_plan.py` for the census), not the Engine's.

    python tests/suite/dryrun_kinds.py --run NAME [--engine EXE]

checks the dry run itself in a few minutes: one job with every kind that must pass, one with each kind made
impossible that must fail on the right tasks, and one that floods and builds in areas it cleared, which must pass. It also compares the bridge's counts with the census of the saved world.

Fixed 2026-12-22: a job that cleared an area and then built or flooded in it could lose that work. The Fleet server's
audit (`SectionAuditor`, `auditRounds`) counted the new blocks and water as left by the `CLEAR_AREA` task and opened its
sections again, and the bots dug them out. Now neither the audit nor a dig that disturbs its columns opens a dig section
again once a later `FLOOD` or `SCHEM_BUILD` task has worked in it (`FleetManager.holdsLaterWork`). The price: blocks a
dig left in such a section are not dug by the server's own second look. The server does not know a schematic's cells, so
for builds that holds for the whole height of the build's sections. The dry run still counts such blocks as left.

Per run, in `F:/workflow/dryruns/<job id>/<run>/`: `preflight.json` (tasks, mods, rules, census of the work),
`status.json` (every 15 s), `summary.json`, `real-audit.jsonl` (chest contents at start and end, each bot's item
stats every minute, `stall` lines: no tool / no food / no blocks / not moving for 3 minutes), `census-end.json`
(what is left, read from the region files), logs and the world. The skill's `scripts/analyze.py` turns that into
`facts.json` and `setup.xlsx` (Summary, Chest stock, Chests, Tools & food, Materials, Tasks, Prep work, Problem
spots, Runs); the skill writes `report.md` with the verdict (go / partial go / no-go) and what to change.

`tests/suite/mca.py` reads 26.3 saves (`dimensions/minecraft/overworld/region`, palettes that mix plain ids,
`{"": id}` and `{id, properties}` entries; game rules in `data/minecraft/game_rules.dat`), and
`tests/suite/job_census.py WORLD JOB.mproj` counts a project's work without a server (it matches the bridge's
REAL_CENSUS: 2483 for the 48 trench job on `world-base-1218`).

# Experiments: measuring Manhattan

`tests/suite/experiments.py` runs small real Fleet jobs with Engine workers and measures them. The suite
([TEST_SUITE.md](TEST_SUITE.md)) answers "does it still work"; this answers "how fast, how safe, and what does it cost".
Combat has to be tested here: a suite case switches off the bots' bow and their flight.

```
python tests/suite/experiments.py list
python tests/suite/experiments.py run --run NAME --category speed,combat [--reps N] [--servers 3]
python tests/suite/experiments.py run --run NAME --category speed --engine old.exe --engine-b new.exe
python tests/suite/experiments.py run --run NAME --only "^scale_64$" --servers 1 --profile --arm on --arm off:botEntityFilter=false
python tests/suite/experiments.py report NAME
python tests/suite/experiments.py compare NAME_A NAME_B
python tests/suite/experiments.py accuracy DRYRUN_FOLDER real.json
```

Build the Engine and `:fleet-server:build` first. Results: `tmp/suite/experiments/<run>/results.json` and `report.md`;
every result also becomes a line of `tmp/suite/experiments/history.jsonl` with the commit, the Engine's hash and the
machine's load. Do not run it beside a full suite or a timed real run: each disturbs the other's times.
Timed categories (speed, crowding, conditions, endurance) want `--servers 1`: `scale_64` took 140 s alone and 240 s beside
six other servers. Combat, damage, supplies and recovery can run six at a time.

## Categories

| category | question | cases |
|---|---|---|
| speed | blocks per bot-minute, the last 100 blocks, the way, a chest trip, filling water, building | `dig_open` `dig_tail` `travel` `restock` `fill_water` `build_hut` |
| crowding | what 4, 16 and 64 bots gain on one dig and at one chest, and the server's tick time | `scale_*` `scale_64_no_drops` `one_chest_*` |
| combat | does a working bot live, what does it cost | `duel_*` `zombies_*` `skeleton_*` `creeper_at_chest` `wave` `wave_calm` |
| recovery | Engine or server restart, everyone kicked: is work lost or done twice | `engine_restart` `server_restart` `all_kicked` |
| damage | does anything outside the job change | `beside_house` `tower` `gravel_on_farm` |
| supplies | late, worn, missing or full | `chest_filled_late` `pickaxe_breaks` `bed_missing` `dump_chest_full` |
| conditions | a server at 8 ticks a second, a ping of 100 and 300 ms | `server_8_tps` `ping_100` `ping_300` |
| endurance | does the tenth job take as long as the first, does the Engine's memory grow | `same_job_again` |

Dry-run accuracy is the `accuracy` command: it needs the real job's numbers in a json file, such as
`{"minutes": 95, "deaths": 2}`.

## Reading a report

- **Combat has no pass mark.** "no death" is a rate with its 95 % interval; 20 of 20 still means only "84 % or more".
- **A mob left alone.** The case ends 30 s after a mob and a bot last hurt each other; "left alive" counts the mob.
- **An interval needs five runs.** Below that `compare` says "too few runs". It says "faster" or "slower" only when the
  whole interval is on one side.
- **`--engine-b`** runs every repeat as a pair on fresh servers in the order A B, B A. Use it for a speed claim, with
  `--servers 1` for the steadiest times. `compare` of two separate runs also contains what changed on the machine.
- **`--arm NAME:setting=value,...`** (repeatable) compares Fleet server settings (`config/manhattan-fleet.json`) the same
  way, each repeat starting with the next arm. `libs=FOLDER` takes the server and bridge jars from there.
- **Server load** (with `--arm` or `--profile`): tick ms and its 95th percentile are taken from every single tick; the
  older **mspt** is the server's own average over 100 ticks. `--profile` makes a flight recording of each server and
  gives the share of server-thread samples with entity tracking, items or the Fleet mod on the stack.
- **breaks per block** over 1.0: work was done twice. **outside changed**: blocks outside the job that are another kind
  now, within 12 blocks of it (20 to the north).
- Times are wall time. **ticks a second** well under 20 means the server was overloaded and held the bots up.
- After `server_restart` the world compare starts at the restart, and deaths before it are not counted.

## Event format

One JSON object a line. The Engine writes to its standard output, the server to its log after `DEMING_METRIC `. Every
Engine event has `ts_ms`, and one of a worker on a section `job` and `section`. A value that was not measured is null.

```
{"v":1,"event":"ledger","worker":"T01","ts_ms":0,"job":"j","section":"s","span_ms":5000,"ticks":{"dig":70,"walk":30}}
{"v":1,"event":"metric","name":"mspt","value":12.5,"unit":"ms","ts_ms":0}
{"v":1,"event":"fight","worker":"T01","ts_ms":0,"mob":"skeleton","outcome":"killed","health_lost":4.0,"ticks":90}
{"v":1,"event":"death","worker":"T01","ts_ms":0,"cause":"arrow","killer":"skeleton"}
```

- **ledger**: every tick of a bot counts for exactly one state: `join` `dead` `escape` (lava, water) `eat` `flee`
  `fight` `bed` `restock_walk` `restock` `dig` `place` `walk` `stall` (on a section, doing none of these)
  `wait_section` `idle`. `span_ms` well over 50 a tick means the Engine missed ticks. Waiting for the server to confirm
  a block counts as `dig` or `place`.
- **fight**: `outcome` is `killed` (gone within three seconds of being hurt), `gone`, `left` (another target or none),
  `gave_up` (out of reach) or `died` (the bot). `health_lost` is all the bot lost meanwhile, whoever did it.
- **death** with `v` comes from the server and has the real damage source. The Engine's own `death` has no `v` and only
  names who hurt the bot last. The Engine's `fight` without `v` marks a fight's start.

## The fast Engine against the normal one (2026-12-24)

Main (05ecae4) against `merge/reliability-speed-512` (34080c6), median seconds, 5 runs each, the two in separate runs in
turn. Two Engines in the same run are no fair pair at 512 bots: the slow one's servers take the processor from the other's.

| Case | main | now |
|---|---|---|
| travel | 89 | 6.5 |
| dig_open / dig_tail | 187 / 27.5 | 3.5 / 2.5 |
| dig_mixed | 537 | 21 |
| dig_deep, dig_top | not finished in 600 | 15 (14 to 24), 10 |
| mine_ore | not finished in 300 | 13.5 |
| fell_trees | 59.5 | 24.5 |
| fill_water | 48 | 2.5 |
| build_hut | 21 | 4.5 |
| restock | 72 | 4 |
| scale_4 / scale_16 | 979 / 307 | 20 / 11 |
| scale_64, 64 bots on one server alone | 169 (16 runs) | 18 and 23 (16 runs of the build before, 8 of this one) |
| scale_64 on 8 servers at once, 512 bots | 420, 461, 475 | 78, 81, 81, 82, 83 |
| one_chest_64, repeats on one server | 2 of 5 not finished | 14 to 142, all 15 finished |
| one_chest_64, a new server each | 188 (4 runs) | 36 (10 runs) |
| 48 trench job, 64 bots | 788, 845, 1060 | 71, 72, 111; last build 71, 78, 99 |

The 512 bot row (medians of 8 servers each) and the last trench runs are from the last build (6918856), the chest row with
new servers from a689897. With `MANHATTAN_FAST=0` a689897 took 175 s with 512 bots.

Look at `outside_changed` too, not only at times and deaths. With 512 bots the build before broke 228 blocks of the ground
outside the job on 21 of 24 servers: a bot waiting for a slow server, or for its next section, counted as stuck and dug
down. Now none on 40 servers. `mine_ore` breaks stone outside its targets with every Engine: the way to buried ore. The
rounds of `round.py` do not hold this case.

Repeats of one case with one Engine run one after another on one server. `--per-server 1 --servers 8 --reps 8` puts each on
a server of its own, at the same time: only that is 512 bots at once.

`build_hut` counts 13 cells as different from the plan with both Engines; not looked into.

Environment variables of the Engine:

- `MANHATTAN_FAST=0`: moves, digs and places like the normal client. For servers with an anti-cheat.
- `MANHATTAN_STRIDE` (4): blocks a tick along a path.
- `MANHATTAN_ACTS` (48): digs or placements a tick.
- `MANHATTAN_AHEAD` (64): digs sent without the server's answer.
- `MANHATTAN_VIEW` (5): view distance. `MANHATTAN_LAYERS` (2): layers dug at once below the top one.

Other values tried last (stride 8, 128 ahead, view 3) gave nothing or were slower. What is left is mostly the server's own
work: about 45 % of its main thread goes into dropped items.

---
name: manhattan-dryrun
description: >-
  Dry-run a Manhattan job before it runs on the real server: a copy of the server's world (zip or folder), a local
  Fabric server with the real server's mods, and N Rust Engine bots that start with nothing. Returns a go / partial
  go / no-go verdict, problem spots, what to change in the script or project, and an Excel setup sheet (chest
  stock, tools and food, materials, prep work). Use when the user asks to test, simulate, dry-run or check a job,
  .mproj, Midtown script or Capture (K) sheet before running it, or invokes /manhattan-dryrun.
---

# /manhattan-dryrun

Simulate a job locally before it runs on the real server, then tell the user whether it will work and what to
change. The run is real (a server, bots, the whole world), only local. One bot count per run; runs of the same job
are compared for the bot-count recommendation.

`<repo>` below is the Manhattan checkout this skill lives in (the folder holding `.claude/`). Run everything from
there. Runs go to `F:/workflow/dryruns/<job id>/<run>/`.

## 1. Ask (always, in one AskUserQuestion round where possible)

Ask for each of these, even when you could guess; offer what you found as the first option:

1. **World**: path to the server world's `.zip` or folder.
2. **Job**: a `.mproj`, a Midtown script (`.txt`), or a pasted K sheet.
3. **Bots**: how many (one count per run).
4. **Start spot**: `x y z` where the bots spawn (offer the project's bed or supply chest as a suggestion).
5. **Real server mods**: the server's `mods` folder, or none. Bukkit/Paper plugins cannot load on the Fabric test
   server: they are listed, not used.
6. **Cap**: minutes (default 120).

Also ask which Engine build the real job will use if it is not the newest `rust/target/release` build
(`--engine`).

## 2. Prepare the job

- `.mproj`: use as is.
- Script or K sheet: compile to a project with `references/kind-mapping.md` (read it first, and the
  `manhattan-script` skill / `docs/FUNCTIONS.md` for the script functions). Write `job.mproj` and
  `script-map.json` into `F:/workflow/dryruns/_compiled/<name>/`. Never guess area coordinates.
- Show the user the task list: kind, area, simulated or **not simulated**. CLEAR_AREA, CLEAR_TREES, FILL_WATER,
  DRAIN, FLOOD, MINE and SCHEM_BUILD run on the bots; DUMP, RESTOCK and SCRIPT tasks do not.
- SCHEM_BUILD needs the schematic in the project: in `embeddedSchematics`, with its data or a `filePath` this PC can
  read. A `.mproj` saved on disk often has neither (the client adds the Litematica placements only when it submits to
  the Fleet server); then the task is not simulated. Ask the user for the `.litematic` and its origin and rotation.

Preflight (fast, no server) to catch problems before a long run:

```
python tests/suite/job_census.py <world folder> <job.mproj>
```

A zip has to be unpacked first; `dryrun.py` does that itself, so for a zip skip this and read `preflight.json`
once the run starts.

## 3. Check the build

- `fleet-server/build/libs/manhattan-fleet-server-*.jar` and `manhattan-fleet-benchbridge-*.jar` exist and are
  newer than `fleet-server/src` (else build: portable JDK in `tools/jdk-25*`, short TMP, `gradlew
  :fleet-server:jar :fleet-server:benchBridgeJar`).
- An Engine: `rust/target/release/manhattan-engine.exe` (`cargo build --release --manifest-path rust/Cargo.toml -p
  manhattan-engine`) or the `--engine` the user named.
- Free memory: a run takes the server heap (`--server-ram-mb`, 8 GB default) plus ~50 MB per bot. Don't start a
  run next to other big runs without saying so.

## 4. Launch detached

```
python tests/suite/dryrun.py --world <zip|folder> --job <job.mproj> --bots <N> --start "<x y z>" \
    [--mods <folder>] [--minutes <cap>] [--script-map <script-map.json>] [--engine <exe>] --detach
```

It prints `{"run_dir": ...}` and returns; the run outlives this session. Tell the user the run dir.

Then wait for it without polling in the shell: check `<run_dir>/status.json` (phase, last `REAL_PROGRESS`, result)
every 10–20 minutes (ScheduleWakeup or a Monitor with a long interval). If `status.json` stops updating for more
than 5 minutes, look at `<job dir>/<run>.err` and `<run_dir>/server-stdout.log`.

A run picked up later (new session): read `status.json`; if `phase` is `finished`, go on with step 5.

## 5. Read the run

1. `python .claude/skills/manhattan-dryrun/scripts/analyze.py <run_dir>` → `facts.json` and `setup.xlsx`
   (needs `openpyxl`). It prints the job's bounds, the base's bounds, the verdict and the numbers.
2. Hand the logs to **Haiku** subagents (Agent, model `haiku`), one per log, with these exact questions; ask for
   coordinates and minute marks and a short answer. Give each agent `job_bounds` and `base_bounds` from
   `facts.json` (never guess where the job is: the base can be hundreds of blocks from the dig):
   - `<run_dir>/logs/latest.log`: deaths (who, cause, where), `REAL_STALL` lines, `REAL_SKIP` lines,
     `REAL_LEFT` / `REAL_CENSUS` lines, errors or exceptions, mod errors at startup, server lag warnings
     ("Can't keep up").
   - `<run_dir>/engine.log`: bots that never got work, repeated `unstick` / teleport / path failures at the same
     place, sections handed back or failed (`lease_work`, `clear_work`), fluid trouble (blocks skipped beside
     water/lava), chest trips that found nothing (restock/base-trip lines), Engine crashes or restarts.
3. Check what is left against `census-end.json` (read from the region files after the run), not only the bridge's
   count.

## 6. Report

Write `<run_dir>/report.md` from `references/report-template.md`:

- Verdict from `facts.json` (`go` / `partial go` / `no-go`) with its reasons.
- **Change before the real run**: concrete changes with places — script `file:line` from `script-map.json` for a
  compiled script, task ids and coordinates for a project. Only what the data shows (stalls, deaths, leftovers,
  chest shortfalls, fluids, unreachable spots).
- **Setup**: what to put in which chest (from the xlsx "Chest stock" sheet), prep work.
- **Problem spots**, **Not simulated**, **Bot count** (from `facts.json` `runs` / `bot_recommendation`; with one
  run, say which count to try next).

Then give the user the verdict in a few lines, the top changes, and links to `report.md` and `setup.xlsx`.

## Rules

- Report only: don't fix the Engine or the bridge as part of a dry run; name such problems as findings.
- Never kill a Minecraft client of the user's; only stop the run's own server/Engine (their PIDs are children of
  the detached `dryrun.py`).
- The bots start with nothing (`--kit none`): a stall for missing tools or food is a real finding (the chests are
  short), not a harness bug.
- Results are for this world copy and this Engine build; say so when the real job will use another build.

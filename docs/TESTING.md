# Testing Manhattan

## All test layers at a glance

| Layer | What runs | Needs Minecraft | Typical cost | Where |
|---|---|---|---|---|
| Java offline checks | 20 `JavaExec` tasks (`langTest`, `midtownTest`, `projectQueueTest`, `harlemTest`, ...) plus `scriptCompilerTest`; they are plain `main` programs, not JUnit | no | seconds to a minute | `build.bat` / `./gradlew check`, sources in `src/test` |
| Shared and server tests | `common` geometry and protection, `:fleet-server:fleetTest`, `:client:javascript:engineTest` | no | seconds | `common/`, `fleet-server/`, `client/javascript/` |
| MCP bridge | `node mcp/test.mjs` | no | seconds | `mcp/` |
| Rust unit tests | 40 tests in `core`, `engine`, `studio` | no | under a second after compiling | `cargo test --locked --manifest-path rust/Cargo.toml --workspace` |
| Suite harness tests | `tests/suite/test_smoke.py`, `test_validation.py` check the runner and the generator, not the game | no | seconds | `python -m unittest` in `tests/suite` |
| In-game tests | about 85 scripted scenarios in a real client (the table further down documents the first 13) | yes, 1 game | minutes | `tests\ingame\run.bat`, see below |
| Deming benchmarks | 29 specs: navigation, digging, water, schematics, survival, fleet, Rust engine | yes, up to 32 games | minutes to hours | `tests/deming/`, see [DEMING_BENCHMARKS.md](DEMING_BENCHMARKS.md) |
| Generated suite | 3,384 cases from 32 families, run through Deming | yes, 20 to 32 games, 1.5 to 2.5 GB RAM each | about 8 hours | `tests/suite/`, see [TEST_SUITE.md](TEST_SUITE.md) and [VALIDATION.md](VALIDATION.md) |
| Roads | Engine bots on a bridge, before a blocked bridge, shut in on one, and on a path through a door | yes, 4 servers, no client | 1 minute | `tests/suite/roads_check.py` |
| Real jobs | The autobahn trench with 4 to 64 Rust engine bots on one server | yes, one server | 8 minutes to 2 hours | `tests/suite/real_run.py` |

**What is well covered:** navigation over obstacles, clearing in many materials and shapes, water fill and drain,
schematic builds, eating and fighting while working, chests, and combinations of these. The last full run passed
3,371 of 3,384 cases (99.6%).

**What is thin:** the Rust worker (6,265 lines, 6 unit tests, no tests against a server inside `cargo test`), fleet
failure handling at scale, fluid and falling-block chains beyond immediate neighbours, and anything that needs more
than one real player. See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for the list.

The sections below describe each level in detail.

## The first three levels

Three levels:

| | what | needs Minecraft |
|---|---|---|
| `build.bat` | the offline tests, run by `gradlew check`: `langTest` (the language through the real parser and interpreter), `parseScripts` (every `scripts/*.txt` parses), `midtownTest` and `midtownBodyTest` (planner, executor, body controller), `projectQueueTest`, `telemetryIncidentTest`, `chunkGridTest`, `chunkRunnerTest`, `nativesTest` (Dear ImGui natives load). Temp folders they make are deleted when they exit | no |
| `tests\ingame\run.bat` | builds, installs into the **"Manhatten Testing"** Modrinth profile, starts the game, runs scripts in a flat test world, checks the results, closes the game | yes, started by the test |
| `python tests\deming\waves.py` | the Deming benchmark scenarios, up to 32 games at once ([DEMING_BENCHMARKS.md](DEMING_BENCHMARKS.md)) | yes, started by Deming |

## In-game tests: one command

```
tests\ingame\run.bat
```

It prints one line per test and a summary, and exits with 0 only if every test passed:

```
PASS  smoke         0.6s  script printed, editor opened
PASS  fill_water   14.8s  18 cells filled bottom-up, 18 dirt used
PASS  eat          20.5s  ate food=20, 6 bread left
PASS  defend        5.1s  zombie killed (defended)
PASS  clear_resume 156.8s  strip cleared, resumed once eating was done (...)
5 passed, 0 failed   (game log: ...\profiles\Manhatten Testing\logs\latest.log)
```

Options (passed through to `tests/ingame/run_tests.py`):

```
tests\ingame\run.bat fill_water eat     only these tests
tests\ingame\run.bat --keep-open        leave the game running afterwards
tests\ingame\run.bat --attach           use the testing instance that is already running (no build/install/launch)
```

Needs: Python 3.9+ (standard library only), the Modrinth App with Minecraft 26.3 + Fabric Loader 0.20.1 already
downloaded once (its `meta` folder; any 26.3 Fabric 0.20.1 profile that has been started once is enough).
Baritone is not used any more; Litematica and MaLiLib are copied from the `Bestes_projekt_1.26.3` profile if it is there.

Nothing to do by hand: there is **no Microsoft login**. The test starts the game itself in offline mode (user
`ManhattanTest`, single-player only), not through the Modrinth App.

### The tests (`tests/ingame/run_tests.py`, scripts in `tests/ingame/scenarios/`)

| test | what it checks |
|---|---|
| `smoke` | a script with variables, a list and `print` runs and prints; the workspace opens on the Scripts page (no vanilla screen) |
| `workspace` | while a script runs: the closed-state overlay draws without taking input; J opens the workspace, E does not leak to the game while the panels have the keyboard; Ctrl+P opens the command palette and Esc closes it; palette commands open Monitor (remembered as the page J opens), Log and Scripts; resize to 960×540 and back; UI scale 125% (fonts rebuilt); the Monitor page's Stop button stops the script; J closes the workspace and the game gets the whole window |
| `viewport` | Scripts page: the game area at the right, the image letterboxed to the window's aspect ratio; focus gating (a click on the panels keeps E away from the game, a click on the game gives it the keyboard), walking, mining, Pick block (middle-click in the game, and the editor's Pick block button inserting `pos(...)` at the cursor), a chest opened and slots clicked through the game area, resize, GUI scale, Monitor page (margins around the game), closed (game fills the window) |
| `monitor` | Monitor page while a multi-step script with an `on food < 14` block runs: running step segment, step counts, the handler listed (`Runner.handlerInfos`), position telemetry; the header's Stop button stops the script |
| `panels` | Editor: file tabs, `Suggest` completion (also in the middle of the script, only the word at the cursor changes), Ctrl+/ comment toggle, `ScriptCheck` Test button, Pick block, Run button and running line; Chests (`ChestIndexView` search, sort, category/low-stock filters, Show in world, Copy `pos(...)`, Go there); Capture (Fetch looked-at; Aim in world closes the workspace, J captures and brings it back on the capture sheet); Log (`LogBuffer` filters, selection, Copy, Clear) |
| `fill_water` | a 3×3 pool, 2 deep, next to the player; `fill_water("dirt")` returns 0, every cell is dry afterwards, dirt came out of the inventory, and **no top cell was filled while the cell under it was still wet** (checked twice a second while it runs) |
| `eat` | `on food < 14 … eat()`: a hunger effect drains the food bar, the handler fires and bread is eaten |
| `defend` | `on mobs > 0 … defend()`: at night a zombie is summoned 4 blocks away; the handler fires and kills it |
| `clear_resume` | a 7×21×2 strip of dirt; `clear_area()` is interrupted by `on food < 14 … eat()` and must carry on ("Carrying on clearing"), not start from the top again; afterwards the strip is empty and it returns 0 |
| `dump` | junk in the inventory (a worse second diamond shovel, an iron shovel, a bow, a leather chestplate, rotten flesh, cobblestone in the hotbar) plus bread and a golden apple; with `want("diamond_shovel", 1)`, `dump()` must leave exactly one diamond shovel, the bread and the golden apple |
| `hotbar_tools` | the hotbar full of cobblestone and bread in slot 9, a diamond pickaxe and shovel in the main inventory; with both on the want-list they must end up in the hotbar, the bread stays |
| `air` | shut in a water-filled stone box with a one-block lid; the air guard must break out before drowning (fails on a "drowned" chat line) |
| `clear_wet` | a 7×5 dirt layer with water beside one end; the three dirt blocks touching the water stay, the report says "next to water" and `clear_area()` returns 0 |

Before each world test the area around (100, -60, 100) is reset: dirt/grass ground, air above, all entities
except the player killed, survival mode, empty inventory, noon. The world rules are set once: no daylight cycle,
no weather, no mob spawning, difficulty easy.

Adding a test: write a scenario script in `tests/ingame/scenarios/` that prints `TEST …` lines, add a
`test_<name>(t)` function to `run_tests.py` (set up with `t.cmd("/…")`, start with `t.run("x.txt")`, wait with
`t.wait_chat("TEST …", seconds)`, check with `t.block((x, y, z))`, `t.count("item")`, `t.state()`, raise `Fail`)
and put it in `TESTS`.

## Parallel runs, schematic tests, no focus stealing (2.5.0)

`tests\ingame\run.bat` starts several games at once when there is RAM for it (about 3.5 GB each; the default is as many as fit in the free RAM, at most 16 and never more than there are tests;
`-j N` / `--workers N` sets it, up to 16, `-j 1` is one game in the "Manhatten Testing" profile as before). Each worker is its own game:
game dir `tmp\ingame\wN` (own `config/`, `saves/`, `logs/`, `options.txt`, Litematica placements), bridge port
25700+N (25701..25716; 25599 and 25601..25603 belong to the other harness), log `tmp\ingame\wN.log`. Workers take tests from a queue (slow ones first), each test has a hard limit
(`--test-timeout`, default 420 s): a stuck test fails and that worker's own game is closed through its own bridge and
restarted. Only games the harness started (matched by their game dir) are ever closed. One combined summary at the end.
Render distance 4, 30 fps, no vsync and an 854x480 window keep the load low.

Test games must not take your mouse or focus: the window is shown without activation, the test bridge jar (which
exists only in test profiles) creates the window with `GLFW_FOCUSED` / `GLFW_FOCUS_ON_SHOW` off through a mixin
(only with `-Dmanhattan.tests=true`) and lets go of the mouse whenever the game grabs it. `tests\ingameocuswatch.py
<seconds> <file>` records the foreground window while a run is going.

Litematica and malilib are copied (read only) from the Bestes_projekt profile into the test profiles when they are
there; the Litematica printer is never installed.

| test | what it checks |
|---|---|
| `roads_draw` | a road is drawn with the pen, straight and with the finder, a stretch is made a bridge, a path leads through a door to a chest; the draft survives leaving the world; a bot uses what was published |
| `roads_record` | a road is recorded while flying, and the line lies on the road below; the test ride marks a wall on it |
| `roads_ride` | a bot takes a road, rides it and leaves it at the exit |
| `roads_blocked` | a wall across the road is reported, and the bot still arrives |
| `roads_bridge` | on a bridge shut ahead and behind, the bot waits; once the way back is free it goes back to the ramp and arrives. It never falls |
| `schem_list` | `/schem list` finds the placement, `/schem materials` counts stone 25, cobblestone 23, stairs 4, slabs 4, redstone 1 |
| `schem_add` | a 5x3x5 house (stairs facing four ways, two upside down, slabs, a log, a wall torch, redstone dust) is built; a wrong block already on a floor spot and a block inside schematic air are left alone |
| `schem_fix` | the wrong floor block is replaced; schematic air is left alone |
| `schem_fix_wrong` | wrong blocks on the redstone, stair, torch, log and slab spots, and a stair with the wrong facing and half, are all replaced; every block is compared with facing, half, type and axis |
| `schem_exact` | built into a hill of dirt: schematic air is dug out top-down, wrong dirt is replaced, everything matches |
| `canal_layers` | 8 adjacent boxes (4 and 3 deep) of trench_a dug into a dirt plateau by `clear_area(2)`: everything dug, top layers first, nothing around or below touched |
| `canal_scaffold_schem` | a schematic floating above the ground built on dirt scaffolding; `collect_scaffold()` takes the scaffolding down and leaves the schematic whole |
| `canal_water_pond`, `canal_water_river` | `fill_water("dirt", chest)` dries a pond (fetching dirt from the chest) and a flowing river |
| `canal_flood_*` | `flood()` on a 2-deep trench open at both ends: with 2 water buckets, with 16 stacked buckets, 11 wide (temporary blocks where nothing can be clicked), no water outside, ends sealed; with one bucket or none it stops with a clear message |
| `chest_index` | three chests, `take_upto` / `put` with the list of them: a cold index opens the nearest chests until the item is found (2), then only the chest that holds the item (1), an item that is nowhere opens none while the entries are fresh, `index_refresh(0)` opens all three again, `put` goes to the chest that holds the item and the index counts what moved; after leaving and rejoining the world the index is read from its file (nothing nowhere opened, the right chest only for sand) |
| `canal_schem_two`, `canal_schem_needed`, `canal_tools_schem` | two placements with one item missing (skipped and reported), `schem_needed` and `take_upto` from chest/barrel/shulker box, the digger takes pickaxe and shovel |
| `canal_survival_dump`, `canal_survival_restock` | a full inventory triggers `dump(storage)` and the task goes on; `restock()` fetches buckets and tools |
| `trees_small` | an oak and a birch, no chest: `clear_trees()` leaves no log and no dirt in the area, reports the logs, all 64 dirt come back |
| `trees_forest` | oak, birch, fancy oak, 2x2 mega spruce, dark oak, jungle, mangrove, two huge mushrooms and a bee nest; `clear_trees(chest)`: nothing of them left, no scaffolding, the logs in the chest (split into four tests, `trees_forest_spruce`, `_jungle`, `_dark`, `_mixed`, each 3-4 min) |
| `canal_schem_unsupported` | a wall 3x3x24 and two bricks in a hole in a stone box (unreachable): the wall must be built completely (the unreachable bottom-layer cells are given up after 60 s so the layers above get built), the two are retried once and reported by `schem_left()` as "2 not reached" |
| `canal_smoke` | the whole `scripts/canal.txt` (from "survival" on) on a small copy of the canal: dig, plug the water, dig the water trench, build two placements from a shulker box, fill with water |

## How it works

### The testing profile
`%APPDATA%\ModrinthApp\profiles\Manhatten Testing` (spelled that way). `mc.install()`
keeps exactly this in its `mods` folder, copying only when a file changed:

| jar | from |
|---|---|
| `fabric-api-0.167.0+26.3.jar` | the Gradle cache (downloaded from maven.fabricmc.net for building this mod) |
| `liskov-<liskov_version>.jar` | the local Maven repository (`~/.m2`, where Liskov's `publishToMavenLocal` puts it) |
| `litematica-fabric-*.jar`, `malilib-fabric-*.jar` | the `Bestes_projekt_1.26.3` profile's `mods` folder (read only; skipped if missing) |
| `manhattan-<version>.jar` | `build\libs` |
| `manhattan-testbridge-<version>.jar` | `build\libs` (test only, see below) |

Every game also starts with the mod's own settings reset (`config/manhattan.json`, `buildtools.json`, `loadchest.json`,
`survivalkit.json`, `manhattan-chests/`: want-list, safe areas, chest index), so one run's `want(...)` cannot change the next run.
The queue is scheduled longest first from `tmp/ingame/durations.json` (the last duration of every test, updated after each run;
unknown tests count as long). Tests that need the shared flat world switch back to it if the game is in another test's world.
A failed test is run once more on a fresh world (`--retries N`, 0 = never); a pass is printed as "PASSED ON RETRY" with the first failure.
`--tick N` sets `/tick rate` of the test worlds (default 20 = vanilla; 40 gave no speed-up when this was measured: the time went into Baritone's
real-time path calculation, not game ticks, and the tree tests got less reliable). The forest test is four tests
(`trees_forest_spruce|jungle|dark|mixed`) so that they run on four games at once.
Test commands wait for the server to have run them (`Ctx.sync`, a `/time query` answer), not for a fixed time.

Older `baritonequeue-*` / `manhattan-*` / `manhattan-testbridge-*` / `fabric-api-*` jars and any Baritone jars there are deleted; the old `survivalkit`,
`buildtools` and `loadchest` jars are never installed (and removed if found). It also sets a few `options.txt`
values for unattended runs: no pause when the window loses focus, sound off, no accessibility first-start screen,
render distance 6.

The test world `saves/manhattan-test` is created by the bridge on the first run (flat, creative, cheats on, no
structures, seed 20261109) and reused afterwards. Delete the folder to start fresh.

### Launching (`tests/ingame/mc.py`)
`mc.launch()` builds the command line the way a launcher does, from the Modrinth App's own files:
`meta/versions/26.3-0.20.1/26.3-0.20.1.json` (libraries, main class `KnotClient`, asset index),
`meta/libraries`, `meta/assets`, Modrinth's Java 25 (`meta/java_versions/zulu25*`, else `tools\jdk-25*`), and its
own copy of the natives in the profile's `.natives` folder. Game output goes to the profile's
`logs/testbridge-stdout.txt`; the normal log is `logs/latest.log`.

**Other Minecraft instances are never touched.** Processes are matched by their `--gameDir`: only a java process
whose game dir is exactly the testing profile counts. A testing instance that is still open from before is closed
through the bridge (`quit`), and force-closed only if it does not exit within a minute — again only processes with
that game dir. `install.bat` (the AFK profile) is separate and unchanged.

### The bridge (`src/ingame`, jar `manhattan-testbridge-<version>.jar`)
A small client mod built by `build.bat` next to the main jar (Gradle source set `ingame`, task `testBridgeJar`).
It is only ever installed into the testing profile. It listens on **127.0.0.1:25599** (loopback only;
`-Dmanhattan.testbridge.port` / env `MANHATTAN_BRIDGE_PORT` change it), one command per line, one JSON answer per
line. It lives in the package `dev.manhattan`, so it can start scripts and read the runner directly. It also
closes the pause screen if one opens, so an unfocused window never pauses the test world.

| command | answer |
|---|---|
| `ping` | `{"ok":true,"pong":true}` |
| `state` | screen class, `inWorld`, position, health, food, game mode, dimension, time, number of chat lines, `script` (running) |
| `chat <text>` / `chat /<command>` | sends chat, or a command as the player (client commands like `/queue …` work too) |
| `chatlog [from]` | every chat line since index `from` (also the client-only lines mods print), and `next` |
| `block x y z` | block id at that position from the integrated server, plus `\|minecraft:water` if it holds a fluid |
| `count <item>` | how many the player carries |
| `entities <type> [radius]` | how many living entities of that type are near the player |
| `world <name> [seed]` | opens that single-player world, or creates it (flat, creative, cheats) |
| `leave` | back to the title screen (saves) |
| `runfile <path>` | starts the Manhattan script in that file (the editor's script is left alone) |
| `script` / `stopscript` | runner status / stop the running script |
| `editor` | opens the editor; `screen` names the open screen, `screen close` closes it |
| `quit` | leaves the world and closes the game |

By hand (or from Claude), with the game open (`run.bat --keep-open`):

```
python tests\ingame\bridge.py state
python tests\ingame\bridge.py chat /tp @s 0 -60 0
python tests\ingame\bridge.py chatlog 0
```

Why not an existing MCP mod: there are some for 26.1.x (e.g. MCP Fabric on Modrinth, InventivetalentDev's
minecraft-mcp), but they can only see the game from outside, through chat. The tests need the script runner's
state, client-only chat lines and exact block checks, and the bridge has no outside dependencies to trust or keep
in step with Minecraft versions.

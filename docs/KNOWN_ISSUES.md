# Known issues and open work

Collected on **2026-12-21** from the repository (version 3.1.1): the "still open" sections of
[TEST_SUITE.md](TEST_SUITE.md), [VALIDATION.md](VALIDATION.md), [REWRITE.md](REWRITE.md) and [MANHATTAN3.md](MANHATTAN3.md),
the README of the Rust workspace, and a read of the code. Each entry names where it comes from. "Open" means open in
the last record, not re-checked by running the game.

**Status key:** `bug` is wrong behaviour, `unverified` is not tested or only partly tested, `missing` is not built,
`docs` is a documentation or setup defect.

## Gameplay (Java client and fleet)

| Status | Issue | Source |
|---|---|---|
| bug | `mine_ores/27f5e27c9d` (`exposed: 0`) still fails. The access tunnels leave the bot in a pit and Midtown finds no path through the protected stone to the stands beside four ores. It passes about 99% of the time in other cases. It is the only case that fails in `clearcheck-11` | VALIDATION.md, validation-005 |
| bug | `combo_build/5ef94605aa`: the two roof logs of a hut are not placed. Reproduces | VALIDATION.md, validation-005 |
| bug | `clear_seal` with a 1-high area and fluid on two sides leaves the corner block: both fluid cells lie under a stone ceiling and only one can be seen from a stand at eye height, so the block stays dry and the dig never floods | TEST_SUITE.md, "Still open" |
| bug | `drown_escape`: a 1-wide shaft full of water still drowns the bot now and then | TEST_SUITE.md, "Still open" |
| bug | Trees: logs left near the first birch log in some `clear_trees` cases; a retry that builds a short pillar in the trunk was added but marked "in-game verification pending" | VALIDATION.md, validation-001 |
| unverified | Fluid and falling-block checks cover immediate neighbours only. Long chains, block updates, multi-block placements and third-party interactions are not verified | MANHATTAN3.md, "Protection" |
| unverified | Full multiplayer behaviour, expired-assignment races, fluid propagation and gravity chains need representative tests. There is no networked lock-race test | REWRITE.md |
| unverified | 3.1.1 ("stability and performance fixes") is recorded as "offline checks passed; not tested in game" | CHANGELOG.md |
| unverified | The validation streak has not started: validation-001 to -005 each had failures or interruptions (best: 3,371 of 3,384 passed, 99.6%). Final qualification also needs both 1,728,000-tick endurance scenarios, which are not built | VALIDATION.md, TEST_SUITE.md |
| missing | Fleet cases that share one server (several cases per server) and the endurance suite | TEST_SUITE.md |
| missing | Full server history in the Monitor and peer terrain sharing | REWRITE.md |

## Tunnels (fleet, 2026-12-26)

| Status | Issue | Source |
|---|---|---|
| missing | A tunnel without an opening is not dug, and bots make no ramp. Dig an entrance first | FLEET.md, "Tunnels" |
| missing | Java clients in a fleet get no tunnel sections; the solo client keeps its own tunnel digging | FLEET.md, "Tunnels" |
| missing | With an entrance, nobody digs on over a cave's open floor from the cave side: a long tunnel with a big cave in the middle has fewer faces for a while | `Tunnels.open` |
| missing | What bots built in caves beside the tunnel, or more than 18 blocks from their section, may stay there | `rust/engine/src/worker/tunnel.rs` |
| unverified | Bots still die to monsters: 7 to 13 deaths in the 60 mob cases with 2 to 32 bots | TEST_SUITE.md, "Tunnel checks" |
| unverified | The two real tunnels are tested as rebuilt from their exports in a built hill, not in the real world. Nothing was tried on a real server | TEST_SUITE.md, "Tunnel checks" |

## Security and trust

| Status | Issue | Source |
|---|---|---|
| unverified | The fleet release check is a compatibility handshake, not client attestation. Mismatched clients may play without worker authorisation | MANHATTAN3.md |
| docs | JavaScript jobs run in a separate JVM with limits (128 MiB heap, 200,000 statements, 12 s, 64 KiB source) but this is not an operating-system sandbox; use trusted sources only. A distribution licence audit is still pending | MANHATTAN3.md, REWRITE.md |
| unverified | Local protection locks are not uploaded when you connect to a fleet | MANHATTAN3.md |

## Rust workspace

| Status | Issue | Source |
|---|---|---|
| missing | The engine does not do schematic builds, drain and flood tasks, or chest and base logistics. It supports `CLEAR_AREA`, `CLEAR_TREES`, `FILL_WATER` and `MINE` only | `rust/engine/src/worker.rs` |
| missing | Online (Microsoft) authentication, encrypted or non-loopback servers, scripts, and live Fleet submission or monitoring in Studio | rust/README.md |
| unverified | `worker.rs` is about 6,000 lines and has 6 unit tests; the 40 Rust tests do not run against a server. Pathfinding has 10 tests, but pillar, bridge, swim and fall behaviour is mostly covered only by slow server runs | `rust/` |
| docs | `rust/README.md` says only excavation is implemented and that mining, tree clearing and fluid fill are not; the code handles `CLEAR_TREES`, `FILL_WATER` and `MINE` | `rust/README.md` vs `worker.rs` |
| docs | `rust/README.md` gives PowerShell commands only | `rust/README.md` |

## Test harness and tooling

| Status | Issue | Source |
|---|---|---|
| bug | Deming downloads the Fabric loader profile for every game, so no game starts without internet. About 1% of games fail at start with "Mod error: I/O error" while copying mods (retries cover them) | TEST_SUITE.md |
| bug | `/tick rate` does not speed up the bot, which runs on the client's 20-ticks-per-second loop. Faster-than-real-time runs need the client timer sped up in the test bridge | TEST_SUITE.md |
| unverified | Throughput above 32 simultaneous games has no controlled evidence; the suite is run at 20 to 32 | VALIDATION.md |
| missing | `tests/suite/baseline/` is the first run's summary; the next full run on a current build should replace it | TEST_SUITE.md |
| docs | Deming (the game launcher the suites use) lives in a separate repository, `GermanCGArtist/Deming`, and is not built by this repository. The Rust and Deming docs assume a sibling checkout | rust/README.md, tests/deming/README.md |

## Docs and setup

| Status | Issue | Source |
|---|---|---|
| docs | `install.bat` and `tests/suite/run_rust.py` contain a hard-coded Windows user path (`C:\Users\PC-Julian\...`), and `docs/TESTING.md` quotes one. They only work on the author's machine unless edited | `install.bat`, `run_rust.py`, TESTING.md |
| docs | Several docs and scripts assume Windows and Modrinth profile names (`Bestes_projekt_1.26.3`, `Manhatten Testing` with that spelling). `build.sh` exists, but the in-game test runner (`tests\ingame\run.bat`) and `install.bat` are Windows-only | README.md, TESTING.md |
| docs | The README and `FLEET.md` link to a standalone `manhattan-fleet-server` repository, while the same code is in `fleet-server/` here. It is not clear which is the source of truth | README.md, FLEET.md |
| docs | The in-game test table in `docs/TESTING.md` lists 13 tests; `tests/ingame/run_tests.py` defines about 85 (many more fill-water shapes, trading, crafting, Westside, schematics, canal, tunnel and tree tests) | TESTING.md, `run_tests.py` |
| docs | `CHANGELOG.md` still says "Tested means seen working in game on the 26.1.1 AFK profile"; the build targets 26.3 | CHANGELOG.md |
| docs | `docs/MANHATTAN3.md` and `docs/REWRITE.md` were written while the rewrite was on a branch; they now carry a status note. Older reference pages still describe the legacy `#`-line workflow | MANHATTAN3.md, REWRITE.md |
| fixed here | A swallowed `\r` split the text `tests\ingame\run.bat` over two lines in `DESIGN.md` and `TESTING.md`; the README had a non-UTF-8 dash; the Minecraft version in `DESIGN.md`, `GETTING_STARTED.md`, `HEAVYMATICA_API.md` and `tests/deming/README.md` said 26.1.1; the README named Liskov 0.2.3 while the build uses 0.2.4 | this change |

## Suggested order of work

1. Add regression tests for the open gameplay bugs above (one case each), starting with `mine_ores/27f5e27c9d` and
   `combo_build/5ef94605aa`, which already reproduce.
2. Cover the Rust worker with unit tests on recorded worlds (like `rust/engine/testdata/trench_hill_3412.txt`) before
   adding new task kinds.
3. Replace the hard-coded paths with environment variables or a config file.
4. Decide where the fleet server lives and remove the other copy of its docs.
5. Merge `sim/dryrun`, then check what `codex/manhattan-rust` still adds (see [BRANCHES.md](BRANCHES.md)).

# The Rust workspace

`rust/` holds a native toolchain for running Manhattan **fleet jobs without a Minecraft game window**. Three crates
live in one Cargo workspace (`rust/Cargo.toml`, members `core`, `engine`, `studio`). It does not replace the Java mod:
the Rust side works Fleet jobs only and does not run scripts.

| Crate | Package | Lines | What it is |
|---|---|---|---|
| `rust/core` | `manhattan-core` | ~1.5k | Shared geometry (`Work` boxes, exclusions, phase planning, `Assignment` checks), `Protection` phase locks, the project schema and section splitting (`ChunkGrid`), and the Fleet v5 wire contract with gzip/Base64 packet framing and reassembly |
| `rust/engine` | `manhattan-engine` | ~22k | A headless Minecraft client for 26.3, 26.4 and 26.4.1 (protocols 777 to 779) that connects to a server, joins a Fleet and works leased sections |
| `rust/studio` | `manhattan-studio` | ~0.2k | An `eframe`/`egui` editor for excavation drafts. It exports local project JSON or a Fleet v5 `submit_job` request and never submits a job itself |

`manhattan-core` is a Rust port of the Java `common` module. The two must stay in step: the Fleet schema, release and
policy strings are injected into the Rust build by `rust/core/build.rs`, and the engine refuses to join a fleet whose
`welcome` does not match them.

## What the engine can do today

As of 3.6.0:

- **Connect:** offline-mode login to a server on the loopback interface (`127.0.0.1`). The Engine asks the server for its
  version first (`version.rs`). Inside, all ids are those of 26.4; what a 26.3 server sends is translated where it is read.
  There is no Microsoft login and no encryption. Bots without an account are described in [FLEET.md](FLEET.md).
- **Fleet:** join, heartbeats, lease requests, section reports and reconnects (a bot that loses its connection retries
  up to 20 times instead of ending the process).
- **Task kinds:** everything but `SCRIPT`: digging, tunnels, strip mines, mining, trees, filling, draining, flooding, schematic builds,
  dumping and restocking. The table is in [rust/README.md](../rust/README.md#job-kinds-a-worker-runs).
- **Base:** trips to the chests for tools, food and blocks, a respawn bed, and sleeping.
- **Movement and survival:** 20 Hz movement, A* pathfinding, pillars, bridges, swimming; food, sword, bow and shield.

Not implemented: online or encrypted servers, scripts, and live Fleet submission or monitoring from Studio. Open problems
are in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

## Where the worker's code is

`rust/engine/src/worker.rs` holds the bot's state, the connection and the tick. The rest is in `worker/`:

| Module | What |
|---|---|
| `packets` | play packets, Fleet messages, locks |
| `lease`, `jobs`, `tunnel`, `mine` | digging a section; the jobs that are not digging; sections of a tunnel; of a strip mine |
| `targets` | which block or cell comes next |
| `blocks`, `travel` | placing and breaking single blocks; ways to a target and getting unstuck |
| `survival`, `combat`, `base` | air, lava and food; mobs; chest trips, bed and sleep |
| `suite`, `tests` | the test suite's steps; unit tests |

## Build and test

You need a recent stable Rust toolchain. From the repository root:

```bash
cargo build --locked --manifest-path rust/Cargo.toml --workspace
cargo test  --locked --manifest-path rust/Cargo.toml --workspace
cargo run   --locked --manifest-path rust/studio/Cargo.toml        # the Studio editor
```

`cargo test` runs about 130 unit tests in a few seconds once compiled; CI runs them on Windows and Linux. They cover packet decoding, block registry data, tool and break-time maths, pathfinding cases, inventory
handling, Fleet framing and project splitting. They do **not** talk to a Minecraft server; behaviour against a real
server is covered by the Deming scenarios and the suite runners described in [TESTING.md](TESTING.md).

## Running the engine

The engine is one executable that runs one or more bots in a single process:

```
manhattan-engine <mode> <port> <name> [<name> ...]
```

| Mode | What it does |
|---|---|
| `join-probe` | Logs in, acknowledges the teleport, receives a chunk and answers keepalives, then exits |
| `fleet-probe` | Also expects a compatible `welcome` from the fleet server |
| `lease-probe` | Also takes a lease, without completing the work |
| `worker` | Joins the fleet and works leased sections until the job ends |

`<port>` is the server's port. Each `<name>` is 1 to 16 letters, digits or underscores and must be unique in the
process; one process can host many bots (the 64-bot trench runs used one process). Output is one JSON object per line.

Environment variables the code reads:

| Variable | Effect |
|---|---|
| `MANHATTAN_WORKER_TIMEOUT_SECS` | Hard limit for one worker, default `1800`. Probes always use 90 s |
| `MANHATTAN_TRACE` | Verbose worker trace |
| `MANHATTAN_TRIP_TRACE` | Trace of long trips |
| `MANHATTAN_NO_SPRINT` | Disable sprinting |
| `MANHATTAN_WATCH` | `x,z`: log every block update the engine applies in that column (debugging) |
| `MANHATTAN_ENGINE` | Used by the Deming specs to find the executable (not read by the engine) |

## Fleet protocol notes

The engine uses the same JSON messages as the Java client (`manhattan_fleet:msg`, protocol 5). Large payloads are
gzip-compressed and Base64-framed into packets and reassembled out of order (`packet_chunk` in `rust/core/src/fleet.rs`,
with a decompression size limit). The fleet server treats an engine bot like any other Worker.

## Benchmarks and real jobs

| What | Where | Result recorded in |
|---|---|---|
| Join, fleet, lease and 4-bot clear scenarios | `tests/deming/bench-rust-*.json` | [rust/README.md](../rust/README.md) |
| The autobahn trench (48 and 97 jobs, 4 to 64 bots) | `tests/suite/real_run.py` | [TEST_SUITE.md](TEST_SUITE.md), "Real job" |
| Generated suite cases against one server | `tests/suite/run_rust.py`, `server_run.py`, `server_cases.py` | [TEST_SUITE.md](TEST_SUITE.md) |

The trench runs cleared 218,484 solid blocks with no block left, at about 95 blocks a minute per bot. Four bots take
roughly four times as long as sixteen. Times vary by about a third between runs.

## Related branches

`codex/manhattan-rust` holds a spectator stream to a viewer that is not merged (see [BRANCHES.md](BRANCHES.md)).

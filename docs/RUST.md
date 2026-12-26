# The Rust workspace

`rust/` holds a native toolchain for running Manhattan **fleet jobs without a Minecraft game window**. Three crates
live in one Cargo workspace (`rust/Cargo.toml`, members `core`, `engine`, `studio`). It does not replace the Java mod:
the Rust side works Fleet jobs only and does not run scripts.

| Crate | Package | Lines | What it is |
|---|---|---|---|
| `rust/core` | `manhattan-core` | ~1.3k | Shared geometry (`Work` boxes, exclusions, phase planning, `Assignment` checks), `Protection` phase locks, the project schema and section splitting (`ChunkGrid`), and the Fleet v5 wire contract with gzip/Base64 packet framing and reassembly |
| `rust/engine` | `manhattan-engine` | ~10.3k | A headless Minecraft client for protocol 777 (26.3) that connects to a server, joins a Fleet and works leased sections |
| `rust/studio` | `manhattan-studio` | ~0.2k | An `eframe`/`egui` editor for excavation drafts. It exports local project JSON or a Fleet v5 `submit_job` request and never submits a job itself |

`manhattan-core` is a Rust port of the Java `common` module. The two must stay in step: the Fleet schema, release and
policy strings are injected into the Rust build by `rust/core/build.rs`, and the engine refuses to join a fleet whose
`welcome` does not match them.

## What the engine can do today

Read from the code on `main` (3.1.1), not only from the older README:

- **Connect:** offline-mode login to a server on the loopback interface (`127.0.0.1`), Minecraft protocol 777. There
  is no Microsoft login, no encryption and no public-server support.
- **Fleet:** join, heartbeats, lease requests, section reports and reconnects (a bot that loses its connection retries
  up to 20 times instead of ending the process).
- **Task kinds:** `CLEAR_AREA`, `CLEAR_TREES`, `FILL_WATER` and `MINE`. Any other kind is refused with
  "unsupported task kind". (The README in `rust/` still says only excavation is supported; that text is out of date.)
- **Movement:** 20 Hz movement, collision, A* pathfinding, pillars, falling and swimming.
- **Work:** chunk and block-update decoding, top-down breaking with tool selection and haste, falling blocks,
  fluid plugging, inventory and tool swapping.

Not implemented (see [KNOWN_ISSUES.md](KNOWN_ISSUES.md)): schematic builds, drain and flood tasks, chest and base
logistics, online or encrypted servers, scripts, and live Fleet submission or monitoring from Studio.

## Build and test

You need a recent stable Rust toolchain. From the repository root:

```bash
cargo build --locked --manifest-path rust/Cargo.toml --workspace
cargo test  --locked --manifest-path rust/Cargo.toml --workspace
cargo run   --locked --manifest-path rust/studio/Cargo.toml        # the Studio editor
```

`cargo test` runs 40 unit tests (core 9, engine 28 plus 1 ignored benchmark, studio 2 for the draft editor) in well under a second once
compiled. They cover packet decoding, block registry data, tool and break-time maths, pathfinding cases, inventory
handling, Fleet framing and project splitting. They do **not** talk to a Minecraft server; behaviour against a real
server is covered by the Deming scenarios and the suite runners described in [TESTING.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md).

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
| The autobahn trench (48 and 97 jobs, 4 to 64 bots) | `tests/suite/real_run.py` | [TEST_SUITE.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TEST_SUITE.md), "Real job" |
| Generated suite cases against one server | `tests/suite/run_rust.py`, `server_run.py`, `server_cases.py` | [TEST_SUITE.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TEST_SUITE.md) |

The trench runs cleared 218,484 solid blocks with no block left, at about 95 blocks a minute per bot. Four bots take
roughly four times as long as sixteen. Times vary by about a third between runs.

## Related branches

Work on the engine continues on branches that are not merged yet (see [BRANCHES.md](BRANCHES.md)): `sim/dryrun`
(dry-run harness, respawn and bed handling, path fixes) and `codex/manhattan-rust` (spectator streaming to a viewer, a
suite parity commit).

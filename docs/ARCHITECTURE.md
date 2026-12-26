# Architecture overview

This page is the map of the repository as of **3.3.0** (client), **1.0.0** (fleet server) and **0.1.0** (Rust engine).
It describes what is in the repository and how the pieces talk to each other. [DESIGN.md](DESIGN.md) goes deeper into
the Java client: the script language, the workspace UI, `clear_area` and `fill_water`.

## Pieces at a glance

| Piece | Where | Language | Size (approx.) | Role |
|---|---|---|---|---|
| **Client mod** | `src/main/java` | Java 25 | 224 files, 81k lines | The Fabric client mod: script language, workspace UI, Jobs, Midtown path engine, survival helpers, Fleet client |
| **Common** | `common/` | Java | 4 files, 0.5k lines | Code shared by client and server: `Work` geometry, `Protection` locks, the Fleet wire contract (`FleetWire`) |
| **Fleet server** | `fleet-server/` | Java | 34 files, 13.6k lines | Server-side Fabric mod that hands chunks of a job to many bots as leases |
| **JavaScript worker** | `client/javascript/` | Java + GraalJS | 2 files | Runs trusted job scripts in a separate process (128 MiB heap, 200,000 statements, 12 s) |
| **Rust engine** | `rust/engine` | Rust | 10.3k lines | A headless Minecraft client (protocol 777) that works Fleet jobs without a game window; see [RUST.md](RUST.md) |
| **Rust core** | `rust/core` | Rust | 1.3k lines | Rust copy of the shared geometry, project schema and Fleet v5 wire contract |
| **Studio** | `rust/studio` | Rust (egui) | 0.2k lines | Offline editor for excavation drafts; exports project JSON or a Fleet `submit_job` request |
| **MCP bridge** | `mcp/` | Node.js | `server.mjs` | Local MCP server that lets an AI assistant read projects, ledgers, telemetry and incident bundles |
| **Tests and harnesses** | the Manhattan-Testing repository (`java/`, `tests/`); Rust unit tests are in `rust/` | Java, Python | | See [TESTING.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md) and [TEST_SUITE.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TEST_SUITE.md) |

Versions pinned in the build: Minecraft 26.3, Fabric Loader 0.20.1, Fabric API 0.167.0+26.3, Liskov 0.4.4+mc26.3,
Java 25. The Rust engine speaks Minecraft protocol 777. Client and server speak Fleet protocol 5 (`FleetWire`); a peer
on another protocol gets a message naming both versions.

## How the pieces connect

```mermaid
flowchart LR
  subgraph Player["Player's PC"]
    UI["Workspace UI (J)<br/>script editor, Jobs, Monitor"]
    Client["Client mod<br/>(Java, Midtown, helpers)"]
    JS["JS worker<br/>(separate JVM)"]
    UI --- Client
    Client -. "trusted scripts" .-> JS
  end
  subgraph Server["Minecraft server"]
    Fleet["Fleet server mod<br/>leases, queue, roads, sleep, chests"]
  end
  subgraph Headless["Headless bots"]
    Engine["Rust engine<br/>worker mode, many bots per process"]
  end
  Client <-- "Fleet v5 JSON<br/>manhattan_fleet:msg" --> Fleet
  Engine <-- "Fleet v5 JSON<br/>+ Minecraft protocol 777" --> Fleet
  Studio["Rust Studio<br/>(offline editor)"] -. "project JSON /<br/>submit_job" .-> Fleet
  MCP["MCP bridge<br/>(Node)"] -. "reads files:<br/>projects, ledger, telemetry" .-> Client
```

Two kinds of bot exist. A **client bot** is a normal Minecraft client with the Manhattan mod: it runs scripts, shows the
UI and can work Fleet jobs. An **engine bot** is a lightweight process with no rendering that only works Fleet jobs.
Both receive their work from the same fleet server over the same wire contract.

## The client mod (`src/main/java/dev/*`)

| Package | Responsibility |
|---|---|
| `dev.manhattan` | Script language (`Lexer` → `Parser` → `Interp`), editor, runner, jobs, ledger, chunking (`ChunkGrid`, `ChunkRunner`), `ClearProcess`, Fleet client (`dev.manhattan.fleet`) |
| `dev.midtown` | Path engine: async 3D A* planner, executor, body controller, peer awareness (`api`, `body`, `exec`, `plan`) |
| `dev.harlem` | Road engine: named roads (Autobahn, Bundesstrasse, Strasse) that bots ride on long trips; see [HARLEM.md](HARLEM.md) |
| `dev.survivalkit` | Eating, defence, sleeping, restock, respawn and reconnect |
| `dev.buildtools` | Water fill, drain, flood, scaffold, escape, safe areas |
| `dev.loadchest` | Unloading into chests, picking up drops |
| `dev.westside` | Villager trading (`villagers()` / `trade()`) |
| `dev.baritonequeue.api` | Only `ManhattanAreas`, kept under the old package name because Heavymatica looks it up by name |

The last three helper packages started as separate addons. They still keep their own config files and chat commands, but
nothing acts on its own: the script starts them, and they talk through the in-process `RuntimeBus`.

## Jobs, projects and the ledger

A **project** is a folder of tasks (kinds such as `CLEAR_AREA`, `CLEAR_TREES`, `FILL_WATER`, `MINE`, schematic builds,
drain and flood). Each task refers to a named **area**, which is cut into **sections** (16 × 16 columns by default).
A **ledger** under `config/manhattan-jobs/` records which sections are `DONE`, `FAILED` or still open, so a stopped run
carries on where it left off.

On a fleet, the editor submits the project once. The server cuts it into sections, and workers hold **leases** on them
(one section at a time, kept one chunk apart from other workers). A worker reports `DONE` or a failure; the server
audits finished jobs and reopens sections with blocks left, up to four rounds (`auditRounds`).
See [FLEET.md](FLEET.md) and the [fleet server README](../fleet-server/README.md).

## Protection

Phase locks cover the full height of their X/Z footprint. Travel may cross a protected area but cannot dig, bridge or
pillar in it. Edits are checked against a `WorkBoundary` (world identity, bounds, masks, protected areas and fleet
grants). The checks cover immediate neighbours for fluids and falling blocks; longer chains are not verified (see
[KNOWN_ISSUES.md](KNOWN_ISSUES.md)).

## Where to read next

| If you want to… | Read |
|---|---|
| use the mod | [GETTING_STARTED.md](GETTING_STARTED.md), [MANHATTAN3.md](MANHATTAN3.md), [SCRIPTING.md](SCRIPTING.md) |
| run many bots | [FLEET.md](FLEET.md), [RUST.md](RUST.md) |
| understand the client internals | [DESIGN.md](DESIGN.md), [MIDTOWN_ROADMAP.md](MIDTOWN_ROADMAP.md) |
| run or extend the tests | [TESTING.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md), [TEST_SUITE.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TEST_SUITE.md), [VALIDATION.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/VALIDATION.md) |
| know what is broken or unverified | [KNOWN_ISSUES.md](KNOWN_ISSUES.md) |
| know which branch holds what | [BRANCHES.md](BRANCHES.md) |

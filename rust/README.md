# Manhattan native 26.3 development builds

The Rust workspace lives under `rust/` with three crates:

- `manhattan-core` (`rust/core`): Shared geometry (`Work` boxes, exclusions, phase planning, `Assignment` checks), `Protection` phase locks, project schema & `ChunkGrid.split` sectioning, and the Fleet v5 wire contract (with `packet_chunk` gzip/Base64 framing & reassembly).
- `manhattan-engine` (`rust/engine`): Loopback-only Minecraft protocol 777 client. Supports `join-probe`, `fleet-probe`, `lease-probe`, and autonomous `CLEAR_AREA` excavation `worker` mode (chunk/block-update decoding, 20 Hz movement + A* pathfinding, top-down block breaking, Fleet heartbeats/leases/reports). No Microsoft accounts or public servers are used.
- `manhattan-studio` (`rust/studio`): Offline excavation draft editor built with `eframe`/`egui` and `manhattan-core`. Exports local project JSON or Fleet v5 `submit_job` requests without submitting jobs.

## Build from the Manhattan checkout

Use Java 25 for Fleet and a recent stable Rust toolchain. Build the matching
Deming branch in a sibling checkout. Commands below use PowerShell.

```powershell
cargo build --locked --manifest-path rust/Cargo.toml --workspace
cargo test --locked --manifest-path rust/Cargo.toml --workspace
cargo run --locked --manifest-path rust/studio/Cargo.toml
./gradlew.bat :fleet-server:assemble
cargo build --locked --manifest-path ../Deming/Cargo.toml -p deming-cli
```

## Deming probes & worker benchmarks

Use a dedicated Deming test configuration with automatic pruning disabled.
The paths in the specs are relative to the Manhattan checkout. Deming supplies
the dynamic server port. Its normal Minecraft provisioning may need downloads.

```powershell
$env:MANHATTAN_ENGINE = (Resolve-Path rust/target/debug/manhattan-engine.exe).Path
$deming = (Resolve-Path ../Deming/target/debug/deming.exe).Path
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-join-4.json
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-fleet-4.json
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-leases-4.json
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-clear-4.json
```

All four scenarios schedule two Engine processes with two identities each. Use
a scheduler limit of at least two processes and 512 MiB total Engine
reservation. Deming records each Engine's JSON lines in its archived instances
directory and verifies a result for each requested worker.

* `bench-rust-join-4`: requires play login, teleport acknowledgement, chunk packet receipt and keepalive.
* `bench-rust-fleet-4`: additionally requires a compatible `welcome` from `manhattan-fleet-server`.
* `bench-rust-leases-4`: uses the `rust_leases_4` benchmark fixture to verify four simultaneous lease owners without completing work.
* `bench-rust-clear-4`: launches four autonomous `worker` bots that claim all nine sections of a 48×48×3 dirt pit, navigate, dig top-down to completion, and pass server-side verification (`0` solid blocks remaining, every chunk `DONE` once).

Online Microsoft authentication, encrypted non-loopback servers, non-excavation tasks (mining, tree clearing, fluid fill/drain, schematics), chest/base logistics, and live Fleet submission/monitoring in Studio are not implemented yet.

# Manhattan native 26.3 development builds

The Engine is a loopback-only Minecraft protocol 777 probe. Each worker uses a
distinct offline profile and connection. The process exits after all probes
succeed or a worker fails. No Microsoft accounts or public servers are used.

Studio is a separate offline excavation draft editor. It writes a project JSON
or a Fleet v5 submit_job request. Only the request contains the assignment
policy. Exporting a file never submits a job. The grid follows ChunkGrid.split
for one inclusive box with no Y subdivision and no custom section overrides.

## Build from the Manhattan checkout

Use Java 25 for Fleet and a recent stable Rust toolchain. Build the matching
Deming branch in a sibling checkout. Commands below use PowerShell.

```powershell
cargo build --locked --manifest-path rust/Cargo.toml
cargo run --locked --manifest-path rust/studio/Cargo.toml
./gradlew.bat :fleet-server:assemble
cargo build --locked --manifest-path ../Deming/Cargo.toml -p deming-cli
```

## Deming probes

Use a dedicated Deming test configuration with automatic pruning disabled.
The paths in the specs are relative to the Manhattan checkout. Deming supplies
the dynamic server port. Its normal Minecraft provisioning may need downloads.

```powershell
$env:MANHATTAN_ENGINE = (Resolve-Path rust/target/debug/manhattan-engine.exe).Path
$deming = (Resolve-Path ../Deming/target/debug/deming.exe).Path
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-join-4.json
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-fleet-4.json
& $deming --config ../Deming/target/deming-test-config.json run submit tests/deming/bench-rust-leases-4.json
```

The config path above is an example of a local test configuration, excluded
from Git. All three scenarios schedule two Engine processes with two identities
each. Use a scheduler limit of at least two processes and 512 MiB total Engine
reservation. Deming records each Engine's JSON lines in its archived
instances directory and verifies a result for each requested worker.

* Join requires play login, teleport acknowledgement, chunk packet receipt
  and a keepalive exchange. Chunk geometry is not decoded.
* Fleet additionally requires a compatible welcome from the server mod.
* Leases additionally uses a benchmark-only fixture with four separated
  sections and a server assertion for four simultaneous lease owners.
  No worker reports a completed excavation. Do not deploy the benchmark jar
  to a live server.

The prototype does not implement movement, digging, online authentication,
remote management or autonomous jobs yet.

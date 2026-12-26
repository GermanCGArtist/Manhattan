# Rewrite verification

> **Status note (2026-12-21).** This page is a snapshot taken while the 3.0 rewrite was still on a branch (client 2.37.4,
> fleet server 0.10.2). The rewrite has since been merged (3.1.0, 3.1.1). Later verification is recorded in
> [VALIDATION.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/VALIDATION.md) and [TEST_SUITE.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TEST_SUITE.md). Open items are tracked in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

Client baseline a394e4a (2.37.4), Fleet upstream GermanCGArtist/manhattan-fleet-server
9d04d7f (0.10.2). Client build.bat --offline passed in 5 s with warm caches,
20 executed tasks and 9 up to date. No live performance baseline recorded.
Keep the root client paths for existing launchers, profiles and scenario runners.

## Verified locally

- Java 25 multi-project offline build passed, 48 tasks in 9 seconds with warm caches. This is build time, not a gameplay performance comparison.
- MCP tests passed. Fleet passed 98 server tests including lock revocation, stale renewal rejection and independent work.
- Shared tests exercise irregular overlapping volumes, exclusions, negative coordinates, different grid sizes, operation grants and lock revisions.
- JavaScript checks exercise compilation, content trust, host access denial and statement limits. The engine ZIP adds roughly 28 MB to the client.
- Live disposable Minecraft runs passed clear_resume (163.7 s), schem_add (29.5 s), workspace (5.4 s), fill_water (8.9 s), phase_protection (4.8 s) and ui_screens (17.9 s) across development revisions. The phase test exercises authority decisions in a loaded world, renders Jobs, duplicates a job and selects a section using mouse events. Offline editor checks cover merging, exclusions, undo, naming, draft persistence and conversion to native tasks. It is not a networked lock race test.
- Earlier bridge launches intermittently reset before world load. Retrying with six active Java processors helped. Input tests now exercise SDL key and mouse events. The earlier unsupported screenshot stub was replaced with actual PNG capture.

## Remaining release work

This is an incremental implementation. Legacy execution, presets and script fixtures remain while parity work continues.
Visual phases use native project tasks and the existing job library. Operations outside the creation tab still use existing tools.
The monitor uses local phase ledgers plus worker positions. Roads, base markers and loaded chunk details are available. Full server history and peer terrain sharing remain pending.
The Fleet manager and client entry point still own substantial coordination logic.
Unknown or mismatched peers cannot be workers. Full multiplayer behavior, expired assignment races, fluid propagation,
gravity chains, auxiliary interactions and cross-platform live performance still need representative testing.
The JS worker is for trusted inputs only. Existing language removal, full integration migration and a distribution license audit remain pending.

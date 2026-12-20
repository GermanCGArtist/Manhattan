# Manhattan 3 preview

The 3.0 rewrite was merged into `main` with release 3.1.0 (the current release is 3.1.1). It is still young: keep backups
and test on a copy of a world before using it on a production one. No automatic save conversion is required.
See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for what is not verified yet.

## Run a job

1. Press J and create or open a folder in Jobs. Expand Folder controls on smaller windows. A folder uses the project file format. Choose **Create job**.
2. **Job** offers excavation, selective mining, tree clearing, filling water with blocks, draining and flooding. Enter block IDs separated by commas. Excavation can preserve specific blocks. Use the storage shortcut to configure beds and chests, then save that infrastructure as a reusable base. Selecting a base applies it to the whole folder on confirmation. Schematic placements use the other tasks shortcut.
3. **Area** accepts in-world corner picks with J, saved areas, the current selection or two XYZ corners. Import replaces the layout. Add or subtract boxes for irregular volumes. Set the grid in Minecraft chunks and choose **Regrid current area** after changing it. This resets custom splits and names.
4. **Sections** lets you toggle individual sections, merge selected sections, split to chunks, rename a single section and exclude work. Undo restores up to 12 previous layouts for this editing session. A single selected section also exposes a full-height lock. This changes the world protection settings immediately, even before saving a draft. Manage existing locks above the tabs. Save a named draft before changing folders. Drafts are scoped to a world and dimension. Saving the same name replaces that draft. Loading a draft replaces the unsaved layout.
5. **Review** summarizes the work. Add it to the folder, add and run the entire folder locally, or add and open Fleet review with the requested pool and worker limit. Fleet review still requires submission. Overlapping predecessor sections must finish before downstream work can begin. Choose the all-tasks barrier for strict ordering.
6. **Monitor** shows the active folder's local phase ledger. Pick an operation and click a section to inspect its chunk, retry a failure, rename it, protect the full column, export diagnostics or duplicate the operation for editing. Duplicating creates a draft and assigns new task IDs only when added.

## Navigating the map

Drag to pan, scroll to zoom around the pointer, and use Fit to recenter. Switch Surface to Slice to sample a Y level. Hatching indicates missing terrain observations. Grid, Roads and Markers toggle independently. Named markers show the current folder's infrastructure and known Fleet workers in the current dimension. Hover for block and chunk coordinates. A purple overlay indicates protection. Editing geometry never unlocks protected columns.

## Protection

Travel may enter protected areas but cannot dig, bridge or pillar. A missing route can leave work unreachable.
Phase locks cover every height within their X/Z footprint, including future construction.
Wait for synchronization to finish before entering an active worksite. Acknowledgment means the client received the lock.
It cannot cancel an interaction already processed by Minecraft. Locks are stored by the Fleet server in world data or locally under manhattan-locks.
Local locks are not automatically uploaded when connecting to Fleet.

WorkBoundary grants break, placement and fluid actions only during scoped execution.
World identity, bounds, masks, protected areas and applicable Fleet grants are checked before edits.
Fluid and falling-block checks cover immediate neighbors only. Long chains, block updates,
multi-block placements and third-party interactions have not been comprehensively verified.

## JavaScript

Open Jobs > JavaScript. Review the entire source, trust its exact digest, compile, then review the folder before confirming.
Editing invalidates trust. The client runs GraalJS Community 25.0.2 in a disposable Java subprocess.
Limits include a 128 MiB Java heap, 200,000 statements, a 12-second timeout and 64 KiB source.
This is intended for trusted sources. A separate process with restricted guest APIs is not an operating system sandbox.
The server receives structured projects only. Fleet rejects script tasks.

The example assumes a saved area named pit. Height settings clip to the saved area.
Build expects the name of an available schematic placement. Each script defines one folder.
Use mine with a blocks array for selective digging. Only adjacent operation references are supported by after.

```js
const job = manhattan.createJob("Central Station");
job.excavate({area: "pit", minY: -32, maxY: 96,
              phaseSize: [4, 4], preserve: ["diamond_ore"]});
job.run();
```

## Build and compatibility

Use Java 25 and publish Liskov fbf3a1ee021e95be0d754f7d7692735e28b7821d to Maven Local first.
The workflow performs this step on clean machines. Run ./gradlew build once online to populate the caches.
Install the root client artifact and the fleet-server artifact separately. Both contain common.
The client is 3.1.1 and the bundled fleet server is 1.0.0, both on Fleet protocol 5. Mismatched clients may play without worker authorization.
The exact release check is a compatibility handshake, not client attestation.

For inexpensive iteration use ./gradlew --offline :common:workTest :projectQueueTest :fleet-server:fleetTest.
Use :scriptCompilerTest and :client:javascript:engineTest for JavaScript changes.
Run node mcp/test.mjs for project validation changes. Build :jar and :testBridgeJar before live tests.
Run python tests/ingame/run_tests.py -j 1 phase_protection workspace to check the UI and work scopes.

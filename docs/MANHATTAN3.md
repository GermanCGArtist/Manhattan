# Manhattan 3 preview

This branch is for isolated testing. Keep backups and avoid deploying it to a production world.
The previous release remains on main. No automatic save conversion is required.

## Run a job

1. Press J, open Jobs, and create a folder with a unique name. A folder uses the existing project file format. Pick an existing base or configure supplies in Base & Survival.
2. In Create job, choose an operation. Pick corners in the world with J, use the current selection, import a saved area, or enter two XYZ corners.
3. Set phase width and depth in chunks before importing. The default is 4 by 4. Reimport to regenerate. Use the wheel to zoom and drag to pan. Click sections to merge, split into chunks, or exclude.
4. Add the phases. Each saves its own copy of the selected cells. Adding another operation creates dependencies on earlier overlapping phases. Jobs without known footprints are conservative barriers.
5. Run the folder locally or submit through Fleet. In Monitor, select an operation and a phase to see progress, dependencies and failures. Retry failed phases or export an incident. Fleet workers appear when connected.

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
The release pair is 3.0.0/1.0.0 with protocol 5. Mismatched clients may play without worker authorization.
The exact release check is a compatibility handshake, not client attestation.

For inexpensive iteration use ./gradlew --offline :common:workTest :projectQueueTest :fleet-server:fleetTest.
Use :scriptCompilerTest and :client:javascript:engineTest for JavaScript changes.
Run node mcp/test.mjs for project validation changes. Build :jar and :testBridgeJar before live tests.
Run python tests/ingame/run_tests.py -j 1 phase_protection workspace to check the UI and work scopes.

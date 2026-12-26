# Manhattan 3 preview

The 3.0 rewrite was merged into `main` with release 3.1.0 (the current release is 3.1.1). It is still young: keep backups
and test on a copy of a world before using it on a production one. No automatic save conversion is required.
See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for what is not verified yet.

## Run a job

1. Press J, open **Jobs** and press **New job**.
2. **What to do**: dig, mine, fill water, clear trees, build, or drain or flood. Block names are separated by commas. A base camp gives the job its beds, chests and survival settings; it can also be set up later under Base and survival.
3. **Where**: pick two corners in the world with J, use the current selection, a saved area or six coordinates. **Add** and **Cut out** change the area by a box. The section size is in chunks; **Divide again** applies a new size and drops names and splits you made.
4. Click sections on the map to join, split, rename or leave them out. **Undo** goes back up to 12 changes. With one section chosen you can protect its full height; that takes effect at once, even without saving. **Save draft** keeps the form for this world and dimension.
5. **Review** shows the job. Create it, create and run it here, or create and run it on the fleet. Sections that overlap earlier ones wait for them.
6. The job's **Sections** map on the Jobs page shows the progress. Click a section to look at its chunk, retry, rename or protect it, copy a report, or copy the whole operation as a new job.

## Navigating the map

Drag to pan, scroll to zoom around the pointer, and use Fit to recenter. Switch From above to One layer to see one height. Hatching indicates missing terrain observations. Grid, Roads and Markers toggle independently. Named markers show the current folder's infrastructure and known Fleet workers in the current dimension. Hover for block and chunk coordinates. A purple overlay indicates protection. Editing geometry never unlocks protected columns.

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

Open Jobs > New job > JavaScript. Read the entire source, confirm that you trust it, let it be read, then check the steps before you create the job.
Editing invalidates trust. The client runs GraalJS Community 25.0.2 in a disposable Java subprocess.
Limits include a 128 MiB Java heap, 200,000 statements, a 12-second timeout and 64 KiB source.
This is intended for trusted sources. A separate process with restricted guest APIs is not an operating system sandbox.
The server receives structured projects only. Fleet rejects script tasks.

The example assumes a saved area named pit. Height settings clip to the saved area.
Build expects the name of an available schematic placement. Each script defines one job.
Use mine with a blocks array for selective digging. Only adjacent operation references are supported by after.

```js
const job = manhattan.createJob("Central Station");
job.excavate({area: "pit", minY: -32, maxY: 96,
              phaseSize: [4, 4], preserve: ["diamond_ore"]});
job.run();
```

## Build and compatibility

Use Java 25 and publish Liskov 034462f4c13ba4f6bf8dfc9b37c91aea0e18187b to Maven Local first.
The workflow performs this step on clean machines. Run ./gradlew build once online to populate the caches.
Install the root client artifact and the fleet-server artifact separately. Both contain common.
The client is 3.1.1 and the bundled fleet server is 1.0.0, both on Fleet protocol 5. Mismatched clients may play without worker authorization.
The exact release check is a compatibility handshake, not client attestation.

For inexpensive iteration use ./gradlew --offline :common:workTest :projectQueueTest :fleet-server:fleetTest.
Use :scriptCompilerTest and :client:javascript:engineTest for JavaScript changes.
Run node ../manhattan-testing/mcp/test.mjs for project validation changes. Build :jar and :testBridgeJar before live tests.
In Manhattan-Testing, run python tests/ingame/run_tests.py -j 1 phase_protection workspace to check the UI and work scopes.

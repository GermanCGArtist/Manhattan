# Manhattan validation log

## 2026-12-13 · Baseline qualification

Clean streak 0/2. Final optimized streak 0/2. No qualifying runs yet.

Manhattan checkpoint `a75a7d6` includes the ten existing source, documentation and test changes.
Deming branch starts at `28f31dacd75886e9b4b469811b58aeac5d16174c`.
GitHub returned no registered self-hosted runners for Manhattan. Execution is local.

| Batch | Fixed | Fresh | Batch seed | Status |
| --- | ---: | ---: | --- | --- |
| validation-001 | 3076 | 308 | 3205265981131695430 | Complete, 501 failures on fe64530 |

Run `python tests/suite/generate.py --batch-seed 3205265981131695430` to recreate the first batch.
Use `--validation` instead for a fresh batch. Run with `python tests/suite/run.py -j 32 --no-retry`.
Each archived case carries its parameters and seed. Fresh cases also carry the batch seed.

Only complete first-attempt passes count. A failed instance, infrastructure fault, missing result
or intervening fix resets the streak. Targeted debugging runs never qualify. Preserve evidence
and document the cause and fix for each failure before closure. Compare performance on fixed cases.
Final qualification also requires both 1,728,000-tick endurance scenarios in each run, within
the combined 64-instance limit approved on December 14.

## Smoke gate · 746df99

The build and offline tests passed. Luna started 32 families at concurrency 20
with 66.3 GiB available before launch. Smoke finished in 10 minutes with 31 passes and one failure. It does not count toward validation.

### mine_ores/2c1c6ecfa1 · investigation

All six ore blocks were mined but the inventory contained five coal. The client
log at 23:10:15 shows exact and nearby paths to (102, -60, 95) both failed.
The last drop was below the west edge, five blocks below the top. The access
pillar provided no safe route back down. Added a four-step stone staircase
on the north face outside the selection. The original access pillar, ore positions,
mining permissions and six-coal assertion remain unchanged. Replaying the same
seed changed only the 91 mining fixtures. In-game verification pending.

### validation-001 · first failures

This batch is diagnostic after first-attempt failures. It continues on the original jars and
archived inputs. Both streaks remain zero. These fixes await a separate build and replay.

* `dump_overflow/ca1cef0904` and `ff398010d3` retained 64 cobblestone because
  ChestProcess.keepPlan reserves one stack for sealing during scripts. Give a dedicated
  dirt reserve first, require it to stay, and verify exact cargo in the free chest as
  well as zero cargo in the inventory.
* `combo_clear/b24efc5077` reported a three-minute setup timeout four seconds after
  joining. The bridge latched an earlier sync while chunks were missing, then treated
  a false sync after 40 ticks as a timeout. Restart the settling window on loss of
  sync, retaining the original deadline.
* `clear_trees/090db60545` and `1095280066` left three logs near (106, -54, 96).
  Both client and server saw the first birch log. Investigation open.
  The same pattern occurred in 004fa5d8cf. Logs show alternating one-step partial paths at ground level toward a stand five blocks higher. Travel alone cannot build support. On retry the bot now attempts a short pillar in the cleared trunk only inside both the selection and tree scaffold zone. Offline compilation passed. In-game verification pending.

## 2026-12-14 · Targeted checks during validation-001

Luna replayed five cases on bb7d9a1. Mining and setup passed. The two-sided water
case 8754abe6b7 passed with seal debugging, but the original failure remains open.
The tree retry left one log. The trace shows the bot climbed onto the new support,
then walked off toward a canopy stop. Prioritize reachable selective work at the
current stand before moving. This change awaits verification.

The initial dirt reserve was independently protected by LoadChest's default keep
rule and did not satisfy the sealing reserve. Switched to tuff. All 94 overflow
cases passed on the first attempt at four concurrent instances with the corrected
fixture, including exact chest contents. No targeted result counts toward a streak.

### Validation-001 completed · 2026-12-14

All 3,384 first attempts accounted for in 508 minutes at concurrency 20.
2,883 passed, 418 failed during gameplay and 83 failed to start or complete setup.
Clean streak 0/2. Reproduce case inputs from fe64530 with the batch seed above.
Use tests/suite/replay.py with the archived run and an empty output path to regenerate
failed IDs on current fixtures. Diagnostic replays cannot qualify.

| Family | Failed | Investigation |
| --- | ---: | --- |
| drain_flowing | 68 | Setup synchronization while water spreads |
| schem_build | 68 | 8 setup failures and 60 construction mismatches |
| combo_build | 60 | Construction mismatches, setup and timeouts |
| dump_overflow | 47 | Fixed and replayed, 94/94 passed |
| mine_ores | 46 | 39 remaining ore and 7 missing drops |
| clear_trees | 44 | Checking whether working from the existing stand prevents canopy detours |
| clear_tall | 37 | No walkable access to top without supplies. Testing spiral ascent within the selection |
| dump_chest | 34 | Same sealing reserve conflict. Testing separate tuff supply |
| nav_climb | 31 | Destination missed |
| drown_escape | 26 | Death during escape |
| clear_tunnel | 17 | Tunnel incomplete |
| terrain_clear | 9 | Heightmap can spawn the bot inside leaves. Checking head clearance |
| terrain_nav | 8 | Travel and setup under review |
| clear_seal | 2 | Two-sided fluid. One lava death and one incomplete water seal |
| combo_clear | 2 | Setup synchronization |
| defend_work | 2 | Deaths during work |

The next diagnostic run covers 95 distinct failed parameter sets across six families.

### Diagnostic runs · December 14

| Batch | Passed | Failed | Minutes | Scope |
| --- | ---: | ---: | ---: | --- |
| diag2 | 84 | 11 | 17 | Six families, including all distinct failing drain and chest parameters |
| diag3 | 73 | 106 | 36 | Nine families, including construction |
| diag4 | 68 | 38 | 17 | The 106 failures from diag3 |

The runs cover different subsets. None count toward qualification.

* Schematics had been asking travel to create support it could not place. Added
  opt-in local scaffold columns and per-target tracking of failed stands. Both build
  families together passed 59 of the 75 construction retries in diag4. Upright logs
  were delayed until other blocks enclosed them. Testing layer-order placement on
  vertical faces for those blocks.
* Tall overhangs caught the player's shoulder during jumps. Centering on the footing
  fixed both replays. Empty-inventory climbs now harvest their pillar material from
  a specified strip. No combinations were removed.
* Mixed tunnels had falling material above the bore. The generator seats the roof
  directly above it and explicitly removes temporary tunnel lighting. The remaining
  wall-torch failure passed in diag4.
* Buried ore needs an explicit access grant. The script now mines stone only in
  stepped approaches before targeting ore. Testing stand selection with line of sight.
* Eight escape cases still failed in diag4. A recovery swim could interrupt the
  selected dig. Testing separate control of opening the lid and reaching air.
* Remaining tree failures include stepping off the pillar before mining. Terrain
  cases include enclosed starts and a drowning on a long route. Fixes under replay.

### Diagnostic runs 5–9

| Batch | Passed | Failed | Finding |
| --- | ---: | ---: | --- |
| diag5 | 22 | 21 | All eight ore and three tree replays passed after changing stand selection |
| diag6 | 10 | 11 | All eight submerged cases passed, as did the isolated overhead block and remaining terrain clear |
| diag7 | 2 | 9 | Roof approach changes still left gaps, and terrain starts included ravines |
| diag8 | 6 | 3 | One large hut, one mixed-material hut and a ravine start remained |
| diag9 | Pending | Pending | Replaying every original failure, including every seed |

Submerged mining can take 225 ticks for glass or 375 for dirt when floating.
The eight-second stall guard abandoned healthy progress. Stay grounded when
the lid is in reach and derive the guard from actual destroy progress. Escape
alone still cannot dig. A floating remnant at height six was in reach at the
underside but its centre was out of reach. Check the actual ray hit.

Temporary columns inside a hut could close its doorway. Use a single attached
support where available. Testing a climb before enclosing the roof. Terrain
telemetry showed a start at Y=44 beside walls 19–22 blocks higher. Testing
a surface check using nearby rim heights, independent of destination.

### Replays and corrections after diag9

* diag9 replayed all 501 IDs. 471 passed and 30 failed in 76 minutes. There were
  no setup failures. Ten of sixteen affected families passed their entire replay.
* diag10 passed 18 of those 30 cases. diag11 passed 21 of the same 30. Neither
  run counts toward qualification. All nine ore cases passed in diag11.
* A dropped item below the quarry required a 40-edge detour. The six-second
  direct-distance timer cancelled a moving route. Count visits to new path
  cells as progress, retain the absolute item limit, and wait for late drops.
  A second ore could also block the staircase. Route access around other veins.
* Partial routes repeatedly reversed the previous segment. Request a wider
  search before walking back. Fail a repeated reversal after the wider search.
* Tree logs show a player stranded atop its own support under leaves. Retrieve
  nearby supports before leaving. Avoid routing to high leaves for their own sake.
  The builder can retract a confirmed self-placed footing when stranded.
* The climb replay recorded a server rejection because the target chunk was not
  loaded. The old bootstrap sent the force-load command through the client, which
  could arrive after fixture setup. Load the flat fixture on the server first.
* The survival event used a seven-block query for a group spawned eight blocks
  away. Match the event to the existing twelve-block query.
* diag12 will replay all 501 IDs on these changes.

### Replays and infrastructure · December 14

* diag12 ran all 501 IDs in 64 minutes. 473 passed, 26 had gameplay failures,
  and two dump_chest games never launched. Both failed fetching the exact same
  Fabric 0.20.1 profile for Minecraft 26.3. Deming aecdb7b now caches validated
  versioned profiles on disk. A first-fetch error still fails the run. All 27
  deming-fetch tests passed. Rebuilt target-manhattan release CLI for diag14.
* diag13 passed 15 of those 28 on the previous CLI. Its replays of the network
  failures do not count as evidence for the cache fix. The replay still had
  ten building failures, two incomplete trees, and one survival failure.
* Investigation showed trees could make progress on the last allowed pass but
  give up before climbing. Allow another pass only when the log count decreased.
  Test access from the central shaft before enclosing a hollow structure.

### Revalidation · December 14

diag14 passed ten of thirteen on Deming aecdb7b. Both incomplete trees passed.
Two buildings had missing cells. The center of a support face was hidden by
adjacent blocks, so placement now checks additional points on the same face.
The remaining survival case started a response, but moved more than twelve
blocks away from other mobs in the group. The script now monitors the wider area.

Validation-002 uses batch seed 1952279748992390301, 3,076 fixed cases and 308
fresh cases. Clean streak 0/2. Final optimized streak 0/2.

### Validation-002 in progress

The first 1,024 cases finished in 182 minutes with 14 failures. Streak 0/2.
Started at 24 concurrent instances. The combined cap has been raised to 64.
After observing 100% CPU load across 32 logical processors and about 55 GiB
of available physical memory, the next Deming job will trial 32 slots. The
runner metadata records initial concurrency only. The case inputs and binaries
remain unchanged.

## 2026-12-15 · Validation-002 complete

Manhattan 9d993f6, Deming aecdb7b. 3,332 of 3,384 passed in 487 minutes.
51 gameplay failures and one failed setup. Neither streak has begun.
The first five chunks ran at 24 simultaneous games, the remainder at 32.
Median time outside the measured script grew from 145 s in chunk 4 to 199 s
in chunk 5. The batches have different workloads. There is no controlled
evidence for higher throughput above 32 slots. Retaining 24 for diagnosis.

* The client started fill_pool/12c4887e36 at Y=-115 despite a server teleport
  to -60. Require the destination chunk before counting setup as complete,
  restore the server position if the client fell through an unloaded floor,
  and defer hostile summons until after synchronization. A zombie case began
  with just 0.67 health. Start with a full air supply before underwater work.
* High drops happened while walking to collect items during the descent.
  Cut from the current standing position and defer those walks at height.
* diag15 passed 44 of 52. The eight remaining failures were seven buildings
  and one terrain excavation. combo_build/af55401019 resumed during final
  settlement and indexed one past the phase list. Continue settlement instead.
  Reclassify replacement cells after clearing them and allow a legitimate
  placement underfoot when the builder occupies the last cell.
* diag16 passed 43/52. diag17 passed 8/13, diag18 passed 1/5, and diag19
  passed 46/52. Every remaining diag19 failure was in construction. The
  terrain case passed after using actual reachable faces rather than block
  centres. Underwater and initial-position checks passed in both broad replays.
* Placement traces showed the builder evaluating stands while airborne
  and leaving isolated support columns on bridges. Test lateral supports
  inside the authorized footprint before climbing a new column.
* diag20 passed 3/6. diag21 covered 269 earlier failures and passed 261.
  diag22 passed 6/8. Repeated movement toward the same failed stand came
  from climbing a support again immediately after retracting it. Remember
  rejected columns per target. Use the movement controller for jump and
  forward inputs so the controller also releases them when the action ends.
* A water case stranded the player with 26 wet cells. Three failed approaches
  removed a target before the dive planner could consider it. Keep those
  targets for a bounded dive attempt.
* diag23 passed all 52 original validation-002 failures in nine minutes at 24
  instances without retries. This is diagnostic only. Validation-003 has
  3,384 cases, batch seed 5997078717858487736, and Deming aecdb7b.

## 2026-12-15 · Validation-003 interrupted

Manhattan 4e9524d, Deming aecdb7b. The run stopped after 1,280 of 3,384
cases when the previous agent session ended: 1,227 passed and 53 failed.
It does not count. Streak 0/2.

* All 44 combo_nav_work build cases failed (validation-002 passed 45/45).
  The wall's top row is two blocks above the floor. Placing its first block
  needs the top face of the row below, which is above eye level. The builder
  only has that face in view in the air. In validation-002 it placed those
  blocks by chance while hopping along a partial path. The new rule to land
  before evaluating supports removed that chance. The script does not request
  scaffolding, and stands on top of the one-block wall are unreachable.
  Fix: when no face is visible from the ground but one is visible from the
  height of a jump, face the target, jump and place at the top of the jump.
  Limit three attempts per cell and phase.
* Five building failures (two huts, one small hut, two towers) left high cells
  unreachable. diag24 checks whether jump placement covers them.
* clear_seal/135fa8cd02 left one block next to lava on purpose. nav_maze/43dbf860e1
  stopped four blocks short after a complete path. Two digging games never
  produced a result after world load.
* Builds now run from the Terminal panel because of the JDK loopback socket.
  Run build.bat, which bundles JDK 25 and the tmpdir option.
* diag24 replayed all 53 validation-003 failures with jump placement and passed all 53 in 10 minutes at 24 instances without retries. This is diagnostic only.


## 2026-12-15 · Validation-004

Manhattan 1e6a983, Deming aecdb7b, batch seed 6395142494066668734. 3,369 of
3,384 passed in 480 minutes at 24 instances without retries. 15 gameplay
failures and no setup failures. Streak 0/2.

diag25 replayed the 15 failures three times each. Ten never failed again.
Five reproduced:

* Three hut builds with scaffolding failed in every replay or two of three
  (schem_build/d057f32741, combo_build/ee0b4d0066, combo_build/103e8de26b).
  All three passed in validation-002 and validation-003, so the jump
  placement caused them. The builder completed the upper wall layers
  from the ground, walked into the closed hut and could not reach the roof.
  Jump placement now applies only without scaffolding. With scaffolding
  the earlier pillar behavior is unchanged.
* clear_seal/135fa8cd02 and eaacfcc5f4 (a block at a corner with fluid on two sides)
  failed in one of three replays. Both fluid cells were plugged, but the block was out of
  sight from that stand. It was skipped without being registered for the
  cleanup pass, which retries blocks where the bot gave up after plugging. Now it is registered.
* combo_clear/304e918f7a: the server was 14 s behind, so two zombies existed
  about 20 s before the client recorded the start. They killed the player
  four seconds after the script started. Hostile summons now start without AI
  and are activated once the client has recorded the start.
* Did not reproduce in three replays: the chest take and dump (server overloaded
  during the transfer), fill_pool with exact material, three navigation
  shortfalls, and one small hut.

### diag26 – diag32: hut builds with scaffolding

diag26 re-ran all 736 build and clear cases from validation-004 together
with the 15 failures. 729 passed. Turning jump placement off for every
scaffold build broke bridge and wall columns (the top row of a column
needs it). Allowing it everywhere broke the large huts. Every hut failure
had the same cause underneath. The stand search picked a pillar spot
inside a hut whose walls had closed, or the builder was itself shut in.
The path to that spot failed, and a reachable stand on the roof was dropped.

* The stand search now skips spots that are walled off at their level
  from both the builder and the outside, using a flood fill across the
  plan footprint.
* No temporary support goes into an opening of the plan's outer ring (a
  doorway). A support under the lintel had closed the only way in. The
  lintel now waits for its neighbors in the wall.
* Jump placement stays off for scaffold builds whose plan contains a
  roofed, walled interior. Elsewhere it is used.
* A goto that reached DONE while the server had pulled the player back
  under lag (nav_maze, 3 blocks short) is retried up to three times.

The 33-case hut and column replay set went from 20/33 (diag29) to 31/33
(diag32). The remaining two (5ef94605aa roof logs, 5b650f7405 after mob
interrupts) are intermittent and stay under observation. A debug trace for
the stand search is available with `MANHATTAN_STAND_DEBUG=1`.

## 2026-12-16 · Validation-005

The full 3,384-case suite at 57933ed, 20 instances. The first run was
stopped on purpose after 768 cases. Validation-005b ran the remaining
2,616 at the same time as the real trench job (below), so the machine was
at full load throughout. 3,371 passed (99.6%).

* 4 failures were the Realms auth error "Failed to parse into SignedJWT"
  (environment).
* 2 defend_work walks were a test fault. The goto arrived in 9 s, the
  spiders caught up only during the trailing `wait 10`, and the fight
  pulled the player up to 33 blocks back. The walk now ends with a second
  goto to the target.
* All 7 remaining failures were replayed (repro-005). 5 passed: clear_trees,
  two combo_clear cases, terrain_nav (stuck in water, replan loop) and
  nav_climb (pillar failed on the last block).
* 2 reproduce:
  * combo_build/5ef94605aa: the two roof logs, already under observation.
  * mine_ores/27f5e27c9d (`exposed: 0`): the access tunnels leave the
    player in a pit. Midtown finds no path through the protected stone to
    the stands beside 4 ores, and climbing out without placing blocks in
    the cleared area fails. The family passes 99% of the time elsewhere.
    Open.

### Real job: autobahn trench on a copy of the server world

The project `autobahn_trench_a_97_dig` (97 CLEAR_AREA tasks, 218,484 solid
blocks) ran as the `fleet_real` scenario with an editor and three workers
on a copy of the real world. See DEMING_BENCHMARKS.md for the setup.

Run r1 (6.3 h) cleared 56,000 blocks. The rate fell from about 15,000 per
hour to 4,500 per hour once both runs shared the machine. There were 51
deaths. Bots fight bare-handed because the supply chests hold no sword.
The two biggest causes of death were:

* Drowning, 19 deaths, all at one spot. A flooded cave lies under the
  trench floor. The air guard only looked for open water straight above or
  within 3 blocks in a straight line, and never found the hole the bot fell
  through. It now follows the connected water by breadth-first search (up
  to 10 blocks) to the nearest cell open to the surface.
* The death-loop guard. FBWorker1 died 4 times in 10 minutes and stopped
  for good. With keepInventory, a death costs only time. The job settings
  clamped "Max deaths" to at least 1. It now accepts 0 (never stop), and
  the trench project runs with 0.

Run r2 continues on the same world with these fixes.

Runs r2–r9 (one hour each unless noted, solid blocks cleared in the first
hour):

| Run | Change under test | Blocks/hour | What stopped it |
|-----|-------------------|-------------|-----------------|
| r5 | stands kept above the floor (findStand) | ~1,000 | FBWorker3 an hour in a pit 5 below the floor: groundStop searched 7 down |
| r6 | every stop finder keeps the floor (`underFloor`) | ~1,370 | FBWorker3 stranded on a ledge after a fall; pillar stops could not pillar |
| r7 | travel may write inside the job's boxes | ~1,600, stalled after 20 min | editor on its own pillar in the previous section; two workers in a flooded cave under the floor |
| r9 | writes only after a failed route, earlier sections and the floor's underside granted, travel breaks let through | **3,677**, no stall | combat: 26 deaths (pillagers 7, skeletons 5, creepers 4) |

Commit a23f92f had made travel non-destructive everywhere: Midtown never
broke or placed while walking. A bot that dug itself into a pit, or fell
onto a ledge, could not get out. Travel now writes only inside a write
area that a job grants (`PathEngine.setWriteArea`):

* clear_area grants its own boxes, but only after a route to a stop has
  failed in that run. Granting from the start made travel tunnel into
  gravel-capped boxes from the side (clear_box and clear_falling,
  clearcheck-3, 6 cases).
* It also grants the boxes of earlier clears within 32 blocks (the same
  dig's previous sections), so a bot can leave a pillar it built there.
* While the player stands up to 24 blocks under a box's bottom, inside its
  footprint, the strip below the box is granted too. Pillaring out refills
  the column it climbs.
* The planner refuses writes outside the area (`CalculationContext
  .writeBounds`). The executor checks every block again before working, so
  a stale path never writes outside it.
* Travel breaks were also refused by the job-step `WorkBoundary`, which
  travel never runs inside: every planned BREAK_THROUGH timed out after
  8 s. Breaks the engine gate admitted now skip that check. Protected
  blocks and blocks another bot stands on are still refused.

The 322-case clear-family sample (clear_box, clear_falling, clear_seal,
mine_ores and others) passes 320/322 on this build (clearcheck-4). The
known mine_ores/27f5e27c9d still fails. clear_seal/29e7066948 failed once
under load and passed twice on its own.

r9 ran overnight with gear added through the bridge (unbreakable diamond
armour with Protection IV, a Sharpness V sword and a shield per bot, plus
64 cooked beef each: the supply chest held no food). Deaths fell from 26
in the first hour to 3 in the next. It cleared 4,000–12,000 blocks an hour
and stopped at 924/948 chunks, with 24 chunks FAILED at the retry limit.
`/fleet retry job_001` re-queued them (939/948, 65 blocks left).

| Run | Change under test | Left before → after |
|-----|-------------------|---------------------|
| r10 | pillar stand straight under an overhang, stands inside the job's boxes preferred (c9f708d) | 65 → 58 |
| r11 | a stop on top of a pillar gets travel writes at once, not after a failed route | 58 → 14 |

Overall: 218,484 solid blocks, 14 left (99.994%). The last 14 lie at
y80–81 on the trench's top edge (x3145–3151 and x3198–3200). The job's
boxes end just below the surface there, so the dirt above them is outside
the job: from below no stand reaches them, and from above the blocks in
the way may not be broken. These need the area's edge moved or hand work.

clearcheck-6 on the r11 build: 321/322, only mine_ores/27f5e27c9d.

#### r12–r18: the last 14 blocks, in code

| Run | Change under test | Left before → after |
|-----|-------------------|---------------------|
| r12 | a pillar stand wins over a stand whose view is blocked; open floors count as floor | 14 → 12 |
| r13 | the trip to a pillar stand goes to the column's foot first, then up (the planner drifted to the surface) | 12 → 10 |
| r14 | travel writes refreshed at the foot; a break waits for sand or gravel falling into it | 10 → 9 |
| r15 | skip reasons logged: 3198,81,1122 is refused because gravel outside the job rests on it | 9 → 9 |
| r16 | (server hung at start while the full suite loaded the machine; rerun as r17) | — |
| r17 | a short stack (≤ 6) of sand or gravel over a wanted top block is let fall into the area and mined | 9 → 8 |
| r18 | stray blocks in finished lower layers: falling blocks are waited for, and a disturbing dig reopens the layers stacked with it | 8 → 0 |

r17's 8 were all in finished chunks of the lower trench copies (90–96):
pillar cobblestone and dirt (some grown to grass) from later work above,
and the gravel r17 dropped, still falling when its bot reported. A clear
run now waits for falling blocks to land and looks once more; its DONE
report says "placed or dropped blocks around it" when it built a pillar,
climbed up from under the floor or dropped sand, and the fleet server then
reopens the other dig tasks' DONE chunks over the same columns (at most
twice each). Travel no longer places blocks in earlier sections that do
not border the current one. For r18 the six chunks holding r17's strays
were reopened by hand in the saved fleet state.

**r18: 948/948 chunks done, the server scan finds 0 blocks in the boxes.
218,484 solid blocks cleared, nothing left.**

clearcheck-9 (r13–r14 build): 319/322 (mine_ores, a zombie death in
combo_clear/abee6d928f, and terrain_clear/838c95764b; both new ones passed
3/3 on their own). clearcheck-10: 317/322. terrain_clear/838c95764b failed
again: a tree canopy over the 3×3 pit made it a "tunnel" it could not
enter. Leaves no longer count as a tunnel roof.
clearcheck-11 (final build, with the canopy fix): 321/322, only the
baseline mine_ores/27f5e27c9d fails. The other clearcheck-10 failures
(clear_wet/fcb6c87122, clear_seal/20285b57e5, an adoptium download error)
did not recur.

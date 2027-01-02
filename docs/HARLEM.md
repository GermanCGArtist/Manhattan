# Harlem: roads for bots

**Harlem** (`dev.harlem`) is Manhattan's road engine. You give the roads you built names and classes (A1, B1, S1, ...),
and bots use them for long trips: walk to an entry, ride the road, leave at an exit and walk to the goal. Midtown
still makes every step. Harlem only decides which roads to take, and it never searches terrain itself.

Normal clients and Rust Engine bots use the same roads and plan the same trips. Roads are made by hand only: you draw
them in the world, and bots use them once you publish them.

## Road classes

| class | getting on and off | default cost per block | on the road (defaults) |
|---|---|---|---|
| **Autobahn** (A) | only at ramps: ON ramps to get on, OFF ramps to get off, independent of each other. Two one-way carriageways, one per direction. | 0.55 | no breaking, no placing, no fighting |
| **Bundesstrasse** (B) | at its access points (BOTH, or ON/OFF) and at-grade junctions with other roads | 0.70 | no breaking, no placing, no fighting |
| **Strasse** (S) | anywhere: a bot joins at the point nearest to it and leaves at the point nearest to its goal, except along closed-off pieces (bridges, tunnels, ...) | 0.85 | no breaking, no placing, fighting allowed |
| **Path** (P) | at its ends and where it meets another road | 0.90 | no breaking, no placing, fighting allowed |

**Roads that touch connect by themselves.** Where a vertex of one road lies on another road (within 2 blocks
sideways and 2 in height), bots may turn there, also partway along a long straight piece: a Strasse that starts on
a Bundesstrasse is joined to it without a junction. A road crossing above on a bridge does not touch. Autobahns
never connect this way, only through links. Where two roads cross without a vertex at the crossing, add one there
(or a junction).

**Road ends** are always a way on and off: a road's first vertex is an entry and its last an exit (on a two-way
road both ends are both), so a road without access points still leads somewhere.

Open ground costs 2.5 per block (straight-line distance), so even a long detour to a road is worth it: a road
that runs alongside the trip wins unless it is more than about 3 times as long as walking straight. A trip takes a road when the road route is at least 15 %
cheaper and the trip is at least 128 blocks long (`roads.mode = "auto"`). `always` takes a road whenever one
connects, but never for a trip under 128 blocks, and never a "route" that rides less than 16 blocks of road. All of these numbers are options.

**The road decides.** While a bot rides a road, the road's flags apply: may break blocks, may place blocks, may fight
mobs. Off the road, the job's own settings apply again. On a road that does not allow fighting the bot keeps
moving, still eats, and below *leave below health* (default 8) it leaves at the next exit and walks the rest. A
script's own `defend()` still fights.

**On a road a bot always eats** when it is hungry or hurt, whatever the job or script says about eating.

**Walls stay.** While a bot walks to a road or away from it, it never breaks the road itself (its floor, walls or
bridge, within 48 blocks of where it walks). A Strasse joined from straight below (a bridge overhead) or above (a
tunnel underneath) is not a way on there. Paint bridges, tunnels and walled pieces as such: bots then join the
road only elsewhere (see [below](#bridges-tunnels-walls-and-stairs)).

**Status:** a road (or one piece of it) is `open`, `maintenance`, `closed` or `degraded`. Only open pieces are used.
Set maintenance in the editor while you work on a road. `degraded` is set by bots that could not pass, and you
clear it in the editor ("Reopen").

## Bridges, tunnels, walls and stairs

Each piece of a road has a kind: normal, **bridge**, **tunnel**, **walled** or **stairs**. On every kind but normal, bots
cannot get on or off along the way, only at an entry or exit you placed there. You paint the kind with the pen, and
*closed off* can be changed for a piece by itself. Pieces marked *no getting on or off* in older versions are now *walled*.

**A bot never leaves such a piece over its side.** That also holds when the way is blocked, when it is low on health, when
its job changes, and when it logs in or starts a trip there:

1. It reports the blocked piece, so that no more bots are sent there.
2. It goes back along the road to the last place to get off. This is the only time a bot goes against a one-way road.
3. It plans again from there.
4. If the way back is blocked too, it stays on the road, says so, and goes on as soon as a way is free. An Engine bot
   gives its section back meanwhile, so another bot can take it.

## Paths and destinations

A path leads bots to one thing: a chest, a bed, a door or a marked area. Draw it with the class *Path*, then set the
destination with pen tool 9. An area stands for everything inside it, for example all chests of a store room.

- Every trip to or from the destination takes its path, however short. Trips of 5 blocks or less that only start or
  end there walk straight.
- Other trips never use the path.
- Bots open a door on the path, go through and close it behind them. Several bots take turns. Iron doors are not
  supported: bots cannot open them, and the check before publishing warns about them.
- `roads.mode = "never"` turns paths off too.

## Drawing roads

`/roads pen` takes the pen up, as do the **+ A / + B / + S / + P** and **Pen** buttons in the editor. It works while you fly
and reaches 256 blocks. While it is on, clicks and number keys belong to the pen, so you break and place nothing. The help at
the top of the screen always says which tool is on and what a click does.

| key | tool | the same key again |
|---|---|---|
| 1 | **Draw**: left click starts a road or goes on at a road's end, each click adds a point, right click ends | other class |
| 2 | **Section**: click the start and the end of a stretch to set its kind | other kind |
| 3 | **Entry / exit**: click on a road | entry, exit or both |
| 4 | **Join roads**: click two roads; points in between make a one-way ramp | |
| 5 | **Move a point** | |
| 6 | **Add a point** on a line | draw a part of the line again |
| 7 | **Erase** a point, entry, junction, ramp, door or destination | |
| 8 | **Directions**: unlink a stretch of an Autobahn, so each side can be changed by itself | link it again (drops those changes) |
| 9 | **Destination**: click a chest, bed or door | an area, or the end of a path |

- **Straight or found.** Between two points the line is straight, however far apart they are: a level, straight 5 km
  piece is two clicks. Hold the *find the way* key while you click, and the finder suggests a line along the road instead.
  Not happy with it? *Suggest another way* shows a clearly different one, *the way suggested before* goes back. The
  same number gives the same line as long as the blocks are the same.
- **The finder knows only blocks you have seen** since you began drawing. Where it has seen nothing it stops and shows where.
  Fly over the gap, or use a straight line there.
- **Snap** puts a point in the middle of the road surface you click and measures width and headroom.
- **Autobahn:** draw the middle once. Both directions come from it, with the lane width, gap and driving side set in
  the editor. Entries and exits are set for each direction.
- Keys: *find the way* left Alt, suggestions `[` and `]`, undo Backspace, redo `\`. Change them in Minecraft's controls.

**Draft, check, publish.** What you draw is a draft that only you see. It survives flying, teleporting, a disconnect and
a crash. **Check** lists gaps, pieces nobody can stand on, missing ways on or off, destinations no path reaches and so on.
Places you have not seen are listed as *not checked*. **Publish** sends one road or all of them at once; if somebody else
changed the road meanwhile, it asks first. **Test ride** walks your own player along the draft and marks where it had
trouble. Closing a road, maintenance and reopening work at once, without a draft.

## The editor

Open it with `/roads`, the **ROADS** button in the Fleet panel, or the command palette (Ctrl+P, "Roads").

- **Top:** the draft: undo, redo, check, publish all, discard.
- **Left:** the roads, **+ A / + B / + S / + P** to draw one (named A1, A2, ... automatically), and the recorder
  (**o A / o B / o S / o P**).
- **Middle:** the selected road.
  - Rename and delete. Status (open / maintenance / closed). The flags.
  - Its carriageways (an Autobahn has *Direction 1* and *Direction 2*).
  - Its vertices: add one at your feet or on the block you look at, move or delete it. A new vertex goes where
    it belongs on the line (between the two vertices it lies next to, or before the start / after the end).
    Each vertex sets the width, headroom and status of the piece after it, and for a Strasse whether bots may get
    on or off along it. Pieces with reported damage show it, with a **REPAIRED** button, and the travel time bots
    measured.
  - **STRAIGHTEN** puts points a block or two off to the side back on the line, as a walked recording has them.
    Corners, steps, access points and junction vertices stay.
  - Junctions and links follow their vertex when you add or delete vertices, re-record or straighten. A junction
    whose two ends end up more than 8 blocks apart is dropped.
  - Access points (on / off / both) at the selected vertex, and the *hand-over point*: where the bot steps off
    the road onto open ground.
  - Junctions and links: **Junction with nearest road** joins the selected vertex with the nearest vertex of
    another road (within 4 blocks). **Start link here / End link here** makes a one-way connector, for example
    an interchange ramp.
- **Right:**
  - A top-down map: wheel to zoom, drag to pan, click a road to select it.
  - **Test a route** from where you stand to `x y z`. It shows the legs and the cost against walking straight,
    and draws the route in the world.
  - The damage reports from bots.

In the world, roads are drawn within 192 blocks: blue Autobahn, yellow Bundesstrasse, white Strasse, orange
maintenance, red closed or degraded, pink damaged, faded where a Strasse has no way on or off. Access points are green boxes with their names, and the running trip is a
green line. Turn the drawing off with `option("roads.showRoads", false)`. It still shows while the editor or
recorder is in use.

### Recording a road

1. Select the road and its direction and press **Record**, or make a new one with an **o** button. The window closes.
2. Walk, ride or fly along the road in its direction of travel. From the air, the line is put on the road below you. At each
   ramp type `/roads mark on`, `/roads mark off` or `/roads mark both`.
   If you teleport, the recording pauses until you come back to its last point, so a jump never becomes a piece of road.
3. `/roads stop` saves the recording in the draft. The walked line is simplified: corners and every change of height are
   kept, and the rest are straight pieces.
4. For an Autobahn, record *Direction 2* the same way, walking the other carriageway.

## Jobs and scripts

- In the quick tasks (key G, under roads): *Use roads* auto / always / never, and which classes may
  be used.
- In scripts: `option("roads.mode", "never")` and so on (see [OPTIONS.md](OPTIONS.md#roads)).
- In a project: *Use roads and paths* under Survival. Off, its bots never take a road. Engine bots follow this setting
  only; they do not read the script options.
- Roads are used only for travel. A bot working inside its job's walk boundary (`confine`) never takes a road.
  The trip into the work area may.

## Fleet

With manhattan-fleet-server 0.4.0 the server keeps the road database (`<world>/data/manhattan-roads.json`, with a
`.bak`) and sends it to every bot. Only operators may change it. Every client keeps a copy in
`config/harlem-roads.json`, so roads also work without a server.

- An edit made without a server stays local, marked `*`, and is sent on the next connect. When both changed the
  same road, the newer change wins.
- A bot that cannot pass a piece reports it. The piece becomes degraded for the whole fleet until someone reopens
  it.
- After connecting, a client gets all roads once, and then only what changes. The Engine keeps one copy for all its bots.
- Update the server and all clients together. Clients older than the server get the roads without paths and
  destinations, and the server refuses their edits. The server and the client keep a copy of the old road file before they first save in
  the new format.

## How a trip runs

1. `goTo` (from a script, a chest trip, the bed trip, ...) asks Harlem first. Harlem routes with a Dijkstra search
   over the road graph:
   - one node per road vertex;
   - the start, the goal, and the 2 nearest usable entries and exits per carriageway within 256 blocks.
2. Without a worthwhile route, Midtown walks straight as before.
3. **Walk** to the entry. **Ride**: Midtown gets a goal about 24 blocks ahead on the road, the corridor (width,
   headroom) as the walk boundary, and the road's flags. **Walk** to the hand-over point, then the job's own goal.
4. If a ride leg fails twice, or makes no progress for 30 s, the piece is reported. The rest of the trip is planned
   again from where the bot stands, without that piece. After 3 such replans the bot walks straight. On a bridge,
   tunnel, walled piece or stairs it goes back along the road first (see above).
5. If a road ahead is closed or moved while bots ride it, they plan again.

Events for the Monitor and incident bundles: `ROAD_ROUTE`, `ROAD_ENTER`, `ROAD_LEAVE`, `ROAD_BLOCKED`.

## For developers

- `dev.harlem.model.RoadDb`: the database (Gson). `dev.harlem.route.HarlemRouter`: the immutable graph and router
  per database revision. `dev.harlem.exec.HarlemTravel`: the trip runner, a `dev.midtown.api.TravelHook` that
  `MidtownEngine.goTo` asks; it drives the legs through `PathEngine.goToDirect`. `dev.harlem.Harlem`: the store
  and the fleet sync. `dev.harlem.record.RoadRecorder`: recording and simplification.
- `dev.harlem.draw`: drafts, Autobahn lanes, finder, seen blocks and the check, all without Minecraft.
  `dev.manhattan.RoadPen`, `RoadDrafts` and `RoadTestRide` are the game side.
- Engine: `rust/engine/src/harlem` (model, router, the copy shared by all bots) and `rust/engine/src/worker/ride.rs`.
- Wire: `road_edit` {op, data}, `road_report`, `road_request` (client to server); `road_sync` {revision, db},
  `road_delta` (only what changed) and `road_revision` (server to client). `roads: 2` in hello and welcome says that a side knows paths
  and changes; the protocol version is unchanged.
- **The client and the Engine must plan alike.** `rust/engine/testdata/roads.json` holds 960 trips over made-up networks that
  both are checked against. After a wanted change to the router, run `gradlew roadGoldenTest -Pwrite`, then change the
  Engine until its tests pass.
- Tests: `harlemTest`, `roadDrawTest`, `roadGoldenTest`, `RoadCoordinatorTest` in the server's `fleetTest`, the in-game
  `roads_*` tests and `tests/suite/roads_check.py` (see [TESTING.md](TESTING.md)).

## Phase 2: bots look after the roads

- **Damage reports.** While riding, a bot looks at the floor up to 12 blocks ahead on the centreline. A hole (no
  floor and nothing under it), lava or water on the road is reported as damage. The piece stays open but costs
  1.5 times as much, is drawn pink, and the report is listed in the editor. **REOPEN** (reports) or **REPAIRED**
  (vertex tools) clears it. A piece a bot cannot pass at all is still reported as degraded, as before. Fleet-wide
  damage marks need manhattan-fleet-server 0.4.1; an older server treats a damage report as degraded.
- **Measured travel times.** A bot times every piece it rides from end to end, as ticks per block, in a running
  average kept per client (`config/harlem-timings.json`). The router scales a piece's cost by measured time / 4
  ticks per block, between 0.75 and 3 times. Stops longer than 20 ticks per block (eating, a fight) do not count,
  and a road's times are forgotten when its vertices change. Off with `option("roads.measuredTimes", false)`.

## Not yet

- Traffic per lane.
- Rest stops (food chest and bed nodes for `restock()` and `sleep()`).
- Lighting checks.
- Roads in the Nether, with portal links.
- Iron doors.
- A test ride with other bots than your own player.

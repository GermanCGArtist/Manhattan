# Spec: drawing roads, and roads for every bot

Status: built on `feat/roads`. Written 2027-01-02 against `main` (d74b5f2, 3.6.0), so "today" below means 3.6.0.
How it works now is described in [HARLEM.md](HARLEM.md).

Built differently from this plan:

- The wire version is not raised. Both sides say `roads: 2` in hello and welcome, and a side that does not is sent the old
  format.
- Closed-off pieces hold for every class, not only for a Strasse: a bot never leaves an Autobahn bridge over its side either.
- An entry or exit placed in the middle of a path works like on a road.
- A trip of 5 blocks or less with only one end at a destination takes no path.
- The test ride walks your own player only. Sending several bots along a draft is not built.
- Not done: the dry run of a real job on a world copy, and the sync test with 256 bots.

## Why

A road is made today by walking it with the recorder on, or by adding vertices one at a time. That does not work for
a network of 100 km. Rust Engine bots do not use roads at all.

## Decisions

Made with the user on 2027-01-02.

| Topic | Decision |
|---|---|
| Bots | Normal clients and Engine bots use the same roads, in one shared format based on the Java `RoadDb` |
| Creation | By hand only. No scan that finds roads, and no roads made from finished jobs |
| Where | In the 3D world. The map stays an overview |
| Classes | Autobahn (A), Bundesstrasse (B), Strasse (S) and the new Path |
| Between two points | A straight line, or the finder's suggestion while a key is held. A seed gives other suggestions |
| Finder data | The blocks the client has seen while drawing. No reading of the server's world files for now |
| Autobahn | Drawn once along the middle, which gives two linked directions. Any stretch can be unlinked |
| Stuck where there is no exit | Back along the road to the last allowed exit, never off the side |
| Paths | Belong to a destination and are used for every trip to or from it, however short |
| Going live | Draft, check, publish. Test ride optional. Closing a road works at once |

Assumed, not confirmed in so many words: walking against traffic is allowed in the stuck case only, and Autobahns
drive on the right unless a road is switched to the left.

## The road model

Three separate layers describe a road.

**1. Class**, once per road: A, B, S or Path.

**2. Section type**, painted over a stretch:

| Type | On and off along it (S) | Meant for |
|---|---|---|
| normal | yes | open road |
| bridge | no | a drop at the side |
| tunnel | no | a closed roof and walls |
| walled | no | walls or fences |
| stairs | no | steep pieces and changes of level |

The type only sets the default. Each stretch can override it. A and B roads are never joined along the way, so there
the type is for display and checks.

An explicit entry or exit point inside a bridge, tunnel, walled or stairs section is allowed. That is how a ramp or a
side door works.

**3. Points**, clicked once: entry, exit, both, junction, ramp (one-way link), door.

A road stays a centre line with a width and headroom for each piece. Painted blocks are never stored.

### Changes to the format

Schema 2. New fields, all optional when read:

- `RoadClass.PATH`.
- `Segment.type`: `NORMAL`, `BRIDGE`, `TUNNEL`, `WALLED`, `STAIRS`. `noAccess` stays as the rule itself. Painting a
  type sets it, and an override changes only `noAccess`.
- `Road.centre`: the drawn middle line of a linked Autobahn, with lane width, gap and driving side. The two
  carriageways are generated from it. Unlinked stretches are marked and keep their own vertices.
- `RoadDb.destinations`: id, name, kind (door, chest, bed, area), a position or box, and the path ends that lead there.
- Door points on a path.

Migration:

- Old files load as they are. Pieces with `noAccess` become `WALLED`, because the old file does not say which kind they
  are. Existing Autobahns stay unlinked.
- The client and the server each write a copy of the old file before the first save in schema 2.

**Old clients must not get schema 2.** An unknown class is read as null, and `normalize()` turns null into a Strasse,
so an old client would treat a Path as an ordinary S road. Saving would also drop the new fields. The server therefore
sends old clients a schema 1 version without paths and destinations, and refuses their edits with a clear message.

## Bridge safety

Today `HarlemTravel.blocked` reports the piece and calls `replan`. That plans from where the bot stands, and after
3 replans, or without a route, hands over to a straight walk. Nothing checks whether the bot is on a bridge. The
walk to a new entry has the same problem.

New rule: **a bot inside a no-access stretch never gets a goal off the road.**

1. Report the piece first, so that no more bots are sent there.
2. Go back along the same carriageway to the last allowed exit, inside the road's corridor. On a one-way road this is
   the only case where a bot may walk against traffic.
3. Plan again from that exit.
4. If the way back is blocked as well, stop on the road, report "stuck" with the position, and try again when the road
   data changes.

An allowed exit is an exit or both point, a road end that counts as an exit, or any place on an S stretch with access.
For step 2, a one-way road's first vertex counts too.

This also holds for low health, a cancelled or changed trip that starts on a bridge, and a bot that logs in on one. So
the check belongs at the start of every trip, not only in `blocked`.

## Drawing tools

All tools work on the block under the crosshair, and while flying.

- **Draw:** each click adds a point, joined to the last one by a straight line. Distance does not matter, so a level,
  straight 5 km stretch is two clicks. The line snaps to the middle of the road surface and measures its width and
  headroom where blocks are loaded. The values can be typed in as well.
- **Finder:** hold the key while placing the next point. See below.
- **Section brush:** click the start and end of a stretch, or drag along it, to set its type.
- **Point tool:** places entries, exits, junctions, ramps and doors.
- **Move, insert, erase**, and **undo / redo** for everything.
- **Record:** as today, but flying and riding are allowed, and the line snaps to the road below.

A draft must survive flying, teleporting, closing the window, changing dimension, a disconnect and a crash. A teleport
between two points is normal and never pauses the drawing.

Each class has its own colour and each section type its own line style. The current tool, class and section type are
always shown on screen. A draft looks clearly different from a published road.

### The finder

Input: two points, the blocks seen so far and a seed. Output: a line for preview, or the reason why there is none.

- It prefers the block types at the two clicked points, and the height and width of the road so far.
- It never adds junctions, entries or other roads.
- Blocks it has not seen are unknown, not air and not road. If the way is missing there, it shows the gap. The user
  flies over it or uses a straight line.
- It runs off the render thread, with a limit on time and memory, and can be cancelled.

**Seed.** Next and Back step through the suggestions and the number is shown. Each new seed makes the stretches already
suggested more expensive, so the result is a different route and not a wobble in the same one. Seed n is worked out
from seeds 0 to n-1, so the same number gives the same line while the blocks are the same. If nothing clearly different
is left, it says "no other route found". Placed points never move.

**Seen blocks.** While a draft is open, the client keeps a small record of each loaded chunk: where a player can stand,
the block type there and the headroom, for every level and not only the top one. It is stored on disk next to the
draft, has a size limit, and can be deleted. The finder reads it through an interface, so that the server's world files
could be added as a source later.

### Autobahn

The user draws the middle and sets lane width, gap and driving side. Moving a point or painting a section changes both
directions. Entries, exits and ramps are placed per direction and are never mirrored. An unlinked stretch is edited on
each side by itself. Linking it again throws those edits away, so it asks first.

## Paths

- A path leads to a **destination**: a door, chest, bed or a marked area. Every chest inside an area uses its path.
- A trip to or from a destination takes its path, at any length. `roads.minTripLength` and the minimum ride do not
  apply. All other trips ignore the path.
- A trip that starts inside an area leaves by its path.
- Paths are two-way. Bots get on and off only at the ends and where a path meets a road or another path, unless a
  stretch allows more.
- At a door, the bot opens it, walks through and closes it. Iron doors need a button or lever and are not part of the
  first version. The check warns about them.
- If a path is blocked, the bridge rule applies first. After that the bot may walk as it does today.
- `roads.mode = "never"` turns paths off as well. A job's walk boundary still wins.

## Draft and publish

- Bots and the router only see published roads. A draft is kept by the client that draws it.
- **Publish** checks the road and lists: gaps, no way on or off, width or headroom that does not fit, a bridge with
  access allowed, points that do not touch what they should join, and unreachable destinations. It can be published
  with warnings.
- Places the client has not seen are listed as **not checked**, never as OK.
- If the published road changed since the draft was begun, publish shows that and asks. It does not overwrite in
  silence.
- A publish arrives as one change: road, junctions, links and destinations together. Bots must never see half of it.
- **Test ride** sends one or more bots along the draft and marks where they had trouble. Only those bots get it.
- **Closing, maintenance and reopening** skip the draft and work at once.

## Sync

Today every edit and every report sends the whole road database to every connected client. Instead:

- After connecting, a client gets the full database once. After that it gets only the changed items and the revision
  they build on. If a revision is missing, it asks for the full database.
- Bots that get lean snapshots (`botLeanSnapshots`) get no road data today. Engine bots that ride need it. One copy for
  each Engine process is enough and should be shared, not one per bot.
- This raises the wire version. Both sides of the contract change together: `FleetWire.java` and `rust/core/src/fleet.rs`.

## Engine bots

`rust/engine/src/harlem.rs` is not called by anything. Its format differs from the Java one (`vertex_index`, access
points inside the carriageway, other link fields), and it has no no-access rule. At an S road it allows getting on and
off at every vertex.

- Replace its model and router with a port of the Java ones.
- Both sides run the same set of test files (a road database, trips and the expected routes), so they cannot drift.
- Add riding: walk to the entry, ride inside the corridor, leave at the exit. Same road flags, damage reports and
  bridge rule as the Java client.
- Long trips to work, chests and beds ask the router first. Jobs with a walk boundary do not.

## Order of work

Each step is usable and tested before the next one starts.

1. **Format and bridge safety.** Schema 2, migration, old clients, smaller sync, bridge rule in the Java client.
2. **Drawing.** 2a: draft, draw, points, sections, undo, publish and check. 2b: linked Autobahn. 2c: seen blocks,
   finder and seeds. 2d: flying recorder and test ride.
3. **Engine bots.** Shared test files, router, sync, riding, bridge rule.
4. **Paths.** Destinations, router rule and doors, in the Java client and the Engine.

Until step 3 is done, Engine bots ignore roads as they do today. Until step 4 is done, the Path class is not offered in
the editor.

## Tests

- **Format:** old files load and keep their meaning, a schema 2 file survives load and save, and an old client gets no
  paths.
- **Bridge:** a hole in the middle of a bridge, both ways blocked, low health, a trip that starts on a bridge, and a
  one-way bridge. In every case the bot must not leave the side.
- **Finder:** the same seed gives the same line, seeds differ where two routes exist, "no other route found" where only
  one exists, stacked roads, and a gap in the seen blocks.
- **Publish:** a bot riding during a publish, two people editing the same road, and a disconnect in the middle.
- **Sync:** a missed revision, and 256 bots connected while a road is edited.
- **Size:** a 100 km network, with times for routing, drawing and sync. Today's check for touching roads compares
  every vertex with every piece of the other roads and may need an index.
- **Dry run:** a real job on a world copy with roads, for both kinds of bots.

## Open points

Small enough to decide when their step is built:

- Keys for the tools, and how far the crosshair reaches while flying.
- Size limit for the seen blocks.
- Whether the 256-block limit for reaching a road (`roads.maxApproach`) should grow for a sparse network.
- Roads in the Nether and portals stay out, as today.

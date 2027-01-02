# Changelog

Newest first. "Tested" means seen working in game on the 26.1.1 AFK profile.

## 3.6.0 – schematics built block for block, and water filled by diving (2027-01-01)

### Filling water (`FILL_WATER`, Rust Engine)
- New: open water is filled by diving bots, from the bed up, with no roof over it and no scaffold.
  256x256 of a generated ocean, up to 44 deep (843,791 cells), is filled without a gap by 32 bots at 4,700 to 6,400 blocks a minute per bot.
  In pieces of ocean where 3.5.0 placed 170 to 570 a minute and did not finish, it is now 2,300 to 6,200.
- New: the task's `fluids` says what is filled. **Changed:** without it only water is filled, no longer lava too.
- **Changed:** in an area with open water, water in caves under the bed stays. The task's `caves` fills it too.
- Ice, kelp, seagrass and waterlogged blocks are filled as well. A section is not reported done while a waterlogged block is left.
- Fixed: bots dug the shore and the bed, built over open water, and took out blocks of the fill again.
- Fixed: a bot that took over a section did not see the holes and the water the one before had left under the fill.
- Fixed: bots drowned in deep open water: the search for air gave up before it reached the surface. It now looks straight up first (all jobs).
- Fixed: cutting a waterlogged block could take longer than a bot's breath. The way down now goes round such blocks.
- Fixed: a late inventory update from the server made a bot believe it still held blocks: hundreds of refused clicks a minute.
- Faster: up to nine stacks a tick out of a chest, and no walk to a far second chest for the last stacks of a load (all jobs).
- Filling water, bots no longer swim after drowned and guardians that are out of reach.
- See "Filling water" in [FLEET.md](FLEET.md#filling-water); tests: "Water checks" in [TEST_SUITE.md](TEST_SUITE.md).

### Diamond Under Flex (Rust Engine)
Found by dry runs of a script job with 8 bots.
- Fixed: a bot in a flooded cave built steps round itself with its head under water, shut its own way out and drowned.
- Fixed: bots plugging water with fish in it placed into the same cells for minutes. The fish is hit first.
- Fixed: over a protected floor (a road bed) a bot could not pillar up, and blocks high over it were left behind. It steps
  off the protected columns and pillars from there.
- Fixed: a bot out of a flooded hole went on stacking blocks under itself for a minute, far over the job, bridged away at
  that height and stayed there. The climb ends once it is out of the water, and at the job's top at the latest.
- Fixed: a bed in the area to clear was never dug and failed its section. The project's own beds stay untouchable.
- Changed: a bot high up (a pillar, a roof) with a far place to go rides down first. It bridges at height only where there
  is land that way within 24 blocks, or no safe way down.
- Fixed: on a long trip bots walked down through caves, 30 blocks under their way, and skeletons shot them. Such a walk
  stays within 16 blocks under both its ends.
- Fixed: filling water far from the chests, a bot out of blocks handed its section back but never went for more, and
  took and handed back sections for the rest of the job. It goes to the chests now.
- Fixed: with return chests high in a tower far away, bots climbed hills toward that height and stood on them. A place
  that is not loaded yet is not aimed at its own height.
- New: the bots share a map of where they have walked, and follow it back to chests too far off to see. Long walks take
  no drop of 2 or more into protected land, where they could not build their way back.

### Bots that start where the last run left them (Rust Engine)
Found by playing two real jobs from the server's own save: the bots began on leftover blocks over a pit, in a flooded hole under the
base and with what they had in their pockets, not beside full chests.
- Fixed: a bot with nothing to place stood for good on a leftover block in a pit, or in a hole under a floor. It digs or swims its
  way out now, never through protected blocks or a block that holds back water or lava. With only gravel or sand it builds up on that.
- Fixed: with no food in the chests bots walked back to look again a minute later. Far off they never got to their section.
- Fixed: refused a block it may not dig, a bot asked for the same one for ever.
- Fixed: on the way down into a pit bots swam into a flooded cave beside it and stayed there.
- **Changed:** the Fleet server jar has the client's version. It was called 1.0.0 in every release, so an old one looked like a new one.

### Schematic builds (`SCHEM_BUILD`, Rust Engine)
Fleet server and Engine both changed: update them together.
- New: water and lava sources, waterlogged blocks, settings (repeater delay, notes, open gates and trapdoors), double chests,
  rail shapes and door hinges are built as the schematic has them.
- New: bots reach any block of a build over pillars, bridges and drops, and get out of a finished one through a hole that is
  closed again behind them.
- New: pillars and holes that a bot leaves behind are handed on. The next bot that is done with its section sees to them.
- New: finished blocks that a piston moves during the build are put right. The last bot looks over every section once more at the end.
- **Changed:** a block that turns up inside the build while it goes on, of a kind the build or its pillars use, is taken for a forgotten one
  and removed. What stood there before the job stays, and so does stone that the build's own water and lava make.
- New: a bot that cannot get to its section goes through the build, and closes it behind it.
- **Changed:** a section waits for the ones beside it, without using up a retry, while blocks of theirs are still missing.
- **Changed:** pistons, hoppers, observers and other blocks that do something are no longer used for pillars and bridges.
- Fixed: bots fell off their own pillars, or dug away what they were standing on.
- Fixed: bots walked to and fro between two places, or built and broke the same block, until the section was given back.
- Fixed: a bot whose time for a section was up stayed shut in between blocks and kept others from them.
- Fixed: water in a closed basin is poured before the way to it is closed again.
- Fixed: a chest found empty was never looked into again. With a full pack a bot came back without water.
- New: a bot closes the build behind it on its way through, and takes its own steps out of cells of the build as soon as it no longer needs them.
- Fixed: a water or lava cell, or a leaf that takes water, was built over when a bot did not get to it at once. It is tried again before anything goes on top.
- Fixed: pillars of a bot that lost its connection stayed standing.
- Fixed: bots dug their way through leaves with water in them.
- Fixed: bots put their pillar into cells meant for a block with water in it, which then stayed dry.
- Fixed: a repeater or wire was set on a filler in the place of a neighbour section's block, and fell off with it, over and over.
- **Changed:** TNT goes in last, when everything else in its section stands, is filled and is set. A cobblestone farm went off again and again while it was being built.
- Fixed: a bot built over its own temporary steps and had to open the finished build again for each of them. They come out first now.
- Fixed: a torch or wire on a block that a bot dug through on its way was not put back.
- Fixed: fillers were put into lava or water that was already poured, and stone in a lava cell was taken for a farm's own and left there.
- Fixed: a bot ran to and fro between two blocks to finish until its section was given back.
- Fixed: a bot stood for minutes in a shaft it had just filled, with the build over the shaft's walls. It rises on the next planned block, or opens the build over a wall.
- Fixed: blocks put into running water to dry a spot were left standing round a schematic.
- Fixed: a bot lost track of a few of its temporary blocks in a stone farm and took them for the farm's own stone.
- Fixed: a bot on top of a wall or fence tried for minutes to put the next one under its own feet, which no jump is high enough for.
- Fixed: a bot on a temporary block with water beside it could not dig it away and chose the same way down again, 20 times a second for minutes.
- Fixed: a schematic section could be reported as built with a block missing next door that nobody was left to put in. It is tried again now.
- Fixed: a block that a piston had pushed into a schematic's cell stayed there if anything else of the section was left to build.
- Fixed: a bot high up looked in vain, 22 seconds per block, for a place to begin a scaffold on the ground far below.
- Fixed: a bot half in the cell it wanted to fill jumped on the spot for minutes instead of stepping aside.
- Fixed: a temporary block stayed if a bot with nothing left to do stood on it.
- Fixed: a bot waited two minutes instead of one for the blocks round a water or lava source next door.
- Fixed: a bot on its own pillar beside lava tried to dig the same block every tick for minutes.
- Fixed: a bot on its way down a long drop steered for a new way above it, missed the block it was to land on, and fell to its death.
- Fixed: a note block that pistons pushed into the place of another in a finished section kept the wrong note.
- Fixed: a temporary block in the place of a redstone part was built over, and the part was missing for good.
- Fixed: after something else in between, a bot went on along its old way in a straight line, over lava it had just poured.
- Faster: a bot no longer waits a minute for blocks beside a fluid that it has given up itself.
- Faster: water over a layer that cannot be filled yet is poured without a wait of ten seconds per bucket.
- Fixed: between 20 and 24 blocks from its next block a bot put up a pillar and dug it out again for minutes.
- Fixed (all jobs): bots swam down deep shafts from side to side and turned back for air on the way. They go straight down now.
- Fixed (all jobs): on a slow server the early end of a dig could come a tick too soon and break nothing. The bot took the block for gone and
  then dug all of it again. Under water, with a lid over their heads, bots drowned over that. The end is sent again now.
- Fixed (all jobs): a block to be dug at once that the server did not break at once cost a second, and after four times it was called unbreakable.
- Known: in a very dense redstone build (a 16x8 bit register file of 9,388 blocks) bots can lose their way. In 1 of 6 tries 3 blocks were missing, and in
  another a bot stood still for 5 minutes. The job lists what is missing.
- Not built, but listed at the end of the job: what is in chests, text on signs, and entities.
- Tests: "Build checks" in [TEST_SUITE.md](TEST_SUITE.md).

### Large jobs far from the chests (Fleet server and Rust Engine, update both)
Found with two real jobs, 16 bots each, played like a normal client (`MANHATTAN_FAST=0`): fill the water, then dig a box of 128x120x31.
- **Changed:** a fill in bands goes from the bottom up. From the top down the upper band shut the water below in.
- Faster: 50 blocks or more from the chests a bot brings 640 blocks for a fill, not 128. Out of blocks there, it hands its section to a bot that has some.
- Faster: a section more than 200 blocks from a bot is left for up to 15 s to an idle bot much closer to it.
- Faster: bots tell each other which dump chests are full.
- Fixed: bots read the End's clock for the time of day and did not go to bed at night.
- Fixed: on long ways bots turned to every skeleton, ran by creepers and ate in range of a trident.
- Fixed: a bot cut the corner of a fence one block down, and the server set it back for good.
- Fixed: bots went to and fro 64 blocks from a section at the bottom of a pit.
- Fixed: bots turned back halfway down water 30 deep, gave up a pool 24 deep, and waited for good for a fish out of reach.
- Fixed: bots stayed in a water hole that the fill had closed over, or swam against a roof for minutes.
- Fixed: a shaft dug through a neighbour's finished fill stayed open.
- Fixed: most bots got no respawn point. They clicked the bed from further away than the server allows, came back at the start point
  after a death, and there gave up beds for good when the project's first bed spot was empty.
- Fixed: a bot jumped on the spot for up to 70 minutes, hung over a cell it may not fill for ten, or went into the same cave again and
  again, and all others waited for its section. A bot that stands still for 5 minutes hands its section back.
- Fixed: the lowest section of a fill was out of reach once everything round it was filled. The bot digs its way down there.
- Fixed: a bot waiting for work was buried in a fill, stayed there, and the cells it stood in stayed open. It comes up now.
- Fixed: a bot was left standing on one block high over a pit it had dug.
- Fixed: a fill section failed with a few holes of air although the bot had just found its way to them.
- Fixed: with no pickaxe left in far chests a bot walked there and back for ever and dug nothing. It digs by hand between two looks now.
- Fixed: a waterfall that dried up with its spring failed its section.
- Fixed: in a chest, and in a bot's own pockets, everything behind an item with special data (a potion, a banner, a filled shulker
  box, a renamed item) was invisible to the bots. One ominous bottle hid four pickaxes, and bots walked to the chests in vain (all jobs).
- Fixed: a bot that lost its section on the way for more dirt never came back to work.
- **Changed:** up to 8 holes of air deep in a fill no longer keep its section open. Water still does.
- Known: a fence under water, far down in a finished fill, can stay: by hand it takes longer to cut than a breath lasts.
- Known: played like a normal client, water more than about 26 deep is slow to fill, and sections of a deep ocean can fail (one breath
  does not last to the bed). The numbers under "Filling water" are with fast mode on.
- Known: a few bots still fall into the pit from its edge.
- Known: some blocks right beside the box are dug too (22 to 109 in the last runs).

## 3.5.0 – strip mines, and many bots on one server (2026-12-28)
Update the Fleet server mod and the Engine together.

### Strip mines
- New: step *Strip mine* (`STRIP_MINE`): a shaft, levels and 1x2 branches, dug by a fleet of Engine bots that take only the ore they
  have uncovered. Needs the new Fleet server and Engine; an older Engine gets no such work. See "Strip mines" in [FLEET.md](FLEET.md#strip-mines).

### Fleet server
- New: `botSimulationDistance` (4) and `botViewDistance` (6): the server ticks and loads fewer chunks around Engine bots,
  also with C2ME. On by default, 0 turns one off. See "Load of many Engine bots" in [FLEET.md](FLEET.md).
- New: the server knows which clients are Engine bots and sends them only the entities they use: items, hostile mobs, what those ride, fish and
  falling blocks. Players and Java clients still see everything. Switch: `botEntityFilter`.
- New: Engine bots get only the job states, when they change, in place of the full fleet snapshot and the chest, stock,
  road and hazard records. Switch: `botLeanSnapshots`.
- New, off by default: `botDropsToInventory` puts what an Engine bot breaks in its leased section straight into its
  inventory. What does not fit falls to the ground. Not vanilla for the bots; players and dupers are not affected.
- New: `/fleet perf` shows the Engine bots, tick time, items lying about and the switches.
- Faster: which tasks a job can hand out is worked out only when a section ends or opens again, not on every claim.
- `botEntityFilter` and `botLeanSnapshots` are on by default. All work through `/fleet reload`. An older Engine works as before, without the gain.

### Rust Engine
- Faster: with 32 dump chests or more, bots go to the nearest one with room on the same floor. Full ones are known to all bots of
  the Engine. Trips inside a storage tower took up to 300 s.
- Fixed: a bot went for a mob behind rock again every 5 s, for 17 minutes in one case. It leaves such mobs alone now, creepers too.
- Fixed: in a tunnel under water a bot without blocks waited a minute at each hole it could not close, five minutes in all.
- Fixed: afloat in a hole of a tunnel's roof, a bot took out its own blocks down in the tunnel from there.
- Fixed: a wall of rock beside an area to clear is climbed on a pillar, and the bot steps off its top into the area. Before, a
  bot now and then cut steps into the rock outside the area, or dug down through it.
- Fixed: in a tunnel, the floor under water that only runs through was never dug.
- Fixed: a bot whose report the server refused, say because its lease ran out while the server stood still, never got work again.
- Fixed: items a bot got in the moment it closed a chest were unknown to it. One handed the same tunnel section back 40 times for
  want of the torches it carried, and the section stayed dark.

### Tested
- A strip mine for copper with 256 bots on a copy of a real world: 10,108 sections, none failed, 72,418 raw copper stored in 51 minutes.
  Numbers in [TEST_SUITE.md](TEST_SUITE.md). Local servers only, so far not on a real one.
  This run was on a slightly earlier build, before the last fixes to the Engine.
- The final build, two full passes on local servers: test suite with up to 512 bots 3,076 of 3,076 and job checks 40 of 40, both times.
  Tunnels 500 and 501 of 502. The three others are mob cases: a team of four bots died twice, the limit is one death. All three tunnels
  were finished.
- Not tried on a real server or against an anti-cheat. macOS is not checked: GitHub had no free machine.

### Known problems
- Bots still die to monsters while they dig: 17 and 12 deaths in the 60 mob cases of the two passes. Earlier builds had about 5 to 20.

## 3.4.0 – tunnels, bots that collect what they dig, and deep digs that finish (2026-12-27)
Update the Fleet server mod and the Engine together.

### Fleet server
- New: a long, narrow, covered dig is dug **as a tunnel**: only from its open ends, valleys and caves, never straight into
  the hill. The faces are shared between the bots; the others close holes, clear leftovers and set torches behind them.
  Copies that touch are one tunnel. See "Tunnels" in [FLEET.md](FLEET.md#tunnels).
- New: task setting *Dig as a tunnel (fleet)*, `tunnel` in scripts: automatic (default), always, never.
- Changed: when a job is dug, its last checks go on as long as each one finds fewer blocks left than the one before.

### Rust Engine: tunnels and mobs
- New: in a tunnel a bot digs only its section, the open tunnel and its own blocks, whatever else goes wrong.
- New: bots use a shield (`MANHATTAN_SHIELD=0` turns it off).
- Fixed: on Minecraft 26.3 bots dropped a piece of food after each bite, and their bow instead of shooting: "release the
  item in use" went out with the number of "drop one item".
- Fixed: a mob a bot had given up on was ignored for 30 s, also while it hit the bot.
- Fixed: creepers went off next to a bot that had turned to another mob.
- Fixed: a baby zombie riding a chicken killed bots that never hit back: they believed it far away.
- Bots go for a witch before any other mob that is not right beside them.
- Fixed: a hurt bot with nowhere to flee to switched between fighting and fleeing every tick and never shot its bow.
- Fixed: with one own block 24 away and another 26, a bot ran to and fro between them for minutes.

### Rust Engine: collecting, water and getting stuck
- New: Fleet bots pick up the items they dug before a section is reported done, and take them to the dump chests.
  The project's `pickupEnabled` turns it off. It costs time, most of all when the chests are far away.
- New: bots with a full inventory put their surplus away, or swap a stack of junk for the tool they need.
- New: a missing shovel, axe or sword is fetched when the digging it saves is worth the walk.
- Fixed: chests are kept free, protected areas hold between sections, and covered chests are tried last.
- Fixed: a waiting bot stood still for good after it died.
- Fixed: bots drowned between seagrass and kelp, and got stuck in water, in lava, in deep shafts and under a floor
  they may not break.
- Fixed: drops of a bot that died are collected. No more trips to dump chests that are full or nearly full.
- Fixed: after a death the server ignored where a bot went for 3 s, and could kick it for floating.
- Fixed: bots walked back and forth for their own helper blocks, crept along pools, stood under a wet block, and two
  bots with bows blocked each other.
- Changed: water is stopped at its sources first, also those up to 8 blocks outside the job (at most 96 blocks a section,
  never on protected or locked land or in the area of another job the bots know, and no sea or river).
- Fixed: bots dug from inside a pool beside the job, 25 times slower, instead of getting out first.
- Fixed: a bot in a hole beside the pit gave up on every drop one by one. It climbs out now.
- Fixed: a bot that gravel or sand fell on stood in it until it suffocated. It digs itself free now.
- Fixed: a bot stepped at a block with lava behind it for over a minute. It goes over it on a block of its own.
- Fixed: a bot standing in water did not dig the block beside it, because of that same water.
- Fixed: a bot on a ledge over a deep drop stood there for good. It lays a floor block and goes on.

### Rust Engine: deep pits
- New: bots plan a dry way to water under rock, across the pit, down its walls and out of it, and dig or build it.
- Fixed: bots dug away the block they, or another bot, stood on high up, and fell.
- Fixed: bots left pillars standing in finished pits. They take them down from the top, also after a lost connection.
- Fixed: a bot dug gravel that held a pond back, and the water ran into the finished pit.
- Fixed: bots went back and forth on the way to a far section, or took the way through caves below it.
- Fixed: bots without a pickaxe, or that had only filled water, did not get out of the pit to the base.
- Fixed: seagrass, kelp and glow lichen in water count as water. Fences and walls are no floor to stand on.

### Tested
All on local servers, with the Engine of this release:
- Two real pits (166,572 and 253,712 blocks) on copies of a real world, side by side with 64 bots each, twice in a row:
  nothing left, no section failed. 65 to 67 minutes and 129 to 144 minutes; 1 death a run in the first, 14 and 17 in the
  second, most of them by skeletons.
- Test suite with up to 512 bots: 3,076 of 3,076, job checks 39 of 39.
- Tunnels: 499 of 502. Two cases with mobs had a death too many, in one a bot dug beside an open pit (see below). All
  three passed ten repeats.
- 19 situations (full bots, full chests, random starts, mobs, water, lava, deaths), see the private repository
  Manhattan-Testing. 18 pass; one finishes, but over its time limit, as bots now also collect their drops.
- Not tried on a real server or against an anti-cheat.

### Known problems
- Beside an open pit (not a tunnel) bots dig a little outside the job, mostly steps in its edge to get in and out, and
  shafts out of caves beside it: 63 to 199 blocks a run in the two pits above, gravel that fell included. They also leave
  some dirt there. Protected and locked land is left alone, so protect what stands right beside a pit.
- A bot on a ledge without a block to place can get stuck.
- Bots sometimes go up and down for a dropped item for about a minute. In one of the four runs above a bot went back and
  forth between two spots for about two and a half minutes before it finished its section.

## 3.3.0 – faster, more reliable Rust Engine with up to 512 bots (2026-12-24)
Update the Fleet server mod and the Engine together.

### Rust Engine
- New: fast digging, placing and movement, never more than 8 blocks ahead of what the server has confirmed. It goes
  beyond a normal client: `MANHATTAN_FAST=0` turns it off, for servers with an anti-cheat.
- New: with many bots each takes its own place at a chest. A missing tool is looked for again after 1, 2, 4, 8 and
  10 minutes instead of always 10.
- Fixed: containers are only dug inside the section's own boxes. A bot without a way dug through chests before.
- Fixed: time spent waiting for the server or for work no longer counts as being stuck.
- Fixed: double slabs in schematics, bots inside a block that was just placed, drowning, bridges that ran out of
  blocks, and fights against several walkers.

### Fleet server
- New: `botPacketFilter` and `botTrackingTicks` make Engine bots cheaper for the server. See [FLEET.md](FLEET.md).

### Tested
- Local test servers only: two full rounds in a row, each 3,076 of 3,076 suite cases and 36 of 36 job checks.
- 512 bots at once on 8 servers dug their boxes in 71 to 89 s (before: 390 to 490 s), with nothing
  broken outside the job on 40 servers.
- Known: ore mining still breaks about 135 stone blocks outside its area per run (before: 200 to 211).
- Not tried on a real server or against an anti-cheat.

### Fleet bots without a Minecraft account
- New: `/fleet bots`: the Fleet server lets registered bots join an `online-mode=true` server without a paid account,
  after they prove a shared secret. Off by default. See "Bots without a Minecraft account" in `docs/FLEET.md`.
- Checked on local servers, also with 16 launcher bots that started with nothing at world spawn on a copy of the real
  world and finished a trench job (`tests/suite/bot_walk_check.py`). Not on the real server yet.

## 3.2.0 – new workspace, and Vitruvius and Manhattan work from the same scene
### New workspace, old features removed
- New: the workspace has pages instead of two layouts and drawers: **Jobs**, **Fleet**, **Monitor**, **Quick tasks**
  (G), **Places** (K), **Scripts** and **Settings**. J opens the page used last. See [WORKSPACE.md](WORKSPACE.md).
- New: **New job** asks what, where, and shows a review. It can build schematics and create the job in one go.
- New: the Jobs page shows a job's sections, steps, base and bots in one place, and imports from Vitruvius (F6).
- Changed: the Job Presets window is now the **Quick tasks** page, with pinned and recent tasks and the containers in
  plain sight. Saved presets keep working.
- Removed: the Job Studio and Job Library windows. What they did is on the Jobs page.
- Removed: `#` command lines (`#goto`, `#sel ca`, `#set` ...). They are errors now, and the message names the function
  to use. `goto()`, `mine()`, `clear_area()` and `midtown("...")` work as before. The shipped scripts are ported.
- Removed: the Presets drawer, **Save preset**, the palette's "Insert preset" and preset sharing.
- Removed: the converter for scripts from before 2.0.
- On the first start the settings are copied to `manhattan-before-3.2.json`, with your saved snippets in it.
- Fixed: stopping a script twice within a minute showed no message the second time.
- Seen working in the test game: every page opens, J/G/K, the palette, sections on the map, the editor, finding items,
  the capture sheet, Monitor and Stop. Not tried yet: a real fleet server, a Vitruvius import, and a full job run.

### Vitruvius
Needs Vitruvius with API 5 for live placements and correct origins; older versions and older jobs still work.
- New: `schem_build("name")`, `/schem`, Capture and the task pickers see what is placed in the live Vitruvius scene,
  without Litematica. "All placements" takes the Vitruvius scene only when there is nothing else to build.
- New: a job's steps have **Update changed**, and queueing a job warns when it holds an older state than the scene.
- Fixed: array copies ("Pier #1,0,0") could not be selected by name, nor names with spaces in `/schem`.
- Fixed: a name also took other placements that come from a file of that name. Only the best match counts now, and
  a Fleet job's own placements win over local ones of the same name.
- Fixed (import from Vitruvius): two objects with the same name overwrote each other; a renamed object gave a second
  task; a changed role, a removed region or a hidden object left the old task and area; new tasks could get the id of
  another task.
- Fixed: a job was submitted without its schematic when the file was gone. It is refused now, with the reason.
- Fixed: looking at one project's preflight gave its schematics to the job that was running, or to the next one.
- Built against Liskov 0.4.4.
- Offline checks only; not tested in game yet.

### Rust Engine and Fleet server
Update the client mod, the Fleet server mod and the Engine together.
- New: Engine workers run schematic builds, drain, flood, dump and restock jobs. Scripts are refused with a reason.
- New: `/manhattan-dryrun` runs a job on a copy of the server world with local Engine bots first.
- New: Engine bots set their respawn point at a base bed, sleep through the night and never break a bed.
- Fixed: digs stay off preserved, locked and protected land, also while travelling. Floods stay off it too.
- Fixed: `MINE` without block names no longer digs everything, and a badly formed job no longer ends the worker.
- Fixed: the check at a job's end no longer reopens a cleared section where a later task built or flooded.
- Fixed: bots got stuck below a high bank, on their own pillar and in a neighbour's wall; they wait for a slow server.
- Tested on local servers, before the merge with the new workspace: all 3,076 suite cases passed (93 of them in a
  rerun, after several test servers froze), 36 of 36 job checks, and the 48 trench job with 16 bots.
- Known: retrying a failed clear section by hand can dig out what was built or flooded there since. Blocks a clear
  missed in a section that is later built or flooded are not found at the job's end.
- Known: a bot bridging a long gap can run out of blocks, and one without armor can lose to five husks.
- Known: some survival settings do nothing yet, such as auto-armor and returning tools.
- Not run on this version: the 97 trench job.

## 3.1.1 – stability and performance fixes (2026-12-20)
Merges `codex/manhattan-stability-performance`: `clear_area` stands, pillars and falling blocks, travel that breaks and
places only inside what a clear job grants, and Fleet fixes. Offline checks passed; not tested in game.

## 3.1.0 – Rust Engine on main (2026-12-20)
The `suite/rust-server` branch is merged: the 3.0 rewrite (Jobs, Fleet, protection, JavaScript) and the headless
Rust Engine now live on `main`. The Java mod keeps the script language, including `villagers()` / `trade()` and the
`scripts/trade-iron*.txt` auto traders. The Rust Engine works Fleet jobs only; it does not run scripts.

## 2.37.4 – leftover blocks say why they were left (2026-12-12)
From B2 Los2 (job_208): stairs at x 3168 / 3155, y 62 kept being left "it could not get at" with 0 blocks broken, and
the log could not tell whether the bot ran 2.37.3 or why the stairs were passed over.
- New: each `clear_area left:` line ends with `| ...`: whether the dig still wanted the block (and why not), how far
  the bot ended from it and whether it was in sight (or what hid it), the best stand within reach (or a pillar spot, or
  "no stand") and what lies on the line from that stand to it, and the six neighbours.
- New: the `clear_area done, left=...` line ends with `v=<version>`, the Manhattan version the bot ran.
- Not tested in game yet (log lines only).

## 2.37.3 – a block whose middle is out of sight is mined through an open face (2026-12-12)
From B2 Los2 (job_208): in eleven Autobahn Trench chunks a row of `stone_brick_stairs` at the feet (x 3168 and 3155,
y 62) was left "it could not get at" on every try, 0 blocks broken, with the bot standing right beside it.
`clear_area` only looked along the line to the middle of a block; when something outside the area sat on that line,
the block was never picked.
- Fixed: when the line to the middle is blocked, `clear_area` also tries points spread over the block's faces turned to
  the eye (as sealing already did), for blocks with at least one face open to the air.
- Not tested in game yet.

## 2.37.2 – digs keep junk blocks to seal water with; leftovers say why water stayed (2026-12-12)
From B2 Los2 (job_208): tunnel chunks failed "unchanged after 3 looks" with the same blocks next to water each time
(3369: 41 left, then three runs with 0 blocks broken and nothing sealed). A dump at the base emptied every junk block,
and without one `clear_area` cannot seal water, so a chunk whose only leftovers were wet got nothing done again.
- Fixed: while a script, project or dig runs, a dump keeps one stack (64) of junk blocks (cobblestone, dirt, stone,
  deepslate, ...) so water can still be sealed after a base trip.
- New: blocks left next to water say why the bot did not seal it when it could not: "no junk block (cobblestone,
  dirt, ...) carried to seal the water with" or "placing blocks is off". In the `clear_area` summary and in the
  fleet's failure records.
- Not tested in game yet.

## 2.37.1 – flowing water is stopped at its source, not filled cell by cell (2026-12-12)
From a trench dug next to a spilling wall: `clear_area` put a junk block into every flowing water cell beside the
blocks it mined, so a stream through the dig became a row of dirt blocks (and more junk used than needed).
- Changed: a block next to flowing water or lava now follows the stream upstream (up falling columns, sideways to
  cells that hold more) and seals the source cell that feeds it, the nearest one it can reach. The stream then runs
  dry by itself and the blocks beside it are mined dry. A source out of reach: the current is blocked beside the
  block, as before.
- Changed: a stream no source feeds any more (it is running dry) is waited for at that stop, up to 10 s, instead of
  being filled; the blocks it wet are mined once it is gone.
- Not tested in game yet.

## 2.37.0 – finished trenches stay dug: fills over them are dug out again, no bridges over other bots' chunks (2026-12-12)
From U1 East Airport (job_206) and dig B22 (job_210): finished trenches had dirt mounds overgrown with grass where
river water had flowed in, and thin dirt bridges and pillars over them, while the failure records showed those chunks
as DONE. A DONE dig chunk was never looked at again.
- Fixed: when a water-fill chunk is done, the fleet server opens the DONE dig chunks of the same job over the same
  columns again (at most twice each), and the next bot there digs out the dirt the fill put into the trench. A fill
  that had nothing to do ("already empty") opens nothing. The spatial gate lets the fills nearby finish first.
- Fixed: a bot kept its blocks out of only the chunks it had finished itself, so bots that did not know another bot
  had finished a chunk built dirt bridges and pillars over its trench while walking. Each lease now names the fleet's
  DONE chunks of its task, and the bot keeps out of those too (except the chunk it is leased, which the server may
  have opened again).
- Needs manhattan-fleet-server 0.10.0 (older servers send no done list and open nothing; everything else works).
- Tested: new unit tests (fleet server: a fill over a done dig opens it again, bounded, a late DONE for the old lease
  does not close it, every lease names its task's done chunks; ChunkRunner: chunks the lease names as done are
  protected, the leased chunk is not). Not tested in game yet.

## 2.36.2 – fleet bots get to far chunks (2026-12-12)
From dig B22 (job_210), run overnight on 2026-12-11: not one block dug. B22 lies about 1200 blocks from the base, and
every chunk came back as "could not reach the chunk: stuck 700-900 blocks away".
- Fixed: the walk to a chunk was cut off after 3 minutes, however far the chunk was. A bot that respawns at the base
  (or swims part of the way) needs longer than that for 1200 blocks, so it never arrived and handed every chunk back.
  The time allowed now grows with the distance (at least 1.2 blocks a second, 30 minutes at most); being stuck in one
  place for 10 s still ends the walk as before.
- Fixed: when the path engine stopped at the end of a partial path, or gave up after its replans, still far from the
  chunk, the bot waited for an unloaded chunk instead of walking on. Now it is sent off again from where it stands, up
  to 8 times, as long as each leg brought it at least 16 blocks closer.
- Time spent planning a long path no longer counts as standing still.
- Tested: new unit test (a 4-minute walk that keeps getting closer is not cut off; a partial path is walked on).
  Not tested in game yet.

## 2.36.1 – sealed-in water gets filled in the field; no drowning in tunnels under the floor (2026-12-12)
From U1 East Airport, 2026-12-11 (job_206): 2.36.0 announced its openings, then filled nothing, and the bots drowned
about 20 times at 2443,1249. The bot logs showed why.
- Fixed: the stand to open from was picked by shape only. In the field it was an air bubble sealed in the ground or
  the top of a ledge high on the pit wall, so the walk there found no path ("could not walk there"), or the path went
  through water under the floor. The walk to an opening's stand may now dig and pillar, as far as the player allows
  breaking and placing, but never breaks a block touching water near the pocket, nor the block to be opened.
- Fixed: water under the pit's rim or floor (the selection's bottom layer and the cells under it) got no opening at
  all. Now the block over the top of such a column is broken, the column filled from the bottom up through the hole,
  and the block put back.
- Fixed: a block can be broken when only part of it is visible (the rim over that water, at the feet of a bot on the
  floor, shows only its lower half); before, only its middle was tried.
- Fixed (drowning): coming up from a water tunnel under the floor, with the way up one block aside and a block at the
  feet in between, the bot pushed against that block until it drowned. Getting nowhere for 1.5 s, it now breaks the
  block in the way (with the right tool, standing on the bottom), else the one over its head.
- An opening that fails says why in chat ("Could not open X for the water shut in at Y: no way to the stand Z"). After
  2 failed walks to stands a fill stops opening, and "Water shut in at ..." is said once per cell.
- On arrival the bot steps to the middle of the stand before it decides the hole cannot be reached from there.
- Tested in game: new tests fill_water_pocket_buried (as at 3403,1233), fill_water_pocket_ledge (3259,1249),
  fill_water_under_rim (2843,1233) and fill_water_tunnel_rise (2443,1249) all failed on 2.36.0 the way the field did
  and pass now, with every earlier fill_water, air, clear_wet, canal_water, canal_schem_water and canal_flood test.
  The walk may leave a dug shaft or a pillar of dirt in the selection on its way to a stand.

## 2.36.0 – water fill gets at sealed-in water and down narrow holes (2026-12-11)
From U1 East Airport, 2026-12-11: after the dig, 6 fill chunks ended "0 cells filled, N still water" within 2 s,
with the bots standing right next to the water.
- New: water that no face can be seen of from anywhere (small pockets the dig left sealed in the pit's wall or floor)
  is opened: the fill breaks one solid block of the area on its side or on top of it (never under it, never in a
  protected zone, never one that would let other water in), fills the cell through the hole and closes the hole
  again right away. At most 12 openings per fill; a hole it could not close is named at the end.
- Placing looks down narrow holes: faces are also aimed at near their edges, where the hole's rim hides the middle.
- Arriving at a stand and finding the cell out of reach from where the eye really is (it stops at the cell's edge),
  the bot edges up to the cell, sneaking so it cannot fall in, before it counts the stand as bad. Before, three such
  arrivals in a row gave up the cell.
- Fixed: "There is water right under the bottom of the selection. It stays there, sealed in" no longer shows when
  the fill has just taken that water in ("filling N cells below it too").
- Tested in game: new tests fill_water_sealed_pocket (3 cells in the wall, 2 under the floor), fill_water_floor_shaft,
  _floor_shaft_l, _floor_shaft_cross, _corridor_shaft(_nodive), plus every earlier fill_water, canal water/flood, air
  and clear_wet test. The field's shaft case did not fail in these tests on 2.35.3 (only the false warning did).

## 2.35.0 – a job with failed chunks shows as INCOMPLETE (2026-12-05)
Best with manhattan-fleet-server 0.8.0+.
- Changed: a fleet job that ended with failed chunks no longer passes for done. The Fleet panel's Finished list
  shows it as **INCOMPLETE · 128/140 done, 12 failed** in the warning colour (before: grey "done, 12 failed"), and
  the Job Library shows "INCOMPLETE 128/140 (12 failed)". B2 East ended "done" with dozens of chunks never dug.
  With an older server (which still reports such a job as DONE) the failed count decides.
- **Clear finished** has a tooltip: INCOMPLETE jobs stay until their failed chunks are retried or you cancel them.
- Not tested in game yet.

## 2.33.0 – respawn at the job's bed, the base stays loaded, faster overlay (2026-12-05)
- New: a fleet bot that takes a job first walks to its assigned bed and clicks it, so a death respawns it at the
  job's camp instead of at an old base or the world spawn. Works in daylight (the server sets the respawn point
  before it checks the time); at night the bot wakes itself again. Once per bed and server; a bed it cannot use
  is tried again after 10 min and never holds up or fails the job. `/survival spawn on|off` (on by default),
  `/survival spawn now`. Tested in game (in-game test spawn_at_bed: day, already set, night).
- New: while a job or script runs, the chunks of the base (every bed and chest, the supply, return, dump, scaffold
  and material areas, plus 1 chunk around them) are kept force-loaded, so hoppers, furnaces and farms there keep
  working while the bot is far away. They are released 30 s after the task ends. In singleplayer (and on a LAN
  host) this needs no cheats; on a server the bot sends `/forceload` and so has to be operator. Only chunks this
  bot forced are released; chunks you forced yourself stay. Chunks left forced by a crash are released the next time
  the bot joins that world without a running task. `/queue baseload [on|off|radius <n>|max <n>]`, on by default.
- Fixed: the world overlay redid all its area work every frame: collecting every box, merging them (which got
  very slow with many boxes) and checking every pair of boxes for overlaps. A Heavymatic with hundreds or
  thousands of boxes cost a lot of frame time. The merged boxes are now kept and rebuilt at most once a second (at
  once when an area or a setting changes). Boxes near you are picked again only after you move 8 blocks. The
  merge and overlap checks use a grid instead of comparing every pair, so 7000 boxes take milliseconds.
- An area's name now shows once, over its box nearest to you. Before, every box of a Heavymatic carried its own
  copy of the name. Overlapping boxes of the same area keep one colour.
- Changed: a saved area (for example a Heavymatic) is drawn only while something uses it: a task of the running
  queue that is not done yet, the running script, this bot's fleet work, or a fleet job that bots are working on
  now. Waiting, paused and finished jobs no longer draw theirs. While you capture or pick areas, all of them show.
  To always show every saved area, use **All Saved Areas** in the overlay settings or `/queue overlay allareas on`.

## 2.31.0 – clear a bot's errors from the Editor (2026-12-05)
Needs manhattan-fleet-server 0.7.0+.
- New: a bot's row in the Fleet panel has **Clear errors** while it is halted, shows an alert or is cooling down. It
  clears the safety halt, last error, cooldown and error alert on that bot, so it takes work again. A held bot stays
  held. Not tested in game yet.

## Unreleased – clear and canal tests pass again on 26.3
- Fixed: a later trip (to a chest, the bed, the next build) pillared up inside a pit `clear_area` had just dug and
  left the pillar block in it, even when the pit had a stair cut into its rim. Cleared boxes are now kept free of
  pillar blocks while there is another way out; only with none does Midtown still pillar (2.15.1 covered only
  `clear_area`'s own climb out).
- Fixed: a schematic build set aside redstone dust (and other blocks without a collision box, like torches) when the
  bot stood half in the target cell, and walked back and forth beside it. Those are now placed where the bot stands,
  as the game allows.
- Tests: the in-game test worlds are the classic flat world again (bedrock, dirt, grass at -61). Since 26.3 the
  "test world" preset is bedrock and sandstone, and every test that builds its own world failed on it.
- Tests: `clear_wet` checks the seal-then-mine behaviour of 2.16.12, `canal_layers` allows the exit stair cut into the
  rim (2.15.1), `clear_resume` no longer counts chunks as restarts, and `clear_shaft` waits until the bot is down in
  the hole and removes its saved stair area afterwards (it turned `clear_resume`'s strip into a shaft dig).
- Tests: every test in the shared world starts with `/queue reset`: chunks an earlier test (or try) finished in the
  same spot no longer count as done.

## 2.27.0 – clear_area digs tunnels from their end (2026-12-04)
- New: a dig area that is long, narrow and covered (a Heavymatic tunnel) is dug **from its open end inward**, a
  slice at a time, instead of top-down. Before, the bot dug straight down from the surface to its first stop, and a
  long tunnel cut into chunks was entered somewhere in the middle. With no open end, a ramp is dug down to the end
  nearest the bot. See "Tunnels" in GUIDES.md.
- New: tunnels get **permanent wall torches** wherever the dug floor reaches block light 0; torches are crafted from
  coal and sticks or planks when the bot runs out (`tunnelTorches`, on by default).
- Torches no longer count as blocks left in a cleared area.

## 2.25.1 – Harlem: no detours to a road (2026-12-04)
- Fixed: with `roads.mode = "always"` a bot could walk to a road and straight back without riding it (a 16-block
  chest trip went 300 blocks to a road end and back, again on every retry). A route now needs at least 16 blocks
  of road, and trips shorter than `roads.minTripLength` (128) never take a road, in `always` as well.

## 2.25.0 – Harlem phase 2: bots look after the roads (2026-12-04)
Fleet-wide damage marks need manhattan-fleet-server 0.4.1.
- New: **damage reports.** Riding bots check the floor ahead; a hole, lava or water on the road is reported. The
  piece stays usable, costs more, is drawn pink, and is cleared with REOPEN or REPAIRED.
- New: **measured travel times.** Bots time each road piece; slow pieces cost more, quick ones a little less
  (`roads.measuredTimes`, kept per client in `config/harlem-timings.json`).
- New: a Strasse piece can be marked **no getting on or off** (walls, bridges, tunnels). A Strasse is also no longer
  joined from straight below or above, and walking to or from a road never breaks the road's floor, walls or bridge.
- New: **STRAIGHTEN** in the road editor puts points a block or two off to the side back on the line.
- Bots on a road always eat, whatever the job or script says about eating.
- Fixed: a new vertex was added after the selected one or at the end, so a road could zigzag back and forth. It now
  goes where it belongs on the line, and the piece it splits keeps its width and status.
- Fixed: junctions and links pointed at vertex numbers and went wrong after vertices were added or deleted (one
  junction joined points 765 blocks apart). They now follow their vertex, and junctions whose ends lie more than
  8 blocks apart are dropped.
- Fixed: a recording that ended with a teleport or flight back to the start got a straight piece back to the start
  (the "double line" in the world). After a jump the recorder now pauses until you are back at its last point.
- Fixed: a long straight piece of road was not drawn when both of its ends were out of range, and far parts of
  long lines were drawn badly. Lines are now cut to the drawing range.

## 2.24.1 – Harlem prefers roads (2026-12-04)
- Roads that touch now connect by themselves: where a vertex of one road lies on another (within 2 blocks, same
  height), bots may turn, also partway along a long straight piece. Autobahns still connect only through links.
  Before, a Strasse that started on a Bundesstrasse between two of its vertices was not connected, and a trip that
  needed both walked straight.
- The ends of every road are now a way on and off. Before, an Autobahn or Bundesstrasse without access points
  could not be used at all, and bots walked (or swam) straight.
- Open ground costs 2.5 per block instead of 1.6 (`roads.offroadFactor`), so bots take a road much more often.
  A saved `harlem.json` that still has the old 1.6 is moved to 2.5.
- "Walks straight" messages name the nearest road and how far away it is.
- The editor warns about an Autobahn or Bundesstrasse without access points, and does not join the same two roads
  twice at one spot (duplicate junctions in a saved database are dropped).

## 2.24.0 – Harlem: bots travel on roads (2026-12-03)
Needs manhattan-fleet-server 0.4.0 to share roads across the fleet (without it, roads are kept per client).
- New: **Harlem**, the road engine ([HARLEM.md](HARLEM.md)). Named roads in three classes:
  - **Autobahn:** two one-way carriageways; on and off only at ramps, each ramp independent.
  - **Bundesstrasse:** access points and at-grade junctions.
  - **Strasse:** on and off anywhere.
- Long trips (chest, bed and work-area trips, and script `goto`) take a road when it is cheaper than walking
  straight. Midtown still makes every step, inside the road's corridor.
- On a road, the road decides whether a bot may break, place or fight. A bot that may not fight keeps moving, and
  leaves at the next exit when its health is low.
- A road or piece can be put into maintenance or closed. A bot that cannot pass a piece reports it, the piece is
  avoided by the whole fleet, and the trip is planned again.
- New road editor (`/roads`, the ROADS button in the Fleet panel): create and name roads, edit vertices, width,
  headroom, access points, junctions and links, a top-down map, damage reports, and a route tester. Roads are
  drawn in the world.
- Record a road by walking it: `/roads mark on|off|both` at the ramps, `/roads stop` to save.
- Job presets: *Use roads* (auto / always / never) and the allowed classes. Scripts: `option("roads.mode", ...)`.
- Fleet protocol v4 (`road_edit`, `road_report`, `road_sync`).

## 2.23.2 – Bots no longer think their beds are gone (2026-12-03)
- Fixed: bots switched to a backup bed, or stopped the project with "All 8 configured beds are missing", while the
  beds stood there. It happened 2–3 s after a respawn and sometimes on the way back to base: the bed check believed
  a single look at chunks that were still arriving. A bed now counts as gone only when it reads as missing on every
  look for 5 s, never in the first 10 s after a respawn, and all configured beds are looked at together. Applies to
  the project's bed guard and to the bed trip.

## 2.23.1 – Fleet panel no longer crashes the game (2026-12-03)
- Fixed: pressing the mouse on or near a job's `#n` drag handle in the Fleet panel (for example on the way to
  "Assign bot...") crashed Minecraft with an ImGui assertion. The handle is now a proper button.

## 2.23.0 – The fleet queue runs in order; Job Library (2026-12-03)
Needs manhattan-fleet-server 0.3.0 for the queue changes (older servers still work, without order and pins).
- Fixed: the fleet queue did not run in order. A bot kept going back to the last job it worked on, and jobs were
  sorted by a hidden priority. Now the top job takes the bots it can use and the rest go to the next one; when a
  chunk is done the bot takes the topmost job that has work for it.
- Fixed: assigning a bot to a job did not last. After its next death or reconnect the bot went back to its old
  job. **Assign** now pins the bot to the job until the job is finished, cancelled or cleared, or you unpin it, and
  a pinned bot ignores queue order, range, tags and max bots.
- Fixed: jobs far from the bots got no bot and showed no reason (a hidden 500-block range). The range now defaults
  to any distance and can be set per job; a job no bot works on says why.
- Fixed: a bot that stood still on a chunk (no gear, stuck) held the chunk for good. It now hands the chunk back
  after 10 minutes without progress (Settings tab, 0 = never).
- New Fleet panel: Queue, Workers and Settings tabs. Jobs are cards you drag to reorder, with ^ / v, pause,
  assign a bot, max bots, range, "Start only after the jobs above", recording and cancel. Every bot shows what it is
  doing or why it is idle, and whether it is assigned. Finished jobs fold away under "Finished".
- New: **Job Library** in place of the project dropdown: nested coloured folders with drag and drop, an Archive,
  search, notes, stars, duplicate, rename, delete to the Liskov trash, and queueing one or many projects on the
  fleet. Also in Ctrl+P ("Manhattan: Open Job Library") and the Fleet panel.
- The Priority field is gone: the place in the queue decides. "Submit to fleet" is now "Add to the end of the fleet
  queue".

## 2.22.1 – Crafting counts the supply chests it just looked into (2026-12-02)
- Fixed: on a server with the fleet, a Crafting job said "Out of ingredients" with full supply chests. The stock
  count was capped at the fleet's own record of each chest, which can be older than what the bot just saw (a chest
  the fleet saw before it was filled counted as empty). It now counts what the bot saw, less what other bots reserved.

## 2.22.0 – Westside: crafting plans the whole tree, fetches and stores (2026-12-02)
- New: **Westside** (`dev.westside`), Manhattan's inventory engine, starting with crafting. `craft()` now plans every
  step on the way (logs -> planks -> sticks -> bows -> dispensers; gold blocks -> ingots -> netherite ingots ->
  netherite block). Storage blocks are ordinary recipes both ways, and an item is never broken up to make itself.
- New: `craft_storage(chests)` and `craft_output(chest)`. `craft()` fetches exactly what a batch needs, crafts it and
  puts the products into the output chest. In a fleet it reserves what it fetches.
- Batches fit the inventory: the planner counts the slots at the fullest moment of a batch (unstackable bows, 4
  torches per coal, buckets left by recipes) and makes the batch as big as fits, so nothing is dropped.
- Makes as many as it can and says what was missing (`craft_missing()`).
- New: only owned items are used. Westside keeps a ledger of what the script crafted, took from a chest, traded or
  (`own_pickups()`, default on) picked up, and never uses what was in the inventory before the script, nor anything
  enchanted, named or damaged. `owned()` shows it. Kept per world and player in `config/manhattan-westside/`.
  Scripts that relied on items put into the inventory by hand now need to take them from a chest.
- Faster grid filling: a held stack is drag-split over all grid slots of its ingredient at once (one packet per
  slot) instead of one right-click per item.
- Many more built-in recipes (torches, chests, hoppers, dispensers, droppers, rails, repeaters, comparators ...).
- New: **Crafting preset** in the G window. Pick a target and draw its crafting chain as a graph of item nodes, top
  to bottom: iron blocks and redstone blocks -> iron ingots and redstone -> pistons -> sticky pistons. Click a node to
  choose what it is made from, swap it for another wood or stone, fetch it instead of crafting it, remove it, or
  (on the target) craft it further. Each node shows how many are fetched or crafted for the goal.
- Goals: make a number (5000 pistons), fill the output chests, or keep a number in stock (craft when below, wait
  when there). Options: batch size per round, wait for the supply chests to be refilled instead of stopping, use what
  the bot picks up. Locations: crafting table, supply chests and output chests (areas, every chest inside is used).
- New: `craft_chain([...])`, `craft_output_full()`, `stored(chests, item)`; `craft_output()` takes a list of chests.
- Leftovers of a craft (spare ingots, redstone) go back to the supply chests, so the next round uses them instead of
  breaking up another block.
- New in-game tests `westside_dispensers` and `westside_chain`; new offline tests `gradlew westsideTest`.
## 2.21.0 – Crafting runs to the end; the bar shows the task (2026-12-01)
- Fixed: the piston script stopped at 642 of 5000 with "The crafting table made no pistons". The server sometimes
  drops the shift-click that takes the result. A round that made nothing is now taken back and tried again (up to 4
  times) instead of ending the craft, and the scripts try a failed craft 3 times before they stop.
- Fixed: after a round that ended short, the next rounds ignored what was still in the grid and filled only the
  empty slots, so a crafting table made 1-3 pistons per round. Rounds are now planned with the grid's contents too.
- Faster, fewer lost clicks: a grid slot that needs a whole inventory stack gets it with one click instead of one
  right-click per item (a piston round was about 600 clicks, now about 30).
- New: the session report counts what was crafted ("642 crafted piston"). Planks and ingots made on the way are not
  counted.
- New: `progress(done, total, "label")`. The progress bar, its percent and the time left follow the task
  ("642 / 5000 pistons") instead of how far the script's lines are. The piston, note block and observer scripts use
  it, and warn when the inventory has too little room for full trips.
- New in-game test `task_progress`.

## 2.20.0 – Crafting note blocks and observers (2026-12-01)
- New: `craft("note_block", n, table)` (8 planks of any wood, mixed too, and a redstone) and
  `craft("observer", n, table)` (6 cobblestone, 2 redstone, 1 quartz) on a crafting table.
- New scripts `scripts/craft-note-blocks.txt` and `scripts/craft-observers.txt`: 5000 of each from the supply area
  (redstone as blocks, any wood as planks or logs) into the return area, like `craft-pistons.txt`.
- New in-game tests `craft_note_blocks` and `craft_observers`.

## 2.19.0 – Crafting planks and pistons (2026-12-01)
- New: `craft()` knows shaped recipes besides storage blocks: `craft("oak_planks", "all")` turns any oak log, wood
  or stripped log into planks (every wood, also stems and bamboo blocks), and `craft("piston", n, table)` makes
  pistons on a crafting table from planks of any wood, cobblestone, iron ingots and redstone. Different woods are
  mixed in one piston: each grid slot gets one kind, and a round is planned so that every slot gets the same amount.
- New script `scripts/craft-pistons.txt`: 5000 pistons from a supply area (iron and redstone as blocks, any wood
  as planks or logs) into a return area.
- Tests: offline `craftRecipeTest`, in-game test `craft_pistons`.

## 2.18.4 – The bot gets its own chat box (2026-12-01)
- New: the bot's messages ("Took 42 iron_block ...", "Traded with the toolsmith ...") show in a second chat box at
  the bottom right instead of the normal chat, so player chat is no longer buried. Lines fade after 10 s like chat;
  with the chat open, the last 20 stay visible under a "Manhattan" title. Errors are red. The full history is still
  in the workspace's Log panel and in the game log (`[Queue] ...` lines).
- `/queue botchat on|off|clear`, and "Own chat box" under Bot Messages in the settings, switch back to the normal chat.
- Tests: the in-game test bridge reads bot messages directly, and has a `vshot` command for vanilla screenshots.
  New in-game test `bot_chat`.

## 2.18.3 – Any food from the food chest (2026-12-01)
- New: `take(chest, "food", n)` and `take_upto(chest, "food", n)` take any good food the chest has (not rotten
  flesh, spider eyes, poisonous potatoes, pufferfish or raw chicken), whatever kind it is.
- New: Job Presets safety settings have "Use any food from the food chest", on by default. With a chosen food
  instead, the bot falls back to any other good food when that one runs out.
- Fixed: an empty food chest ("The chest ... has no bread") stopped the whole job. Taking food and eating now log
  the problem, and the job goes on.
- New in-game test `take_food`.

## 2.18.2 – Crafting waits for the server (2026-12-01)
- Fixed: on a real server, compacting emeralds still failed now and then with "Ran out of emerald while filling the
  crafting grid", and unpacking iron blocks could hang for a minute. The client cannot craft by itself, so after the
  shift-click the bot now waits for the server's answer (up to 5 s) before it counts what was made and plans the next
  round. Before, it counted after a fixed 4 ticks and planned with stale counts.
- Fixed: an item left on the cursor by a click the server answered differently made the 2x2 grid wait as if you
  were moving an item. It now only waits while your inventory is open, and otherwise puts the item back at once.
- Running out of input in the middle of a round takes the grid back and plans again from fresh counts. A missing
  result after some blocks were already made no longer counts as a failure.
- Crafting writes a `[Craft]` line per round to the game log, for diagnosing server problems.
- New in-game tests `unpack_many` (42 iron blocks with a half-full inventory, must take under 15 s) and
  `compact_rounds` (600 emeralds over two rounds). The test harness copes with Modrinth naming a
  `-mojang-` LWJGL build it has not downloaded yet.

## 2.18.1 – Compacting no longer loses grid slots (2026-12-01)
- Fixed: `compact()` could fail with "The server did not craft emerald_block" and a grid with an empty or short slot
  (for example 207 emeralds: one slot got nothing). Grid clicks are now spread over several ticks (12 a tick instead
  of ~25), and when no result shows up the grid is compared with the plan and short slots are topped up (3 times)
  before the round is retried. New in-game test `compact_many` (207 emeralds -> 23 blocks in one round).
- Fixed: in trade presets, a failed compact no longer ends the job: the loose items go to the return chests and the
  next round tries compacting again.

## 2.18.0 – Job Presets, trades with any offer, repeat infinitely (2026-12-01)
- New: Job Presets window (G, or `/presets`): ready-made jobs for villager trading, area mining, filling water and
  clearing trees. Pick locations in the world, see them in a 3D preview, save presets locally or push them to the
  server, and run them or open the generated script in the editor.
- New: villager trade picker for every profession. `trade()`, `villagers()` and `all_sold_out()` take an optional
  result, second payment item and enchantment (`trade(v, "emerald", "enchanted_book", "book", "mending")`), so the
  bot can buy as well as sell.
- New: "Repeat infinitely" for trade presets. The job never ends on its own: when the source chests run out it waits
  for a refill, when every villager is sold out it waits for a restock, and a failed restock, craft or stash is logged
  and retried. Only Stop ends it. "Stop after received" is ignored while it is on.
- Fixed: the "Low threshold" field next to "Unpack pay item from storage block" was squeezed to one digit (64 read
  as "6"). It now has its own row, and the number fields in that section are wide enough for three digits.

## 2.17.1 – Trading keeps going in menus, collects XP (2026-11-30)
- Fixed: the bot kept stopping while your inventory or another menu was open. It now works on, and single-player no
  longer pauses for menus while it works (`set("pauseInMenus", true)` restores the pause). While it holds a chest or
  villager open, or crafts in your 2x2 grid, clicks into your inventory wait a moment. Closing your inventory no
  longer closes the bot's open container.
- New: `trade()` picks up the experience orbs the villager drops (`set("collectXp", false)` turns that off) and
  reports `xp`.
- Fixed: "Reached the toolsmith but it is out of reach" for villagers behind glass or their workstation: no line of
  sight is needed any more, and the bot steps one block closer before giving up.
- Fixed: `compact()` stopped the script with "The server did not craft emerald_block" when the result was late.
  It waits 5 s, takes the grid back and tries again (twice) before giving up, and then says what was in the grid.
- Tests: `trade_iron_inventory` and `trade_iron_menu` (the same trade with the inventory or the options menu open).

## 2.17.0 – Villager trading, hidden containers, free camera, walk boundary (2026-11-30)
- New: villager trading. `villagers()`, `trade()` and `all_sold_out()` handle the villagers, `craft()`, `compact()`
  and `room_for()` handle storage blocks, and `storage()` lists the chests in an area. The preset script
  `scripts/trade-iron.txt` turns iron blocks into emerald blocks and dumps them in the dump chests
  ([guide](GUIDES.md#villager-trading)).
- New: containers the bot opens (chests, shulker boxes, barrels, crafting tables, villagers) open without a screen,
  for the take/put/dump, restock and LoadChest trips too. A small view in the top-right corner shows them
  (`set("containerPreview", false)` hides it, `set("headless", false)` brings the vanilla screens back). If you open
  a container yourself, the bot gives way.
- New: free camera. While a script runs or the engine walks, your mouse turns only the camera, and the bot turns the
  player on its own (`set("freeLook", false)` turns this off). Pick block and Capture aiming still use the crosshair
  as before.
- New: `confine("area")` / `unconfine()`, a walk boundary for Midtown. Its planner never stands outside the area.
- Tests: the in-game harness runs on Minecraft 26.3. It now uses Fabric API 0.167.0 and Liskov, takes Litematica
  from the 1.26.3 profile, and reads chat through Fabric's message events (26.3 moved the chat out of `Gui`). New
  test `trade_iron`. Still failing on 26.3 with or without this release: `workspace`, `panels` (a mouse method
  changed), `defend`, `chest_index` (no path in a new world) and `canal_survival_restock` (respawns at world spawn).

## 2.16.16 – Crisp 16:9 in-world clip preview screenshots (2026-11-29)
- New: `ReplayRecorderService` captures a crisp 384 px-wide widescreen `.preview.png` beside each clip after 3 s (60 ticks) cleanly in-world with no modal screen open (avoiding Flashback's blurry 64x64 "Loading terrain..." screenshot at tick 20).

## 2.16.15 – Hidden/background bots never steal the mouse (2026-11-29)
Fixed Minecraft 26.3 hidden/background bot windows launched through ModsUndBots hijacking or warping the OS cursor:
- Fixed: `WindowFocusInitMixin` syncs Minecraft's `Window.focused` field from actual `SDL_WINDOW_INPUT_FOCUS` on window creation instead of leaving it hardcoded `true` when launched with `SDL_WINDOW_ACTIVATE_WHEN_SHOWN=0`.
- Fixed: `MouseHandlerGuardMixin` and `BotWindowGuard` (plus `ImGuiManager.closeShell()`) block `MouseHandler.grabMouse()` and suppress OS cursor warping on `releaseMouse()` whenever the window is unfocused, marked hidden/no-grab (`-Dmodsundbots.hiddenWindow=true` / `-Dmodsundbots.noMouseGrab=true`), or running as a ModsUndBots Worker-mode bot.

## 2.16.14 – BuildTools and LoadChest stay off in Editor mode too (2026-11-29)
Found on the AFK server right after 2.16.13: swimming by hand through a water tube, BuildTools' air escape
("Running out of air - swimming up") took over, could not get up, and the player drowned.
- Fixed: the Editor-mode gate from 2.16.13 only covered SurvivalKit. BuildTools (drain, fill, air escape,
  scaffold) and LoadChest (chest trips, pickups) now also stay off in Fleet **Editor** mode unless a script runs,
  and let go if busy. A terminator started by hand with `/buildtools terminator` keeps going.
- Fixed: in every mode, the air escape only steps in while a script or an engine task runs, never while you swim
  by hand.

## 2.16.13 – survival tools stay off in Editor mode (2026-11-29)
Found on the AFK server: a survival tool took over the player in Editor mode and got them killed.
- Fixed: in Fleet **Editor** mode, eating, defence, sleeping, restocking and death recovery now stay off unless a
  script is running. If one of them was busy when you switched to Editor mode, it lets go. Running
  `/survival fight` or a forced eat by hand still works. Local, Worker and Editor + Worker modes behave as before.
- New: headless Flashback replay recording, rotation and Fleet UI controls (in since 2.16.12).

## 2.16.12 – fleet jobs that stop "done" with work left, overflow dump chests (2026-11-28)
Found on the AFK server: the metro tunnel job ended "DONE" at 19 of 45 placements, and the U1 tunnel dig left
blocks standing everywhere while its chunks counted as done.
- Fixed: a fleet run that ended with an error reported its chunk FAILED at once and for good. Every schematic
  placement is one fleet chunk, so one bad run (materials short for a while, cells left wrong) lost the placement,
  and the job ended "DONE" with most of it unbuilt. It is now handed back for another try; the server fails it
  only after its retry limit.
- Fixed: `clear_area` left every block that touches water or lava, and a fleet chunk whose leftovers were all such
  blocks counted as 0 left and was reported DONE, so nobody came back. Now `clear_area` seals the fluid first: it
  puts a junk block (cobblestone, dirt, deepslate, ...) into the water or lava beside the block, then mines it. It
  does so when it may place blocks and carries junk, which it gets from the first blocks it mines. Blocks it still
  cannot get at keep the chunk open ("N left next to water or lava") instead of done.
- New: when the fluid hides behind the block (a wall of water or lava along the selection's edge), `clear_area`
  mines the block and plugs the fluid through the hole straight away. If that plug fails, it puts the block back.
  A last pass walks to a spot beside or just behind each leftover wet block from which the fluid can be plugged,
  and tries again.
- Fixed: a block under a low ceiling counted as out of sight when the line to its middle grazed the block above,
  and placing through a block about to be mined failed when looking at it from its east, top or south side.
- Fixed: climbing out of a finished pit could dig its stair through the wall holding water or lava back and flood
  the dig. Edges without fluid beside them are used first.
- New: the Fleet panel shows failed chunks ("DONE, 26 failed") with the reasons, and **Retry failed chunks** puts
  them back in the queue (needs fleet server 0.2.3; `/fleet retry <jobId>` on the console).
- New: overflow dump chests. A project can have **Extra Dump Chests** and **Dump Chest Areas**; trips fill them in
  order and skip a chest found full in the last 10 minutes. When the dump chest is also the return chest, the extra
  return chests count as overflow too. `dump(chest)` in a script goes on into them, and `dump([a, b, c])` takes a
  list. When all are full, one line says so ("all 3 dump chests are full") instead of trips that put 0 items in.
- Capture: a second `dump` place becomes an extra dump chest instead of replacing the first; new role `dump_area`.

## 2.16.11 – fixes from the generated test suite (2026-11-28)
Fixes found by the new generated test suite (about 2900 Deming cases, see [TEST_SUITE.md](TEST_SUITE.md)).
- Schematic builds: the final count waits for the last placements to settle and goes up to 3 more rounds for
  blocks that came back, so a build no longer reports "everything is as it should be" with cells still empty.
  Cells the server turned down are queued again.
- Schematic builds: pillars and bridges only use throwaway blocks the build does not still need, paths never break
  a schematic block that is already right, and breaking a placed block costs extra instead of being banned (the
  builder no longer gets stranded on its own towers).
- Schematic builds: an upright log in a ceiling gets a short temporary column under it; an oriented block (a log
  in a tower wall) with no stand on the ground in sight gets a stand on a pillar outside the build.
- `clear_area` aims at a block's outline centre, so leaf litter, carpets and snow layers get mined too.
- `fill_water`: a bot that walled itself into a pit climbs out instead of giving up, and one shut into a wet corner
  swims up and fills its own cell.
- Midtown: four partial paths stuck near one spot buy one big search; `goto` now reports failure when no way was
  found instead of success.
- Benchmarks no longer pass when `timeout(...)` stopped an action.
- Tested in game through Deming only (suite runs at 98% on the fixed families); not yet on the AFK profile.

## 2.16.10 – no false "beds are missing" halt after a respawn (2026-11-27)
- Fixed: a fleet worker that died and respawned at its bed halted 2 s later with "All 7 configured beds are
  missing" and stayed off fleet work until the halt was cleared by hand (seen on manhat_01). The client had not
  received the bed's chunk data yet, so the bed spot read as air. The bed check now waits 10 s after a respawn,
  a world change or a teleport, and needs the bed gone in 5 checks in a row (5 s) before it halts.
- A missing-bed halt now clears itself as soon as a configured bed is seen again nearby.
- Untested in game (no Deming run for this release); unit tests pass.

## 2.16.9 – scale fleet jobs while they run (2026-11-27)
- New: the Server Job Queue in the Fleet panel can change a running job's worker count (*Max bots* `-` / `+`) and
  add or remove single workers (**Add worker...**, **Remove worker...**) without resubmitting it. Needs fleet
  server 0.2.2+; an older server ignores these buttons. See [FLEET.md](FLEET.md).
- Untested in game (no Deming run for this release); unit tests pass.

## 2.16.4 – fewer pointless chest visits, honest pillar count (2026-11-25)
- Fixed: with one wanted item that no supply chest has (e.g. a `diamond_hoe`), the restock opened every chest in the
  supply area on every trip ("Nothing to take from the supply chest ... trying the next supply chest" about 18 times
  in a row). Chests the index saw within the last 30 minutes without anything that is missing are now left off the
  route (the nearest one is still visited when nothing else is left, so the index stays fresh).
- Fixed: `clear_trees` announced "taking down 11 pillar blocks (chunk done)" on every empty chunk while taking none
  down. It counted every recorded scaffold block, including ones more than 128 blocks away that the teardown never
  reaches. It now counts, and only announces, what the teardown can reach from where the bot stands.
- Untested in game (no Deming run for this release); unit tests pass.

## 2.16.3 – no getting stuck beside a safe area (2026-11-25)
- Fixed: near a safe area (such as a project's `..._protect_1`), BuildTools switched breaking and placing off
  everywhere, not just inside the area. A bot halfway up its own pillar beside one (on the way to the dump chest)
  could then go neither up nor down: every path failed at once, the chest trip backed off again and again, and
  `clear_area` wrote off the whole area ("2301 it could not get at", 0 blocks broken) so fleet chunks were handed
  back as done with thousands of blocks left. Safe areas now only reach the planner as their own boxes, with
  exactly what each denies (mining, bridging, or both), and `/buildtools protect mining|bridging <name> allow`
  takes effect in the planner straight away. Guard still vetoes any click into one.
- `clear_area`: when paths fail instantly again and again from the same block, the bot counts as boxed in and waits
  and retries the same stop (up to about two minutes) instead of skipping every stop as unreachable.
- Untested in game (no Deming run for this release); unit tests pass.

## 2.16.2 – no stop/start loop on fleet workers (2026-11-25)
- Fixed: fleet workers could stop and restart their leased project every 4 seconds for hours ("Stopped project:
  Switched active project to 'default'." / "Started project ..."), redoing the chest trip, the pre-dusk sleep or
  "bridging to it once" at every start. Anything the bot wrote under `liskov/local/manhattan` (a death record, the
  config) woke Liskov's file watcher; its reload re-selected the active project, which stops a running queue; the
  fleet worker restarted it, and the reload had rewritten `_active.txt`, which woke the watcher again. A reload
  that arrives while a queue runs now waits until the run has ended, and `_active.txt` is only written when it
  changes.
- Fixed: a fleet project without an id ran under the id `default` with the local default project's ledger on disk;
  it now keeps its own in-memory ledger as intended.
- Fleet workers keep their chest-trip and sleep backoffs from one lease to the next, so a supply chest that is short
  (e.g. no diamond sword) is not walked to again at the start of every chunk.
- Fleet workers take the pre-dusk sleep gate only when the Fleet Server made them the designated sleeper (the same
  rule as normal bedtime), instead of every worker going to bed before every task all night.
- Tests: Deming spec `bench-fleet-reload-4` (fleet project id `default`, a file written under the manhattan folder
  mid-run; fails when one chunk is started more than 3 times). `waves.py` adds the Liskov jar to every game.

## 2.16.0 – Liskov shared UI & filesystem redesign (2026-11-24)
Requires `liskov >= 0.2.0` (`dev.liskov:liskov:0.2.0+mc26.3`).
- Shared ImGui host (`LiskovUiHost`): removed Manhattan's duplicated Dear ImGui natives, RenderPearl quad renderer, and input mixins in favor of Liskov's unified UI host (`manhattan.shell` + `manhattan.overlay` layers and `LiskovUiHost.registerTexture` for `ItemIcons`).
- ModsUndBots sharp `0px` terminal redesign: synced `UiTheme`, `Widgets`, `Shell`, `Overlay`, and `CommandPalette` to Liskov's `MubTheme` / `MubWidgets` (all 4 live-switchable presets, `16×16` dot-grid backdrop, sharp `0px` controls, and quick `LK` / `RL` / `TH` activity-rail buttons).
- Liskov filesystem (`LiskovFs`) & live reload: moved Manhattan's `config/`, `projects/` (`.mproj` + `.json` fallback), `scripts/` (`.mscript` + `.txt` fallback), `captures/` (`.mcap` + `.txt` fallback), and `deaths/` under `<gameDir>/liskov/local/manhattan/` with `VcsStore` auto-snapshots on script saves and `ReloadWatcher` / `LiskovReloadBus` disk reloading without restarting the game.
- Explorer & menu integrations: registered `OPEN IN MANHATTAN` and live `CompletionTag` badges in `FileActionRegistry`, shared `Ctrl+P` commands in `MubWidgets.CommandPalette`, and toggleable Title Screen & ESC Pause Menu overview cards in `MenuOverviewRegistry`.
- 3D world outlines (`WorldOverlay`): suppressed outlines when idle by default (`overlayShowWhenIdle = false`) and added instant cache invalidation on reload.

## 2.15.2 – no endless shuffling next to an unreachable goal (2026-11-24)

- Fixed: a bot could step back and forth between two blocks forever (seen in `clear_trees`, walking to a drop that
  lay in the tree canopy). Every plan towards a goal it could not stand on was a one-step partial path, and reaching
  that step cleared Midtown's replan count, so `maxReplans` never ran out. Reaching a step now clears the count only
  when it brings the bot at least 0.75 blocks closer to the goal than before; a shuffle gives up after 25 replans
  (about ten seconds) and `clear_trees` moves on to the next drop. Long trips made of partial plans are unaffected.

## 2.15.1 – clear_area leaves its pit cleanly (2026-11-24)
- Fixed: after `clear_area` dug a pit (deeper than the ground around it), the next chest trip pillared out of the pit
  and left the pillar block in the area just cleared (chest trips may not break blocks, so placing was the only way
  out). `clear_area` now climbs out itself before it ends, while it still may dig, with placing inside the cleared
  boxes forbidden: Midtown cuts a step into the rim instead. Nothing changes when the bot can simply walk out.
  The Deming scenario `project_queue_pipeline`, which failed this way also on 2.14.16, passes again.
- Midtown: `setNoPlaceArea(name, boxes)` keeps boxes free of placed blocks while breaking stays allowed.

## 2.15.0 – fleets: reliable reports, bots that see each other (2026-11-24)
Needs manhattan-fleet-server 0.2.0 (fleet protocol v2); see [FLEET.md](FLEET.md).
- Chunk reports go through an outbox that is saved to disk and resent until the server acknowledges them, so a
  report made while disconnected, or lost on the way, still arrives (and is applied only once).
- Every lease has an epoch: a late report on a lease another bot has taken over is refused instead of overwriting
  its work. Heartbeats only renew the lease they name.
- A finished chunk is answered with the next lease in the same round trip: no 2.5-4 s idle gap between chunks.
- Midtown sees the other bots: paths avoid cells they stand in and the next steps they are about to walk (relayed by
  the fleet server), blocks they stand on are never broken, nothing is placed into them, and a bot waits for or
  routes around a bot on its next step (right of way by id, detours do not count as failures).
- Deaths are shared with the fleet; every bot's planner avoids those places, like its own deaths.
- What a bot sees inside chests is shared as fleet stock; bots reserve items before a supply trip and prefer chests
  with unreserved stock.
- The fleet worker loop is its own state machine (`FleetWorker`), out of `GameProjectRuntime`; the Fleet panel shows
  its state and how many reports wait for the server.
- Fixed: `survivalkit` reported "not recovering" to the fleet even while waiting after a death (it read a system
  property nothing set any more), and the tools-in-the-hotbar helper had not run since 2.x for the same reason. The
  last system properties between the packages are gone; everything goes through `RuntimeBus`.
- Tests: `MidtownPeerTest` (peer costs, protection, yielding), more `FleetClientTest` checks (outbox, wire contract,
  task scoping, stock), and five Deming fleet scenarios on a dedicated server (`bench-fleet-*.json`).

## Before 2.15.0 (collected notes; the GitHub releases list 2.13.x and 2.14.x one by one)
- `clear_trees` is chunked like `clear_area`: a big selection is cut into chunks (and bands in Y, regions apart from
  each other on their own), and each chunk is scanned just before it is cut, so work starts at once instead of after a
  scan of the whole selection. Finished chunks go into the job ledger and are skipped after a restart. A tree belongs
  to the chunk that finds its first block and is cut whole. Every scan (trees, scaffolding, decaying leaves) now skips
  16x16x16 sections of the world that hold only air, which is most of a tall selection.
- Fixed: chunks of bands in Y (ids like `10,20,5`) were not counted by `/queue jobs` and the resume message.
- The mod is now called **manhattan** everywhere: mod id, `manhattan-<version>.jar`, `config/manhattan.json`,
  `config/manhattan-presets.txt`. An existing `config/baritonequeue.json` (and presets file) is copied over on the
  first start and left in place. The old id is still provided, so addons that name `baritonequeue` keep working.
  The internal system properties, keybinds and assets keep their names, so nothing has to be rebound.
- The Java package `dev.baritonequeue` is now `dev.manhattan`. Only the Heavymatica API,
  `dev.baritonequeue.api.ManhattanAreas`, stays where it was, because Heavymatica finds it by that name.
- The build no longer has the Baritone API jar (`libs/`, `baritone_version`); nothing used it any more.
- Deming specs: the Baritone halves of the old A/B specs are gone (they ran Midtown twice), every spec points at the
  current `manhattan-<version>.jar`, and `tests/deming/waves.py` runs all of them, up to 32 games at once.
- The offline tests delete their temp folders when they exit (`ChunkRunnerTest` left 11 in `tmp/` per build).
- New: a stair shaft for digging. `stairs("name", corner1, corner2)` (or the role STAIRS from Heavymatica, API version 2)
  marks a 2 x 2 or larger area inside the dig. `clear_area()` never mines it; it carves a spiral staircase along its
  ring, one step deeper with every layer, and when an `on` block fires inside the hole the bot first climbs out by
  the stairs. The shaft is a saved area, so it is remembered.
- `clear_area` no longer bridges over a gap just to tear the bridge down again: spots it can only reach by placing
  blocks in mid-air wait, and are bridged once at the very end only when six or more lie behind the gap.
- `clear_area` also splits a tall selection into bands (`chunk.sizeY`, 16 by default, top band first) and boxes that
  are far apart (`chunk.gap`, 8 by default) into separate regions; chunks with nothing left to dig are skipped
  without walking there.
- Defence: mobs that are not after the bot and not close or in plain sight (behind a wall, down a cave) no longer
  start a fight, and a fight is not followed more than 5 blocks from where it began unless the mob is after the bot.
- Fixed: a job stayed "ended with N chunks open" on every run, and the script walked from chest to chest for nothing,
  because old ledger entries of a `clear_area` that had moved to another line (`clear_area@116`, now `@120`) still
  counted as open. Only the actions of the current script count now.
- Fixed: `goto()`, `mine()`, `clear_trees()` and the other native functions logged "PROBLEM: Legacy '#sel' command is
  deprecated" on every call. Only a literal `#command` line in a script warns now.
- `/queue jobs` shows the job ledger (which jobs and chunks earlier runs finished), `/queue reset [job]` forgets a
  job's (or the whole script's) progress, `/queue retry <job>` opens its failed and deferred parts again. They use the
  running script, or else the editor's open tab; reset and retry refuse while a script runs.
- Documentation rewritten: getting started, language, every function, guides, workspace, chat commands, options,
  troubleshooting (`docs/`).

## 2.12.1 – workspace polish, chunks on the map (2026-11-15)
- Inventory and Tools show the real item pictures from the game's textures (letters only when there is none).
- Nothing overlaps or is cut off any more: names, steps, alerts and handlers are shortened to the space they have
  (the full text on hover); handlers take two lines (condition, then what runs); the drawers are wider, wrap long
  lines and scroll.
- The step bar's "green chunk" is explained: green = done steps, a white tick where the script is, grey = to come;
  hovering a cell shows its step and line.
- The Log tile: click to select (Ctrl adds, Shift a range), Ctrl+C or Copy copies, Open goes to the Log drawer.
- Skip/Stop and the drawer's Close button are aligned.
- MapLayers: a running job can put regions on the Monitor map (to do / working / done / failed, numbered), and the
  map header counts them ("6/15 chunks done"). Meant for the spatial chunk runner.

## 2.12.0 – the workspace: one UI, Edit and Monitor (2026-11-15)
The vanilla screens (editor, presets, capture menu, HUD bar) and the docked 2x2 layout are replaced by one Dear ImGui
workspace with two fixed layouts around the live game.
- **J opens and closes the workspace** (in the layout used last). **Edit**: a wide script editor, and on the right
  the game above a Now running card (big percent, step, estimate, step bar, Skip/Stop), Vitals, Tools and Alerts.
  **Monitor**: a top strip (step, step bar, big percent, step estimate, Skip/Stop), the game in the middle, Steps,
  Vitals and Handlers on the left, Alerts and Log under the game, a top-down Map and the Inventory on the right.
  The activity bar on the left switches layouts and opens Presets, Chests, Areas, Capture (also K) and Log as a drawer.
- **Closed**, the game is full size with normal mouse look; while a script runs a small glass pill at the top shows
  the step and progress, and errors pop up as toasts for 8 s. This replaces the HUD bar. F8 (fullscreen game) and
  F9 (runner window) are gone.
- **Editor**: completion at the cursor as grey ghost text and a list (Tab accepts; Up/Down, Enter, Esc, Ctrl+Space,
  a click on the list), live problems (checked 400 ms after typing: a squiggle and the message on the line),
  Ctrl+/ comments lines, Pick block puts `pos(...)` in at the cursor (a named `let` line on an empty line), presets go
  in at the cursor line and Save preset saves the selected lines, Run uses the tab's name.
- **Ctrl+P command palette**: run, test, skip, stop, layouts, drawers, UI scale, Pick block, insert a preset, open a
  script tab, go to a chest.
- **Map**: saved areas (the last one highlighted), `#sel`, chests and captured spots, positions written in the script
  as `let name = pos(...)`, the player and where it looks. **Handlers**: each `on` block with how often it fired and
  when it last finished. **Alerts**: the latest error, a stalled step, a tool close to the itemSaver threshold, low
  health or food, a full inventory.
- **Capture drawer** has everything the old menu had: role list, name, Litematica placement, Fetch looked-at, Aim in
  world (closes the workspace; J captures and brings it back), Rapid, Use #sel, the sheet, Import saved, Copy sheet,
  Copy full context, Show in world, and the stale check.
- New look: own colour theme, Inter / JetBrains Mono / Barlow Condensed fonts bundled in the jar (SIL OFL, licences
  next to the fonts), sharp at every UI scale (100/125/150% from Ctrl+P). The layout is not saved to an ini file any more.
- `option("ui.mode", ...)` is now `ui.layout` (`"edit"` or `"monitor"`: the layout J opens); `/queue ui` takes
  `edit`, `monitor` or `close`.
- In-game tests: `imgui_spike` and `docked_shell` are replaced by `workspace` and `monitor`; `smoke`, `viewport` and
  `panels` test the workspace.

## 2.11.3 – flood() refills, faster in-game tests (2026-11-13)
- `flood()` placed its first two water sources far apart, so they never made new water and it ran out ("No water
  source to refill from within 16 blocks"). With few buckets it now places them with a one-block gap, so the water
  between them refills.
- `clear_trees` tries a tree three times instead of twice.
- In-game tests: up to 16 games at once, longest tests first, the forest test split into four, setup commands
  awaited instead of fixed waits, a clean mod config per test game, a failed test retried on a fresh world (shown as
  "PASSED ON RETRY"). A full run takes about 9-11 min instead of 17-26.

## 2.11.2 – chest index, canal build finishes honestly (2026-11-12)
Fetching a material no longer walks through every supply chest, again and again (the canal build opened about 70
chests per trip: 17 chests for each of four materials).
- **Index of what is in which chest, saved per server/world** (`config/manhattan-chests/<sp-world|mp-server>.json`,
  replaces the global `chestindex.json`, which is no longer read). It is filled every time a chest, barrel or shulker
  box is open: by `take` / `put` / `dump` / `take_upto`, the restock, `unload` or the player. What a script takes out
  or puts in is counted, each entry has a "seen at" time. Double chests record both halves. Shulker boxes are indexed too.
- **`take`, `take_upto` and `put` accept a list of chests.** Only chests known to hold the item are visited, nearest
  first, until there is enough; never-seen or stale chests (older than 30 min) are opened once to look; if the index
  says nobody has it and nothing is stale, nothing is walked to. `take_upto` has an optional `keep_free` slots argument.
- New `index_refresh(minutes)` (default 30, `0` = always refresh, lasts one run) and `chest_age(chest)`;
  `chest_contents` and `find_item` read the index and never walk.
- The chest the helper opens is now the chest recorded (the index could attribute the contents of a chest to a
  neighbouring one when chests stand side by side).
- `scripts/canal-build.txt` uses it (`take_upto(all_chests, item, share, 2)`, `put(chests, item)`). A first trip with
  17 empty-index chests opens each chest at most once (about 21 openings instead of about 70), later trips only the
  chests that hold the item: about 1-3 per material, 0 for a material that is nowhere.
- New in-game test `chest_index`; new scenarios `chest-index.txt`, `chest-index-2.txt`.
Why the canal run of 2026-11-12 (1 h 35 min) ended with "Canal build done." while ~1100 blocks were missing:
- **Baritone builds one layer at a time** (`SchemProcess.apply`, `buildInLayers`). Cells it cannot reach in the bottom
  row kept its pathfinder searching for ever (the game log shows millions of "movements considered", never a path), so
  every layer above them was never started: thousands of blocks "stalled" behind a few cells, and after 60 s without
  progress `schem_build` just moved on. Now, after such a stall, the cells of the lowest unfinished layer are **given up**
  (`giveUpLayer`: the builder ignores them), the layers above are built, and the given-up cells get one more try at the
  end; what still fails is reported. A phase that built something then stalled is restarted this way up to 3 times
  without progress in between. Test `canal_schem_unsupported` (a 3x3x24 wall next to two bricks in a hole in a stone box):
  before, the 144 wall blocks above the unreachable cells were never built; now only the two are left and reported.
  (Turning layers off in add mode was tried and rejected: it entombs cells, e.g. the middle bottom cell of a wall.)
- **The script ignored the leftovers.** `canal-build.txt` stopped a section at "no progress", stopped the whole loop when the
  loaded chunks showed 0 left (the next sections were not loaded and so not counted), and ended with "Canal build done."
  whatever was left. It now ends with `schem_left()` and says "NOT finished: N blocks" with the reasons.
- **New `schem_left(["reset"])`** (also printed after every `schem_build` that leaves blocks): the blocks still not built over
  all builds, also in sections no longer loaded, grouped by reason: no material with you (with the item names), water in
  the cell, nothing to place against, not reached.
- **`schem_check` counted fewer than `schem_build`** (793 vs 1147 at the end of the run): a fresh plan does not know which
  cells were open when the build started, so in add mode a block that scaffolding had left in a schematic cell counted as
  "foreign, leave alone". The check now takes that memory over from the last build of the same placements.
- Missing materials (stone, gravel: 212 blocks on that run) are only part of it; they are listed in the report as such.

## 2.11.0 – Docked panels and view-models (Stage 3) (2026-11-12)
- Extracted view-models (`ChestIndexView`, `AreasView`, `PlacesView`, `LogBuffer`) so the docked ImGui panels and the
  vanilla screens share the same underlying state.
- **Flashback native loader compatibility (`ImGuiManager.prepareNatives`)**: Scoped the global `imgui.library.path`
  system property strictly around `Class.forName("imgui.ImGui", ...)` in a `try/finally` block so other ImGui mods
  (such as Flashback) load their own bundled native DLL without conflict.
- **Full-brightness Game Viewport & Crisp TrueType Fonts (`ImGuiManager`)**: Set `ImGuiCol.DockingEmptyBg` transparent and
  blitted `mainRenderTarget` into the Game Viewport after `gl3.renderDrawData` so the dock node background never tints the
  game view; loaded crisp TrueType fonts (`segoeui.ttf` 16px for UI, `consola.ttf` 15px for code) with a Top Bar UI scale
  selector (`100%` / `125%` / `150%`, persisted as `Config.uiScale`) and auto-sized buttons across all panels.
- **Aspect-ratio-preserving Game Viewport (`ImGuiManager.fittedViewportRect`)**: Resizing docked panels fits the blitted
  game frame within the viewport node while preserving Minecraft's aspect ratio, preventing distorted or stretched rendering.
- **Mouse isolation in UI mode (`MouseHandlerMixin`)**: Blocks `grabMouse` and `turnPlayer` while ImGui is active,
  forwarding clicks inside the Game Viewport to interact with world UI screens (Game Menu, Chat, Chests) without
  letting mouse movements alter player pitch/yaw, unless toggled to F8 Fullscreen game mode.
- **Unified Script Editor (`DockedPanels.renderScriptEditorPanel`)**: single full-height editable code view (`Consolas`
  font) where you type directly inside the syntax-coloured, line-numbered editor with active running-step highlight (`▶`),
  inline `ScriptCheck` error/warning markers (`!`), and `Suggest` Tab completion. Single-pass `ImDrawList` syntax text
  rendering with prefix measurement and a custom blinking caret over a 100% transparent `InputTextMultiline` buffer
  eliminates double-rendered ghost text. Pressing **J** or **K** in docked mode releases the cursor and focuses the docked
  `Script Editor` or `Capture` panel directly.
- **Presets panel (`DockedPanels.renderPresetsPanel`)**: filterable list of `Config.presets` with code preview tooltips,
  **Insert**, **Copy**, delete (**X**), **Save script as preset**, and `PresetShare` **Copy all / Paste / Export / Import**.
- **Chests panel (`DockedPanels.renderChestsPanel`, `ChestIndexView`)**: searchable, sortable 4-column table (`Item`,
  `Count`, `Chest`, `Status`) over `dev.survivalkit.ChestIndex`, category filters (`All`, `Blocks`, `Tools`, `Food`,
  `Ores`, `Redstone`, `Other`), **Low stock only** filter, and detail pane with **Show in world** (particle highlight),
  **Copy position as pos(...)**, and **Go there (Baritone)**.
- **Areas & Capture panels (`DockedPanels.renderAreasPanel`, `renderCapturePanel`, `AreasView`, `PlacesView`)**: lists
  saved areas, chests, spots, and Litematica placements; ports all `Capture.Type` roles (`dump`, `supply`, `return`,
  `material`, `scaffolding`, `bed`, `mine`, `fill`, `build`, `safe`, `spot`, `area`, `schematic`) with **Fetch looked-at**,
  **Aim in world**, **Use #sel**, **Import saved**, **Copy context**, and live editable capture sheet.
- **Log & Assistant panels (`DockedPanels.renderLogPanel`, `renderAssistantPanel`, `LogBuffer`)**: 500-entry ring buffer
  fed by `Util.msg`, `Util.warn`, Baritone actions, and script errors with **All / Errors / Baritone** filters, clickable
  multi-line selection (`Click`, `Ctrl+Click`, `Shift+Click`, `Ctrl+C`, **Copy selected (N)** / **Copy all**), **Clear**,
  a disabled **Send error to Assistant** button, and an Assistant tab stub.
- Tested with unit tests in `LangTest` and in-game test `panels`.

## 2.10.0 – Docked shell and dashboard (Stage 2) (2026-11-12)
- Enabled Dear ImGui `DockSpace` (`ImGuiConfigFlags.DockingEnable`) with a default 2x2 layout built via `DockBuilder`
  (`ImGuiManager.buildDefault2x2Layout`): Top-left (`Script Editor`, `Presets`), Top-right (`Game Viewport` with tab bar
  hidden), Bottom-left (`Chests`, `Areas`, `Capture`), Bottom-right (`Log`, `Assistant`).
- Layout state is saved to `config/manhattan-imgui.ini` and restorable via the Top Bar **Reset layout** button
  (`ImGuiManager.resetLayout()`).
- Updated Top Bar with running step status (`Step i/n: ...`), layout indicator (`2x2 Docked`), **Reset layout**,
  **Skip**, **Stop**, and **Fullscreen game (F8)**. Pause is omitted because `Runner` and custom Baritone processes
  (`ClearProcess`, `TerminatorProcess`, `SchemProcess`) do not support safe mid-action pause/resume outside `on` handlers.
- Extracted `ProgressModel` (`ProgressModel.computeSegments`, `computeOverallPercent`, `snapshot`) shared by the vanilla
  `ProgressView` overlay and the ImGui dashboard: segmented step bar (green `#3fb27f` done, blue `#4a9ee0` running with
  partial fill, grey `#2c303a` pending), controller name, elapsed time, estimate, health, hunger, player position, and
  active `on` interrupts.
- Tested with unit tests in `LangTest` (`testProgressModel`) and in-game test `docked_shell`.

## 2.9.0 – Game viewport (Stage 1) (2026-11-12)
- When `ui.mode = docked` and F8 fullscreen is off, the Minecraft frame (`mainRenderTarget`) is blitted into the
  top-right quarter of the window (`ImGuiManager`, `GlStateManager._glBlitFrameBuffer`) with a 1px focus border,
  top control bar, and surrounding panel shell.
- Remapped mouse coordinates (`MouseHandlerMixin`, `ImGuiManager.remapMouseX/Y`) so aiming, clicking, Pick block, and
  vanilla screens (inventory, chests, script editor) work at the reduced viewport size across window resizes and
  Minecraft GUI scales.
- Keyboard input is gated on Game Viewport focus (`ImGuiManager.isGameFocused()`): clicking inside the Game Viewport
  focuses it and sends keys to Minecraft; clicking outside on ImGui panels unfocuses the game view and blocks keys from
  leaking into gameplay.
- Added **F8** keybind (`key.baritonequeue.fullscreen`) and top-bar **Fullscreen game (F8)** button to hide all panels
  and expand the game to fill the window, restoring the docked layout on toggle.
- Tested in game with new `viewport` test (top-right viewport geometry, focus gating, walking, Baritone mining,
  Pick block, chest slot clicking, resize, GUI scale, and F8 fullscreen toggle).

## 2.8.0 – Dear ImGui spike (Stage 0) (2026-11-12)
- Bundled `imgui-java` 1.90.0 (`imgui-java-binding`, `imgui-java-lwjgl3`, `imgui-java-natives-windows`) directly into the
  mod jar (`ImGuiManager`, client mixins `RenderSystemMixin`, `KeyboardHandlerMixin`, `MouseHandlerMixin`). Natives are
  extracted per game folder (`config/manhattan-natives/imgui-java64.dll`) and layout state goes to
  `config/manhattan-imgui.ini`, avoiding conflicts with other ImGui mods such as Flashback or parallel test instances.
- Press **F9** in game to toggle the Stage 0 ImGui spike window showing `RunnerView` state (`running`, `line`, `actionsDone`,
  `elapsed`, Baritone controller, current step) with **Stop** and **Skip** buttons.
- Added `RunnerView` view-model and config switch `ui.mode = vanilla | docked` (default `vanilla`, reachable via
  `option("ui.mode", ...)` and `/queue ui <vanilla|docked>`). Vanilla screens (J editor, K capture) remain unchanged.
- New in-game test `imgui_spike`.

## 2.7.3 – add-mode builds without layers (2026-11-11)
- `schem_build` in add mode no longer has Baritone build layer by layer. On the 800-block canal the bottom layer never
  finished (cells under water or boxed in), so Baritone searched paths to them for hours ("Starting layer 0" 90
  times, never layer 1) and built nothing above. Add mode places only against existing blocks anyway, so it still
  goes up from below; fix and exact mode keep their layers.

## 2.7.2 – count("food") (2026-11-11)
- `count("food")` and `has("food")` counted items with "food" in their name, so always 0. They now count anything
  edible, as `want("food")` and `hotbar(9, "food")` already did.

## 2.7.1 – sleep from far away (2026-11-11)
- `sleep()` said "No bed at ... (it was removed?)" every minute while working ~250 blocks from the bed, and never
  went: a chunk that far away can read as loaded without its blocks. A missing bed is now only believed within 48
  blocks; further away it walks there and looks then.

## 2.7.0 – clear_trees (2026-11-11)
- New function `clear_trees([chest])`: mines the selection's trees one by one, nearest first, each with its own
  `#sel replace … air` and `buildInLayers` off; picks up the drops and takes the scaffolding down after every tree;
  leaves are left to decay, then one sweep collects saplings, sticks and apples. Logs, mangrove roots, huge
  mushrooms, nether stems, vines and bee nests. With a chest, a full inventory and the end go into it (scaffolding
  blocks are kept). Returns and prints what was gained.
- The "Clear trees" preset uses it (an unedited old copy is replaced on upgrade).
- Scaffolding is found by comparing with the world before each tree and before the run, so pillars BuildTools'
  recorder missed (climbing to drops on the leaves) are taken down too.
- In-game tests `trees_small` and `trees_forest` pass (forest: 9 trees, 399 blocks, 11 min, nothing left).

## 2.6.0 – capture menu (2026-11-11)
- New capture menu (key K, `/queue capture`, or Capture... in the editor): pick a role (dump, supply / tools, return,
  material, scaffolding, bed, mine / fill / building block / safe area, other spot or area by name, schematic), then
  **Fetch looked-at** or **Aim in world** and J. Rapid mode keeps you in the world, one line per J press. Areas take
  two corners or the `#sel` selection; saved chests and areas can be imported.
- The sheet is plain script, kept as a file per world and set (`manhattan-context/<world>_<set>.txt`), editable in
  the menu, `//` switches a line off. Copy full context adds the world, inventory, want-list, area contents, wrong
  lines and the built-in functions for an LLM (also written to `<world>_<set>.context.txt`).
- Captured places and areas are marked with particles in the world; a chest or bed that is gone shows in flames.
- New function `area_box("name", c1, c2)`: an area written in the script.
- Merged with the Litematica schematic builder (2.5.0). The capture menu's schematic role lists the Litematica
  placements and writes `let canal = "canal"`; `schem_build`, `schem_check`, `schem_materials` and `schem_needed`
  now also take a placement's name instead of its number.
- Not tested in game yet.

## 2.5.0 – build Litematica placements with Baritone (step 1) (2026-11-09)
- `/schem list | build [n|all] [add|fix|exact] | materials | check | stop` and the script functions `schem_list()`,
  `schem_build()`, `schem_materials()`, `schem_check()`, `schem_stop()`. See [SCRIPTING.md](SCRIPTING.md).
- The placement (position, rotation, mirror, sub-regions, enabled) is read from the running Litematica by reflection
  (the mod still loads without it), else from Litematica's per-world file. The `.litematic` is read by the mod itself.
- The placement is wrapped in our own `ISchematic` and handed to Baritone's builder, one phase per run (clear,
  full, shaped, attached, redstone, power), bottom-up per layer. Fluids are listed, not built yet. Safe areas are left out.
- New in-game tests `schem_list`, `schem_add`, `schem_fix`, `schem_exact`; the test profile gets Litematica and
  malilib (copied from the Bestes_projekt profile) and never the Litematica printer.
- New presets, all in the current language and parsed at build time: the canal, building a schematic with materials from
  chests, digging top down with `clear_area(2)`, filling with water (`flood()`), filling water with dirt from a chest.
  The digging presets use `clear_area` instead of `#layerOrder true` + `#sel ca` (which gets stuck), "Remove water
  (layers)" is gone (use the water fill), the helpers use `enable(...)` and `on bed_time`. On the first start, presets
  you never changed are replaced; edited ones stay as "name (yours)".
- Canal work (tested end to end by the new `canal_smoke` test, which runs `scripts/canal.txt` on a small canal):
  - `flood()` works in trenches of any width: it stands or swims in the water (head always dry, comes up for air),
    puts water on temporary blocks where there is nothing to click against, empties a bucket only when the line of
    sight really ends on the intended face (no more water on the rim), never lets Baritone dig while filling, takes
    out blocks Baritone pillared into the trench, refills several buckets per trip and checks every scoop.
  - `clear_area(2)`: 2 layers per pass (Baritone's own `#layerOrder` top-down `#sel ca` gets stuck).
  - `collect_scaffold()` never digs through a fresh build (Baritone only walks while it collects); `fill_water` steps
    out of the last wet cell when it stands in it; `take_upto` takes exactly the count still needed.
  - `schem_build(..., "skip")` (default) builds what it has items for and leaves out the rest; the builder takes
    items from the whole inventory; the digger uses the fastest tool; Test checks the world too (chests, bed,
    placements, materials, water for `flood()`).
  - After the first live canal run: schematic blocks wanted where water is now are placed by our own placer (Baritone's
    builder stopped the whole bottom layer at "Unreplaceable liquids", so nothing above it was built), and Baritone
    may not place blocks while `flood()` walks (it pillared dirt 30 blocks up out of the water at cells it could not
    reach). New tests `canal_schem_water`, `canal_move`; `canal_flood_wide` checks that nothing stands above the trench.
  - After the second live run (9 hours on the last step, nothing filled): a chest is never opened while sneaking with a
    block or bucket in hand (that put a stone brick on top of the tools chest, which then never opened again; the
    message now says when a block is on top); a restock trip that cannot reach or open the chest waits 1, 2, 4 ... 30
    minutes and `restock_needed` waits as long; `flood()` carries on after an `on` block with the same cells and skips
    instead of starting over; where Baritone finds no path (it never walks through flowing water) `flood()` walks or
    swims the last few blocks itself; our schematic placer may stand in water. New test `canal_flood_resume`.
- `/queue move <dx> <dy> <dz>` moves the whole setup (every saved area, saved chest and Litematica placement) by an
  offset, to run a test again somewhere else; `/queue area move <name|all> ...` and `/schem move <n|all> ...` move
  one kind. Positions written into a script as `pos(...)` stay where they are.

## 2.4.4 – clear_area says why blocks are left (2026-11-09)
- `clear_area` returned every block left, so `if clear_area() > 0 then #sel ca end` handed the blocks next to the
  water to Baritone, whose builder will not break them either: on the AFK run it walked back and forth for 15 min.
  It now returns only the blocks it could not get at, and the chat line splits the rest: "415 left: 400 next to
  water or lava (left alone so nothing floods), 15 it could not get at."
- `scripts/water-job.txt` no longer runs `#sel ca` after `clear_area`.

## 2.4.3 – air guard, tools in the hotbar, Baritone giving up (2026-11-09)
- Drowned on the AFK run: `#sel ca` after `clear_area` dug at the blocks next to the water that `clear_area` leaves
  alone on purpose, and Baritone got stuck under water. New always-on air guard (script or not, before fights and
  everything else): with less than half the air left under water it swims up to open water in the same pool, breaks
  the block over the head when closed in (with the best hotbar tool), waits for the air to fill, then swims to dry
  land. The water fill's own dives are left alone.
- A Baritone build (`#sel ca`, `#build`) that pauses itself ("Unable to do it. Pausing, resume to resume") is
  cancelled after 10 s and the script goes on; it used to wait there for good.
- While a script runs, the want-list tools always sit in the hotbar (Baritone only uses tools from the hotbar): once
  a second one that is only in the main inventory is swapped into an empty slot, else over blocks or other things -
  never over food, another wanted tool, the selected slot or a slot `hotbar()` pinned.
- New in-game tests `hotbar_tools` and `air`.

## 2.4.2 – dump() keeps only the wanted tools (2026-11-09)
- `dump()` kept everything that can wear out and all food. Bows, armour and tools from the mobs `defend()` killed,
  spare shovels and rotten flesh piled up, and the hotbar was never emptied: on the AFK run a dump trip carried only
  100–200 items instead of 350–400, so it walked to the dump chest twice as often.
- Now tools and armour stay only as far as the want-list asks for them (the best copies first; with no want-list, the
  best one of each kind). Food stays except rotten flesh, spider eyes, poisonous potatoes, pufferfish and raw chicken.
  The hotbar is emptied too. Buckets and the `keep` rules stay as before.
- New in-game test `dump`.

## 2.4.1 – clear_area carries on instead of starting over (2026-11-09)
- An `on` block (eating, a fight, the bed, the dump chest) used to restart `clear_area` from the first stop of the
  first lane, forgetting what it had given up on: on the AFK run that was 128 restarts in under 5 hours, each walking
  back towards old leftovers and often ending in failed Baritone searches. Now it pauses and carries on at the same
  stop ("Carrying on clearing at stop N of M"); a different selection still starts fresh.
- The 45 s travel timeout only counts while Baritone gets no closer, so a long walk back from the bed is not cut short.
- Breaking: the game's 5-tick pause between two blocks counts down while it turns to the next block (about 13% faster
  breaking in the test: 10.4 → 9.0 ticks per dirt block with a diamond shovel).
- Every 5 minutes of work a line goes into the game log: `[Queue] clear_area progress: broken=… ticks break=… walk=…
  travel=… pick=… resumes=… travelFails=…`; the chat report at the end also says how long it was paused.
- New in-game test `clear_resume`.

## 2.4.0 – housekeeping (2026-11-09)
- The project is now **Manhattan** (github.com/GermanCGArtist/Manhattan). Mod id and jar name stay `baritonequeue`,
  so saved scripts and configs carry over. Shown names: "Manhattan (Baritone Script)" in the mod list, "Manhattan"
  in the controls, "Manhattan script" on the editor.
- `build.bat` / `install.bat` work from the project folder; `install.bat` reads the version from `gradle.properties`.
- The offline language tests live in `src/test` and run with every build (`gradlew langTest`); every script in
  `scripts/` is parse-checked too (`gradlew parseScripts`).
- Docs: this changelog and [DESIGN.md](DESIGN.md) replace the old handoff notes; stale "addon" wording removed.
- No behaviour changes.

## 2.3.8 – restock loop (2026-11-08)
- `restock_needed` ignored the "supply chest is short on X – I'll look again in N min" wait. With no diamond shovel
  and no food in the tool chest, `on restock_needed` walked back to the base every minute for an hour.
- Now items the chest was short on do not count as needed until their wait is up (5, 10, 20, then every 30 min).
  A running script's `restock()` keeps those waits; only a hand-typed `/survival restock now` clears them. A tool
  that newly wears out still clears its own wait.

## 2.3.7 – stuck at the surface
- `fill_water` refuses dive spots under a bubble column (it bobbed there forever).
- Sinking first centres over the hole, switches to UNDER early, and places on the way down; 40 ticks without
  getting deeper aborts the dive.

## 2.3.1 – 2.3.6 – fill and survival fixes (2026-11-08)
- Long Baritone searches while filling: allowBreak only for spots that need digging, `GoalNear` instead of
  `GoalBlock`, and a 15 s no-progress check (retry once with digging, then mark the spot bad).
- No more walking in circles: it turns before walking when the target is within 2 blocks, only uses stands from
  which the cell can actually be clicked (`Placer.placeableFrom`), and gives targets strikes.
- Eating no longer happens from the off hand while the main hand holds a block (it placed dirt while eating).
- `on` blocks nest by order: a block written higher up interrupts the ones below it (a fight interrupts eating,
  sleeping and restocking).
- Sleep walks to a bed in an unloaded chunk instead of giving up; `option("survival.bedLead", s)` adds slack.
- `hotbar(slot, item)` keeps an item in a hotbar slot (food in slot 9).
- Safe areas: `protect(name, a, b)`; Baritone may not break or place inside, re-forced every tick, so
  `set("allowBreak", true)` in the script cannot override it near the base.
- `protect()` and other game-changing functions run on the game thread (fixed the "RenderSystem called from wrong
  thread" crash).

## 2.3.0 – survival decided by the script (tested)
- `defend()`, getters `mobs`, `mobs_near(r)`, `restock_needed`, `bed_time`; `eat()` eats until full; `sleep()`
  leaves early enough to reach the bed by dusk.
- An `on` block fires again if its condition is still true a minute after it ended.
- Want-list and tool wear from the script: `want("diamond_pickaxe", 1)`, `set("itemSaverThreshold", 50)`,
  `option("survival.returnChest", pos(...))`.

## 2.2.0 – clear_area
- `clear_area()`: its own area-clearing executor (Baritone only travels). Top-down passes 3 layers thick, lanes 6
  apart, a stop every 3 blocks, instant blocks one per tick, drops picked up on the way, a time report at the end.
  Returns what it could not clear (use `#sel ca` for the rest).

## 2.1.0 – 2.1.2 – dive mode (tested)
- `fill_water` plans over the whole selection and dives where the shore cannot reach: sink, place under water,
  rise through an open column (or break the block above the head). Hover dives where there is no floor.
- `fill_water(block, chest[, per_trip])` fetches more blocks by itself and keeps going round after round while
  anything gets filled. Returns the number of wet cells left.
- `put()` into a full chest only warns; `dump()` that fits nothing stops the script.

## 2.0.0 – 2.0.2 – the script language (2026-11-07)
- SurvivalKit, BuildTools and LoadChest merged into this mod; their jars are not installed any more.
- A real language: `let`, `if/elif/else`, `while`, `for`, `repeat`, `loop`, functions, `try/catch`, `wait until`,
  `on <condition> … end`, `#` Baritone lines and `/` chat lines with `{…}` interpolation.
- Editor: Tab completion like `/setblock`, Pick block for positions, Test button, syntax colours.
- Water fill rewritten bottom-up: seagrass, kelp and bubble columns count as water, a cell is only filled when its
  column below is dry.
- "Script only": no helper acts on its own; `enable(...)` / `option(...)` switch one on.
- Old scripts are converted once on load (`Migrate`).

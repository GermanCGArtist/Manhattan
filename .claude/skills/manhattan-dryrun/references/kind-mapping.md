# Script / K sheet → project (.mproj) for a dry run

The dry run runs a **project**: `tasks` (one per job step) over named `places.areas` boxes, plus the chest
places and `survival` settings. Midtown scripts and Capture (K) sheets are turned into one with these rules, every
time the same way. Keep the result small and readable: one task per script step, not per phase.

## Project skeleton

```json
{
  "version": 1, "id": "<script name, a-z0-9_>", "name": "<script name> (dry run)", "world": "<world>",
  "chunkSize": 16, "chunkSizeY": 16,
  "places": {
    "bed": [x, y, z], "bedPool": [[x, y, z], ...], "extraBeds": [],
    "supplyAreas": [[x0, y0, z0, x1, y1, z1]], "extraToolChests": [],
    "returnChest": [x, y, z], "extraReturnChests": [], "returnAreas": [],
    "dumpChest": [x, y, z], "extraDumpChests": [], "dumpAreas": [],
    "scaffoldAreas": [], "extraScaffoldChests": [], "materialChests": [], "materialAreas": [],
    "protectedAreas": {}, "areas": {"<area>": [[x0, y0, z0, x1, y1, z1], ...]}, "areaRoles": {"<area>": "dig"}
  },
  "survival": {"want": {"diamond_pickaxe": 2, "food": 32}, "keep": {"dirt": 128}, "restockEnabled": true,
               "dumpEnabled": true, "eatEnabled": true, "defendEnabled": true, "respawn": true,
               "resumeAfterDeath": true, "reconnect": true},
  "tasks": [ ... ]
}
```

A task: `{"id": "<step>_<n>", "label": "...", "kind": "<KIND>", "areaName": "<area>", "enabled": true,
"expand": 0, "waitForPrevious": true, "overrides": {"allowBreak": true, "allowPlace": true},
"partialPolicy": "WARN_CONTINUE", "errorPolicy": "STOP"}`. Steps that may run side by side get
`"waitForPrevious": false`.

## Script lines → tasks

| Script | Task kind | Simulated | Notes |
|---|---|---|---|
| `area("a")` / `area_box("a", p1, p2)` / `#sel` … then `clear_area(...)` | `CLEAR_AREA` | yes | `layers` → task `layers`; `"seal"` → `overrides.allowPlace: true` |
| `clear_trees([chest])` | `CLEAR_TREES` | yes | the chest becomes a `dumpChest` / `dumpAreas` entry |
| `fill_water(block [, chest [, per_trip]])` | `FILL_WATER` | yes | block → `survival.keep[block]` = per_trip (default 512); chest → `materialChests` |
| `mine("block", ...)` with a selection | `MINE` | yes | names → task `mineBlocks: [...]` (required: without names every section fails) |
| `drain()` | `DRAIN` | yes | needs filler blocks (`scaffoldChest` / `scaffoldAreas`); they are dug out again |
| `flood()` | `FLOOD` | yes | needs `water_bucket`s in a tool or supply chest (two a bot), and filler blocks for open sides |
| `schem_build(...)` | `SCHEM_BUILD` | yes, if the project carries the schematic | `placement`: the placement name; mode → `schemMode` (`add`, `fix`, `exact`); chests → `materialChests`. Add the file to `embeddedSchematics`: `{"name", "origin": [x,y,z], "rotation", "mirror", "enabled": true, "filePath"}` (`dryrun.py` packs it) |
| `project({...operations...})` (JavaScript jobs) | each operation's `kind` | as above | `minY`/`maxY` clip the area's boxes; `preserve` → task `preserve` |
| `job "name"` blocks | one task per action inside | | the job name goes into the task `label` |
| `want(item, n)`, `keep(item, n)` | `survival.want` / `survival.keep` | | |
| `take_upto(chest, item, n)`, `restock()` from a chest | chest → `supplyAreas` (a 1-block box) | | |
| `dump(chest)` | `dumpChest` (+ `extraDumpChests`) | | |
| `survival.bed` / `option("survival.bed", p)` | `bed`, `bedPool` | | |
| `option("survival.supply", chest)` | `supplyAreas` (a 1-block box) | | |
| `option("survival.returnChest", chest)` | `returnChest` | | |
| `protect("name", p1, p2)` | `protectedAreas["name"]` | | the bots never break or place there |
| `set("allowBreak"/"allowPlace", v)` | every task's `overrides` | | |
| `set("itemSaver", ...)`, `want`, `hotbar` | `survival.itemSaver`, `itemSaverThreshold`, `want`, `hotbar` | | |
| `on food < n` / `on mobs > 0` handlers | `survival.eatFoodBelow`, `defendEnabled` | | the Rust bots eat and defend on their own |

Not simulated at all (list them under "not simulated" with the script line): `goto`, waits on time or
redstone, trading, crafting, `say`/chat, branching on world state (`if count_blocks(...)`), loops whose count
depends on the world. Assume they behave and say so.

## Areas

* `area_box("a", p1, p2)` and K-sheet areas carry their coordinates: use them.
* `area("a")` alone needs the saved area: ask the user for the coordinates or the Minecraft profile folder and
  look for the name in its `config/` files. Never guess coordinates.
* Several boxes of one name → several entries in `places.areas["a"]`.

## script-map.json

For every task and every not-simulated line, record where it came from, so the report can name lines to change:

```json
{"script": "F:/.../scripts/canal.txt",
 "tasks": {"dig_1": {"line": 12, "text": "clear_area(3)"}},
 "not_simulated": [{"line": 4, "text": "goto(pos(1,2,3))", "why": "travel is not simulated"}]}
```

For a K sheet use `"script": "K sheet"` and the sheet's row numbers.

# The workspace

Press **J** in game to open the workspace, and **J** again to close it. It opens on the page you used last.
On macOS, use Cmd wherever this page says Ctrl.

When it is closed, the game is full size with normal mouse look. While a script runs, a small pill at the top of the
screen shows the step and the progress, and errors pop up as toasts for 8 seconds.

## The pages

The menu on the left switches pages; so do **Ctrl+Shift+P** and `/queue ui jobs|monitor|edit|close`.

| page | what it is for |
|---|---|
| **Jobs** | your jobs in folders; the chosen job's sections, steps, base and bots |
| **Fleet** | the server's queue, the bots, and what this client does in the fleet |
| **Monitor** | watching a run: the game, steps, health and tools, map, problems, the log, Pause and Stop |
| **Quick tasks** (G) | ready-made tasks such as villager trading or crafting, with the chests they use |
| **Places** (K) | chests, beds, areas, schematics and roads; finding an item; the capture sheet |
| **Scripts** | the script editor with the live game beside it |
| **Settings** | size, colours, bot messages and what is drawn in the world |

**Files** opens Liskov's file window (F8).

### Jobs

- **Folders**: drag jobs onto a folder to move them, right-click a folder to rename, colour or archive it. **Run
  order** is a list of jobs this computer runs one after another.
- **New job**: choose what to do (dig, mine, fill water, clear trees, build, drain or flood), choose where, check it.
  Large areas are cut into sections, so several bots can work at once and a failed part can be repeated alone.
- **Steps**: click one to change it. **More** moves, skips or retries it. **Add step** adds one, also from the
  Vitruvius scene (F6); you can drag schematics from there onto the steps. When the scene changes later, **Update changed** above the
  steps takes over the new state.
- **Base and survival**: beds, chests, protected areas, eating, sleeping and fighting. Save them as a **base camp** to
  use them in other jobs.
- While a job runs on this computer, other jobs can be looked at but not changed. Opening one stops the running job.

### Quick tasks

Choose a task, set its containers under **Containers and places** and press Start. Pin the ones you use often.

### The keyboard and the live game

Click the game on Monitor or Scripts to give it the keyboard and mouse: you can move, chat, and use chests and
inventories inside it.

- While a Minecraft screen (chat, inventory, chest) is open there, typing, `Enter`, `Esc` and clicks go to Minecraft.
- **Esc** in the game gives the keyboard back to the panels.
- **Esc** in the panels goes one step back: completion list, palette, text field, page, then it closes the workspace.
- **J** closes the workspace, unless you are typing.

## The editor

| key / button | |
|---|---|
| **Run** / `Ctrl+Enter` / `F5` | runs the script of this tab |
| `Ctrl+S` | saves the active script to disk immediately |
| **Test** | checks the script and the world without running it ([what it checks](SCRIPTING.md#checking-a-script)) |
| **Stop** / **Skip** | ends the script / ends only the action that runs now |
| **Pick block** | aim at a block and press J: its position goes into the script |
| `Tab` / `Enter` | takes the completion (shown as grey ghost text and a list) |
| `Up` / `Down` / `PgUp` / `PgDn` / `Esc` | moves through / closes the completion list |
| `Ctrl+Space` | lists every completion |
| `Ctrl+/` | comments or uncomments the selected lines |
| `Ctrl+P` | Liskov unified command palette (all installed suite mods, themes, explorer, Manhattan quick actions) |
| `Ctrl+Shift+P` | Manhattan workspace palette: run, test, skip, stop, pages, UI scale (100/125/150%), Pick block, open a script tab, go to a chest or spot |
| `F8` | open / toggle Liskov File Explorer |

**Tabs**: `main` is the script saved in the mod's config; every `<game folder>/scripts/*.txt` is a tab too. The job
memory ([jobs](SCRIPTING.md#jobs-resumable-phases)) is kept per tab.

Problems are marked 400 ms after you stop typing: a squiggle under the line, with the message.

## The capture sheet

On the **Places** page (K), tab **Capture sheet**.

Capture collects chests, beds and areas into a **sheet**: plain script you can paste into a script, or hand to an LLM
to write the script around it.

* **Role**: dump, supply / tools, return chest, material chest, scaffolding chest, bed, mine area, fill area,
  building block area, safe area, other spot, other area, schematic (Litematica). **Name** is optional (other spot and
  other area use it as their name; an area with a name you used before gets one more box).
* **Fetch looked-at** takes the block you looked at when you opened the workspace.
* **Aim in world (J)** closes the workspace: look at a block and press J. With **Rapid: on** every press adds a line and
  you stay in the world (chest after chest). K brings the page back, and so does J while looking at the sky.
* Areas take two corners (Fetch or J, twice). The box being made is outlined while you aim. **Use selection** takes
  the current selection instead.
* **Schematic**: pick a Litematica placement, then Fetch. It adds `let canal = "canal"`, so the script can say
  `schem_build(canal)`. **Import saved** adds the chests and areas saved with `/queue chest set` and `/queue area save`,
  and every Litematica placement the sheet does not have yet.
* **Copy** puts the sheet on the clipboard. **Copy full context** adds what an LLM needs: the world, where you stand,
  the inventory, the want-list, what each area holds (air, water cells, the most common blocks), lines that look
  wrong (a "chest" that is now air), the Litematica placements and the list of built-in functions.
* **Show in world** marks the captured places (flames when the block is no longer a chest or bed) and the areas.
* **Set**: several sheets per world (main base, outpost ...): type a name, **Open set**.

The sheet is a file per world and set: `<game folder>/manhattan-context/<world>_<set>.txt`, with the full context next
to it as `<world>_<set>.context.txt`, so an LLM with file access can read it directly. `/queue capture dir <folder>`
puts them somewhere else (`/queue capture dir default` switches back). Edits on the page are saved to the file, and
when the file changes outside, the page shows the new text.

A sheet looks like this. `//` in front of a line switches it off:

```
// --- places
let dump_chest = pos(1787, 74, -837)   // dump: dump() puts the inventory in here; chest; holds: 640 cobblestone
let dirt_chest = pos(1794, 74, -840)   // material: blocks for fill_water / building; chest; holds: 1728 dirt
let bed = pos(1791, 74, -839)   // bed: sleep() uses it; red_bed

// --- areas
area_box("mine_1", pos(1700, 60, -900), pos(1720, 74, -880))   // mine: clear_area() mines it out; 21x15x21 = 6615 blocks
// area_box("fill_1", pos(1730, 50, -900), pos(1750, 62, -880))   // fill: switched off
protect("protect_1", pos(1779, 68, -844), pos(1797, 80, -832))   // safe: never broken or built in

// --- schematics
let canal = "canal"   // schematic: Litematica placement at 1750 64 -850, 2 regions; schem_build(canal) builds it
```

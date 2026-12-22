# Dry run: <job name> with <N> bots — <GO | PARTIAL GO | NO-GO>

<One or two sentences: what was tested and the verdict's main reason, in plain words.>

| | |
|---|---|
| Job | `<job file>` (<n> tasks, <m> simulated) |
| World | `<world path>` (Minecraft <version>, <difficulty>, keepInventory <on/off>) |
| Bots | <N>, starting with <nothing / armour only / full kit> at <x y z> |
| Result | <cleared> of <start> done, <left> left, in <minutes> min (<rate>/min) |
| Finish | <done / projected another ~<m> min at the current rate> |
| Deaths | <n> (<causes>) |
| Engine | <path> built <date>, repo <commit> |

## Why <go / no-go>

- <verdict reasons, most important first; each with the number that shows it>

## Change before the real run

<Numbered list. Each item: what to change, where (script file:line from script-map.json, or task id /
coordinates), and what the run showed. Only things the run's data supports.>

1. **<script.txt:12>** `clear_area(3)` → <change>: <evidence>.

## Setup to prepare

<From setup.xlsx "Chest stock" and "Prep work": what to put in which chest, prep work by hand.>

| Chest / item | Needed | There now | Short |
|---|---|---|---|

## Problem spots

<Coordinates where bots stalled, died or left blocks, grouped; one line each with what happened (from the Haiku log
digests).>

## Not simulated

<Tasks or script lines the dry run could not run, and what the user should check by hand.>

## Bot count

<Compare with earlier runs of this job (facts.json "runs"); the recommendation when there are 2+ runs, otherwise
which count to try next and why.>

Files: `report.md`, `setup.xlsx`, `facts.json`, logs in `<run dir>`.

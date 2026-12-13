# Manhattan validation log

## 2026-12-13 · Baseline qualification

Clean streak 0/2. Final optimized streak 0/2. No qualifying runs yet.

Manhattan checkpoint `a75a7d6` includes the ten existing source, documentation and test changes.
Deming branch starts at `28f31dacd75886e9b4b469811b58aeac5d16174c`.
GitHub returned no registered self-hosted runners for Manhattan. Execution is local.

| Batch | Fixed | Fresh | Batch seed | Status |
| --- | ---: | ---: | --- | --- |
| validation-001 | 3076 | 308 | 3205265981131695430 | Generated, pending smoke gate |

Run `python tests/suite/generate.py --batch-seed 3205265981131695430` to recreate the first batch.
Use `--validation` instead for a fresh batch. Run with `python tests/suite/run.py -j 32 --no-retry`.
Each archived case carries its parameters and seed. Fresh cases also carry the batch seed.

Only complete first-attempt passes count. A failed instance, infrastructure fault, missing result
or intervening fix resets the streak. Targeted debugging runs never qualify. Preserve evidence
and document the cause and fix for each failure before closure. Compare performance on fixed cases.
Final qualification also requires both 1,728,000-tick endurance scenarios in each run, within
the same combined 32-instance limit.

## Smoke gate · 746df99

The build and offline tests passed. Luna started 32 families at concurrency 20
with 66.3 GiB available before launch. The smoke run cannot count toward validation.

### mine_ores/2c1c6ecfa1 · investigation

All six ore blocks were mined but the inventory contained five coal. The client
log at 23:10:15 shows exact and nearby paths to (102, -60, 95) both failed.
The last drop was below the west edge, five blocks below the top. The access
pillar provided no safe route back down. Added a four-step stone staircase
on the north face outside the selection. The original access pillar, ore positions,
mining permissions and six-coal assertion remain unchanged. Replaying the same
seed changed only the 91 mining fixtures. In-game verification pending.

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

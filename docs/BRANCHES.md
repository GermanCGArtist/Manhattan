# Branches

State of the remote branches on **2026-12-31**. "Ahead" is the number of commits a branch has that `main` does not;
"behind" is the number of `main` commits it lacked on that day.

`main` is the default branch and the only one that is released. Releases are the tags `v*`.

## Branches with work that is not in `main`

| Branch | Ahead / behind | Last commit | What is on it |
|---|---|---|---|
| `fix/s1-day726` | 11 / 0 | 2026-12-31 | In progress: the S1 jobs on the Day 726 world |
| `feat/schematic-build` | 61 / 56 | 2026-12-31 | In progress: schematic builds in the Rust Engine |
| `tests/move-to-testing-repo` | 1 / 268 | 2026-12-26 | Pull request 8: moves the tests, harnesses and test docs to the private Manhattan-Testing repository. Conflicts with everything that changed a test since |
| `codex/manhattan-rust` | 2 / 592 | 2026-12-19 | Suite parity work, and a spectator stream to a viewer (`viewer-protocol` crate). Conflicts with today's Engine |
| `claude/project-thread-w3uaju` | 9 / 653 | 2026-12-12 | Pull request 1: the MCP bridge reads the fleet through the client |
| `westside` | 4 / 688 | 2026-12-04 | Villager trading: several items and offers at once, indexed return chests, two fixes. Compare with `dev.westside` first |
| `suite/10k-fixes` | 3 / 698 | 2026-11-30 | Java client: plugs a corner under a low ceiling, places against a face seen through a slit; reports a crashed game as a crash |
| `test` | 1 / 867 | 2026-11-12 | An early test guide, superseded by `docs/TESTING.md` and `docs/TEST_SUITE.md` |

## Branches already contained in `main`

They have no commits of their own. 35 older ones were deleted on 2026-12-27.

| Branch | Last commit | Note |
|---|---|---|
| `fix/s1-day723` | 2026-12-30 |  |
| `feat/water-fill` | 2026-12-29 |  |
| `feat/strip-mine` | 2026-12-28 |  |
| `sim/dryrun` | 2026-12-21 | The first dry-run harness; the `manhattan-dryrun` skill runs from `main` now |

## Check again

    git fetch origin
    git branch -r --no-merged origin/main     # still has work of its own
    git branch -r --merged origin/main        # contained in main

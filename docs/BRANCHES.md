# Branches

State of the remote branches on **2026-12-21**, compared with `main` (3.1.1, commit `f340a3a`). "Ahead" is the number of
commits the branch has that `main` does not; "behind" is the number of `main` commits it lacks. A branch that is only
behind is already contained in `main`.

`main` is the default branch and the only one that is released. Tags: `v3.0.0`, `v3.1.0`, `v3.1.1` (and earlier).

## Branches with work that is not in `main`

| Branch | Ahead / behind | Last commit | What is on it |
|---|---|---|---|
| `sim/dryrun` | 16 / 0 | 2026-12-20 | Dry-run harness for real jobs (`tests/suite/dryrun.py`, `job_census.py`, `mca.py`, a `manhattan-dryrun` skill); engine fixes: path search steers around spots where the bot died and no longer drops three or more blocks into water; bots set their respawn point at a base bed, never break a bed and sleep through the night; the real-job bridge gains a no-kit option and clear-trees and fill-water tasks. Based on the current `main`, so it can be merged without a rebase |
| `codex/manhattan-rust` | 2 / 146 | 2026-12-19 | "Implement full 32-family suite capabilities and parity fixes in Rust worker" and "Stream on-demand spectator snapshots and block changes to the Manhattan viewer" (adds a `viewer-protocol` crate). Far behind `main`; check which of its changes `main` already has before merging |
| `claude/project-thread-w3uaju` | 9 / 207 | 2026-12-12 | The MCP bridge reading the fleet through the client (status, failure records grouped by signature), plus merge commits of `main` up to 2.37.4. Old base; the MCP changes would need to be rebased |
| `westside` | 4 / 242 | 2026-12-04 | Villager trading: multi-item and simultaneous multi-offer trading, indexed return chests, fixes for an infinite loop and for inventory overflow. `main` has its own `dev.westside` package with `westsideTest`, so compare before merging |
| `test` | 1 / 421 | 2026-11-12 | "Add test execution guide and 40-test inventory". Superseded by `docs/TESTING.md` and `docs/TEST_SUITE.md` |

## Branches already contained in `main`

These have no commits of their own. They can be deleted without losing work if you want a shorter branch list.

| Branch | Behind | Last commit | Note |
|---|---|---|---|
| `suite/rust-server` | 36 | 2026-12-20 | Merged as 3.1.0: the 3.0 rewrite and the Rust engine |
| `codex/manhattan-stability-performance` | 116 | 2026-12-18 | Merged as 3.1.1 |
| `claude/realjob-trench` | 116 | 2026-12-18 | Same commit as `codex/manhattan-stability-performance` |
| `codex/manhattan-3-rewrite` | 149 | 2026-12-13 | Merged as part of the 3.0 rewrite (3.1.0) |
| `claude/fill-pocket-field` | 215 | 2026-12-12 | Contained in `main` |
| `claude/fill-narrow-holes` | 217 | 2026-12-11 | Contained in `main` |
| `fix/fill-logistics` | 219 | 2026-12-09 | Contained in `main` |
| `test-suite` | 258 | 2026-11-29 | Contained in `main` |
| `redesign/projects-and-midtown` | 349 | 2026-11-19 | Contained in `main` |
| `cross-platform-ui` | 374 | 2026-11-15 | Contained in `main` |
| `midtown-impl` | 396 | 2026-11-14 | Contained in `main` |
| `midtown-roadmap` | 407 | 2026-11-13 | Contained in `main` |
| `ui-docked` | 427 | 2026-11-12 | Contained in `main` |
| `claude/schem-builder-2d33ff` | 438 | 2026-11-11 | Contained in `main` |

## Notes

- The Rust workspace is on `main` since 3.1.0. Older notes that say it lives on a "codex branch" refer to
  `codex/manhattan-rust`, which is now an offshoot, not the home of the engine.
- Pull requests cannot be listed from the sandbox that produced this page, so open PRs are not covered here.
- Re-run the comparison with
  `gh api repos/GermanCGArtist/manhattan/compare/main...<branch> --jq '"\(.status) ahead=\(.ahead_by) behind=\(.behind_by)"'`
  (replace `/` in the branch name with `%2F`).

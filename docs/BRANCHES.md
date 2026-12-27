# Branches

State of the remote branches on **2026-12-27**, after the housekeeping branch `housekeeping/2026-12-27` (based on 3.4.0).
"Ahead" is the number of commits a branch has that `main` does not; "behind" is the number of `main` commits it lacked on
that day.

`main` is the default branch and the only one that is released. Releases are the tags `v*`.

## Branches with work that is not in `main`

| Branch | Ahead / behind | Last commit | What is on it |
|---|---|---|---|
| `tests/move-to-testing-repo` | 1 / 101 | 2026-12-26 | Pull request 8: moves the tests, harnesses and test docs to the private Manhattan-Testing repository. Conflicts with everything that changed a test since |
| `codex/manhattan-rust` | 2 / 425 | 2026-12-19 | Suite parity work, and a spectator stream to a viewer (`viewer-protocol` crate). Conflicts with today's Engine in 9 files |
| `claude/project-thread-w3uaju` | 9 / 486 | 2026-12-12 | Pull request 1: the MCP bridge reads the fleet through the client. Two small conflicts |
| `westside` | 4 / 521 | 2026-12-04 | Villager trading: several items and offers at once, indexed return chests, two fixes. Compare with `dev.westside` first |
| `suite/10k-fixes` | 3 / 531 | 2026-11-30 | Java client: plugs a corner under a low ceiling, places against a face seen through a slit; reports a crashed game as a crash |
| `test` | 1 / 700 | 2026-11-12 | An early test guide, superseded by `docs/TESTING.md` and `docs/TEST_SUITE.md` |

## Branches already contained in `main`

They have no commits of their own and can be deleted without losing work.

| Branch | Last commit | Note |
|---|---|---|
| `release/3.4.0` | 2026-12-27 | |
| `fix/s1-digs` | 2026-12-27 | |
| `fix/covered-chests` | 2026-12-26 | |
| `feat/tunnel-mode` | 2026-12-26 | |
| `feat/bot-chunk-distances` | 2026-12-26 | |
| `merge/reliability-speed-512` | 2026-12-24 | |
| `speed/512` | 2026-12-24 | |
| `feat/bot-performance` | 2026-12-24 | |
| `reliability/512` | 2026-12-23 | |
| `merge/logins-experiments` | 2026-12-22 | |
| `feat/bot-login` | 2026-12-22 | |
| `suite/experiments` | 2026-12-22 | |
| `suite/rust-merged` | 2026-12-22 | |
| `docs/audit-2026-12` | 2026-12-22 | |
| `suite/dryrun-kinds` | 2026-12-22 | |
| `release/3.2.0` | 2026-12-22 | |
| `fix/flood-protected` | 2026-12-22 | |
| `ui/cleanup` | 2026-12-22 | |
| `claude/suite-integration` | 2026-12-22 | |
| `suite/rust-server` | 2026-12-21 | |
| `feat/port-old-jar-to-rust` | 2026-12-21 | |
| `sim/dryrun` | 2026-12-21 | Keep: the `manhattan-dryrun` skill works from it |
| `claude/realjob-trench` | 2026-12-18 | |
| `codex/manhattan-stability-performance` | 2026-12-18 | |
| `codex/manhattan-3-rewrite` | 2026-12-13 | |
| `claude/fill-pocket-field` | 2026-12-12 | |
| `claude/fill-narrow-holes` | 2026-12-11 | |
| `fix/fill-logistics` | 2026-12-09 | |
| `test-suite` | 2026-11-29 | |
| `redesign/projects-and-midtown` | 2026-11-19 | |
| `cross-platform-ui` | 2026-11-15 | |
| `midtown-impl` | 2026-11-14 | |
| `midtown-roadmap` | 2026-11-13 | |
| `ui-docked` | 2026-11-12 | |
| `claude/schem-builder-2d33ff` | 2026-11-11 | |

## Check again

    git fetch origin
    git branch -r --no-merged origin/main     # still has work of its own
    git branch -r --merged origin/main        # contained in main

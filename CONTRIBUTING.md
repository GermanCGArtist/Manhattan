# Contributing

Manhattan is mainly a personal tool, but changes are welcome. This page is the short path from a clone to a checked change.

## Set up

- JDK 25 (`build.bat` uses a portable JDK in `tools/jdk-25*` if present, otherwise `JAVA_HOME`).
- A recent stable Rust toolchain for `rust/`.
- [Liskov](https://github.com/GermanCGArtist/Liskov) published to Maven Local. The CI workflow builds the pinned commit
  (see `.github/workflows/build.yml`); run `./gradlew build` once online to fill the caches.
- Python 3.9+ for the test harnesses (standard library only).
- Node.js for `mcp/`.

## Check a change

| You changed | Run |
|---|---|
| Java client, language, Midtown, Harlem | `./gradlew check` (or `build.bat`); a single area, e.g. `./gradlew langTest midtownTest` |
| Shared code or fleet server | `./gradlew :common:workTest :fleet-server:fleetTest` |
| JavaScript worker | `./gradlew :scriptCompilerTest :client:javascript:engineTest` |
| Rust | `cargo test --locked --manifest-path rust/Cargo.toml --workspace` |
| MCP bridge | `node mcp/test.mjs` |
| Test generator or runner | `cd tests/suite && python -m unittest` |
| Behaviour in the game | `tests\ingame\run.bat <test names>` on Windows, or a Deming spec; see [docs/TESTING.md](docs/TESTING.md) |

CI runs `./gradlew build` on Windows and Linux, on macOS in a workflow of its own (GitHub often has no runner for it), and the Rust tests on
Windows and Linux. It does not run the in-game tests or the server suite.

## Conventions

- Document user-visible changes in `docs/CHANGELOG.md` (newest first) and say plainly whether the change was tested
  in game or only offline.
- The Fleet wire contract exists twice (`common/.../FleetWire.java` and `rust/core/src/fleet.rs`). Change both together
  and bump the protocol version if the format changes.
- Add a regression case for each fixed gameplay bug: a generated-suite family parameter, a Deming scenario or an in-game
  test. See [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md) for bugs that still lack one.
- Do not commit machine-specific paths. Use environment variables such as `APPDATA`.
- Keep documentation in English and in UTF-8.

## Where things are

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the map of the repository and [docs/BRANCHES.md](docs/BRANCHES.md)
for what lives on which branch.

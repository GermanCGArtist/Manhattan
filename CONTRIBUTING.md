# Contributing

Manhattan is mainly a personal tool, but changes are welcome. This page is the short path from a clone to a checked change.

## Set up

- JDK 25 (`build.bat` uses a portable JDK in `tools/jdk-25*` if present, otherwise `JAVA_HOME`).
- A recent stable Rust toolchain for `rust/`.
- [Liskov](https://github.com/GermanCGArtist/Liskov) published to Maven Local. The CI workflow builds the pinned commit
  (see `.github/workflows/build.yml`); run `./gradlew build` once online to fill the caches.
- The tests: a checkout of the private [Manhattan-Testing](https://github.com/GermanCGArtist/Manhattan-Testing) repository
  beside this one, named `manhattan-testing` (or `MANHATTAN_TESTING=<folder>`). Without it `./gradlew build` only builds the mods.
- Python 3.9+ for the test harnesses (standard library only).
- Node.js for `mcp/`.

## Check a change

| You changed | Run |
|---|---|
| Java client, language, Midtown, Harlem | `./gradlew check` (or `build.bat`); a single area, e.g. `./gradlew langTest midtownTest` |
| Shared code or fleet server | `./gradlew :common:workTest :fleet-server:fleetTest` |
| JavaScript worker | `./gradlew :scriptCompilerTest :client:javascript:engineTest` |
| Rust | `cargo test --locked --manifest-path rust/Cargo.toml --workspace` |
| MCP bridge | `node ../manhattan-testing/mcp/test.mjs` |
| Test generator or runner | `cd ../manhattan-testing/tests/suite && python -m unittest` |
| Behaviour in the game | `..\manhattan-testing\tests\ingame\run.bat <test names>` on Windows, or a Deming spec; see [docs/TESTING.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md) |

CI here runs `./gradlew build` on Windows, Linux and macOS, which builds but does not test: the tests are not public. The
Manhattan-Testing repository runs the offline Java checks and the Rust tests against this one every night and on its own pushes.

## Conventions

- Document user-visible changes in `docs/CHANGELOG.md` (newest first) and say plainly whether the change was tested
  in game or only offline.
- The Fleet wire contract exists twice (`common/.../FleetWire.java` and `rust/core/src/fleet.rs`). Change both together
  and bump the protocol version if the format changes.
- Add a regression case for each fixed gameplay bug: a generated-suite family parameter, a Deming scenario or an in-game
  test. See [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md) for bugs that still lack one.
- Do not commit machine-specific paths. `install.bat` still contains some; do not copy that.
- Keep documentation in English and in UTF-8.

## Where things are

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the map of the repository and [docs/BRANCHES.md](docs/BRANCHES.md)
for what lives on which branch.

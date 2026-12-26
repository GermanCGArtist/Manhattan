# Manhattan

> **Version 3.3.0.** Start with the [Jobs, Fleet, protection and JavaScript guide](docs/MANHATTAN3.md), the [architecture overview](docs/ARCHITECTURE.md) and the [known issues](docs/KNOWN_ISSUES.md).

A script language and project automation suite for Minecraft 26.3 (Fabric client mod, mod id `manhattan`), built on [Liskov](https://github.com/GermanCGArtist/Liskov).

Everything the bot does is one script: variables, `if`/`while`/`for`, functions, `try`/`catch`, resumable `job`
phases, and `on <condition> ... end` blocks that interrupt the main script to fight, eat, sleep or restock. Movement
uses Manhattan's own path engine, **Midtown**.

Built-in jobs: filling water bottom-up (`fill_water`), digging out areas (`clear_area`), clearing trees, flooding and
draining, Litematica schematics (`schem_build`), chest trips backed by a per-world chest index, safe areas, and the
survival helpers (`defend`, `eat`, `sleep`, `restock`). Big areas are worked chunk by chunk, and a stopped script
carries on where it left off.

```
let dirt_chest = pos(1794, 74, -840)
option("survival.bed", pos(1791, 74, -839))

on mobs > 0 do defend() end
on bed_time do sleep() end

job "fill"
  area("pond")
  fill_water("dirt", dirt_chest)
end

job "dig"
  area("pond")
  clear_area()
end
```

Press **J** in game to open the workspace (jobs, fleet, live monitor, scripts), **G** for quick
tasks, **K** for places.

## Documentation

| | |
|---|---|
| [Getting started](docs/GETTING_STARTED.md) | install, first script, a first real job |
| [The language](docs/SCRIPTING.md) | syntax, `on` blocks, jobs, the old `#` lines |
| [Functions](docs/FUNCTIONS.md) | every built-in function and getter |
| [Guides](docs/GUIDES.md) | AFK scripts, chest index, water, digging, trees, schematics, chunked runs, safe areas |
| [Fleets](docs/FLEET.md) | several bots sharing one job through manhattan-fleet-server |
| [Workspace](docs/WORKSPACE.md) | editor, Monitor, Capture |
| [Chat commands](docs/COMMANDS.md) | `/queue`, `/schem`, `/survival`, `/buildtools`, `/loadchest` |
| [Options](docs/OPTIONS.md) | `option()`, `set()`, config files |
| [Troubleshooting](docs/TROUBLESHOOTING.md) | symptoms, causes, fixes |
| [Changelog](docs/CHANGELOG.md) | changes per version |
| [Known issues](docs/KNOWN_ISSUES.md) | open bugs, unverified areas, missing features, doc and setup defects |

For developers: [architecture overview](docs/ARCHITECTURE.md), [the Rust workspace](docs/RUST.md), [branches](docs/BRANCHES.md), [contributing](CONTRIBUTING.md), [how the code is built](docs/DESIGN.md), [testing](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md),
[Heavymatica API](docs/HEAVYMATICA_API.md), [Midtown roadmap](docs/MIDTOWN_ROADMAP.md),
[Deming benchmarks](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/DEMING_BENCHMARKS.md).

Example scripts are in [scripts/](scripts/), for example [water-job.txt](scripts/water-job.txt) (fill an area's
water bottom-up, then mine two areas).

## Requirements

- **Minecraft:** `26.3`
- **Fabric Loader:** `0.20.1+` and **Fabric API**
- **Java:** `25`
- **[Liskov](https://github.com/GermanCGArtist/Liskov):** `0.4.4+mc26.3` (shared ImGui UI host, Drives filesystem, Command Palette, and server sync)
- **Optional:** Litematica (for schematics) and [Manhattan Fleet Server](https://github.com/GermanCGArtist/manhattan-fleet-server) (for multi-bot fleets). Baritone is not needed.

## Related Suite Mods

- **[Liskov](https://github.com/GermanCGArtist/Liskov)** — Shared UI host (`Ctrl+P` Command Palette, `F8` File Explorer), Drives filesystem, `.liskov-vcs/` version control, and `liskov:sync`
- **[Manhattan Fleet Server](https://github.com/GermanCGArtist/manhattan-fleet-server)** — Server-side multi-bot fleet coordinator
- **[Vitruvius](https://github.com/GermanCGArtist/Vitruvius)** — Blender-style 3D schematic scene editor (`F6`)
- **Neurath** — Transit network diagram, JourneyMap vector overlay, and Spectate mode (`N` / `V`)

## Building

Needs JDK 25. `build.bat` (Windows) or `./build.sh` (Linux/macOS) builds `build/libs/manhattan-<version>.jar`
and, with a checkout of the test repository beside this one, runs the offline tests (language, script parsing, Midtown, chunking). It uses a portable JDK in `tools/jdk-25*` if present, otherwise `JAVA_HOME`.

```
build.bat
install.bat
```

`install.bat` copies the jar into the "Bestes_projekt_1.26.3" Modrinth profile and moves older copies, Baritone and the old
addon jars to `mods-disabled`. It refuses while that profile is running.

The tests are in the private [Manhattan-Testing](https://github.com/GermanCGArtist/Manhattan-Testing) repository. Its in-game tests start the game on the "Manhatten Testing" profile, run scripts, check the world and close it:
`tests\ingame\run.bat`. See [docs/TESTING.md](https://github.com/GermanCGArtist/Manhattan-Testing/blob/main/docs/TESTING.md).

## License

MIT, see [LICENSE](LICENSE).

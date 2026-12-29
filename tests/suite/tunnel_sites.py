"""The generated worlds of the terrain tunnel cases, and the search for the places the tunnels go through.

    python tests/suite/tunnel_sites.py worlds [--at-once 3]   # generates the worlds that are missing (tmp/suite/tunnel-worlds)
    python tests/suite/tunnel_sites.py pick                   # writes tunnel_sites.json: 120 places, 24 of each kind

The places are fixed in tunnel_sites.json, so a case is the same one every time; picking again is only for new ones.
"""
import concurrent.futures
import argparse, json, os, random, re, shutil, struct, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import mca  # noqa: E402
import server_run  # noqa: E402

KEPT = os.path.join(REPO, "tmp", "suite", "tunnel-worlds")
SITES = os.path.join(HERE, "tunnel_sites.json")
SIDE = 24  # chunks
# seed: (kind, biome the area lies round)
WORLDS = {
    101: ("mountain", "jagged_peaks"), 102: ("mountain", "stony_peaks"), 103: ("mountain", "frozen_peaks"), 104: ("mountain", "snowy_slopes"),
    201: ("hills", "windswept_hills"), 202: ("hills", "windswept_forest"), 203: ("hills", "meadow"), 204: ("hills", "windswept_gravelly_hills"),
    301: ("desert", "desert"), 302: ("desert", "badlands"), 303: ("desert", "desert"), 304: ("desert", "eroded_badlands"),
    401: ("forest", "dark_forest"), 402: ("forest", "taiga"), 403: ("forest", "birch_forest"), 404: ("forest", "jungle"),
    501: ("water", "river"), 502: ("water", "beach"), 503: ("water", "ocean"), 504: ("water", "stony_shore"),
}
# (for the water fill only: no tunnels are laid through them)
SEAS = {505: ("deep", "deep_ocean"), 506: ("deep", "deep_lukewarm_ocean"), 507: ("deep", "deep_cold_ocean")}
BIOMES = {**WORLDS, **SEAS}


def world_dir(seed):
    return os.path.join(KEPT, str(seed))


def generate(seeds, java=None, at_once=3):
    """Worlds round a biome, each generated once and never played in."""
    java, template = server_run.find_java(java), server_run.find_template()
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    todo, running = [s for s in seeds if not os.path.isdir(world_dir(s))], []
    while todo or running:
        while todo and len(running) < at_once:
            seed = todo.pop(0)
            d = world_dir(seed) + ".%d.part" % os.getpid()
            os.makedirs(d)
            server_run.prepare_server(d, template, server_run.free_port(), os.path.join(d, "none.json"), seed)
            p = subprocess.Popen([java, "-Xmx3G", "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"], cwd=d,
                                 env=dict(os.environ, TMP=tmp, TEMP=tmp), stdin=subprocess.PIPE, text=True, stdout=open(os.path.join(d, "server.log"), "w"), stderr=subprocess.STDOUT)
            running.append({"p": p, "d": d, "seed": seed, "t0": time.time(), "step": 0})
        for r in list(running):
            log = open(os.path.join(r["d"], "server.log"), encoding="utf-8", errors="replace").read()
            say = lambda *cs: (r["p"].stdin.write("".join(c + "\n" for c in cs)), r["p"].stdin.flush())
            if (r["p"].poll() is not None and r["step"] < 2) or time.time() > r["t0"] + 1500:
                running.remove(r)
                r["p"].kill()
                sys.exit("world of seed %d was not generated, see %s" % (r["seed"], r["d"]))
            if r["step"] == 0 and "Done (" in log:
                say("locate biome minecraft:" + BIOMES[r["seed"]][1])
                r["step"] = 1
            m = re.search(r"nearest .*?\[(-?\d+), [^,]+, (-?\d+)\]", log)
            if r["step"] == 1 and m:
                cx, cz = int(m[1]) // 16 - SIDE // 2, int(m[2]) // 16 - SIDE // 2
                r["at"] = [16 * cx, 16 * cz, 16 * (cx + SIDE) - 1, 16 * (cz + SIDE) - 1]
                x0, z0 = r["at"][:2]
                say(*["forceload add %d %d %d %d" % (x0 + 192 * i, z0 + 192 * j, x0 + 192 * i + 191, z0 + 192 * j + 191) for i in range(SIDE // 12) for j in range(SIDE // 12)])
                say("say GENERATED", "forceload remove all", "stop")
                r["step"] = 2
            elif r["step"] == 1 and "Could not find a biome" in log:
                sys.exit("seed %d has no %s near its spawn" % (r["seed"], BIOMES[r["seed"]][1]))
            if r["step"] == 2 and "GENERATED" in log:
                try:
                    r["p"].wait(1)
                except subprocess.TimeoutExpired:
                    continue
                running.remove(r)
                json.dump(r["at"], open(os.path.join(r["d"], "world", "area.json"), "w"))
                shutil.move(os.path.join(r["d"], "world"), world_dir(r["seed"]))
                shutil.rmtree(r["d"], ignore_errors=True)
                print("seed %d (%s) in %.0f s" % (r["seed"], BIOMES[r["seed"]][1], time.time() - r["t0"]), flush=True)
        time.sleep(0.5)


class Land:
    """Heights of a generated area: the ground (no leaves), and the ground under water."""

    def __init__(self, seed):
        self.w = mca.World(world_dir(seed))
        self.area = json.load(open(os.path.join(world_dir(seed), "area.json")))
        self.top, self.floor = {}, {}
        x0, z0, x1, z1 = self.area
        for cx in range(x0 >> 4, (x1 >> 4) + 1):
            for cz in range(z0 >> 4, (z1 >> 4) + 1):
                root = mca.read_chunk(os.path.join(self.w.region_dir, "r.%d.%d.mca" % (cx >> 5, cz >> 5)), cx, cz)
                if not root or "Heightmaps" not in root:
                    continue
                low = root["yPos"] * 16
                for name, out in (("MOTION_BLOCKING_NO_LEAVES", self.top), ("OCEAN_FLOOR", self.floor)):
                    data = root["Heightmaps"][name]
                    for i in range(256):
                        out[cx * 16 + i % 16, cz * 16 + i // 16] = ((data[i // 7] >> (9 * (i % 7))) & 511) + low
        # (the ocean floor's map has the trees' leaves in it)
        self.floor = {c: min(y, self.top[c]) for c, y in self.floor.items()}


def pick(seeds, per_seed, have=()):
    """Places for `per_seed` tunnels in each world, those in `have` counted. In some worlds there are fewer (jungle): fill() tops up."""
    import tunnel_check as tc
    out = []
    for seed in seeds:
        kind, biome = WORLDS[seed]
        found = [f for f in have if f["seed"] == seed]
        rng = random.Random(20261225 + 1000 * seed + len(found))
        land = Land(seed)
        x0, z0, x1, z1 = land.area
        for attempt in range(400_000):
            if len(found) >= per_seed:
                break
            profile = rng.choice(rng.choices([["3x3", "3x4", "4x4", "5x4"], ["5x5", "7x5", "arch"], ["metro", "road"]], (5, 3, 1))[0])
            p = tc.PROFILES[profile]
            w, h = tc.width(p), tc.height(p)
            # (the longer ones first: later any will do)
            length = rng.choice([24, 32, 40, 48, 64, 80, 100] if attempt < 200_000 else [24, 32, 40])
            length = max(length, 3 * w + 3)
            axis, way = rng.choice("xz"), rng.choice([1, -1])
            mx, mz = rng.randrange(x0 + 30, x1 - 30), rng.randrange(z0 + 30, z1 - 30)

            def at(u, v):
                return (mx + way * u, mz + v) if axis == "x" else (mx + v, mz + way * u)

            cols = [at(u, v) for u in range(length) for v in range(w)]
            if not all(x0 + 8 < c[0] < x1 - 8 and z0 + 8 < c[1] < z1 - 8 for c in (cols[0], cols[-1])):
                continue
            if any(abs(f["x"] - mx) < 90 and abs(f["z"] - mz) < 90 or abs(f["end"][0] - cols[-1][0]) < 60 and abs(f["end"][1] - cols[-1][1]) < 60 for f in found):
                continue
            ground = lambda u, v: land.top.get(at(u, v), -999)
            dry = lambda u, v: land.top.get(at(u, v)) == land.floor.get(at(u, v))
            ramp = 0
            if kind in ("mountain", "hills"):
                # in at the foot of a slope: level ground before it, rock over it
                y = ground(-2, w // 2)
                if y < 60 or any(abs(ground(u, v) - y) > 1 or not dry(u, v) for u in range(-6, 0) for v in range(w)):
                    continue
            else:
                # flat land or water: the ways down are there (cut into the ground by the setup)
                low = min(land.floor.get(c, -999) for c in cols)
                y = low - h - rng.randrange(3, 7)
                ramp = ground(-1, w // 2) - y
                if low < 0 or not 4 <= ramp <= 28 or any(not dry(u, v) for u in range(-ramp - 6, 1) for v in range(w)):
                    continue
                if max(abs(ground(u, w // 2) - ground(-1, w // 2)) for u in range(-ramp - 6, 0)) > 3:
                    continue
                if kind == "water" and sum(land.top[c] != land.floor[c] for c in cols) < 0.4 * len(cols):
                    continue
            cover = sum(land.floor.get(c, -999) >= y + h + 1 for c in cols) / len(cols)
            if cover < 0.8:
                continue
            # where the bots begin: some steps on over the open ground
            if ramp:
                start = at(-ramp - 5, w // 2)
                start = [start[0], ground(-ramp - 5, w // 2), start[1]]
            else:
                u0 = 6
                while u0 < 16 and abs(ground(-u0 - 1, w // 2) - ground(-u0, w // 2)) <= 1 and dry(-u0 - 1, w // 2):
                    u0 += 1
                start = at(-u0, w // 2)
                start = [start[0], ground(-u0, w // 2), start[1]]
            found.append({"seed": seed, "kind": kind, "biome": biome, "x": mx, "y": y, "z": mz, "axis": axis, "way": way, "length": length, "profile": profile,
                          "bots": rng.choice([2, 4, 4, 8, 8, 16] if w < 9 else [8, 16]), "ramp": ramp, "start": start, "end": list(cols[-1])})
        print(seed, kind, biome, len(found), "places after", attempt, "tries", [(f["profile"], f["length"], f["ramp"]) for f in found], flush=True)
        out += found
    return out


def fill():
    """The places there are, topped up to 120: six in every world, more from the worlds that have enough room."""
    out = json.load(open(SITES)) if os.path.isfile(SITES) else []
    n = lambda s: sum(f["seed"] == s for f in out)
    with concurrent.futures.ProcessPoolExecutor(6) as pool:
        for want in (6, 7, 8, 9):
            some = [s for s in WORLDS if n(s) == want - 1 or want == 6 and n(s) < 6][:120 - len(out)]
            for part in pool.map(pick, [[s] for s in some], [want] * len(some), [out] * len(some)):
                out += [f for f in part if f not in out]
    out = out[:120]
    with open(SITES, "w", newline="\n") as f:
        f.write("[\n" + ",\n".join(json.dumps(s) for s in out) + "\n]\n")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("what", choices=["worlds", "fill"])
    ap.add_argument("--at-once", type=int, default=3)
    a = ap.parse_args()
    if a.what == "worlds":
        os.makedirs(KEPT, exist_ok=True)
        generate(list(BIOMES), at_once=a.at_once)
    else:
        fill()

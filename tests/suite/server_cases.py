"""Turns generated suite cases (tests/suite/generate.py) into server-side cases for the Rust Engine.

    python tests/suite/server_cases.py                 # classify tmp/suite/cases, write tmp/suite/server-classes.json
    python tests/suite/server_cases.py --show <id>     # one case shifted to slot 3, as the server bridge gets it

A case runs on a dedicated server (fleet-server's SlotSuiteBridge) in one slot of a shared world: its coordinates move
by the slot's offset (setup commands, the script's pos(...) and the checks), "@p" becomes the slot's bot, world-wide
commands are dropped (the server sets them once per world) and entity kills stay inside the slot. The bridge turns
the shifted script into Engine suite steps with SuiteServerBridge.translateScript and sends them to the slot's bot.

Flat cases share one flat world (slots SLOT blocks apart). Terrain cases (a world seed) share a world per seed, with
slots TERRAIN_SLOT apart so every case gets untouched terrain of its seed. A case whose script uses a function the
translator does not turn into steps is not run: it fails as "unsupported", so nothing is ever run with part of its
script left out.
"""
import argparse, collections, glob, json, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))

# script functions SuiteServerBridge.translateScript turns into Engine steps (or that need no step)
SUPPORTED = {"timeout", "disable", "enable", "let", "print", "select", "add_box", "protect", "stairs", "clear_area",
             "clear_trees", "fill_water", "mine", "pillar_to", "goto", "pickup", "wait", "eat", "defend", "dump",
             "take", "take_upto", "schem_build"}
# the flat case area is x/z 84..196 (113 wide); slots sit on a grid of SLOT blocks, chunk aligned
SLOT = 128
# terrain cases look for ground within ~40 blocks of the origin and walk up to ~125 blocks: keep slots well apart
TERRAIN_SLOT = 512
GLOBAL = ("difficulty ", "tick ", "weather ", "time ", "gamerule ")
CALL = re.compile(r"\s*(\w+)\b")
POS = re.compile(r"pos\(\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*\)")
NUM = re.compile(r"^~?-?\d+(\.\d+)?$")
SHIFT_HEADS = {"fill", "setblock", "tp", "teleport", "summon", "clone", "forceload", "spawnpoint", "particle", "item",
               "place"}


def functions(case):
    out = []
    for line in case["script"]:
        m = CALL.match(line)
        if m and m.group(1) not in ("end", "try", "catch", "on", "if", "else"):
            out.append(m.group(1))
        # a handler's body: "on food < 14" / "  eat()"
    return out


def classify(case):
    """None when the Engine runs the whole case, else why not."""
    missing = sorted({f for f in functions(case) if f not in SUPPORTED})
    if missing:
        return "unsupported: " + ", ".join("%s()" % f for f in missing)
    return None


def offset(slot, terrain=False):
    """Slot n's offset: rows of 8 slots along x, then along z (slot 0 is the case's own place)."""
    size = TERRAIN_SLOT if terrain else SLOT
    return (slot % 8) * size, (slot // 8) * size


def shift_command(cmd, dx, dz, bot, area):
    c = cmd.strip().lstrip("/")
    if c.startswith(GLOBAL):
        return None
    if c.startswith("kill @e"):
        x0, z0, x1, z1 = area
        sel = "x=%d,y=-64,z=%d,dx=%d,dy=384,dz=%d" % (x0, z0, x1 - x0, z1 - z0)
        return re.sub(r"@e\[([^\]]*)\]", lambda m: "@e[%s,%s]" % (m.group(1), sel), c, count=1)
    c = c.replace("@p", bot)
    t = c.split(" ")
    if t[0] == "suite:surface":
        t[1], t[2] = str(int(t[1]) + dx), str(int(t[2]) + dz)
        return " ".join(t)
    if t[0] not in SHIFT_HEADS:
        return c
    # every run of three numbers is x y z (fill's two corners, tp's target, summon's place); forceload has x z pairs
    out, i = [], 0
    if t[0] == "forceload":
        nums = [k for k, v in enumerate(t) if NUM.match(v)]
        for n, k in enumerate(nums):
            t[k] = str(int(t[k]) + (dx if n % 2 == 0 else dz))
        return " ".join(t)
    while i < len(t):
        if i + 2 < len(t) and all(NUM.match(v) and not v.startswith("~") for v in t[i:i + 3]):
            out += [_add(t[i], dx), t[i + 1], _add(t[i + 2], dz)]
            i += 3
        else:
            out.append(t[i])
            i += 1
    return " ".join(out)


def _add(v, d):
    return str(int(v) + d) if re.match(r"^-?\d+$", v) else "%g" % (float(v) + d)


def shift_script(line, dx, dz):
    return POS.sub(lambda m: "pos(%d, %s, %d)" % (int(m.group(1)) + dx, m.group(2), int(m.group(3)) + dz), line)


def shift_check(chk, dx, dz):
    c = json.loads(json.dumps(chk))
    if c.get("rel"):
        return c
    for k in ("from", "to", "pos"):
        if k in c:
            c[k] = [c[k][0] + dx, c[k][1], c[k][2] + dz]
    if "cells" in c:
        c["cells"] = [[x + dx, y, z + dz, b] for x, y, z, b in c["cells"]]
    return c


def is_night(case):
    return any(s.strip() == "time set midnight" for s in case["setup"])


def server_case(case, slot, bot):
    """The case as the server bridge runs it in a slot."""
    terrain = case.get("world_seed") is not None
    dx, dz = offset(slot, terrain)
    if terrain:
        area = (-160 + dx, -160 + dz, 160 + dx, 160 + dz)
    else:
        area = (84 + dx, 84 + dz, 196 + dx, 196 + dz)
    setup = [s for s in (shift_command(c, dx, dz, bot, area) for c in case["setup"]) if s]
    return {"id": case["id"], "family": case["family"], "limit_s": case["limit_s"],
            "max_deaths": case.get("max_deaths", 0), "min_start_y": case.get("min_start_y"), "bot": bot,
            "slot": slot, "area": list(area), "terrain": terrain, "night": is_night(case), "setup": setup,
            "script": [shift_script(l, dx, dz) for l in case["script"]],
            "checks": [shift_check(c, dx, dz) for c in case["checks"]],
            "schematics": [dict(s, origin=[s["origin"][0] + dx, s["origin"][1], s["origin"][2] + dz])
                           for s in case.get("schematics") or []]}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", default=os.path.join(REPO, "tmp", "suite", "cases"))
    ap.add_argument("--show")
    a = ap.parse_args()
    cases = [json.load(open(p, encoding="utf-8")) for p in sorted(glob.glob(os.path.join(a.cases, "*.json")))]
    if a.show:
        c = next(c for c in cases if c["id"] == a.show)
        print(json.dumps(server_case(c, 3, "R0_03"), indent=1))
        return
    why = collections.Counter()
    fam = collections.defaultdict(lambda: [0, 0])
    classes = {}
    for c in cases:
        r = classify(c)
        classes[c["id"]] = r
        fam[c["family"]][0 if r is None else 1] += 1
        why[r or "runnable"] += 1
    out = os.path.join(REPO, "tmp", "suite", "server-classes.json")
    json.dump(classes, open(out, "w"), indent=0)
    print("%d cases, %d runnable on the Engine" % (len(cases), why["runnable"]))
    for k, n in why.most_common():
        print("  %5d  %s" % (n, k))
    print("per family (runnable / not):")
    for f, (y, n) in sorted(fam.items(), key=lambda kv: -kv[1][0]):
        print("  %-15s %4d / %4d" % (f, y, n))


if __name__ == "__main__":
    main()

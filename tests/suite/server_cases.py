"""Turns generated suite cases (tests/suite/generate.py) into server-side cases for the Rust Engine.

    python tests/suite/server_cases.py                 # classify tmp/suite/cases, write tmp/suite/server-classes.json
    python tests/suite/server_cases.py --show <id>     # one case shifted to slot 3, as the server bridge gets it

A case runs on a dedicated server (fleet-server's SuiteServerBridge) in one slot of a shared flat world: its
coordinates move by the slot's offset, "@p" becomes the slot's bot, world-wide commands are dropped (the server sets
them once) and entity kills stay inside the slot. Its script becomes a Fleet CLEAR_AREA job pinned to that bot.

A case is runnable on the Engine when it needs a flat world, no schematic, and its script only selects one box and
clears it. Everything else gets a reason (the first script function the Engine lacks, terrain seed, schematic).
"""
import argparse, collections, glob, json, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))

ENGINE_FUNCTIONS = {"timeout", "disable", "select", "clear_area", "print"}
# the flat case area is x/z 84..196 (113 wide); slots sit on a grid of SLOT blocks, chunk aligned
SLOT = 128
GLOBAL = ("difficulty ", "tick ", "weather ", "time ", "gamerule ")
CALL = re.compile(r"\s*(\w+)\(")
SELECT = re.compile(r"select\(\s*pos\(\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*\)\s*,\s*pos\(\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*\)\s*\)")
NUM = re.compile(r"^~?-?\d+(\.\d+)?$")
SHIFT_HEADS = {"fill", "setblock", "tp", "teleport", "summon", "clone", "forceload", "spawnpoint", "particle"}


def functions(case):
    return [m.group(1) for line in case["script"] for m in [CALL.match(line)] if m]


def classify(case):
    """None when the Engine can run the case, else why not."""
    if case.get("world_seed") is not None:
        return "terrain seed world"
    if case.get("schematics"):
        return "schematic"
    fns = functions(case)
    missing = [f for f in fns if f not in ENGINE_FUNCTIONS]
    if missing:
        return "engine lacks %s()" % missing[0]
    if fns.count("select") != 1 or fns.count("clear_area") != 1:
        return "not exactly one select + clear_area"
    if not any(SELECT.search(l) for l in case["script"]):
        return "select() is not two literal positions"
    for s in case["setup"]:
        head = s.split()[0].lstrip("/")
        if head.startswith("suite:"):
            return "setup uses %s" % head
        if head == "execute" or "~" in s:
            return "setup uses relative/execute commands"
    return None


def offset(slot):
    """Slot n's offset: rows of 8 slots along x, then along z (slot 0 is the case's own place)."""
    return (slot % 8) * SLOT, (slot // 8) * SLOT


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


def server_case(case, slot, bot):
    """The case as the server bridge runs it in a slot."""
    dx, dz = offset(slot)
    area = (84 + dx, 84 + dz, 196 + dx, 196 + dz)
    sel = next(SELECT.search(l) for l in case["script"] if SELECT.search(l))
    a = [int(v) for v in sel.groups()]
    box = [min(a[0], a[3]) + dx, min(a[1], a[4]), min(a[2], a[5]) + dz,
           max(a[0], a[3]) + dx, max(a[1], a[4]), max(a[2], a[5]) + dz]
    setup = [s for s in (shift_command(c, dx, dz, bot, area) for c in case["setup"]) if s]
    return {"id": case["id"], "family": case["family"], "limit_s": case["limit_s"],
            "max_deaths": case.get("max_deaths", 0), "bot": bot, "slot": slot, "area": list(area),
            "night": any(s.strip() == "time set midnight" for s in case["setup"]),
            "setup": setup, "box": box, "checks": [shift_check(c, dx, dz) for c in case["checks"]]}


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

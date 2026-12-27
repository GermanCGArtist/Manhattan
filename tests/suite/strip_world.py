"""Project and building file of a strip mine test: a storage tower (blocks as [x, y, z, state], own coordinates) on flat
ground beside the area to mine.

    python tests/suite/strip_world.py --tower tower.json --at 3154 74 1150 --area 3048 44 1100 3143 53 1199 --ground 66 \
        --base <any .mproj> --out <folder> --name strip16
"""
import argparse
import copy
import json
import os

# the tower's chests (its own coordinates): supply halls, scaffold hall, and the six dump floors
SUPPLY = [[3, 8, 21, 10, 11, 21], [3, 8, 25, 10, 11, 25]]
SCAFFOLD = [[3, 8, 11, 10, 11, 11]]
DUMP = [[x0, y, z, x1, y + 3, z] for y in (24, 32, 40, 48, 56, 64)
        for x0, x1, zs in ((3, 12, (13, 14, 18, 19, 23, 24)), (18, 27, (3, 4, 8, 9, 13, 14, 18, 19))) for z in zs]
ORES = ["copper", "iron", "coal", "gold", "redstone", "lapis", "diamond", "emerald"]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tower", required=True)
    ap.add_argument("--at", type=int, nargs=3, required=True)
    ap.add_argument("--area", type=int, nargs=6, required=True)
    ap.add_argument("--ground", type=int, required=True)
    ap.add_argument("--base", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--name", required=True)
    ap.add_argument("--ores", default="copper")
    ap.add_argument("--params", default="{}")
    a = ap.parse_args()
    blocks = json.load(open(a.tower, encoding="utf-8"))
    ox, oy, oz = a.at

    def move(b):
        return [b[0] + ox, b[1] + oy, b[2] + oz, b[3] + ox, b[4] + oy, b[5] + oz]
    lo = [min(b[i] for b in blocks) for i in range(3)]
    hi = [max(b[i] for b in blocks) for i in range(3)]
    chests = {tuple(b[:3]) for b in blocks if "chest" in b[3]}
    for box in SUPPLY + SCAFFOLD + DUMP:
        n = sum(box[0] <= c[0] <= box[3] and box[1] <= c[1] <= box[4] and box[2] <= c[2] <= box[5] for c in chests)
        if not n:
            raise SystemExit("no chests in %s" % box)
    x0, z0, x1, z1 = lo[0] + ox - 5, lo[2] + oz - 5, hi[0] + ox + 5, hi[2] + oz + 5
    paste = {"clear": [[x0, a.ground + 1, z0, x1, hi[1] + oy + 2, z1]],
             "fill": [[x0, a.ground - 14, z0, x1, a.ground - 1, z1, "minecraft:stone"], [x0, a.ground, z0, x1, a.ground, z1, "minecraft:grass_block"]],
             "blocks": [[b[0] + ox, b[1] + oy, b[2] + oz, b[3]] for b in blocks]}
    p = json.load(open(a.base, encoding="utf-8"))
    p["id"] = p["name"] = a.name
    t = copy.deepcopy(p["tasks"][0])
    names = ORES if a.ores == "all" else a.ores.split(",")
    t.update(id=a.name + "_mine", label="Strip mine", kind="STRIP_MINE", areaName="mine", block="", params=json.loads(a.params),
             mineBlocks=["minecraft:%s%s_ore" % (d, n) for n in names for d in ("", "deepslate_")])
    t["overrides"] = {"allowBreak": True, "allowPlace": True, "keep": {}, "want": {}, "suppressSurvival": []}
    p["tasks"] = [t]
    p["places"].update(areas={"mine": [a.area]}, areaRoles={"mine": "dig"}, bed=None, bedPool=[], extraBeds=[], returnChest=None, dumpChest=None,
                       supplyAreas=[move(b) for b in SUPPLY], scaffoldAreas=[move(b) for b in SCAFFOLD], dumpAreas=[move(b) for b in DUMP],
                       materialAreas=[], returnAreas=[], protectedAreas={"tower": [[x0, a.ground - 14, z0, x1, hi[1] + oy + 2, z1]]})
    p["survival"].update(sleepEnabled=False, restockEnabled=True, dumpEnabled=True, dumpFreeSlotsBelow=3,
                         want={"diamond_pickaxe": 2, "diamond_shovel": 1, "diamond_sword": 1, "food": 32, "torch": 64}, keep={"cobblestone": 64})
    os.makedirs(a.out, exist_ok=True)
    json.dump(p, open(os.path.join(a.out, a.name + ".mproj"), "w"))
    json.dump(paste, open(os.path.join(a.out, a.name + ".paste.json"), "w"))
    print(a.name, "dump rows", len(DUMP), "chest blocks", len(chests))


if __name__ == "__main__":
    main()

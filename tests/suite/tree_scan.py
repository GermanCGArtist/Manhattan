"""Is a single tree, or a single tree block, left? Reads the region files of a saved world (no server needed).

    python tests/suite/tree_scan.py WORLD PROJECT.mproj [--json out.json] [--before before.json] [--margin 12]

The job's CLEAR_TREES boxes are scanned cell by cell for every block of the vanilla tags #logs and #leaves, plus the
things that only grow on or as part of a tree (EXTRA, reported apart). "Left" is told three ways:

  blocks   every log/leaf cell inside the boxes. 0 = not a single tree block left.
  trees    those cells grouped into connected clusters (26 neighbours, looked at with a margin outside the boxes, so
           a tree cut by the box's edge is seen whole). A cluster with a log is a tree or a stump; one of leaves only
           is a floating canopy.
  why      per leaf: "persistent" (placed by a player or built, never decays), "decaying" (no log within 6, goes on
           its own by random ticks), "held" (a log within 6 still holds it) or "stale" (its stored distance says held,
           but no log is within 6 any more: the game missed the update at a chunk border, so it stays until a block
           next to it changes or it is cut); per cluster: whether its logs are
           inside, or above / below / beside the boxes, where the job may not cut them.

Exit code 0 when no log or leaf is left in the boxes, else 1.
"""
import argparse
import collections
import json
import math
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import mca  # noqa: E402

EXTRA = ("vine", "bee_nest", "cocoa", "creaking_heart", "pale_hanging_moss", "mangrove_propagule", "hanging_roots",
         "red_mushroom_block", "brown_mushroom_block", "mushroom_stem", "shroomlight")


def is_log(b):
    """#minecraft:logs: logs, wood and the nether stems, stripped or not."""
    return (b.endswith(("_log", "_wood")) or b in ("crimson_stem", "warped_stem", "stripped_crimson_stem",
            "stripped_warped_stem") or b.endswith("_hyphae"))


def is_leaf(b):
    return b.endswith("_leaves")


def is_extra(b):
    return b in EXTRA or b.endswith("_sapling") or b in ("mangrove_roots", "muddy_mangrove_roots")


def section_cells(pal, data, wanted):
    """(index, palette entry) of the cells whose palette entry is in wanted (a set of palette indices)."""
    if len(pal) == 1 or not data:
        if 0 in wanted:
            for i in range(4096):
                yield i, 0
        return
    bits = max(4, math.ceil(math.log2(len(pal))))
    per = 64 // bits
    mask = (1 << bits) - 1
    i = 0
    for word in data:
        word &= 0xFFFFFFFFFFFFFFFF
        for _ in range(per):
            v = word & mask
            if v in wanted:
                yield i, v
            word >>= bits
            i += 1
            if i == 4096:
                return


def find_cells(w, box, match):
    """{(x, y, z): full block name} of the matching blocks in box (inclusive), and the missing chunks."""
    x0, y0, z0, x1, y1, z1 = box
    out, missing = {}, []
    for cx in range(x0 >> 4, (x1 >> 4) + 1):
        for cz in range(z0 >> 4, (z1 >> 4) + 1):
            secs = w._sections(cx, cz)
            if secs is None:
                missing.append((cx, cz))
                continue
            for sy in range(y0 >> 4, (y1 >> 4) + 1):
                s = secs.get(sy)
                if not s:
                    continue
                pal, data = s
                wanted = {i for i, n in enumerate(pal) if match(mca.base(n))}
                if not wanted:
                    continue
                for i, v in section_cells(pal, data, wanted):
                    x, y, z = (cx << 4) + (i & 15), (sy << 4) + (i >> 8), (cz << 4) + ((i >> 4) & 15)
                    if x0 <= x <= x1 and y0 <= y <= y1 and z0 <= z <= z1:
                        out[(x, y, z)] = pal[v]
    return out, missing


def clusters(cells):
    left = set(cells)
    while left:
        stack = [left.pop()]
        comp = []
        while stack:
            c = stack.pop()
            comp.append(c)
            x, y, z = c
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    for dz in (-1, 0, 1):
                        n = (x + dx, y + dy, z + dz)
                        if n in left:
                            left.remove(n)
                            stack.append(n)
        yield comp


def held_cells(tree):
    """The leaves within 6 steps (face to face through leaves) of a log: what the game's distance should say."""
    dist = {c: 0 for c, n in tree.items() if is_log(mca.base(n))}
    queue = collections.deque(dist)
    while queue:
        c = queue.popleft()
        if dist[c] == 6:
            continue
        for dx, dy, dz in ((1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1)):
            n = (c[0] + dx, c[1] + dy, c[2] + dz)
            if n in tree and n not in dist:
                dist[n] = dist[c] + 1
                queue.append(n)
    return dist


def scan(world, project, margin=12):
    w = mca.World(world)
    boxes = [b for _, _, b in mca.boxes(project, kinds=("CLEAR_TREES",))]
    if not boxes:
        raise SystemExit("no enabled CLEAR_TREES task")

    def inside(c):
        return any(b[0] <= c[0] <= b[3] and b[1] <= c[1] <= b[4] and b[2] <= c[2] <= b[5] for b in boxes)
    hull = (min(b[0] for b in boxes), min(b[1] for b in boxes), min(b[2] for b in boxes),
            max(b[3] for b in boxes), max(b[4] for b in boxes), max(b[5] for b in boxes))
    solid = sum((b[3]-b[0]+1)*(b[4]-b[1]+1)*(b[5]-b[2]+1) for b in boxes) == \
        (hull[3]-hull[0]+1)*(hull[4]-hull[1]+1)*(hull[5]-hull[2]+1)
    if solid:  # the boxes fill their hull: a plain range test
        def inside(c):  # noqa: F811
            return hull[0] <= c[0] <= hull[3] and hull[1] <= c[1] <= hull[4] and hull[2] <= c[2] <= hull[5]
    wide = (hull[0]-margin, hull[1]-margin, hull[2]-margin, hull[3]+margin, hull[4]+3*margin, hull[5]+margin)
    cells, missing = find_cells(w, wide, lambda b: is_log(b) or is_leaf(b) or is_extra(b))
    tree = {c: n for c, n in cells.items() if not is_extra(mca.base(n))}
    r = {"hull": hull, "missing_chunks": missing, "logs": 0, "leaves": 0, "by_block": collections.Counter(),
         "by_y": collections.Counter(), "leaf_state": collections.Counter(), "extra": collections.Counter(),
         "outside": collections.Counter()}
    held, stale = held_cells(tree), []
    for c, n in cells.items():
        b = mca.base(n)
        if not inside(c):
            if b in EXTRA or is_extra(b):
                continue
            r["outside"]["above" if c[1] > hull[4] else "below" if c[1] < hull[1] else "beside"] += 1
            continue
        if is_extra(b):
            r["extra"][b] += 1
            continue
        r["by_block"][b] += 1
        r["by_y"][c[1]] += 1
        if is_log(b):
            r["logs"] += 1
        else:
            r["leaves"] += 1
            state = "persistent" if "persistent=true" in n else "decaying" if "distance=7" in n else \
                "held" if c in held else "stale"
            r["leaf_state"][state] += 1
            if state == "stale":
                stale.append(c)
    kinds = collections.Counter()
    rest = []
    for comp in clusters(tree):
        ins = [c for c in comp if inside(c)]
        if not ins:
            continue
        logs_in = [c for c in ins if is_log(mca.base(tree[c]))]
        logs_out = [c for c in comp if not inside(c) and is_log(mca.base(tree[c]))]
        leaves = sum(1 for c in ins if is_leaf(mca.base(tree[c])))
        kind = ("tree" if leaves else "logs only") if logs_in else \
            ("leaves of a tree outside" if logs_out else "floating leaves")
        kinds[kind] += 1
        lo = min(logs_in or ins, key=lambda c: c[1])
        rest.append({"kind": kind, "at": lo, "logs": len(logs_in), "leaves": leaves, "logs_outside": len(logs_out),
                     "top": max(c[1] for c in comp)})
    r["clusters"] = kinds
    r["stale_leaves"] = sorted(stale)
    r["blocks_left"] = r["logs"] + r["leaves"]
    rest.sort(key=lambda e: (-e["logs"], -e["leaves"]))
    r["largest"] = rest[:200]
    r["cut_by_edge"] = sum(1 for e in rest if e["logs_outside"])
    return r


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("world")
    ap.add_argument("project")
    ap.add_argument("--json")
    ap.add_argument("--before", help="the --json of a scan before the job, for the share cleared")
    ap.add_argument("--margin", type=int, default=12)
    a = ap.parse_args()
    r = scan(a.world, json.load(open(a.project, encoding="utf-8")), a.margin)
    if a.json:
        json.dump(r, open(a.json, "w"), indent=1)
    print("logs %d, leaves %d %s" % (r["logs"], r["leaves"], dict(r["leaf_state"])))
    print("by block", dict(r["by_block"].most_common()))
    print("clusters", dict(r["clusters"]), "| with logs outside the boxes:", r["cut_by_edge"])
    print("tree blocks just outside", dict(r["outside"]), "| extras in the boxes", dict(r["extra"]))
    print("missing chunks", len(r["missing_chunks"]))
    if a.before:
        b = json.load(open(a.before))
        for k in ("logs", "leaves"):
            print("%s: %d -> %d" % (k, b[k], r[k]))
    print("PASS: not a single log or leaf left" if not r["blocks_left"] else
          "LEFT: %d tree blocks, e.g. %s" % (r["blocks_left"], [e["at"] for e in r["largest"][:5]]))
    sys.exit(1 if r["blocks_left"] else 0)


if __name__ == "__main__":
    main()

"""Counts what a project's tasks have to do, by reading a world's region files (no server needed).

    python tests/suite/job_census.py WORLD PROJECT.mproj [--json out.json]

Per task and kind:
  CLEAR_AREA   blocks left but air and bedrock (fluids and plants count), as the real-job bridge counts them
  CLEAR_TREES  logs and leaves
  MINE         blocks left (same as CLEAR_AREA; the task's block filter is not applied)
  FILL_WATER   fluid cells: blocks needed to fill them
  DRAIN        fluid cells to remove
  FLOOD        air cells: water needed (buckets for the sources)
  SCHEM_BUILD  not counted here (needs the schematic): listed with its box volume
It also lists the left blocks by id and the 16x16 columns they sit in, for the dry-run report. Chunks that are not
in the world (never generated) are counted as "missing".
"""
import argparse
import collections
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import mca  # noqa: E402

SOLID_SKIP = ("air", "cave_air", "void_air", "bedrock")


def cell_counts(kind, w, x, y, z):
    """(counts, block) for one cell, or (None, None) when the chunk is missing."""
    b = w.block(x, y, z)
    if b is None:
        return None, None
    base = mca.base(b)
    fluid = w.fluid(x, y, z)
    if kind in ("CLEAR_AREA", "MINE"):
        return base not in SOLID_SKIP, base
    if kind == "CLEAR_TREES":
        return base.endswith(("_log", "_leaves", "_wood", "_stem", "_hyphae")) or base in ("mangrove_roots",), base
    if kind in ("FILL_WATER", "DRAIN"):
        return fluid, base
    if kind == "FLOOD":
        return base in ("air", "cave_air"), base
    return False, base


def census(world, project):
    w = mca.World(world)
    tasks = collections.OrderedDict()
    seen = {}
    for t, kind, b in mca.boxes(project):
        tid = t.get("id", "?")
        e = tasks.setdefault(tid, {"task": tid, "label": t.get("label", ""), "kind": kind,
                                   "area": t.get("areaName"), "boxes": 0, "volume": 0, "count": 0, "missing": 0,
                                   "by_block": collections.Counter(), "columns": collections.Counter()})
        e["boxes"] += 1
        vol = (b[3] - b[0] + 1) * (b[4] - b[1] + 1) * (b[5] - b[2] + 1)
        e["volume"] += vol
        if kind == "SCHEM_BUILD":
            continue
        for x in range(b[0], b[3] + 1):
            for z in range(b[2], b[5] + 1):
                for y in range(b[1], b[4] + 1):
                    key = (kind, x, y, z)
                    if key in seen:
                        continue
                    seen[key] = True
                    c, base = cell_counts(kind, w, x, y, z)
                    if c is None:
                        e["missing"] += 1
                    elif c:
                        e["count"] += 1
                        e["by_block"][base] += 1
                        e["columns"]["%d,%d" % (x >> 4 << 4, z >> 4 << 4)] += 1
    out = []
    for e in tasks.values():
        e["by_block"] = dict(e["by_block"].most_common())
        e["columns"] = dict(e["columns"].most_common(40))
        out.append(e)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("world")
    ap.add_argument("project")
    ap.add_argument("--json")
    a = ap.parse_args()
    res = census(a.world, json.load(open(a.project, encoding="utf-8")))
    if a.json:
        json.dump(res, open(a.json, "w"), indent=1)
    total = collections.Counter()
    for e in res:
        total[e["kind"]] += e["count"]
        print("%-40s %-12s count=%-7d volume=%-8d missing=%d" % (e["task"][:40], e["kind"], e["count"], e["volume"],
                                                                 e["missing"]))
    print("total by kind:", dict(total))


if __name__ == "__main__":
    main()

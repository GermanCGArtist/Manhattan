"""Counts what a project's tasks have to do, by reading a world's region files (no server needed).

    python tests/suite/job_census.py WORLD PROJECT.mproj [--json out.json]

Per task, "count" is what its kind has to do:
  CLEAR_AREA   blocks left but air and bedrock (fluids and plants count), as the real-job bridge counts them
  CLEAR_TREES  logs and leaves
  MINE         the named blocks (mineBlocks)
  FILL_WATER   fluid cells: blocks needed to fill them
  DRAIN        fluid cells to remove
  FLOOD        cells without a solid block that are not source water yet
  SCHEM_BUILD  cells that do not hold the schematic's block; "materials" lists the items they take, "foreign" the
               cells where an "add" build leaves another block, "unbuildable" the ones no bot can place (fluids)
"left" is the same without the cells a later task decides about: a pit that is cleared and then flooded is not left
for being full of water. The job is done when every "left" is 0 (the bridge's REAL_RESULT counts the same way).
It also lists the left blocks by id and the 16x16 columns they sit in, for the dry-run report. Chunks that are not
in the world (never generated) are counted as "missing". A task that cannot run in a dry run has the reason in "why".
"""
import argparse
import collections
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import mca  # noqa: E402
import schem_plan  # noqa: E402

SIMULATED = ("CLEAR_AREA", "CLEAR_TREES", "FILL_WATER", "MINE", "DRAIN", "FLOOD", "SCHEM_BUILD")
SOLID_SKIP = ("air", "cave_air", "void_air", "bedrock")
LEFT, SETTLED, PASS = "left", "settled", "pass"  # PASS: this task has nothing to say, an earlier one decides


class Check:
    """What one task wants of its cells (RealJobBridge.judge in the bridge)."""

    def __init__(self, project, task):
        self.task, self.kind = task, (task.get("kind") or "").upper()
        self.boxes = [b for _, _, b in mca.boxes({"places": project["places"], "tasks": [task]})]
        self.why, self.invalid, self.plan, self.foreign, self.cache = None, None, None, set(), {}
        self.mode = (task.get("schemMode") or "add").lower()
        self.ores = {n.strip().replace("minecraft:", "") for n in task.get("mineBlocks") or []}
        if self.kind not in SIMULATED:
            self.why = "bots do not run this kind in a dry run"
        elif self.kind == "SCHEM_BUILD":
            try:
                self.plan = schem_plan.plan(project, task.get("placement"))
                b = self.plan.bounds()
                self.boxes = [tuple(b)]
            except (ValueError, KeyError, OSError) as e:
                self.why, self.boxes = str(e), []
        elif not self.boxes:
            self.why = "area '%s' has no boxes" % (task.get("areaName") or "")
        elif self.kind == "MINE":
            bad = sorted(n for n in self.ores if n not in schem_plan.FLAGS)
            if bad or not self.ores:
                self.invalid = "no block '%s'" % bad[0] if bad else "MINE needs block names (mineBlocks)"
        # the boxes by the 16x16 columns they touch (a drawn canal has 20,000 of them)
        self.near = collections.defaultdict(list)
        for i, b in enumerate(self.boxes if not self.plan else ()):
            for x in range(b[0] >> 4, (b[3] >> 4) + 1):
                for z in range(b[2] >> 4, (b[5] >> 4) + 1):
                    self.near[x, z].append((i, b))

    def covers(self, c):
        if self.plan:
            return c in self.plan.cells
        return any(b[0] <= c[0] <= b[3] and b[1] <= c[1] <= b[4] and b[2] <= c[2] <= b[5]
                   for _, b in self.near.get((c[0] >> 4, c[2] >> 4), ()))

    def cells(self):
        if self.plan:
            for c in self.plan.cells:
                yield c
            return
        for i, b in enumerate(self.boxes):
            near = {j: o for x in range(b[0] >> 4, (b[3] >> 4) + 1) for z in range(b[2] >> 4, (b[5] >> 4) + 1)
                    for j, o in self.near[x, z] if j < i}
            earlier = [o for o in near.values() if all(o[a] <= b[a + 3] and b[a] <= o[a + 3] for a in range(3))]
            for x in range(b[0], b[3] + 1):
                for z in range(b[2], b[5] + 1):
                    for y in range(b[1], b[4] + 1):
                        if not any(o[0] <= x <= o[3] and o[1] <= y <= o[4] and o[2] <= z <= o[5] for o in earlier):
                            yield x, y, z

    def judge(self, c, block):
        if self.plan:
            return self.judge_build(c, block)
        if block not in self.cache:
            self.cache[block] = self.judge_block(block)
        return self.cache[block]

    def judge_block(self, block):
        base = mca.base(block)
        if self.kind == "CLEAR_AREA":
            return SETTLED if base in SOLID_SKIP else LEFT
        if self.kind == "CLEAR_TREES":
            return LEFT if base.endswith(("_log", "_leaves", "_wood", "_hyphae")) or (
                base.endswith("_stem") and base != "mushroom_stem") else PASS
        if self.kind == "MINE":
            return LEFT if base in self.ores else PASS
        if self.kind in ("FILL_WATER", "DRAIN"):
            return LEFT if mca.is_fluid(block) else SETTLED if self.kind == "FILL_WATER" else PASS
        if self.kind == "FLOOD":
            if schem_plan.solid(block):
                return PASS
            source = base in ("bubble_column", "kelp", "kelp_plant", "seagrass", "tall_seagrass") or "waterlogged=true" in block or (
                base == "water" and schem_plan.split(block)[1].get("level") == "0")
            return SETTLED if source else LEFT
        return PASS

    def judge_build(self, c, block):
        want = self.plan.cells[c]
        key = (block, want, c in self.foreign)
        if key not in self.cache:
            if mca.base(want) in schem_plan.AIR:
                v = LEFT if self.mode == "exact" and mca.base(block) not in schem_plan.AIR + ("water", "lava") else PASS
            elif schem_plan.same(block, want):
                v = SETTLED
            elif not schem_plan.item(want):
                v = PASS
            else:
                v = PASS if key[2] and schem_plan.in_the_way(block, want) else LEFT
            self.cache[key] = v
        return self.cache[key]

    def note_foreign(self, w, earlier):
        """an "add" build leaves the blocks that stood in its cells before the job, unless an earlier task clears them"""
        clears = [o for o in earlier if o.kind == "CLEAR_AREA"]
        if self.plan and self.mode not in ("fix", "exact"):
            for c, want in self.plan.cells.items():
                b = w.block(*c)
                if b and mca.base(want) not in schem_plan.AIR and not schem_plan.same(b, want) and schem_plan.in_the_way(b, want) \
                        and not any(o.covers(c) for o in clears):
                    self.foreign.add(c)


def census(world, project, before=None):
    """before: the world as it was before the job, when `world` is the one after it"""
    w = mca.World(world)
    start = mca.World(before) if before else w
    checks = [Check(project, t) for t in project["tasks"] if t.get("enabled", True)]
    for i, k in enumerate(checks):
        k.note_foreign(start, checks[:i])
    out = []
    for i, k in enumerate(checks):
        e = {"task": k.task.get("id", "?"), "label": k.task.get("label", ""), "kind": k.kind, "area": k.task.get("areaName"),
             "boxes": len(k.boxes), "volume": sum((b[3] - b[0] + 1) * (b[4] - b[1] + 1) * (b[5] - b[2] + 1) for b in k.boxes),
             "count": 0, "left": 0, "missing": 0}
        if k.why or k.invalid:
            e["why" if k.why else "invalid"] = k.why or k.invalid
        by_block, columns, materials = collections.Counter(), collections.Counter(), collections.Counter()
        later = [o for o in checks[i + 1:] if not o.why]
        foreign = unbuildable = 0
        for c in k.cells() if not k.why else ():
            block = w.block(*c)
            if block is None:
                e["missing"] += 1
                continue
            v = k.judge(c, block)
            if k.plan and v == PASS and mca.base(k.plan.cells[c]) not in schem_plan.AIR:
                if schem_plan.item(k.plan.cells[c]):
                    foreign += 1
                else:
                    unbuildable += 1
            if v != LEFT:
                continue
            e["count"] += 1
            if k.plan and mca.base(k.plan.cells[c]) not in schem_plan.AIR and not schem_plan.half_of_another(k.plan.cells[c]):
                want = k.plan.cells[c]
                materials[schem_plan.item(want)] += 2 if "type=double" in want else 1
            if any(o.covers(c) and o.judge(c, block) != PASS for o in later):
                continue
            e["left"] += 1
            by_block[mca.base(block) + ("->" + mca.base(k.plan.cells[c]) if k.plan else "")] += 1
            columns["%d,%d" % (c[0] >> 4 << 4, c[2] >> 4 << 4)] += 1
        e["by_block"] = dict(by_block.most_common())
        e["columns"] = dict(columns.most_common(40))
        if k.plan:
            e.update(bounds=k.plan.bounds(), materials=dict(materials.most_common()), foreign=foreign, unbuildable=unbuildable,
                     unknown=sorted(k.plan.unknown))
        out.append(e)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("world")
    ap.add_argument("project")
    ap.add_argument("--before", help="the world before the job, when WORLD is the one after it")
    ap.add_argument("--json")
    a = ap.parse_args()
    res = census(a.world, json.load(open(a.project, encoding="utf-8")), a.before)
    if a.json:
        json.dump(res, open(a.json, "w"), indent=1)
    total = collections.Counter()
    for e in res:
        total[e["kind"]] += e["left"]
        print("%-40s %-12s count=%-7d left=%-7d volume=%-8d missing=%d%s" % (
            e["task"][:40], e["kind"], e["count"], e["left"], e["volume"], e["missing"],
            "  " + (e.get("why") or e["invalid"]) if "why" in e or "invalid" in e else ""))
        if e.get("materials"):
            print("    " + ", ".join("%s %d" % m for m in e["materials"].items()))
    print("total by kind:", dict(total))


if __name__ == "__main__":
    main()

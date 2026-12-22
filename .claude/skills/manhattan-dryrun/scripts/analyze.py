"""Reads a dry-run directory and writes facts.json (for the report) and setup.xlsx (the setup audit).

    python analyze.py RUN_DIR [--no-xlsx]

Inputs (written by tests/suite/dryrun.py and the real-job bridge): preflight.json, summary.json, status.json,
real-progress.jsonl, real-audit.jsonl, census-end.json, logs/latest.log. Earlier runs of the same job are the
sibling folders of RUN_DIR; they feed the bot-count comparison.
"""
import argparse
import collections
import json
import math
import os
import re
import sys

FOODS = {
    "apple", "baked_potato", "beetroot", "beetroot_soup", "bread", "carrot", "chorus_fruit", "cooked_beef",
    "cooked_chicken", "cooked_cod", "cooked_mutton", "cooked_porkchop", "cooked_rabbit", "cooked_salmon", "cookie",
    "dried_kelp", "enchanted_golden_apple", "golden_apple", "golden_carrot", "honey_bottle", "melon_slice",
    "mushroom_stew", "potato", "pumpkin_pie", "rabbit_stew", "beef", "chicken", "cod", "mutton", "porkchop",
    "rabbit", "salmon", "sweet_berries", "glow_berries", "suspicious_stew", "tropical_fish",
}
TOOL_SUFFIX = ("_pickaxe", "_shovel", "_axe", "_hoe", "_sword", "shears", "bow", "crossbow", "shield",
               "_helmet", "_chestplate", "_leggings", "_boots", "fishing_rod", "flint_and_steel", "bucket")
MARGIN = 1.25


def load_json(p, default=None):
    try:
        return json.load(open(p, encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return default


def load_jsonl(p):
    out = []
    if os.path.isfile(p):
        for line in open(p, encoding="utf-8", errors="replace"):
            line = line.strip()
            if line:
                try:
                    out.append(json.loads(line))
                except ValueError:
                    pass
    return out


def is_tool(item):
    return item.endswith(TOOL_SUFFIX) or item in TOOL_SUFFIX


def category(item):
    if item in FOODS:
        return "food"
    if is_tool(item):
        return "tool/armour"
    return "block/other"


def parse_result(s):
    return dict(re.findall(r"(\w+)=(\S+)", s or ""))


def runs_of_job(job_dir):
    """Summaries of every finished run in the job's folder, for the bot-count comparison."""
    rows = []
    for name in sorted(os.listdir(job_dir)):
        d = os.path.join(job_dir, name)
        s = load_json(os.path.join(d, "summary.json"))
        pf = load_json(os.path.join(d, "preflight.json"), {})
        if not s or not os.path.isdir(d):
            continue
        r = parse_result(s.get("result"))
        start = int(r.get("solid_start", 0) or 0)
        left = int(r.get("solid_left", start) or 0)
        sec = int(r.get("seconds", s.get("wall_s", 0)) or 0)
        nb = int(s.get("bots") or pf.get("bots") or 0)  # the result line's fields come in as text
        rows.append({"run": name, "bots": nb, "kit": s.get("kit") or pf.get("kit"),
                     "pass": r.get("pass") == "true", "end": r.get("end") or s.get("end_reason"),
                     "seconds": sec, "start": start, "left": left, "deaths": int(r.get("deaths", 0) or 0),
                     "rate_per_min": round((start - left) / (sec / 60.0), 1) if sec > 0 else None,
                     "per_bot_per_min": round((start - left) / (sec / 60.0) / nb, 2) if sec > 0 and nb else None,
                     "engine": s.get("engine_mtime"), "git": s.get("git")})
    return rows


def analyze(run_dir):
    pf = load_json(os.path.join(run_dir, "preflight.json"), {})
    summary = load_json(os.path.join(run_dir, "summary.json"), {})
    status = load_json(os.path.join(run_dir, "status.json"), {})
    progress = load_jsonl(os.path.join(run_dir, "real-progress.jsonl"))
    audit = load_jsonl(os.path.join(run_dir, "real-audit.jsonl"))
    census_start = pf.get("census") or []
    census_end = load_json(os.path.join(run_dir, "census-end.json"))
    bots = int(pf.get("bots") or summary.get("bots") or 0)
    res = parse_result(summary.get("result"))
    f = {"run_dir": run_dir, "job": pf.get("job"), "job_name": pf.get("job_name"), "bots": bots,
         "kit": pf.get("kit"), "minutes_cap": pf.get("minutes"), "start": pf.get("start"),
         "world": pf.get("world"), "world_version": pf.get("world_version"), "difficulty": pf.get("difficulty"),
         "keep_inventory": pf.get("keep_inventory"), "block_drops": pf.get("block_drops"),
         "status": status.get("phase"), "result": res, "end_reason": summary.get("end_reason"),
         "engine": summary.get("engine"), "engine_mtime": summary.get("engine_mtime"), "git": summary.get("git")}

    # ---- where: the job's bounds and the base (chests), for reading the logs ----
    job = load_json(os.path.join(run_dir, "job.mproj"), {}) or {}
    areas = (job.get("places") or {}).get("areas") or {}
    used = {t.get("areaName") for t in job.get("tasks", []) if t.get("enabled", True)}
    bx = [b for n, bs in areas.items() if n in used for b in bs] + [e["bounds"] for e in census_start if e.get("bounds")]
    if bx:
        f["job_bounds"] = {"x": [min(min(b[0], b[3]) for b in bx), max(max(b[0], b[3]) for b in bx)],
                           "y": [min(min(b[1], b[4]) for b in bx), max(max(b[1], b[4]) for b in bx)],
                           "z": [min(min(b[2], b[5]) for b in bx), max(max(b[2], b[5]) for b in bx)]}
    pts = []
    for k, v in (job.get("places") or {}).items():
        if k in ("areas", "areaRoles", "protectedAreas") or not isinstance(v, list) or not v:
            continue
        for e in ([v] if not isinstance(v[0], list) else v):
            if len(e) >= 3:
                pts.append(e)
    if pts:
        f["base_bounds"] = {"x": [min(p[0] for p in pts), max(p[3] if len(p) >= 6 else p[0] for p in pts)],
                            "z": [min(p[2] for p in pts), max(p[5] if len(p) >= 6 else p[2] for p in pts)]}

    # ---- tasks ----
    end_by_task = {e["task"]: e for e in (census_end or [])}
    tasks = []
    for t in pf.get("tasks", []):
        c = next((e for e in census_start if e["task"] == t["task"]), None)
        e = end_by_task.get(t["task"])
        # "left": without the cells a later task decides about (runs before 2026-12-22 have only "count")
        tasks.append(dict(t, start=c["count"] if c else None, left=e.get("left", e["count"]) if e else None,
                          owed=c.get("left", c["count"]) if c else None, materials=c.get("materials") if c else None,
                          foreign=e.get("foreign") if e else None, unbuildable=e.get("unbuildable") if e else None,
                          invalid=c.get("invalid") if c else None,
                          volume=c["volume"] if c else None, missing_chunks_cells=c["missing"] if c else None,
                          left_by_block=e["by_block"] if e else None, left_columns=e["columns"] if e else None))
    f["tasks"] = tasks
    f["not_simulated"] = pf.get("not_simulated_tasks", [])
    sim = [t for t in tasks if t["enabled"] and t["simulated"]]
    f["simulated_start"] = sum(t["owed"] or 0 for t in sim)
    f["simulated_left"] = sum(t["left"] or 0 for t in sim) if census_end is not None else None

    # ---- time and rate ----
    sec = int(res.get("seconds", 0) or 0) or (summary.get("wall_s") or 0)
    start_n = int(res.get("solid_start", 0) or 0) or f["simulated_start"]
    left_n = int(res.get("solid_left", 0) or 0) if res else (progress[-1]["solid_left"] if progress else start_n)
    if f["simulated_left"] is not None:
        left_n = f["simulated_left"]
    done_n = max(0, start_n - left_n)
    f["seconds"] = sec
    f["cleared"] = done_n
    f["left"] = left_n
    # the rate over the last 10 minutes of progress (the start includes walking to the chests)
    rate = None
    if len(progress) >= 2:
        tail = progress[-11:]
        dm = tail[-1]["min"] - tail[0]["min"]
        dn = tail[0]["solid_left"] - tail[-1]["solid_left"]
        if dm > 0:
            rate = dn / dm
    if rate is None and sec:
        rate = done_n / (sec / 60.0)
    f["rate_per_min"] = round(rate, 1) if rate else 0
    f["projected_minutes_left"] = round(left_n / rate) if rate and left_n else (0 if not left_n else None)
    f["progress"] = progress

    # ---- verdict ----
    passed = res.get("pass") == "true" and (f["simulated_left"] in (None, 0))
    stalls = [a for a in audit if a.get("type") == "stall"]
    missing_reasons = sorted({s["reason"] for s in stalls if s["reason"] != "stuck"})
    unlike = [t for t in sim if t["foreign"] or t["unbuildable"]]
    if passed and not f["not_simulated"] and not unlike:
        verdict = "go"
    elif passed:
        verdict = "partial go"
    else:
        verdict = "no-go"
    f["verdict"] = verdict
    f["verdict_reasons"] = []
    if not passed:
        if res.get("end") == "timeout":
            f["verdict_reasons"].append("not done within the %s-minute cap (%d left, ~%s more minutes at %s/min)" % (
                pf.get("minutes"), left_n, f["projected_minutes_left"], f["rate_per_min"]))
        elif left_n:
            f["verdict_reasons"].append("%d blocks left after the job ended (%s)" % (left_n, res.get("end") or f["end_reason"]))
        if not res:
            f["verdict_reasons"].append("no REAL_RESULT: %s" % (f["end_reason"] or status.get("phase")))
    for t in sim:
        if t["invalid"]:
            f["verdict_reasons"].append("task %s cannot be done as written: %s" % (t["task"], t["invalid"]))
        if t["left"]:
            f["verdict_reasons"].append("%d left in task %s (%s)" % (t["left"], t["task"], t["kind"]))
    for t in unlike:
        f["verdict_reasons"].append("task %s: %d schematic cells keep another block (mode add), %d no bot can place" % (
            t["task"], t["foreign"] or 0, t["unbuildable"] or 0))
    for r in missing_reasons:
        n = len({s["bot"] for s in stalls if s["reason"] == r})
        f["verdict_reasons"].append("%d of %d bots stalled with %s" % (n, bots, r.replace("_", " ")))
    if f["not_simulated"]:
        f["verdict_reasons"].append("%d task(s) not simulated: %s" % (
            len(f["not_simulated"]), ", ".join(sorted({t["kind"] for t in f["not_simulated"]}))))

    # ---- chests ----
    starts = [a for a in audit if a.get("type") == "chests" and a.get("when") == "start"]
    ends = [a for a in audit if a.get("type") == "chests" and a.get("when") == "end"]
    c0 = {c["pos"]: c for c in (starts[0]["chests"] if starts else [])}
    c1 = {c["pos"]: c for c in (ends[-1]["chests"] if ends else [])}
    chests = []
    for pos in sorted(set(c0) | set(c1)):
        a, b = c0.get(pos, {}), c1.get(pos, {})
        items = sorted(set(a.get("items", {})) | set(b.get("items", {})))
        for it in items or [""]:
            s0 = a.get("items", {}).get(it, 0)
            s1 = b.get("items", {}).get(it, 0)
            chests.append({"pos": pos, "role": a.get("role") or b.get("role"), "block": a.get("block") or b.get("block"),
                           "item": it, "start": s0, "end": s1, "taken": s0 - s1})
    f["chests"] = chests

    # ---- bots: the last line per bot has the cumulative stats ----
    last = {}
    for a in audit:
        if a.get("type") == "bot":
            last[a["bot"]] = a
    per_bot = []
    totals = collections.defaultdict(lambda: collections.Counter())
    for name in sorted(last):
        a = last[name]
        food_eaten = sum(v for k, v in a.get("used", {}).items() if k in FOODS)
        tools_broken = sum(a.get("broken", {}).values())
        placed = sum(v for k, v in a.get("used", {}).items() if category(k) == "block/other")
        per_bot.append({"bot": name, "deaths": a.get("deaths", 0), "food_eaten": food_eaten,
                        "tools_broken": tools_broken, "blocks_placed": placed, "health": a.get("health"),
                        "food_level": a.get("food"), "broken": a.get("broken", {}),
                        "inventory": a.get("inv", {})})
        for k, v in a.get("broken", {}).items():
            totals["broken"][k] += v
        for k, v in a.get("used", {}).items():
            if k in FOODS:
                totals["eaten"][k] += v
            elif category(k) == "block/other":
                totals["placed"][k] += v
        for k, v in a.get("picked", {}).items():
            totals["picked"][k] += v
    f["per_bot"] = per_bot
    f["totals"] = {k: dict(v.most_common()) for k, v in totals.items()}
    f["stalls"] = stalls

    # ---- what to stock: the bots' starting wants plus what the whole job uses, with a margin ----
    want = (pf.get("survival") or {}).get("want") or {}
    keep = (pf.get("survival") or {}).get("keep") or {}
    scale = (start_n / done_n) if done_n else None   # unfinished: the whole job uses proportionally more
    present = collections.Counter()
    for c in chests:
        if c["item"]:
            present[c["item"]] += c["start"]
    present_food = sum(v for k, v in present.items() if k in FOODS)
    stock = []

    def need_row(item, per_bot_n, used):
        job_use = math.ceil(used * scale) if scale else None
        need = math.ceil((per_bot_n * bots + (job_use or 0)) * MARGIN)
        have = present_food if item == "food" else present.get(item, 0)
        stock.append({"item": item, "per_bot": per_bot_n, "bots": bots, "start_kit": per_bot_n * bots,
                      "used_in_run": used, "projected_job_use": job_use, "recommended": need, "in_chests": have,
                      "short": max(0, need - have)})
    for item, n in want.items():
        if item == "food":
            used = sum(totals["eaten"].values())
        else:
            used = totals["broken"].get(item, 0)
        need_row(item, n, used)
    for item, n in keep.items():
        if item not in want:
            need_row(item, n, totals["placed"].get(item, 0))
    for item, n in totals["broken"].items():
        if item not in want:
            need_row(item, 0, n)
    # blocks a build takes: known from the schematic, whatever the run got done
    build = collections.Counter()
    for t in sim:
        build.update(t["materials"] or {})
    for item, n in build.items():
        have = present.get(item, 0)
        stock.append({"item": item, "per_bot": 0, "bots": bots, "start_kit": 0, "used_in_run": totals["placed"].get(item, 0),
                      "projected_job_use": n, "recommended": n, "in_chests": have, "short": max(0, n - have)})
    f["stock"] = stock
    f["scale_to_full_job"] = round(scale, 2) if scale else None

    # ---- materials for fill/flood/build tasks, from the census ----
    mats = []
    for t in tasks:
        if not t["enabled"]:
            continue
        if t["kind"] == "FILL_WATER":
            mats.append({"task": t["task"], "kind": t["kind"], "what": "blocks to fill water cells",
                         "count": t["start"], "simulated": t["simulated"]})
        elif t["kind"] == "FLOOD":
            mats.append({"task": t["task"], "kind": t["kind"], "what": "cells to flood (two water buckets a bot; they refill)",
                         "count": t["start"], "simulated": t["simulated"]})
        elif t["kind"] == "DRAIN":
            mats.append({"task": t["task"], "kind": t["kind"], "what": "fluid cells to drain (blocks to plug the sources, dug out again)",
                         "count": t["start"], "simulated": t["simulated"]})
        elif t["kind"] == "SCHEM_BUILD":
            unknown = {"schematic not in the project: count unknown": None}
            for item, n in (unknown if t["materials"] is None or not t["simulated"] else t["materials"]).items():
                mats.append({"task": t["task"], "kind": t["kind"], "what": item, "count": n, "simulated": t["simulated"]})
    f["materials"] = mats

    # ---- prep work the run points at ----
    prep = []
    for m in pf.get("mods", []):
        if not m.get("used"):
            prep.append({"what": "mod/plugin not in the test: %s" % m["jar"], "why": m["reason"]})
    for t in f["not_simulated"]:
        prep.append({"what": "check task %s (%s) by hand or in a small test" % (t["task"], t["kind"]),
                     "why": t.get("why") or "the Rust Engine cannot run %s yet" % t["kind"]})
    if not starts or not c0:
        prep.append({"what": "set up the project's chests (supply, scaffold, dump)",
                     "why": "the bridge found no containers at the project's chest places"})
    for s in stock:
        if s["short"]:
            prep.append({"what": "stock %d more %s" % (s["short"], s["item"]),
                         "why": "%d recommended for %d bots, %d in the chests" % (s["recommended"], bots, s["in_chests"])})
    if pf.get("world_version") and pf.get("world_version") != "26.3":
        prep.append({"what": "world saved by Minecraft %s" % pf["world_version"], "why": "the test server runs 26.3"})
    armour = ("_helmet", "_chestplate", "_leggings", "_boots")
    # armour the bots can get: in supply/tool chests (a dump chest's odd pieces don't count), enough for each bot
    supply_armour = sum(c["start"] for c in chests if c["item"].endswith(armour)
                        and (c["role"] or "") in ("supply", "tool", "material"))
    if not any(k.endswith(armour) for k in want) or supply_armour < bots:
        prep.append({"what": "put armour in the supply chests and on the want-list (survival.want)",
                     "why": "%s on the want-list, %d pieces in the supply chests for %d bots" % (
                         "armour" if any(k.endswith(armour) for k in want) else "no armour",
                         supply_armour, bots)})
    deaths = sum(b["deaths"] for b in per_bot)
    if deaths:
        prep.append({"what": "light up / wall off the work area against mobs",
                     "why": "%d bot deaths in the run" % deaths})
    f["prep"] = prep

    # ---- earlier runs of this job ----
    rows = runs_of_job(os.path.dirname(os.path.abspath(run_dir)))
    f["runs"] = rows
    passed_rows = [r for r in rows if r["pass"] and r["seconds"]]
    if len(rows) >= 2 and passed_rows:
        # the fewest bots within 15 % of the fastest passing time
        best = min(r["seconds"] for r in passed_rows)
        pick = min((r for r in passed_rows if r["seconds"] <= best * 1.15), key=lambda r: r["bots"])
        f["bot_recommendation"] = {"bots": pick["bots"], "run": pick["run"], "seconds": pick["seconds"],
                                   "why": "fewest bots within 15% of the fastest passing run (%d s)" % best}
    else:
        f["bot_recommendation"] = None
    return f


def write_xlsx(f, path):
    from openpyxl import Workbook
    from openpyxl.formatting.rule import CellIsRule
    from openpyxl.styles import Alignment, Font, PatternFill
    from openpyxl.utils import get_column_letter

    head_fill = PatternFill("solid", fgColor="1F3A5F")
    head_font = Font(bold=True, color="FFFFFF")
    red = PatternFill("solid", fgColor="F8D7DA")
    green = PatternFill("solid", fgColor="D4EDDA")
    amber = PatternFill("solid", fgColor="FFF3CD")
    wb = Workbook()

    def sheet(title, header, rows, widths=None, first=False):
        ws = wb.active if first else wb.create_sheet()
        ws.title = title
        ws.append(header)
        for c in ws[1]:
            c.fill, c.font = head_fill, head_font
            c.alignment = Alignment(vertical="center", wrap_text=True)
        for r in rows:
            ws.append(r)
        ws.freeze_panes = "A2"
        if rows:
            ws.auto_filter.ref = "A1:%s%d" % (get_column_letter(len(header)), len(rows) + 1)
        for i, h in enumerate(header, 1):
            w = (widths or {}).get(h)
            if w is None:
                w = max([len(str(h))] + [len(str(r[i - 1])) for r in rows if i - 1 < len(r) and r[i - 1] is not None]) + 2
            ws.column_dimensions[get_column_letter(i)].width = min(60, max(8, w))
        return ws

    # Summary
    v = f["verdict"]
    rows = [["Verdict", v.upper()], ["Reasons", "\n".join(f["verdict_reasons"]) or "-"],
            ["Job", f.get("job_name") or f.get("job")], ["Job file", f.get("job")], ["World", f.get("world")],
            ["Bots", f["bots"]], ["Kit at start", f.get("kit")], ["Start spot", f.get("start")],
            ["Difficulty", f.get("difficulty")], ["keepInventory", f.get("keep_inventory")],
            ["Block drops", f.get("block_drops")], ["Blocks to do (simulated tasks)", f["simulated_start"]],
            ["Done", f["cleared"]], ["Left", f["left"]], ["Run time (min)", round(f["seconds"] / 60.0, 1)],
            ["Rate (blocks/min, last 10 min)", f["rate_per_min"]],
            ["Projected minutes to finish", f["projected_minutes_left"]],
            ["Deaths", sum(b["deaths"] for b in f["per_bot"])],
            ["Recommended bots", (f["bot_recommendation"] or {}).get("bots", "needs 2+ runs")],
            ["Engine build", "%s (%s)" % (f.get("engine"), f.get("engine_mtime"))], ["Repo commit", f.get("git")],
            ["Run folder", f["run_dir"]]]
    ws = sheet("Summary", ["Item", "Value"], rows, {"Item": 34, "Value": 80}, first=True)
    ws["B2"].fill = green if v == "go" else amber if v == "partial go" else red
    ws["B2"].font = Font(bold=True, size=14)
    ws["B3"].alignment = Alignment(wrap_text=True, vertical="top")

    # Chest stock
    st = f["stock"]
    ws = sheet("Chest stock", ["Item", "Per bot (want)", "Bots", "Start kits", "Used in run", "Projected job use",
                               "Recommended (+25%)", "In chests at start", "Short"],
               [[s["item"], s["per_bot"], s["bots"], s["start_kit"], s["used_in_run"], s["projected_job_use"],
                 s["recommended"], s["in_chests"], s["short"]] for s in st])
    if st:
        ws.conditional_formatting.add("I2:I%d" % (len(st) + 1), CellIsRule(operator="greaterThan", formula=["0"], fill=red))
    ws2 = sheet("Chests", ["Position", "Role", "Block", "Item", "At start", "At end", "Taken"],
                [[c["pos"], c["role"], c["block"], c["item"], c["start"], c["end"], c["taken"]] for c in f["chests"]])

    # Tools & food
    sheet("Tools & food", ["Bot", "Deaths", "Food eaten", "Tools broken", "Blocks placed", "Health", "Food level",
                           "Broken (by item)", "Carrying at the end"],
          [[b["bot"], b["deaths"], b["food_eaten"], b["tools_broken"], b["blocks_placed"], b["health"], b["food_level"],
            ", ".join("%s x%d" % kv for kv in b["broken"].items()),
            ", ".join("%s x%d" % kv for kv in sorted(b["inventory"].items()))] for b in f["per_bot"]]
          + [["TOTAL", sum(b["deaths"] for b in f["per_bot"]), sum(b["food_eaten"] for b in f["per_bot"]),
              sum(b["tools_broken"] for b in f["per_bot"]), sum(b["blocks_placed"] for b in f["per_bot"]), None, None,
              ", ".join("%s x%d" % kv for kv in f["totals"].get("broken", {}).items()), ""]],
          {"Broken (by item)": 40, "Carrying at the end": 60})

    # Materials and tasks
    sheet("Materials", ["Task", "Kind", "What", "Count", "Simulated"],
          [[m["task"], m["kind"], m["what"], m["count"], "yes" if m["simulated"] else "NO"] for m in f["materials"]]
          + [["(placed by bots)", "", k, n, "yes"] for k, n in f["totals"].get("placed", {}).items()])
    ws = sheet("Tasks", ["Task", "Label", "Kind", "Area", "Enabled", "Simulated", "To do at start", "Left at end",
                         "Box volume", "Left by block"],
               [[t["task"], t["label"], t["kind"], t["area"], "yes" if t["enabled"] else "no",
                 "yes" if t["simulated"] else "NO", t["start"], t["left"], t["volume"],
                 ", ".join("%s x%d" % kv for kv in list((t["left_by_block"] or {}).items())[:8])] for t in f["tasks"]],
               {"Left by block": 50})
    if f["tasks"]:
        ws.conditional_formatting.add("H2:H%d" % (len(f["tasks"]) + 1),
                                      CellIsRule(operator="greaterThan", formula=["0"], fill=red))

    # Prep work and problem spots
    sheet("Prep work", ["To do before the real job", "Why"], [[p["what"], p["why"]] for p in f["prep"]],
          {"To do before the real job": 60, "Why": 70})
    spots = [[s["bot"], s["reason"], s["pos"], s["min"]] for s in f["stalls"]]
    for t in f["tasks"]:
        for col, n in list((t["left_columns"] or {}).items())[:10]:
            spots.append(["-", "%d left in task %s" % (n, t["task"]), "column x,z " + col, None])
    sheet("Problem spots", ["Bot", "What", "Where", "Minute"], spots, {"What": 50, "Where": 28})

    # Runs of this job
    sheet("Runs", ["Run", "Bots", "Kit", "Pass", "End", "Seconds", "Start", "Left", "Deaths", "Blocks/min",
                   "Blocks/min/bot", "Engine", "Commit"],
          [[r["run"], r["bots"], r["kit"], "yes" if r["pass"] else "no", r["end"], r["seconds"], r["start"], r["left"],
            r["deaths"], r["rate_per_min"], r["per_bot_per_min"], r["engine"], r["git"]] for r in f["runs"]])
    wb.save(path)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("run_dir")
    ap.add_argument("--no-xlsx", action="store_true")
    a = ap.parse_args()
    f = analyze(a.run_dir)
    json.dump(f, open(os.path.join(a.run_dir, "facts.json"), "w"), indent=1)
    if not a.no_xlsx:
        try:
            write_xlsx(f, os.path.join(a.run_dir, "setup.xlsx"))
        except ImportError:
            sys.exit("openpyxl missing: pip install openpyxl")
    print(json.dumps({k: f.get(k) for k in ("job_bounds", "base_bounds", "verdict", "verdict_reasons", "bots", "cleared", "left", "seconds",
                                        "rate_per_min", "projected_minutes_left", "bot_recommendation")}, indent=1))


if __name__ == "__main__":
    main()

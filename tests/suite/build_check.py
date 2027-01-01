"""Builds whole folders of Litematica schematics with Fleet bots and compares every block (docs/TEST_SUITE.md).

    python tests/suite/build_check.py list [--set folder,redstone] [--only REGEX]
    python tests/suite/build_check.py run --run NAME [--only REGEX | --failed RUN | --smoke] [--turn 0,1] [--max-bots 512]
    python tests/suite/build_check.py report NAME
    python tests/suite/build_check.py compare OLD NEW

The schematics are not in git: tmp/schem/folder/ (a copy of the instance's folder) and tmp/schem/redstone/. Files with
the same blocks count once; .trash, .cache and sync are left out. All materials come out of chests that are kept full.

The compare reads the saved world with its own code, not the Engine's, and is strict: settings (repeater delay, note,
open gates), rail shapes, chest halves, waterlogging and fluid sources count. Results: tmp/suite/build/<run>.
"""
import argparse, base64, collections, gzip, hashlib, json, os, re, shutil, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import experiments  # noqa: E402
import mca  # noqa: E402
import round as rounds  # noqa: E402
import schem_plan  # noqa: E402
import server_run  # noqa: E402

ROOT = os.path.join(REPO, "tmp", "suite", "build")
SETS = {"folder": os.path.join(REPO, "tmp", "schem", "folder"), "redstone": os.path.join(REPO, "tmp", "schem", "redstone"),
        "made": os.path.join(REPO, "tmp", "schem", "made")}
G = experiments.G
STUCK_S = 120
TURNS = ("NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90")
CASES = collections.OrderedDict()
FLOWS = ("water", "lava", "bubble_column")

# ---- what has to stand there ---------------------------------------------------------------------------------------

# set by redstone, light, growth or who stands there, at any moment: no builder can keep them
LIVE = {"powered", "power", "triggered", "extended", "enabled", "occupied", "distance", "snowy", "locked", "age", "stage", "leaves", "persistent",
        "disarmed", "attached", "tip_merge", "cracked", "sculk_sensor_phase", "inverted_power", "crafting", "short"}
SIDES = {"north", "east", "south", "west", "up", "shape", "in_wall", "instrument"}


def connects(name, prop):
    """decided by the neighbours: at the rim of a schematic those are not part of it"""
    return prop in SIDES and not (name.endswith("rail") and prop == "shape")


def difference(is_, want):
    """None, or the kind of difference: block, direction, setting, chest half, waterlogged, connection, fluid"""
    n, b = schem_plan.split(want)
    m, a = schem_plan.split(is_ or "air")
    if n in FLOWS:
        source = n != "bubble_column" and b.get("level") == "0"
        wet = m in FLOWS and (m == n or "lava" not in (m, n))
        if source:
            return None if (m == n and a.get("level") == "0") or (n == "water" and m == "bubble_column") else "fluid source"
        return None if wet else "fluid flow"
    if n in schem_plan.AIR:
        return None if m in schem_plan.AIR else "fluid spilled" if m in FLOWS else "left behind"
    if m == "bamboo_sapling" and n == "bamboo":
        # (one bamboo is a sapling until it grows or the next one stands on it)
        return None
    if m != n:
        # (the torch of a circuit that is off is another state, never another block)
        return "missing" if m in schem_plan.AIR or m in FLOWS else "wrong block"
    found = None
    for k, v in b.items():
        if a.get(k) == v or k in LIVE or (k == "lit" and "campfire" not in n and "candle" not in n and "bulb" not in n):
            continue
        if k == "open" and n == "iron_trapdoor" and a.get("open") == a.get("powered") and b.get("open") == b.get("powered"):
            # (no hand opens it: it follows the signal, like a lamp)
            continue
        if connects(n, k):
            found = found or "connection"
        elif k == "waterlogged":
            found = "waterlogged"
        elif n.endswith("chest") and k == "type":
            return "chest half"
        elif k in ("delay", "mode", "note", "open", "hinge", "lit", "eye", "has_book", "signal_fire"):
            return "setting"
        else:
            return "direction"
    return found


def pane(n):
    return n.endswith("glass_pane") or n in ("iron_bars", "copper_bars")


def cannot_stand(plan, c, want, is_):
    """What the schematic has there breaks at once in the game or cannot be placed: it was cut out of a bigger build."""
    n, b = schem_plan.split(want)
    around = {"east": (1, 0), "west": (-1, 0), "south": (0, 1), "north": (0, -1)}
    if pane(n) and mca.base(is_ or "air") == n:
        # (panes side by side always join: a file with loose ones was not made in the game)
        a = schem_plan.split(is_)[1]
        off = [k for k in around if a.get(k) != b.get(k)]
        return bool(off) and all(b.get(k) == "false" and pane(mca.base(plan.cells.get((c[0] + around[k][0], c[1], c[2] + around[k][1])) or "air")) for k in off)
    shape = b.get("shape", "")
    if n.endswith("rail") and shape.startswith("ascending_"):
        dx, dz = around[shape[10:]]
        up = mca.base(plan.cells.get((c[0] + dx, c[1] + 1, c[2] + dz)) or "air")
        return mca.base(is_ or "air") == n and (mca.base(plan.cells.get((c[0] + dx, c[1], c[2] + dz)) or "air") in schem_plan.AIR or not up.endswith("rail"))
    if n.endswith("chest") and b.get("type") in ("left", "right"):
        # (half a double chest whose other half was cut off: it stands alone)
        turn = {"north": "east", "east": "south", "south": "west", "west": "north"}
        side = turn[b["facing"]] if b["type"] == "left" else {v: k for k, v in turn.items()}[b["facing"]]
        dx, dz = around[side]
        m, o = schem_plan.split(plan.cells.get((c[0] + dx, c[1], c[2] + dz)) or "air")
        return mca.base(is_ or "air") == n and (m != n or o.get("facing") != b["facing"] or o.get("type") in (None, "single", b["type"]))
    if n == "sugar_cane":
        x, y, z = c
        while mca.base(plan.cells.get((x, y, z)) or "air") == "sugar_cane":
            y -= 1
        near = [plan.cells.get((x + dx, y, z + dz)) or "air" for dx, dz in around.values()]
        return not any(mca.base(s) in ("water", "frosted_ice") or "waterlogged=true" in s for s in near)
    return False


def joined_to_stone(w, plan, c, want, is_, placed):
    """A pane that differs only towards stone the farm made in a cell for air or a fluid, where no bot put any."""
    a, b = schem_plan.split(is_)[1], schem_plan.split(want)[1]
    for k, (dx, dz) in {"east": (1, 0), "west": (-1, 0), "south": (0, 1), "north": (0, -1)}.items():
        if a.get(k) == b.get(k):
            continue
        o = (c[0] + dx, c[1], c[2] + dz)
        free = mca.base(plan.cells.get(o) or "air")
        if a.get(k) != "true" or o in placed or (free not in schem_plan.AIR and free not in FLOWS) or mca.base(w.block(*o) or "air") not in ("cobblestone", "stone", "obsidian"):
            return False
    return True


HARD = ("missing", "wrong block", "direction", "setting", "chest half", "waterlogged", "fluid source", "left behind")


def by_bots(log):
    """Cells a bot put something in, or a piston pushed a bot's filler to, by the clicks in the log. None without --trace."""
    cells, traced = set(), False
    for line in log.splitlines():
        if not line.startswith('{"event":"') or not re.match(r'\{"event":"(place_click|build_click|filler_pushed|own_dug)"', line):
            continue
        try:
            d = json.loads(line)
        except ValueError:
            continue
        traced = traced or d["event"] == "place_click"
        if d["event"] == "own_dug":
            # (dug out again: stone there later is not the bot's)
            cells.discard(tuple(d["target"]))
            continue
        cells.update(tuple(d[k]) for k in ("target", "to") if isinstance(d.get(k), list))
    return cells if traced else None


def compare_world(world, plan, bounds, placed=None):
    """Kinds of difference with their number and some places, and what stands round the build that was not there.
    `placed`: the cells bots put something in. Stone in other cells of a build with water and lava is what those made."""
    sources = {schem_plan.split(s)[0] for s in plan.cells.values() if schem_plan.split(s)[0] in ("water", "lava") and schem_plan.split(s)[1].get("level") == "0"}
    farm = placed is not None and len(sources) == 2
    w = mca.World(world)
    counts, places = collections.Counter(), collections.defaultdict(list)

    def note(kind, c, is_, want):
        counts[kind] += 1
        if len(places[kind]) < 12:
            places[kind].append("%d %d %d: %s, wanted %s" % (c + (is_, want)))
    for c, want in plan.cells.items():
        is_ = w.block(*c)
        kind = "no chunk" if is_ is None else difference(is_, want)
        if kind == "connection" and any((c[0] + dx, c[1] + dy, c[2] + dz) not in plan.cells for dx, dy, dz in ((1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, 0, 1), (0, 0, -1))):
            kind = "connection at the rim"
        if kind and kind != "no chunk" and cannot_stand(plan, c, want, is_):
            kind = "cannot stand"
        if kind == "left behind" and farm and c not in placed and mca.base(is_) in ("cobblestone", "stone", "obsidian"):
            kind = "made by water and lava"
        if kind == "connection" and farm and pane(mca.base(is_)) and joined_to_stone(w, plan, c, want, is_, placed):
            kind = "made by water and lava"
        if kind:
            note(kind, c, is_, want)
    x0, y0, z0, x1, y1, z1 = bounds
    for x in range(x0 - 6, x1 + 7):
        for z in range(z0 - 6, z1 + 7):
            for y in range(G - 3, y1 + 6):
                if (x, y, z) in plan.cells:
                    continue
                is_, was = w.block(x, y, z), "air" if y >= G else "grass_block[snowy=false]" if y == G - 1 else "dirt"
                if is_ is None or is_ == was or (y == G - 1 and mca.base(is_) in ("grass_block", "dirt")) or mca.base(is_) in FLOWS:
                    continue
                note("outside", (x, y, z), is_, was)
    return dict(counts), dict(places)

# ---- the cases -----------------------------------------------------------------------------------------------------


def files(which):
    """(set, relative path, bytes) of each schematic that has blocks of its own."""
    seen = set()
    for s in which:
        root, found = SETS[s], []
        for d, _, names in os.walk(root):
            found += [os.path.join(d, n) for n in names if n.endswith(".litematic")]
        rel = {p: os.path.relpath(p, root).replace("\\", "/").replace("schematics/", "", 1) for p in found}
        for p in sorted(found, key=lambda p: (len(rel[p]), rel[p])):
            if re.search(r"(^|/)(\.trash|\.cache|sync)/", rel[p]):
                continue
            data = open(p, "rb").read()
            regions = mca.parse_nbt(gzip.decompress(data))["Regions"]
            key = hashlib.md5(repr([(r["Size"], r["BlockStatePalette"], r.get("BlockStates")) for _, r in sorted(regions.items())]).encode()).hexdigest()
            if key not in seen:
                seen.add(key)
                yield s, rel[p], data


def project_of(data, origin, turn):
    return {"embeddedSchematics": [{"name": "it", "origin": list(origin), "rotation": TURNS[turn], "mirror": "NONE", "enabled": True,
                                    "dataBase64": base64.b64encode(data).decode()}]}


def cases(which=("folder", "redstone", "made"), turns=(0,)):
    if CASES:
        return CASES
    experiments.CASES, experiments.Ground = CASES, Build
    for s, rel, data in files(which):
        for turn in turns:
            plan = schem_plan.plan(project_of(data, (0, 0, 0), turn))
            solid = {c: b for c, b in plan.cells.items() if mca.base(b) not in schem_plan.AIR}
            if not solid:
                continue
            b = plan.bounds()
            stem = re.sub(r"[^A-Za-z0-9]+", "-", os.path.basename(rel)[:-10]).strip("-")[:40]
            name = "%s-%s-%s%s" % (s[0], stem, hashlib.md5(rel.encode()).hexdigest()[:4], "-r%d" % turn if turn else "")
            columns = {(c[0] - b[0] >> 4, c[2] - b[2] >> 4) for c in solid}
            # (each a bucket to fetch and a way to where it goes)
            wet = sum(1 for s in solid.values() if "waterlogged=true" in s or material(s) in ("water_bucket", "lava_bucket"))
            bots = next((n for n in (2, 4, 8, 16) if len(columns) <= n * 2), 32)
            CASES[name] = {"group": s, "tricky": any(tricky(x) for x in set(solid.values())), "file": rel, "data": data, "turn": turn, "bounds": b, "blocks": len(solid), "bots": bots, "f": Build.make, "args": {},
                           "category": "build", "delay": 0, "reps": 1, "seconds": int(240 + (1.5 * len(solid) + min(6 * wet, 1000)) / min(bots, len(columns)) + 2 * (b[4] - b[1]))}
    return CASES


def tricky(block):
    """more than a click with the right item: a direction, a setting, a fluid, something to hang on"""
    n, p = schem_plan.split(block)
    return n in FLOWS or bool(set(p) - {"axis", "type", "waterlogged", "snowy", "north", "south", "east", "west", "up"}) or n.endswith("chest")


class Build(experiments.Ground):
    """A schematic on flat land, its lowest corner on a section's corner, the chests north of it."""
    WHERE = {}

    def __init__(self, name, slot, bots, seconds):
        super().__init__(name, slot, bots, seconds)
        self.x = self.WHERE[name]

    def make(self):
        c = CASES[self.name]
        b = c["bounds"]
        origin = (self.x - b[0], G - b[1], -b[2])
        project = project_of(c["data"], origin, c["turn"])
        plan = schem_plan.plan(project)
        w, h, d = b[3] - b[0] + 1, b[4] - b[1] + 1, b[5] - b[2] + 1
        need = collections.Counter(filter(None, (material(s) for s in plan.cells.values())))
        # (buckets do not stack: many of them have a chest of their own, or three a trip is all there is)
        many = [i for i in ("water_bucket", "lava_bucket") if need[i] > 9]
        items = [i for i, _ in need.most_common() if i not in many]
        stock, setup, spots = [], [], []
        groups = [items[i:i + 9] for i in range(0, len(items), 9)] + [[i] for i in many]
        for k in range(max(1, -(-self.bots // 4))):
            for group in groups:
                spots.append(group)
        for i, group in enumerate(spots + [["dirt", "cobblestone"]]):
            at = (2 * (i % 16), 0, -10 - 3 * (i // 16))
            setup.append("setblock %s chest" % self.p(*at))
            stock.append({"at": self.xyz(*at), "items": ["minecraft:" + n for n in group]})
        for x in range(self.x - 32, self.x + w + 32, 240):
            for z in range(-64, d + 32, 240):
                setup.insert(0, "forceload add %d %d %d %d" % (x, z, min(x + 239, self.x + w + 31), min(z + 239, d + 31)))
        columns = sorted({(p[0] >> 4, p[2] >> 4) for p, s in plan.cells.items() if mca.base(s) not in schem_plan.AIR})
        self.job({"kind": "SCHEM_BUILD", "placement": "it", "areaName": None}, setup, [((0, 0, 0), (w - 1, h - 1, d - 1))], start=(3, 0, -6),
                 places={"areas": {}, "materialChests": [s["at"] for s in stock[:-1]], "scaffoldChest": stock[-1]["at"]},
                 sections=columns, **project)
        self.case.update(build=c["file"], stock=stock)
        del self.case["watch"]
        # (lightning set a cell beside a register on fire, an hour into it)
        self.case["setup"].insert(0, "gamerule advance_weather false")
        # (kept loaded: the server saves what the compare reads)
        self.case["setup"] = [s for s in self.case["setup"] if not s.startswith("?forceload remove")]


def material(block):
    n = mca.base(block)
    if n in schem_plan.AIR:
        return None
    p = schem_plan.split(block)[1]
    if n in ("water", "lava"):
        return n + "_bucket" if p.get("level") == "0" else None
    if n == "bubble_column":
        return "water_bucket"
    return None if schem_plan.half_of_another(block) else schem_plan.item(block)


class Session(experiments.Session):
    def attach(self):
        super().attach()
        log = os.path.join(self.dir, "engine.log")
        text = open(log, encoding="utf-8", errors="replace").read() if os.path.isfile(log) else ""
        spec = {c["name"]: c for c in self.spec}
        for r in self.results:
            r["crashes"] = re.findall(r"panicked at ([^\r\n]+)", text)
            plan = schem_plan.plan(spec[r["case"]]["project"])
            r["differs"], r["places"] = compare_world(os.path.join(self.dir, "world"), plan, plan.bounds(), by_bots(text))


def faults(r):
    out = []
    if r["failed_commands"]:
        out.append("SETUP " + r["failed_commands"][0])
    if r["ended"] != "done":
        out.append("not finished in %d s" % CASES[r["case"]]["seconds"])
    for k in HARD + ("connection", "outside", "no chunk"):
        if r["differs"].get(k):
            out.append("%d %s: %s" % (r["differs"][k], k, r["places"][k][0]))
    if r["sections_not_done"]:
        out.append("%d sections not done: %s" % (len(r["sections_not_done"]), r["sections_not_done"][0]))
    if r["deaths"]:
        out.append("%d deaths (%s)" % (len(r["deaths"]), ", ".join(sorted({d.get("cause") for d in r["deaths"]}))))
    if r.get("crashes"):
        out.append("%d bots crashed: %s" % (len(r["crashes"]), r["crashes"][0]))
    if r.get("stuck_s", 0) >= STUCK_S:
        out.append("stuck %d s: %s" % (r["stuck_s"], "; ".join(r["stuck_bots"][:2])))
    return out


def speed(r):
    return CASES[r["case"]]["blocks"] / max(0.01, r["bots"] * (r["job_ms"] or r["end_ms"] - r["start_ms"]) / 60000)

# ---- running -------------------------------------------------------------------------------------------------------


def plan_sessions(names, seconds):
    """Cases with as many bots share a server one after the other, up to about `seconds` of time limits."""
    by, out = collections.defaultdict(list), []
    for n in sorted(names, key=lambda n: -CASES[n]["seconds"]):
        by[CASES[n]["bots"]].append(n)
    for bots, g in by.items():
        loads = [[] for _ in range(max(1, min(len(g), round(sum(CASES[n]["seconds"] for n in g) / seconds))))]
        for n in g:
            min(loads, key=lambda l: sum(CASES[x]["seconds"] for x in l)).append(n)
        out += loads
    for load in out:
        x = 416
        for n in load:
            Build.WHERE[n] = x
            b = CASES[n]["bounds"]
            x += (b[3] - b[0] + 1 + 160) // 16 * 16
    return sorted(out, key=lambda l: -sum(CASES[n]["seconds"] for n in l))


def run(a, names):
    root = os.path.join(ROOT, a.run)
    if os.path.exists(root):
        sys.exit("%s exists: take another name" % root)
    os.makedirs(root)
    engine = os.path.join(root, "manhattan-engine.exe")
    shutil.copy2(server_run.engine_binary(a.engine), engine)
    libs = os.path.join(root, "libs")
    shutil.copytree(server_run.LIBS, libs)
    server_run.LIBS = libs
    java, template = server_run.find_java(a.java), server_run.find_template()
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    env = dict(os.environ, TMP=tmp, TEMP=tmp)
    env.pop("JAVA_TOOL_OPTIONS", None)
    env["JDK_JAVA_OPTIONS"] = "-XX:ActiveProcessorCount=%d" % a.cpus
    if a.trace:
        env["MANHATTAN_TRACE_CLICKS"] = "1"
    git = lambda *x: subprocess.run(["git", "-C", REPO] + list(x), capture_output=True, text=True).stdout.strip()
    meta = {"run": a.run, "started": time.strftime("%Y-%m-%d %H:%M"), "commit": git("rev-parse", "--short", "HEAD") + ("+" if git("status", "--porcelain", "-uno") else ""),
            "engine": rounds.digest([engine]), "asked": names, "sets": a.set, "turns": a.turn, "machine": experiments.machine()}
    todo = plan_sessions(names, a.session)
    print("%d schematics, %d blocks, on %d servers, at most %d bots and %d servers at once" % (
        len(names), sum(CASES[n]["blocks"] for n in names), len(todo), a.max_bots, a.servers), flush=True)
    t0, results, problems, cond, state = time.time(), [], [], threading.Condition(), {"bots": 0, "servers": 0}

    def save():
        json.dump({"meta": dict(meta, problems=problems, minutes=round((time.time() - t0) / 60, 1)), "results": results}, open(os.path.join(root, "results.json"), "w"), indent=1)

    def work(i, group):
        found, bad = [], []
        try:
            s = Session(root, i, "A", engine, [(n, 0) for n in group], java, template, env)
            s.run()
            found, bad = s.results, s.problems
            # (another program took the port before the server had it: once more, on another)
            log = os.path.join(s.dir, "server.log")
            if not found and os.path.isfile(log) and "FAILED TO BIND TO PORT" in open(log, encoding="utf-8", errors="replace").read():
                s = Session(root, i + 500, "A", engine, [(n, 0) for n in group], java, template, env)
                s.run()
                found, bad = s.results, s.problems + ["port taken, ran again as s%d" % (i + 500)]
        except Exception as e:
            bad = ["%s: %s" % (type(e).__name__, e)]
        with cond:
            for r in found:
                r["faults"] = faults(r)
                results.append(r)
                print("%s %s (s%02d) %.0f a minute per bot %s" % ("FAIL" if r["faults"] else "ok  ", r["case"], i, speed(r), " | ".join(r["faults"])[:300]), flush=True)
            problems.extend("s%02d: %s" % (i, b) for b in bad)
            problems.extend("s%02d: %s has no result" % (i, n) for n in sorted(set(group) - {r["case"] for r in found}))
            state["bots"] -= CASES[group[0]]["bots"]
            state["servers"] -= 1
            save()
            cond.notify_all()

    threads, waiting = [], list(enumerate(todo))
    while waiting:
        with cond:
            fit = next((x for x in waiting if state["servers"] < a.servers and (state["bots"] + CASES[x[1][0]]["bots"] <= a.max_bots or not state["bots"])), None)
            if not fit:
                cond.wait(5)
                continue
            waiting.remove(fit)
            state["bots"] += CASES[fit[1][0]]["bots"]
            state["servers"] += 1
        t = threading.Thread(target=work, args=fit)
        t.start()
        threads.append(t)
        time.sleep(1.5)
    for t in threads:
        t.join()
    save()
    print(report(a.run))
    sys.exit(any(r["faults"] for r in results) or len(results) != len(names))


def load(name):
    return json.load(open(os.path.join(ROOT, name, "results.json"), encoding="utf-8"))


def report(name):
    d = load(name)
    rs, kinds = d["results"], collections.Counter()
    for r in rs:
        kinds.update(r["differs"])
    blocks = sum(CASES[r["case"]]["blocks"] for r in rs)
    L = ["# Build run %s" % name, "", "Commit %s, %s, %s minutes." % (d["meta"]["commit"], d["meta"]["started"], d["meta"]["minutes"]), "",
         "%d of %d schematics right, %d blocks, %.0f blocks per bot-minute." % (sum(not r["faults"] for r in rs), len(d["meta"]["asked"]), blocks,
                                                                                    blocks / max(0.01, sum(CASES[r["case"]]["blocks"] / max(0.01, speed(r)) for r in rs))), "",
         "Differences: " + ", ".join("%d %s" % (n, k) for k, n in kinds.most_common()), ""]
    L += ["- PROBLEM %s" % p for p in d["meta"].get("problems", [])] + ["", "## Failed", ""]
    L += ["- %s (%s, %d bots, %s): %s" % (r["case"], r["session"], r["bots"], CASES[r["case"]]["file"], " | ".join(r["faults"])) for r in sorted(rs, key=lambda r: r["case"]) if r["faults"]]
    text = "\n".join(L) + "\n"
    open(os.path.join(ROOT, name, "report.md"), "w", encoding="utf-8").write(text)
    return text


SMOKE = r"Small_cube|AND-gate|SR-latch|Full-adder|Loader|unloader|track-2x2|standart_iron_beacon|copper-gohlem|Crane_modified_red|flat_stonebrick|mod-farm"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["list", "run", "report", "compare"])
    ap.add_argument("name", nargs="*")
    ap.add_argument("--run")
    ap.add_argument("--set", default="folder,redstone,made")
    ap.add_argument("--turn", default="0", help="quarter turns, e.g. 0,1,2,3: each schematic once per turn")
    ap.add_argument("--only")
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--tricky", action="store_true", help="only schematics with directions, settings, fluids or hanging blocks")
    ap.add_argument("--failed", metavar="RUN")
    ap.add_argument("--max-bots", type=int, default=512)
    ap.add_argument("--servers", type=int, default=16)
    ap.add_argument("--cpus", type=int, default=4)
    ap.add_argument("--patience", type=float, default=1.0, help="times the usual time limits: does a build that ran out of time get there at all?")
    ap.add_argument("--session", type=int, default=1500, help="time limits of the cases that share a server, in seconds")
    ap.add_argument("--trace", action="store_true", help="a line per click in engine.log")
    ap.add_argument("--engine")
    ap.add_argument("--java")
    a = ap.parse_args()
    if a.name and a.cmd != "list":
        m = load(a.name[-1])["meta"]
        a.set, a.turn = m["sets"], m["turns"]
    cases([s for s in a.set.split(",") if os.path.isdir(SETS[s])], [int(t) for t in a.turn.split(",")])
    for c in CASES.values():
        c["seconds"] = int(c["seconds"] * a.patience)
    if a.cmd == "report":
        return print(report(a.name[0]))
    if a.cmd == "compare":
        old, new = ({r["case"]: r for r in load(n)["results"]} for n in a.name)
        for n in CASES:
            if n in old and n in new:
                print("%-52s %6d blocks %7.0f -> %7.0f a bot-minute  %s -> %s" % (n, CASES[n]["blocks"], speed(old[n]), speed(new[n]),
                                                                                  *("FAIL" if r[n]["faults"] else "ok" for r in (old, new))))
        return
    names = [n for n in CASES if not a.only or re.search(a.only, n)]
    if a.smoke:
        names = [n for n in names if re.search(SMOKE, n)]
    if a.tricky:
        names = [n for n in names if CASES[n]["tricky"]]
    if a.failed:
        d = load(a.failed)
        good = {r["case"] for r in d["results"] if not r["faults"]}
        names = [n for n in names if n in d["meta"]["asked"] and n not in good]
    if a.cmd == "list":
        for n in names:
            c = CASES[n]
            print("%-52s %6d blocks %2d bots %5d s  %s" % (n, c["blocks"], c["bots"], c["seconds"], c["file"]))
        return print(len(names), "schematics,", sum(CASES[n]["blocks"] for n in names), "blocks")
    if not a.run or not names:
        sys.exit("give --run a name, and cases that exist")
    run(a, names)


if __name__ == "__main__":
    main()

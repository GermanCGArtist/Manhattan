"""The 500 tunnel cases: Fleet jobs that dig a tunnel, with every shape, ground, fleet and trouble (docs/TEST_SUITE.md).

    python tests/suite/tunnel_check.py list [--group hill] [--only REGEX]
    python tests/suite/tunnel_check.py run --run NAME [--smoke | --group a,b | --only REGEX | --failed RUN] [--max-bots 256]
    python tests/suite/tunnel_check.py report NAME
    python tests/suite/tunnel_check.py status             # every full round and the clean streak

A case passes when nothing is left in the tunnel, no block outside it was dug, no bot dug into it from above, no floor
cell is dark, no bot stood still for two minutes and no bot died (mob cases: at most one death per four bots). Cases
that must be refused pass when nothing at all was dug. Ids and seeds are fixed. Results: tmp/suite/tunnels/<run>.
"""
import argparse, collections, hashlib, json, os, random, re, shutil, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import experiments  # noqa: E402
import round as rounds  # noqa: E402
import server_run  # noqa: E402
import tunnel_sites  # noqa: E402

ROOT = os.path.join(REPO, "tmp", "suite", "tunnels")
STUCK_S = 120
PICK = experiments.PICK
TOOLS = ["give @a " + PICK, "give @a diamond_shovel[unbreakable={},enchantments={efficiency:5}]", "give @a diamond_axe[unbreakable={}]",
         "give @a cooked_beef 32", "give @a cobblestone 64"]
GEAR = ["item replace entity @a armor.head with iron_helmet[unbreakable={}]", "item replace entity @a armor.chest with iron_chestplate[unbreakable={}]",
        "item replace entity @a armor.legs with iron_leggings[unbreakable={}]", "item replace entity @a armor.feet with iron_boots[unbreakable={}]",
        "give @a diamond_sword[unbreakable={}]", "give @a shield[unbreakable={}]"]

# ---- shapes: a profile is a list of (v0, v1, y0, y1), across the tunnel and up from its floor ------------------------


def rect(w, h):
    return [(0, w - 1, 0, h - 1)]


METRO = [(2, 6, 0, 7), (7, 7, 2, 6), (1, 1, 2, 6), (8, 8, 3, 5), (0, 0, 3, 5), (4, 4, 8, 8)]
ROAD = [(1, 13, 0, 7), (0, 0, 1, 5), (14, 14, 1, 5), (2, 12, 8, 8), (5, 9, 9, 9)]
ARCH = [(1, 5, 0, 5), (0, 0, 1, 4), (6, 6, 1, 4)]
PROFILES = {"3x3": rect(3, 3), "3x4": rect(3, 4), "4x4": rect(4, 4), "5x4": rect(5, 4), "5x5": rect(5, 5), "7x5": rect(7, 5), "6x7": rect(6, 7),
            "arch": ARCH, "metro": METRO, "road": ROAD}


def width(p):
    return max(b[1] for b in p) + 1


def height(p):
    return max(b[3] for b in p) + 1


def cells(p):
    return len({(v, y) for v0, v1, y0, y1 in p for v in range(v0, v1 + 1) for y in range(y0, y1 + 1)})


class Tunnel(experiments.Ground):
    """A tunnel case's ground. (u, v, y): along the tunnel, across it, up from its floor."""

    def begin(self, axis, profile, length):
        self.axis, self.p_, self.length = axis, PROFILES[profile], length
        self.setup, self.work, self.lo, self.hi = [], [], None, None

    site = None

    def at(self, u, v, y):
        if self.site:  # a place in a generated world
            s, u = self.site, u * self.site["way"]
            x, z = (u, v) if self.axis == "x" else (v, u)
            return s["x"] + x - self.x, s["y"] + y - experiments.G, s["z"] + z
        x, z = (u, v) if self.axis == "x" else (v, u)
        return x + 40, y, z + 40

    def grow(self, *cs):
        for c in cs:
            self.lo = c if self.lo is None else tuple(map(min, self.lo, c))
            self.hi = c if self.hi is None else tuple(map(max, self.hi, c))

    def put(self, u0, v0, y0, u1, v1, y1, block, mode=""):
        """A box of blocks, cut into pieces one fill command takes."""
        a, b = self.at(u0, v0, y0), self.at(u1, v1, y1)
        a, b = tuple(map(min, a, b)), tuple(map(max, a, b))
        self.grow(a, b)
        side = 0 if b[0] - a[0] >= b[2] - a[2] else 2
        other = (b[1] - a[1] + 1) * (b[2 - side] - a[2 - side] + 1)
        step, i = max(1, 32768 // other), a[side]
        while i <= b[side]:
            j = min(b[side], i + step - 1)
            p, q = list(a), list(b)
            p[side], q[side] = i, j
            self.setup.append(self.fill(tuple(p), tuple(q), block) + mode)
            i = j + 1

    def dig(self, u0, u1, v=0, y=0, profile=None):
        """This part of the tunnel is work."""
        for v0, v1, y0, y1 in profile or self.p_:
            a, b = self.at(u0, v + v0, y + y0), self.at(u1, v + v1, y + y1)
            self.grow(a, b)
            self.work.append((tuple(map(min, a, b)), tuple(map(max, a, b))))

    def blob(self, u, v, y, ru, rv, ry, block):
        """A rounded lump (or cave, of air) round a place: three boxes."""
        self.put(u - ru, v - rv // 2, y - ry // 2, u + ru, v + rv // 2, y + ry // 2, block)
        self.put(u - ru // 2, v - rv, y - ry // 2, u + ru // 2, v + rv, y + ry // 2, block)
        self.put(u - ru // 2, v - rv // 2, y - ry, u + ru // 2, v + rv // 2, y + ry, block)

    def hill(self, rng, cover, back, margin=8, ground="stone"):
        """The hill over the tunnel: from its mouth at u = 0 to its other end, or 10 past it (no way out there)."""
        w, top = width(self.p_), height(self.p_) + cover - 1
        u1 = self.length - 1 + (10 if back == "closed" else 0)
        self.top, self.u1 = top, u1
        self.put(0, -margin, 0, u1, w - 1 + margin, top, ground)
        self.put(0, -margin, top, u1, w - 1 + margin, top, "grass_block")
        for _ in range(self.length // 10):
            b = rng.choice(["dirt", "andesite", "granite", "tuff", "coal_ore", "iron_ore", "deepslate"])
            u, v = rng.randrange(3, max(4, u1 - 3)), rng.randrange(-margin + 3, w + margin - 3)
            self.blob(u, v, rng.randrange(2, max(3, top - 2)), 2, 2, 2 if top > 6 else 1, b)

    def finish(self, copies=0, chunk=16, start=None, torches=True, gear=False, night=False, spawn=False, difficulty="peaceful", actions=(), places=None,
               survival=None, want="done", deaths=0, open_=False, tunnel=None, checks=()):
        boxes = [self.box(*b) for b in self.work]
        areas, tasks, sections = {}, [], []
        # as an export gives it: every copy of the module its own area and task
        groups = collections.OrderedDict()
        for b in self.work:
            i = 0 if self.axis == "x" else 2
            for k in range(0, 1) if not copies else range(b[0][i] // copies, b[1][i] // copies + 1):
                a, c = list(b[0]), list(b[1])
                if copies:
                    a[i], c[i] = max(a[i], k * copies), min(c[i], k * copies + copies - 1)
                groups.setdefault(k, []).append(self.box(tuple(a), tuple(c)))
        own = getattr(self, "case_tasks", None)
        for n, bs in enumerate(own or groups.values()):
            t = "t%d" % n if copies or own else "t"
            areas[t] = bs
            tasks.append(dict({"id": t, "kind": "CLEAR_AREA", "areaName": t}, **({"tunnel": tunnel} if tunnel else {})))
            sections += ["%s/%d,%d" % (t, x, z) for x, z in sorted({(chunk * i, chunk * j) for b in bs for i in range(b[0] // chunk, b[3] // chunk + 1)
                                                                  for j in range(b[2] // chunk, b[5] // chunk + 1)})]
        start = start or self.at(-18, width(self.p_) // 2, 0)
        self.grow(start)
        x0, z0, x1, z1 = self.x + self.lo[0], self.lo[2], self.x + self.hi[0], self.hi[2]
        here = self.p(*start)
        sv = {"want": {"diamond_pickaxe": 1}, "sleepEnabled": False}
        sv.update(survival or {})
        load = ["?forceload add %d %d %d %d" % (x, z0 - 28, min(x + 127, x1 + 28), z1 + 28) for x in range(x0 - 28, x1 + 29, 128)]
        before = ["tick rate 20", "difficulty " + ("peaceful" if difficulty == "peaceful" and not spawn else difficulty), "gamerule keep_inventory true",
                  "gamerule block_drops true", "gamerule spawn_mobs %s" % str(spawn).lower(), "gamerule advance_time false", "gamerule random_tick_speed 0",
                  "time set " + ("midnight" if night else "noon"), "weather clear", "?kill @e[type=!player]", "?forceload remove all"] + load + [
                  "?clear @a", "?effect clear @a", "effect give @a instant_health 1 5", "tp @a " + here, "spawnpoint @a " + here]
        after = []
        if self.bots > 2 and not self.site:
            after.append("spreadplayers %d %d 1 9 false @a" % (self.x + start[0], start[2]))
        kit = TOOLS + (["give @a torch 64"] if torches else []) + (GEAR if gear else [])
        self.case = {"name": self.name, "seconds": self.seconds, "work": boxes, "checks": list(checks), "tunnel": True,
                     "watch": [x0 - 12, experiments.G + (min(self.lo[1], 0) - 4 if not self.site else self.lo[1] - 10), z0 - 12, x1 + 12,
                               experiments.G + self.hi[1] + (8 if not self.site else 24), z1 + 12],
                     "setup": before + self.setup + after + kit, "actions": list(actions), "sections": sections,
                     "project": {"id": self.name, "chunkSize": chunk, "places": dict({"areas": areas}, **(places or {})), "survival": sv, "tasks": tasks}}
        if open_:
            self.case["open"] = True


# ---- the cases -------------------------------------------------------------------------------------------------------

CASES = collections.OrderedDict()


def add(group, build, bots, length, profile, seconds=None, seed=None, env=None, want="done", deaths=0, monsters=False, **args):
    n = sum(c["group"] == group for c in CASES.values()) + 1
    name = "%s-%03d" % (group, n)
    p = PROFILES[profile]
    # one face takes a bot per 5 of width; two ends
    hands = min(bots, 2 * -(-width(p) // 5))
    CASES[name] = {"group": group, "bots": bots, "seconds": seconds or int(300 + 1.5 * length * cells(p) / hands), "f": build, "seed": seed, "env": env or {}, "want": want,
                   "deaths": deaths, "monsters": monsters, "args": dict(args, length=length, profile=profile), "category": "tunnel", "delay": 0, "reps": 1}
    return name


def rng_of(g):
    return random.Random("tunnel/" + g.name)


def b_hill(g, length, profile, axis, cover, back, copies=0, chunk=16, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    g.hill(rng, cover, back)
    g.dig(0, length - 1)
    g.finish(copies, chunk, **more)


def b_cave(g, length, profile, axis, cover, back, caves, valley, copies=0, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    g.hill(rng, cover, back, margin=12)
    w, h = width(g.p_), height(g.p_)
    for i in range(caves):
        u = int((i + 1) * length / (caves + 1)) + rng.randrange(-2, 3)
        kind = rng.choice(["through", "side", "over", "under_way"])
        v, y = {"through": (w // 2, h // 2), "side": (rng.choice([-2, w + 1]), h // 2), "over": (w // 2, h + 1), "under_way": (w // 2, 1)}[kind]
        g.blob(u, v, max(2, min(y, g.top - 4)), rng.randrange(3, 6), rng.randrange(3, 6), 2, "air")
    if valley:
        u = length // 2
        g.put(u - valley // 2, -12, 0, u + valley // 2, w + 11, g.top, "air")
    g.dig(0, length - 1)
    g.finish(copies, **more)


def b_fluid(g, length, profile, axis, cover, back, what, where, copies=0, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    g.hill(rng, cover, back, margin=9)
    w, h = width(g.p_), height(g.p_)
    for u in range(8, length - 5, 14):
        if where == "roof":
            g.put(u, 0, h, u + 4, w - 1, h + 1, what)
        elif where == "side":
            g.put(u, w, 0, u + 4, w + 2, min(h, 3), what)
        else:
            g.put(u, 0, 0, u + 3, w - 1, min(h, 3) - 1, what)
    g.dig(0, length - 1)
    g.finish(copies, **more)


def b_mobs(g, length, profile, axis, cover, back, caves, pack, wave, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    g.hill(rng, cover, back, margin=12)
    w, h = width(g.p_), height(g.p_)
    spots = []
    for i in range(caves):
        u = int((i + 1) * length / (caves + 1))
        v = rng.choice([-3, w + 2])
        g.blob(u, v, 2, 4, 4, 2, "air")
        spots.append(g.at(u, v, 1))
    g.dig(0, length - 1)
    kinds = rng.choices(["zombie", "skeleton", "spider", "creeper"], [4, 3, 2, 1], k=pack)
    if spots:
        g.setup += [g.summon(m, *spots[i % len(spots)]) for i, m in enumerate(kinds)]
        actions = []
    else:
        mouth = g.at(-6, w // 2, 0)
        actions = [{"left": 1 - 0.8 * (i + 1) / (wave + 1), "run": [g.summon(m, *mouth) for m in kinds]} for i in range(wave)]
    g.finish(gear=True, night=True, spawn=True, difficulty="normal", actions=actions, **more)


def b_bend(g, length, profile, axis, cover, shape, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    w, h, a = width(g.p_), height(g.p_), length // 2
    if shape == "corner":
        g.put(0, -8, 0, a + w + 7, a + w - 1, h + cover - 1, "stone")
        g.dig(0, a + w - 1, profile=rect(w, h))
        c, d = g.at(a, w, 0), g.at(a + w - 1, w + a - 1, h - 1)
        g.work.append((tuple(map(min, c, d)), tuple(map(max, c, d))))
    elif shape == "zigzag":
        steps = length // 8
        g.put(0, -8, 0, length - 1, w + 7 + steps, h + cover - 1, "stone")
        for i in range(steps):
            g.dig(8 * i, 8 * i + 7 if i < steps - 1 else length - 1, v=i, profile=rect(w, h))
    elif shape == "slope":
        steps = length // 6
        g.put(0, -8, 0, length - 1, w + 7, h + cover - 1 + steps, "stone")
        g.put(length, -8, 0, length + 30, w + 7, steps - 2, "stone")
        for i in range(steps):
            g.dig(6 * i, 6 * i + 5 if i < steps - 1 else length - 1, y=i, profile=rect(w, h))
    else:  # crossing
        g.put(0, -a - 4, 0, length - 1, w + a + 3, h + cover - 1, "stone")
        g.dig(0, length - 1, profile=rect(w, h))
        c, d = g.at(a, -a - 4, 0), g.at(a + w - 1, w + a + 3, h - 1)
        g.work.append((tuple(map(min, c, d)), tuple(map(max, c, d))))
    g.finish(**more)


def b_trouble(g, length, profile, axis, cover, what, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    g.hill(rng, cover, "open")
    g.dig(0, length - 1)
    w, args = width(g.p_), {}
    chest = g.at(-12, w + 3, 0)
    act = {"death": {"left": 0.6, "run": ["kill @a[limit=1]"]}, "kick": {"left": 0.6, "kick": True}, "engine": {"left": 0.6, "do": "engine"},
           "server": {"left": 0.6, "do": "server"}}.get(what)
    if act:
        args["actions"] = [act]
    if what == "death":
        args["deaths"] = 1
    if what == "chest":
        g.setup += g.chest(*chest, "torch 64", "torch 64", "diamond_pickaxe", "cobblestone 64")
        args.update(torches=False, places={"toolChest": g.xyz(*chest)}, survival={"want": {"diamond_pickaxe": 1}})
    if what == "empty_chest":
        g.setup += g.chest(*chest)
        args.update(torches=False, places={"toolChest": g.xyz(*chest)})
    if what == "protected":
        # a building right beside and over the tunnel: untouched
        a, b = g.at(length // 3, w, 0), g.at(length // 2, w + 6, height(g.p_) + 2)
        args["places"] = {"protectedAreas": {"house": [g.box(tuple(map(min, a, b)), tuple(map(max, a, b)))]}}
    args.update(more)
    g.finish(**args)


def b_refuse(g, length, profile, axis, what, **more):
    rng = rng_of(g)
    g.begin(axis, profile, length)
    w, h = width(g.p_), height(g.p_)
    if what in ("buried", "old"):
        g.put(-10 if what == "buried" else 0, -8, 0, length + 9, w + 7, h + 5, "stone")
        g.dig(0, length - 1)
        g.finish(start=g.at(-24, w // 2, 0), **more)
    else:  # a trench or a pit: dug as before, from the top
        g.put(0, -4, 0, length - 1, w + 3, h - 1, "stone")
        g.dig(0, length - 1)
        g.finish(open_=True, **more)


def b_terrain(g, length, profile, axis, site, copies=0, **more):
    """Through generated ground as it is (caves, water and all); in flat land a ramp leads down to the tunnel."""
    g.site = site
    g.begin(axis, profile, length)
    w = width(g.p_)
    g.dig(0, length - 1)
    if site["ramp"]:
        # by a river or the sea the entrance is lined, as whoever dug it would: cut bare into the bed, it flooded
        for fluid in (" replace water", " replace lava"):
            g.put(-site["ramp"] - 2, -2, -1, 1, w + 1, site["ramp"] + 2, "stone", fluid)
    for i in range(site["ramp"] + 1):
        # a step down each block, open to the sky
        u = i - site["ramp"] - 1
        y = site["ramp"] - i
        g.put(u, 0, y, u, w - 1, site["ramp"] + 6, "air")
        g.put(u, 0, y - 1, u, w - 1, y - 1, "stone")
    s = site["start"]
    start = (s[0] - g.x, s[1] - experiments.G, s[2])
    g.setup.append("setblock %s stone" % g.p(start[0], start[1] - 1, start[2]))
    # (the bots break no leaves outside the tunnel: not in the middle of a tree)
    for tree in ("#leaves", "#logs"):
        g.setup.append("fill %s %s air replace %s" % (g.p(start[0] - 3, start[1], start[2] - 3), g.p(start[0] + 3, start[1] + 14, start[2] + 3), tree))
    # (what is there already is no error)
    g.setup = ["?" + c if c.startswith(("fill ", "setblock ")) else c for c in g.setup]
    g.finish(copies, start=start, **more)


def b_real(g, length, profile, axis, which, **more):
    """A tunnel the project really has, box by box as Heavymatica exported it, copy by copy its own task. The ground is
    rebuilt from the export's counts: a copy that was all rock lies under a hill, one that was partly air is a dip whose
    ground reaches as high into the tunnel as the count says (tunnel_real.json)."""
    copies = json.load(open(os.path.join(HERE, "tunnel_real.json")))[which]
    g.begin(axis, profile, length)
    w, h = width(g.p_), height(g.p_)
    for i, c in enumerate(copies):
        rock, rows = 1 - c["air"] / c["cells"], [0] * h
        for b in c["boxes"]:
            for y in range(b[1], b[4] + 1):
                rows[y] += (b[3] - b[0] + 1) * (b[5] - b[2] + 1)
            g.work.append((g.at(b[2], b[0], b[1]), g.at(b[5], b[3], b[4])))
        z0, z1 = min(b[2] for b in c["boxes"]), max(b[5] for b in c["boxes"])
        if rock > 0.85:
            top = h + 4 + (3 * i) % 7
        else:
            top, seen = -1, 0
            while top < h - 1 and seen + rows[top + 1] / 2 < rock * sum(rows):
                top += 1
                seen += rows[top]
        if top >= 0:
            g.put(z0, -14, 0, z1, w + 13, top, "stone")
            g.put(z0, -14, top, z1, w + 13, top, "grass_block")
    g.case_tasks = [[g.box(g.at(b[2], b[0], b[1]), g.at(b[5], b[3], b[4])) for b in c["boxes"]] for c in copies]
    g.finish(**more)


def cases():
    if CASES:
        return CASES
    experiments.CASES = CASES  # (its Session looks the cases up there)
    experiments.Ground = Tunnel
    r = random.Random(20261225)
    small, mid, big = ["3x3", "3x4", "4x4", "5x4"], ["5x5", "7x5", "6x7", "arch"], ["metro", "road"]
    lens = {"s": [16, 20, 24, 32, 40], "m": [48, 64, 80], "l": [120, 160, 220, 290]}

    def base(i, sizes=(5, 3, 2), lengths=(6, 3, 1)):
        prof = r.choice(r.choices([small, mid, big], sizes)[0])
        n = r.choice(lens[r.choices("sml", lengths)[0]])
        if prof == "road":
            n = min(n, 64)
        if prof == "metro":
            n = min(n, 120)
        n = max(n, 3 * width(PROFILES[prof]) + 3)
        bots = r.choice([2, 4, 4, 8, 8, 16]) if prof not in big else r.choice([4, 8, 16, 32])
        return dict(profile=prof, length=n, bots=bots, axis="xz"[i % 2], cover=r.choice([2, 3, 4, 6, 9]))

    for i in range(120):
        k = base(i)
        if i in (30, 60, 90):  # the longest, small and wide
            k.update(profile=["3x3", "5x5", "metro"][i // 30 - 1], length=290, bots=16)
        add("hill", b_hill, back="closed" if i % 3 == 0 else "open", copies=10 if i % 4 == 1 else 0, chunk=32 if i % 5 == 2 else 16, **k)
    for i in range(60):
        k = dict(base(i), cover=r.choice([4, 6, 9]))
        valley = r.choice([7, 11, 15]) if i % 3 == 0 else 0
        k["length"] = max(k["length"], 32 + 2 * valley)
        add("cave", b_cave, back="closed" if i % 4 == 0 else "open", caves=r.choice([1, 2, 3]) if not valley else i % 2, valley=valley, copies=10 if i % 5 == 1 else 0, **k)
    for i in range(60):
        k = dict(base(i, lengths=(7, 3, 0)), cover=r.choice([4, 6]))
        k["length"] = max(k["length"], 24)
        add("ground", b_fluid, back="closed" if i % 4 == 0 else "open", what=["water", "lava", "gravel", "sand"][i % 4], where=["roof", "side", "way"][i // 4 % 3], **k)
    for i in range(60):
        k = dict(base(i, sizes=(5, 4, 1), lengths=(6, 4, 0)), cover=r.choice([4, 6]))
        k["bots"] = max(4, k["bots"])
        k["length"] = max(k["length"], 24)
        caves = r.choice([1, 2]) if i % 2 else 0
        add("mobs", b_mobs, back="open", caves=caves, pack=r.choice([2, 4, 6]), wave=1 + i % 3, monsters=True, deaths=max(1, k["bots"] // 4), **k)
    for i in range(30):
        shape = ["corner", "zigzag", "slope", "crossing"][i % 4]
        add("bend", b_bend, bots=r.choice([2, 4, 8, 16]), length=r.choice([32, 40, 48, 64]), profile=r.choice(["3x3", "3x4", "4x4", "5x4", "5x5"]), axis="xz"[i // 4 % 2],
            cover=r.choice([3, 5]), shape=shape)
    for i in range(30):
        k = dict(base(i, lengths=(5, 5, 0)), cover=r.choice([3, 5]))
        what = ["death", "kick", "engine", "server", "chest", "empty_chest", "protected"][i % 7]
        add("trouble", b_trouble, what=what, want="no_torches" if what == "empty_chest" else "done", deaths=int(what == "death"), **k)
    if os.path.isfile(tunnel_sites.SITES):
        for i, s in enumerate(json.load(open(tunnel_sites.SITES))):
            add("terrain", b_terrain, s["bots"], s["length"], s["profile"], seed=s["seed"], axis=s["axis"], site=s, copies=10 if i % 6 == 2 else 0)
    for i in range(20):
        what = ["buried", "trench", "pit", "old"][i % 4]
        k = dict(bots=r.choice([2, 4, 8]), axis="xz"[i // 4 % 2], profile=r.choice(["3x3", "4x4", "5x4", "5x5"]), length=r.choice([20, 24, 32]))
        if what == "pit":
            k["length"] = width(PROFILES[k["profile"]]) + 3
        add("refuse", b_refuse, what=what, want="untouched" if what in ("buried", "old") else "open", seconds=60 if what in ("buried", "old") else None,
            env={"MANHATTAN_NO_TUNNEL": "1"} if what == "old" else None, **k)
    # over and above the 500
    add("real", b_real, 16, 290, "metro", which="metro", axis="z")
    add("real", b_real, 16, 280, "road", which="road", axis="z")
    return CASES


SMOKE = 24


def smoke():
    """A mixed few: every group, short ones, always the same."""
    by = collections.OrderedDict()
    for n, c in cases().items():
        if c["seconds"] <= 900:
            by.setdefault(c["group"], []).append(n)
    out, i = [], 0
    while len(out) < SMOKE:
        for ns in by.values():
            if i * 7 < len(ns) and len(out) < SMOKE:
                out.append(ns[i * 7])
        i += 1
    return out


# ---- the verdict -----------------------------------------------------------------------------------------------------

def faults(r):
    """What is wrong with a result; empty: the case passed."""
    c, out = CASES[r["case"]], []
    if r["failed_commands"]:
        out.append("SETUP " + r["failed_commands"][0])
    if r["dug_outside"]:
        out.append("%d dug outside: %s" % (r["dug_outside"], "; ".join(r["dug_outside_places"][:2])))
    if c["want"] == "untouched":
        if r["left"] != r["work"]:
            out.append("%d blocks dug, none expected" % (r["work"] - r["left"]))
        return out
    if r["ended"] != "done":
        out.append("not finished in %d s" % CASES[r["case"]]["seconds"])
    if r["left"]:
        out.append("%d of %d left" % (r["left"], r["work"]))
    if r["sections_not_done"]:
        out.append("%d sections not done: %s" % (len(r["sections_not_done"]), r["sections_not_done"][0]))
    if len(r["deaths"]) > c["deaths"]:
        out.append("%d deaths (%s)" % (len(r["deaths"]), ", ".join(sorted({"%s by %s" % (d.get("cause"), d.get("killer")) for d in r["deaths"]}))))
    if r["stuck_s"] >= STUCK_S:
        out.append("stuck %d s: %s" % (r["stuck_s"], "; ".join(r["stuck_bots"][:2])))
    if c["want"] != "open":
        if r["dug_from_above"]:
            out.append("%d dug from above: %s" % (r["dug_from_above"], r["dug_from_above_places"][0]))
        if r["dark"] and c["want"] != "no_torches":
            out.append("%d of %d floor cells dark: %s" % (r["dark"], r["floor"], r["dark_places"][0]))
    if r["failed_checks"]:
        out.append("check failed: " + r["failed_checks"][0])
    return out


# ---- running ---------------------------------------------------------------------------------------------------------

class Session(experiments.Session):
    """A server and an Engine for some cases of one kind of world, fleet and environment."""

    def __init__(self, root, number, names, engine, java, template, env):
        first = CASES[names[0]]
        super().__init__(root, number, "A", engine, [(n, 0) for n in names], java, template, dict(env, **first["env"]))
        if first["seed"] is not None:
            shutil.copytree(tunnel_sites.world_dir(first["seed"]), os.path.join(self.dir, "world"))
            p = os.path.join(self.dir, "server.properties")
            text = open(p).read().replace("level-type=minecraft\\:flat", "level-type=minecraft\\:normal").replace("level-seed=\n", "level-seed=%d\n" % first["seed"])
            open(p, "w").write(text)
        if first["monsters"]:
            p = os.path.join(self.dir, "server.properties")
            s = open(p).read().replace("spawn-monsters=false", "spawn-monsters=true")
            open(p, "w").write(s)


def plan(names, per_server):
    """Lists of cases that share a server: the same world, fleet and environment, the longest first."""
    groups = collections.OrderedDict()
    for n in names:
        c = CASES[n]
        groups.setdefault((c["seed"], c["bots"], c["monsters"], json.dumps(c["env"])), []).append(n)
    out = []
    for g in groups.values():
        k = -(-len(g) // per_server)
        g.sort(key=lambda n: -CASES[n]["seconds"])
        loads = [[] for _ in range(k)]
        for n in g:
            min(loads, key=lambda l: sum(CASES[x]["seconds"] for x in l)).append(n)
        out += loads
    out.sort(key=lambda l: -sum(CASES[x]["seconds"] for x in l))
    return out


def build_of(engine):
    return {"engine": rounds.digest([engine]),
            "jars": rounds.digest(os.path.join(server_run.LIBS, j) for j in os.listdir(server_run.LIBS)
                                  if j.endswith(".jar") and "sources" not in j),
            "cases": rounds.digest([os.path.join(HERE, "tunnel_check.py")])}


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
    git = lambda *x: subprocess.run(["git", "-C", REPO] + list(x), capture_output=True, text=True).stdout.strip()
    meta = {"run": a.run, "started": time.strftime("%Y-%m-%d %H:%M"), "commit": git("rev-parse", "--short", "HEAD") + ("+" if git("status", "--porcelain", "-uno") else ""),
            "build": build_of(engine), "asked": names, "machine": experiments.machine()}
    tunnel_sites.generate(sorted({CASES[n]["seed"] for n in names if CASES[n]["seed"] is not None}), a.java)
    todo = plan(names, a.per_server)
    print("%d cases on %d servers, %d bots and %d servers at once" % (len(names), len(todo), a.max_bots, a.servers), flush=True)
    t0, results, problems, cond = time.time(), [], [], threading.Condition()
    state = {"bots": 0, "servers": 0}

    def save():
        json.dump({"meta": dict(meta, problems=problems, minutes=round((time.time() - t0) / 60, 1)), "results": results}, open(os.path.join(root, "results.json"), "w"), indent=1)

    def work(i, group):
        found, bad = [], []
        try:
            s = Session(root, i, group, engine, java, template, env)
            s.run()
            found, bad = s.results, s.problems
        except Exception as e:
            bad = ["%s: %s" % (type(e).__name__, e)]
        with cond:
            for r in found:
                r["faults"] = faults(r)
                results.append(r)
                if r["faults"]:
                    print("FAIL %s (s%02d): %s" % (r["case"], i, " | ".join(r["faults"])[:300]), flush=True)
            problems.extend("s%02d: %s" % (i, b) for b in bad)
            problems.extend("s%02d: %s has no result" % (i, n) for n in sorted(set(group) - {r["case"] for r in found}))
            state["bots"] -= CASES[group[0]]["bots"]
            state["servers"] -= 1
            save()
            cond.notify_all()

    threads = []
    waiting = list(enumerate(todo))
    while waiting:
        with cond:
            fit = next((x for x in waiting if state["servers"] < a.servers and (state["bots"] + CASES[x[1][0]]["bots"] <= a.max_bots or state["bots"] == 0)), None)
            if not fit:
                cond.wait(5)
                continue
            waiting.remove(fit)
            state["bots"] += CASES[fit[1][0]]["bots"]
            state["servers"] += 1
        t = threading.Thread(target=work, args=fit)
        t.start()
        threads.append(t)
        time.sleep(1.5)  # (servers that start together all wait for the disk)
    for t in threads:
        t.join()
    save()
    if len(names) == len(CASES):
        ok = sum(not r["faults"] for r in results)
        with open(os.path.join(ROOT, "rounds.jsonl"), "a", encoding="utf-8") as f:
            f.write(json.dumps({"run": a.run, "started": meta["started"], "git": meta["commit"], "build": meta["build"], "pass": ok, "total": len(CASES),
                                "minutes": round((time.time() - t0) / 60, 1), "clean": ok == len(CASES)}) + "\n")
    print(report(a.run))
    sys.exit(any(r["faults"] for r in results) or len(results) != len(names))


def load(name):
    return json.load(open(os.path.join(ROOT, name, "results.json"), encoding="utf-8"))


def report(name):
    d = load(name)
    L = ["# Tunnel run %s" % name, "", "Commit %s, %s, %s minutes. Build %s." % (d["meta"]["commit"], d["meta"]["started"], d["meta"].get("minutes"), d["meta"]["build"]), "",
         "| group | passed | dug outside | from above | left | dark cells | deaths | blocks per bot-minute |", "|---|---|---|---|---|---|---|---|"]
    by = collections.OrderedDict((c["group"], []) for c in CASES.values())
    for r in d["results"]:
        by[CASES[r["case"]]["group"]].append(r)
    for g, rs in list(by.items()) + [("all", d["results"])]:
        if not rs:
            continue
        s = lambda k: sum(r[k] for r in rs)
        mins = sum(r["bots"] * (r["end_ms"] - r["start_ms"]) / 60000 for r in rs)
        L.append("| %s | %d/%d | %d | %d | %d | %d | %d | %.0f |" % (g, sum(not r["faults"] for r in rs), len(rs), s("dug_outside"), s("dug_from_above"),
                 sum(r["left"] for r in rs if CASES[r["case"]]["want"] != "untouched"), s("dark"), sum(len(r["deaths"]) for r in rs), sum(r["work"] - r["left"] for r in rs) / max(mins, 0.01)))
    for p in d["meta"].get("problems", []):
        L.append("- PROBLEM %s" % p)
    L += ["", "## Failed", ""]
    for r in sorted(d["results"], key=lambda r: r["case"]):
        if r["faults"]:
            c = CASES[r["case"]]
            L.append("- %s (%s, %d bots, %s %s): %s" % (r["case"], r["session"], r["bots"], c["args"]["profile"], c["args"]["length"], " | ".join(r["faults"])))
    text = "\n".join(L) + "\n"
    open(os.path.join(ROOT, name, "report.md"), "w", encoding="utf-8").write(text)
    return text


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["list", "run", "report", "status"])
    ap.add_argument("name", nargs="?")
    ap.add_argument("--run")
    ap.add_argument("--group")
    ap.add_argument("--only")
    ap.add_argument("--failed", metavar="RUN", help="the cases that failed or have no result in that run")
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--max-bots", type=int, default=256)
    ap.add_argument("--servers", type=int, default=16)
    ap.add_argument("--per-server", type=int, default=6)
    ap.add_argument("--engine")
    ap.add_argument("--java")
    a = ap.parse_args()
    cases()
    if a.cmd == "report":
        d = load(a.name)
        for r in d["results"]:
            r["faults"] = faults(r)
        json.dump(d, open(os.path.join(ROOT, a.name, "results.json"), "w"), indent=1)
        return print(report(a.name))
    if a.cmd == "status":
        p = os.path.join(ROOT, "rounds.jsonl")
        rs = [json.loads(x) for x in open(p, encoding="utf-8")] if os.path.isfile(p) else []
        for r in rs:
            print("%-14s %s %-9s %d/%d  %.0f min %s" % (r["run"], r["started"], r["git"], r["pass"], r["total"], r["minutes"], "CLEAN" if r["clean"] else ""))
        return print("clean in a row: %d" % rounds.streak(rs))
    names = [n for n, c in CASES.items() if (not a.group or c["group"] in a.group.split(",")) and (not a.only or re.search(a.only, n))]
    if a.smoke:
        names = [n for n in smoke() if n in names]
    if a.failed:
        d = load(a.failed)
        ok = {r["case"] for r in d["results"] if not faults(r)}
        names = [n for n in d["meta"]["asked"] if n not in ok]
    if a.cmd == "list":
        for n in names:
            c = CASES[n]
            print("%-12s %2d bots %5d s  %s" % (n, c["bots"], c["seconds"], " ".join("%s=%s" % kv for kv in c["args"].items())))
        return print("%d cases, %s" % (len(names), dict(collections.Counter(CASES[n]["group"] for n in names))))
    if not a.run or not names:
        ap.error("--run NAME, and at least one case")
    run(a, names)


if __name__ == "__main__":
    main()

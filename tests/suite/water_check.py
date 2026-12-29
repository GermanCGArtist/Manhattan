"""The water fill cases: Fleet jobs that turn water (or lava) into blocks, up to a whole sea (docs/TEST_SUITE.md).

    python tests/suite/water_check.py list [--group shore] [--only REGEX]
    python tests/suite/water_check.py run --run NAME [--smoke | --group a,b | --only REGEX | --failed RUN] [--max-bots 512]
    python tests/suite/water_check.py report NAME
    python tests/suite/water_check.py compare OLD NEW     # speed, case by case
    python tests/suite/water_check.py status              # every full round and the clean streak

A case passes when every cell of the fluid is a block of the right kind, no ground was dug, nothing was placed outside
the area, no bot stood still for two minutes and no bot died (mob cases: at most one death per four bots). The area
of an open sea ends in the water: beyond it the sea stays. Results: tmp/suite/water/<run>.
"""
import argparse, collections, json, os, random, re, shutil, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import experiments  # noqa: E402
import round as rounds  # noqa: E402
import server_run  # noqa: E402
import tunnel_sites  # noqa: E402

ROOT = os.path.join(REPO, "tmp", "suite", "water")
STUCK_S = 120
SEA = 62  # the top water layer of a generated sea
KIT = ["give @a diamond_pickaxe[unbreakable={},enchantments={efficiency:5}]", "give @a diamond_shovel[unbreakable={},enchantments={efficiency:5}]",
       "give @a diamond_axe[unbreakable={}]", "give @a cooked_beef 64"]
GEAR = ["item replace entity @a armor.head with iron_helmet[unbreakable={}]", "item replace entity @a armor.chest with iron_chestplate[unbreakable={}]",
        "item replace entity @a armor.legs with iron_leggings[unbreakable={}]", "item replace entity @a armor.feet with iron_boots[unbreakable={}]",
        "give @a diamond_sword[unbreakable={}]", "give @a shield[unbreakable={}]"]
CASES = collections.OrderedDict()


class Water(experiments.Ground):
    """A case's ground. (x, y, z): from the area's corner, y = 0 the top layer of the fluid, down is negative."""
    site = None

    def begin(self, w, d, depth):
        self.w, self.d, self.depth, self.setup, self.stock, self.base = w, d, depth, [], [], depth
        self.lo, self.hi = (0, -depth, 0), (w - 1, 0, d - 1)

    def at(self, x, y, z):
        if self.site:
            return self.site["x"] + x, SEA + y, self.site["z"] + z
        return self.x + 48 + x, experiments.G + self.base + y, 48 + z

    def put(self, x0, y0, z0, x1, y1, z1, block, mode=""):
        """A box of blocks, cut into pieces that one fill command takes."""
        a, b = self.at(x0, y0, z0), self.at(x1, y1, z1)
        self.lo, self.hi = tuple(map(min, self.lo, (x0, y0, z0))), tuple(map(max, self.hi, (x1, y1, z1)))
        for x in range(a[0], b[0] + 1, 32):
            for z in range(a[2], b[2] + 1, 32):
                for y in range(a[1], b[1] + 1, 32):
                    self.setup.append("?fill %d %d %d %d %d %d %s%s" % (x, y, z, min(x + 31, b[0]), min(y + 31, b[1]), min(z + 31, b[2]), block, mode))

    def one(self, x, y, z, block):
        self.setup.append("?setblock %d %d %d %s" % (self.at(x, y, z) + (block,)))

    def pool(self, margin=(0, 0, 0, 0), fluid="water", rim=6, floor=lambda x, z: None):
        """Rock with the fluid in it. margin: how far the fluid goes on past the area (west, north, east, south);
        floor(x, z): the depth there, asked for every 4 x 4 columns."""
        w0, n0, e0, s0 = margin
        self.put(-w0 - rim, -self.depth, -n0 - rim, self.w - 1 + e0 + rim, 0, self.d - 1 + s0 + rim, "stone")
        self.put(-w0, 1 - self.depth, -n0, self.w - 1 + e0, 0, self.d - 1 + s0, "air")
        step = 4 if self.w * self.d <= 4096 else 8
        for x in range(-w0, self.w + e0, step):
            for z in range(-n0, self.d + s0, step):
                deep = floor(x, z)
                if deep is not None and deep < self.depth:
                    x1, z1 = min(x + step, self.w + e0) - 1, min(z + step, self.d + s0) - 1
                    self.put(x, 1 - self.depth, z, x1, -max(1, int(deep)), z1, "stone")
        self.put(-w0, 1 - self.depth, -n0, self.w - 1 + e0, 0, self.d - 1 + s0, fluid, " replace air")
        self.margin = margin

    def chests(self, n, block):
        """Full chests on the rim (in a sea: on a platform past the area's edge), spread round the area."""
        m = getattr(self, "margin", (0, 0, 0, 0))
        out = []
        for i in range(n):
            side, k = i % 4, i // 4
            per = -(-n // 4)
            u = (2 * k + 1) / (2 * per)
            x, z = {0: (int(self.w * u), -m[1] - 4), 1: (int(self.w * u), self.d + m[3] + 3), 2: (-m[0] - 4, int(self.d * u)), 3: (self.w + m[2] + 3, int(self.d * u))}[side]
            if self.site or m[{0: 1, 1: 3, 2: 0, 3: 2}[side]] > 6:
                # in open water: a pier as wide as the bots need, that touches the area
                x, z = {0: (x, -5), 1: (x, self.d + 4), 2: (-5, z), 3: (self.w + 4, z)}[side]
                a, b = {0: ((x - 3, -7), (x + 3, -1)), 1: ((x - 3, self.d), (x + 3, self.d + 6)), 2: ((-7, z - 3), (-1, z + 3)), 3: ((self.w, z - 3), (self.w + 6, z + 3))}[side]
                self.put(a[0], 1, a[1], b[0], 6, b[1], "air")
                self.put(a[0], 0, a[1], b[0], 0, b[1], "stone")
            self.one(x, 1, z, "chest")
            out.append(list(self.at(x, 1, z)))
            self.stock.append({"at": out[-1], "item": "minecraft:" + block})
        self.pier = (x, z) if n == 1 else None
        return out

    def finish(self, block="dirt", fluids=("water",), chests=None, carry=0, gear=False, night=False, spawn=False, difficulty="peaceful", actions=(),
               places=None, all_=False, empty=(), start=None, extra=None):
        # (the bots' first load too comes from the chests, unless `carry` stacks are given)
        kind = block or "dirt"
        at = self.chests(chests or max(1, min(8, -(-self.bots // 2))), kind)
        self.stock = [s for i, s in enumerate(self.stock) if i not in empty]
        box = list(self.at(0, 1 - self.depth, 0)) + list(self.at(self.w - 1, 0, self.d - 1))
        first = at[0]
        here = "%d %d %d" % (first[0] + (0 if start is None else start[0]), first[1], first[2] - 1)
        a, b = self.at(*self.lo), self.at(*self.hi)
        load = ["?forceload add %d %d %d %d" % (x, z, min(x + 127, b[0] + 28), min(z + 127, b[2] + 28)) for x in range(a[0] - 28, b[0] + 29, 128) for z in range(a[2] - 28, b[2] + 29, 128)]
        before = ["tick rate 20", "difficulty " + difficulty, "gamerule keep_inventory true", "gamerule block_drops true", "gamerule spawn_mobs %s" % str(spawn).lower(),
                  "gamerule advance_time false", "gamerule random_tick_speed 0", "time set " + ("midnight" if night else "noon"), "weather clear", "?kill @e[type=!player]",
                  "?forceload remove all"] + load + ["?clear @a", "?effect clear @a", "effect give @a instant_health 1 5"]
        put = ["tp @a " + here, "spawnpoint @a " + here]
        if self.bots > 16 and len(at) > 1:
            # (the server crushes who stands with 24 others: they start spread over the chests)
            put = ["?tag @a remove placed", "?tag @a remove now"]
            for c in at:
                spot = "%d %d %d" % (c[0], c[1], c[2] - 1)
                put += ["?tag @a[tag=!placed,limit=%d] add now" % -(-self.bots // len(at)), "?tp @a[tag=now] " + spot, "?spawnpoint @a[tag=now] " + spot,
                        "?tag @a[tag=now] add placed", "?tag @a remove now"]
        after = put + KIT + ["give @a %s 64" % kind] * carry + (GEAR if gear else [])
        task = {"id": "t", "kind": "FILL_WATER", "areaName": "a"}
        if block:
            task["block"] = "minecraft:" + block
        if tuple(fluids) != ("water",) or extra:
            task["params"] = dict(extra or {}, fluids=list(fluids))
        x0, z0, x1, z1 = box[0], box[2], box[3], box[5]
        sections = ["t/%d,%d" % (16 * i, 16 * j) for i in range(x0 // 16, x1 // 16 + 1) for j in range(z0 // 16, z1 // 16 + 1)]
        pl = {"areas": {"a": [box]}, "scaffoldChest": at[0], "extraScaffoldChests": at[1:]}
        pl.update(places or {})
        self.case = {"name": self.name, "seconds": self.seconds, "work": [box], "checks": [], "stock": self.stock,
                     "fill": {"block": block, "fluids": list(fluids), "all": all_},
                     "watch": [x0 - 14, max(-64, box[1] - 4), z0 - 14, x1 + 14, box[4] + 8, z1 + 14],
                     "setup": before + self.setup + after, "actions": list(actions), "sections": sections,
                     "project": {"id": self.name, "chunkSize": 16, "places": pl, "tasks": [task],
                                 "survival": {"want": {"diamond_pickaxe": 1, "diamond_shovel": 1}, "keep": {kind: 1728}, "sleepEnabled": False}}}


# ---- the cases -------------------------------------------------------------------------------------------------------

def add(group, build, bots, w, d, depth, cells=None, seed=None, monsters=False, deaths=0, seconds=None, **args):
    name = "%s-%02d" % (group, 1 + sum(c["group"] == group for c in CASES.values()))
    n = cells or w * d * depth
    hands = min(bots, max(1, -(-w // 16) * -(-d // 16)))
    CASES[name] = {"group": group, "bots": bots, "seconds": seconds or int(300 + n / hands), "f": build, "seed": seed, "env": {}, "deaths": deaths, "monsters": monsters,
                   "args": dict(args, w=w, d=d, depth=depth), "category": "water", "delay": 0, "reps": 1}
    return name


def shape(kind, w, d, depth, rng):
    """The depth at (x, z), 1 is a single layer; None: the full depth."""
    if kind == "flat":
        return lambda x, z: None
    if kind == "slope":  # from the shore in the north down to the full depth
        return lambda x, z: 1 + (depth - 1) * max(0, z) / max(1, d - 1)
    if kind == "trench":  # shallow, with a deep trench across it
        return lambda x, z: depth if abs(x - w // 2) <= 3 else max(2, depth // 5)
    if kind == "bowl":
        return lambda x, z: 1 + (depth - 1) * max(0.0, 1 - ((x - w / 2) ** 2 + (z - d / 2) ** 2) ** 0.5 / (0.6 * max(w, d)))
    if kind == "hills":  # rough ground, some of it above the water
        spots = [(rng.uniform(0, w), rng.uniform(0, d), rng.uniform(4, 10)) for _ in range(max(3, w * d // 200))]
        return lambda x, z: max(1, depth - max(max(0, r - ((x - a) ** 2 + (z - b) ** 2) ** 0.5) * depth / 8 for a, b, r in spots))
    raise ValueError(kind)


SIDES = {"pool": (0, 0, 0, 0), "one": (0, 0, 0, 10), "two": (10, 0, 0, 10), "three": (10, 0, 10, 10), "sea": (10, 10, 10, 10)}


def b_pool(g, w, d, depth, ground="flat", sides="pool", fluid="water", **more):
    g.begin(w, d, depth)
    g.pool(SIDES[sides], fluid, floor=shape(ground, w, d, depth, random.Random("water/" + g.name)))
    g.finish(**more)


def b_things(g, w, d, depth, what, sides="pool", **more):
    """Water with something in it or on it."""
    rng = random.Random("water/" + g.name)
    g.begin(w, d, depth)
    g.pool(SIDES[sides], floor=shape("flat", w, d, depth, rng))
    spots = [(x, z) for x in range(w) for z in range(d)]
    for x, z in rng.sample(spots, len(spots) // 3):
        f = 1 - depth
        if what == "kelp":
            top = rng.randrange(f, 1)
            g.one(x, f - 1, z, "stone")
            if top > f:
                g.put(x, f, z, x, top - 1, z, "kelp_plant")
            g.one(x, top, z, "kelp[age=25]")
        elif what == "grass":
            if depth > 1 and rng.random() < 0.4:
                g.one(x, f, z, "tall_seagrass[half=lower]")
                g.one(x, f + 1, z, "tall_seagrass[half=upper]")
            else:
                g.one(x, f, z, "seagrass")
        elif what == "coral":
            g.one(x, f, z, rng.choice(["tube_coral", "brain_coral_fan", "fire_coral", "sea_pickle[pickles=3,waterlogged=true]"]))
        elif what == "waterlogged":
            g.one(x, rng.randrange(f, 1), z, rng.choice(["oak_slab[waterlogged=true]", "oak_fence[waterlogged=true]", "stone_brick_stairs[waterlogged=true]", "oak_trapdoor[waterlogged=true]",
                                                          "iron_bars[waterlogged=true]", "ladder[waterlogged=true]"]))
        elif what == "bubbles":
            g.one(x, f - 1, z, rng.choice(["magma_block", "soul_sand"]))
    if what == "ice":
        for x, z in rng.sample(spots, 2 * len(spots) // 3):
            g.one(x, 0, z, "ice")
    if what == "lilies":
        for x, z in rng.sample(spots, len(spots) // 4):
            g.one(x, 1, z, "lily_pad")
    if what == "wreck":  # planks, logs and a chest on the ground, as of a ship
        for i in range(3):
            x, z = rng.randrange(2, w - 9), rng.randrange(2, d - 5)
            g.put(x, 1 - depth, z, x + 6, 3 - depth, z + 3, "oak_planks", " hollow")
            g.put(x + 1, 2 - depth, z + 1, x + 5, 2 - depth, z + 2, "water")
            g.one(x + 3, 3 - depth, z + 1, "water")
    g.finish(**more)


def b_flow(g, w, d, depth, what, **more):
    """Running water: falls from a wall, or a pit that fills from springs beside it."""
    rng = random.Random("water/" + g.name)
    g.begin(w, d, depth)
    if what == "falls":
        g.pool()
        for i in range(3):
            x = rng.randrange(1, w - 1)
            g.put(x - 1, 1, d, x + 1, 5, d + 1, "stone")
            g.one(x, 5, d, "water")
    else:  # no source in the area at all: it only runs through
        g.pool(fluid="air")
        g.put(0, 1 - depth, 0, w - 1, 0, d - 1, "air")
        for i in range(4):
            g.one(rng.randrange(w), 1 - depth + rng.randrange(depth), rng.choice([-1, d]), "water")
    g.setup.append("?tick sprint 1")
    g.finish(**more)


def b_mobs(g, w, d, depth, mob, pack, sides="pool", **more):
    rng = random.Random("water/" + g.name)
    g.begin(w, d, depth)
    g.pool(SIDES[sides])
    g.setup.append("gamerule mob_griefing false")  # (a creeper's crater in the shore is not the bots' doing)
    for _ in range(pack):
        x, y, z = g.at(rng.randrange(1, w - 1), rng.randrange(1 - depth, 0), rng.randrange(1, d - 1))
        g.setup.append('summon %s %d.5 %d %d.5 {Tags:["exp"],PersistenceRequired:1b}' % (mob, x, y, z))
    g.finish(gear=True, night=True, spawn=True, difficulty="normal", **more)


def b_trouble(g, w, d, depth, what, sides="pool", **more):
    g.begin(w, d, depth)
    g.pool(SIDES[sides])
    act = {"death": {"left": 0.6, "run": ["kill @a[limit=2]"]}, "kick": {"left": 0.6, "kick": True}, "engine": {"left": 0.6, "do": "engine"}, "server": {"left": 0.6, "do": "server"}}.get(what)
    args = {"actions": [act]} if act else {}
    if what == "empty_chest":
        args.update(chests=4, empty=(0, 1))
    if what == "protected":  # a building right beside the area
        args["places"] = {"protectedAreas": {"house": [list(g.at(w, 1, 0)) + list(g.at(w + 5, 6, d - 1))]}}
        g.put(w, 1, 2, w, 3, d - 3, "oak_planks")
    g.finish(**dict(args, **more))


def b_mixed(g, w, d, depth, **more):
    """Lava beside the water, behind a wall: only the fluid that was asked for is filled."""
    g.begin(w, d, depth)
    g.pool()
    x = w // 2
    g.put(x, 1 - depth, 0, x, 0, d - 1, "stone")
    g.put(x + 1, 1 - depth, 0, w - 1, 0, d - 1, "lava")
    g.finish(**more)


def b_sea(g, w, d, depth, site, **more):
    """A piece of a generated sea, as it is."""
    g.site = site
    g.begin(w, d, depth)
    g.finish(**more)


# places in the generated worlds (tunnel_sites.WORLDS and SEAS): the mean depth of the water there
SITES = {"river": (501, -336, -768), "beach": (502, -160, 528), "ocean": (503, 512, -736), "shore": (504, -480, 752), "ocean128": (503, 480, -800),
         "beach128": (502, -208, 480), "ocean256": (503, 400, -928),
         "deep": (505, 448, 352), "ravine": (506, -1440, 1424), "deep128": (505, 416, 288)}


def cases():
    if CASES:
        return CASES
    experiments.CASES = CASES  # (its Session looks the cases up there)
    experiments.Ground = Water
    for bots, w, d, depth in [(1, 8, 8, 1), (1, 8, 8, 3), (1, 12, 12, 6), (1, 5, 5, 20), (2, 16, 16, 4), (2, 16, 16, 12), (4, 32, 32, 3), (4, 32, 32, 8), (4, 24, 24, 24),
                              (8, 32, 32, 16), (8, 48, 48, 6), (16, 64, 64, 8)]:
        add("pool", b_pool, bots, w, d, depth)
    for i, ground in enumerate(["slope", "trench", "bowl", "hills"] * 3):
        bots, w, d, depth = [(2, 24, 24, 10), (4, 32, 32, 20), (8, 48, 48, 30)][i // 4]
        add("ground", b_pool, bots, w, d, depth, ground=ground)
    for i, sides in enumerate(["one", "two", "three", "sea"] * 3):
        bots, w, d, depth = [(2, 16, 16, 5), (4, 32, 32, 12), (8, 32, 32, 24)][i // 4]
        add("edge", b_pool, bots, w, d, depth, sides=sides, ground=["flat", "slope", "hills"][i // 4])
    for i, what in enumerate(["kelp", "grass", "coral", "waterlogged", "bubbles", "ice", "lilies", "wreck"] * 2):
        add("things", b_things, 2 + 2 * (i // 8), 16, 16 + 16 * (i // 8), [5, 12][i // 8], what=what, sides=["pool", "one"][i // 8])
    for i, what in enumerate(["falls", "springs"] * 3):
        add("flow", b_flow, [1, 2, 4][i // 2], 16, 16, [3, 5, 8][i // 2], what=what)
    for i, block in enumerate(["cobblestone", "stone", "sand", "gravel", "oak_planks", "glass", "red_concrete_powder", None]):
        add("block", b_pool, 2, 16, 16, 6, block=block, sides=["pool", "one"][i % 2])
    for i, (w, depth) in enumerate([(8, 1), (12, 3), (16, 6)]):
        add("lava", b_pool, 1 + i, w, w, depth, fluid="lava", fluids=("lava",), seconds=900)
    add("lava", b_mixed, 2, 24, 16, 4, fluids=("water",))
    add("lava", b_mixed, 2, 24, 16, 4, fluids=("water", "lava"))
    for i, mob in enumerate(["drowned", "guardian", "drowned", "guardian", "cod", "squid"]):
        add("mobs", b_mobs, 4, 24, 24, 8, mob=mob, pack=[3, 2, 8, 5, 12, 8][i], sides=["pool", "one"][i // 2 % 2], monsters=True, deaths=1)
    for i, what in enumerate(["death", "kick", "engine", "server", "empty_chest", "protected"] * 2):
        add("trouble", b_trouble, [4, 8][i // 6], 32, 32, [6, 16][i // 6], what=what, sides=["pool", "two"][i // 6], deaths=2 if what == "death" else 0)
    for name, depth, bots in [("river", 31, 4), ("beach", 24, 8), ("ocean", 32, 16), ("shore", 30, 16), ("ocean", 32, 32), ("beach128", 28, 32), ("ocean128", 32, 32),
                              ("deep", 46, 16), ("ravine", 68, 16), ("deep128", 46, 32)]:
        seed, x, z = SITES[name]
        side = 128 if name.endswith("128") else 64
        add("sea", b_sea, bots, side, side, depth, seed=seed, site={"x": x, "z": z}, seconds=300 + 2 * side * side * 16 // min(bots, side * side // 256))
    seed, x, z = SITES["ocean256"]
    add("ocean", b_sea, 32, 256, 256, 44, seed=seed, site={"x": x, "z": z}, chests=16, seconds=4 * 3600)
    return CASES


SMOKE = ["pool-02", "pool-06", "pool-09", "ground-01", "ground-04", "ground-06", "edge-01", "edge-08", "things-01", "things-02", "things-03", "things-04", "things-05", "things-06",
         "flow-01", "flow-02", "block-03", "block-08", "lava-01", "lava-04", "mobs-01", "trouble-01", "trouble-05", "sea-02"]


def faults(r):
    """What is wrong with a result; empty: the case passed."""
    c, out = CASES[r["case"]], []
    if r["failed_commands"]:
        out.append("SETUP " + r["failed_commands"][0])
    if not r["work"]:
        out.append("SETUP no fluid to fill")
    if r["ended"] != "done":
        out.append("not finished in %d s" % c["seconds"])
    if r["left"]:
        out.append("%d of %d left (%s): %s" % (r["left"], r["work"], ", ".join("%d %s" % (n, k) for k, n in r["left_kinds"].items()), "; ".join(r["left_places"][:2])))
    if r["wrong_kinds"]:
        out.append("wrong block: %s: %s" % (r["wrong_kinds"], r["wrong_places"][0]))
    if r.get("damaged"):
        out.append("%d ground dug: %s" % (r["damaged"], "; ".join(r["damaged_places"][:2])))
    if r.get("placed_outside"):
        out.append("%d placed outside: %s" % (r["placed_outside"], "; ".join(r["placed_outside_places"][:2])))
    if r["sections_not_done"]:
        out.append("%d sections not done: %s" % (len(r["sections_not_done"]), r["sections_not_done"][0]))
    if len(r["deaths"]) > c["deaths"]:
        out.append("%d deaths (%s)" % (len(r["deaths"]), ", ".join(sorted({"%s by %s" % (d.get("cause"), d.get("killer")) for d in r["deaths"]}))))
    if r.get("crashes"):
        out.append("%d bots crashed: %s" % (len(r["crashes"]), r["crashes"][0]))
    if r["stuck_s"] >= STUCK_S:
        out.append("stuck %d s: %s" % (r["stuck_s"], "; ".join(r["stuck_bots"][:2])))
    return out


def speed(r):
    """Blocks a bot places a minute, over the whole job."""
    return (r["work"] - r["left"]) / max(0.01, r["bots"] * (r["job_ms"] or r["end_ms"] - r["start_ms"]) / 60000)


class Session(experiments.Session):
    def __init__(self, root, number, names, engine, java, template, env):
        first = CASES[names[0]]
        super().__init__(root, number, "A", engine, [(n, 0) for n in names], java, template, dict(env, **first["env"]))
        p = os.path.join(self.dir, "server.properties")
        text = open(p).read()
        if first["seed"] is not None:
            shutil.copytree(tunnel_sites.world_dir(first["seed"]), os.path.join(self.dir, "world"))
            text = text.replace("level-type=minecraft\\:flat", "level-type=minecraft\\:normal").replace("level-seed=\n", "level-seed=%d\n" % first["seed"])
        if first["monsters"]:
            text = text.replace("spawn-monsters=false", "spawn-monsters=true")
        open(p, "w").write(text)

    def attach(self):
        super().attach()
        # (a bot that crashes is gone for good, and the others finish its work: two rounds passed with that)
        log = os.path.join(self.dir, "engine.log")
        text = open(log, encoding="utf-8", errors="replace").read() if os.path.isfile(log) else ""
        for r in self.results:
            r["crashes"] = re.findall(r"panicked at ([^\r\n]+)", text)


def plan(names, per_server):
    """Lists of cases that share a server: the same world and fleet, the longest first."""
    groups = collections.OrderedDict()
    for n in names:
        c = CASES[n]
        # (a filled sea is no sea for the next case)
        groups.setdefault((n if c["seed"] is not None else None, c["bots"], c["monsters"]), []).append(n)
    out = []
    for g in groups.values():
        g.sort(key=lambda n: -CASES[n]["seconds"])
        loads = [[] for _ in range(-(-len(g) // per_server))]
        for n in g:
            min(loads, key=lambda l: sum(CASES[x]["seconds"] for x in l)).append(n)
        out += loads
    return sorted(out, key=lambda l: -sum(CASES[x]["seconds"] for x in l))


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
    # (each JVM makes threads for the whole machine: 16 of them starved the bots, which the server then dropped under water)
    if a.cpus:
        env["JDK_JAVA_OPTIONS"] = (env.get("JDK_JAVA_OPTIONS", "") + " -XX:ActiveProcessorCount=%d" % a.cpus).strip()
    git = lambda *x: subprocess.run(["git", "-C", REPO] + list(x), capture_output=True, text=True).stdout.strip()
    meta = {"run": a.run, "started": time.strftime("%Y-%m-%d %H:%M"), "commit": git("rev-parse", "--short", "HEAD") + ("+" if git("status", "--porcelain", "-uno") else ""),
            "build": {"engine": rounds.digest([engine]), "jars": rounds.digest(os.path.join(libs, j) for j in sorted(os.listdir(libs)) if j.endswith(".jar") and "sources" not in j),
                      "cases": rounds.digest([os.path.abspath(__file__)])}, "asked": names, "machine": experiments.machine()}
    os.makedirs(tunnel_sites.KEPT, exist_ok=True)
    tunnel_sites.generate(sorted({CASES[n]["seed"] for n in names if CASES[n]["seed"] is not None}), a.java)
    todo = plan(names, a.per_server)
    print("%d cases on %d servers, at most %d bots and %d servers at once" % (len(names), len(todo), a.max_bots, a.servers), flush=True)
    t0, results, problems, cond, state = time.time(), [], [], threading.Condition(), {"bots": 0, "servers": 0}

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
                print("%s %s (s%02d) %.0f a minute per bot %s" % ("FAIL" if r["faults"] else "ok  ", r["case"], i, speed(r), " | ".join(r["faults"])[:400]), flush=True)
            problems.extend("s%02d: %s" % (i, b) for b in bad)
            problems.extend("s%02d: %s has no result" % (i, n) for n in sorted(set(group) - {r["case"] for r in found}))
            state["bots"] -= CASES[group[0]]["bots"]
            state["servers"] -= 1
            save()
            cond.notify_all()

    threads, waiting = [], list(enumerate(todo))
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
    if len(names) == len(CASES) and not a.seconds:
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
    L = ["# Water run %s" % name, "", "Commit %s, %s, %s minutes. Build %s." % (d["meta"]["commit"], d["meta"]["started"], d["meta"].get("minutes"), d["meta"]["build"]), "",
         "| group | passed | cells | left | wrong | ground dug | outside | deaths | blocks per bot-minute |", "|---|---|---|---|---|---|---|---|---|"]
    by = collections.OrderedDict((c["group"], []) for c in CASES.values())
    for r in d["results"]:
        by[CASES[r["case"]]["group"]].append(r)
    for g, rs in list(by.items()) + [("all", d["results"])]:
        if rs:
            s = lambda k: sum(r.get(k) or 0 for r in rs)
            mins = sum(r["bots"] * (r["job_ms"] or r["end_ms"] - r["start_ms"]) / 60000 for r in rs)
            L.append("| %s | %d/%d | %d | %d | %d | %d | %d | %d | %.0f |" % (g, sum(not r["faults"] for r in rs), len(rs), s("work"), s("left"), sum(sum(r["wrong_kinds"].values()) for r in rs),
                     s("damaged"), s("placed_outside"), sum(len(r["deaths"]) for r in rs), (s("work") - s("left")) / max(mins, 0.01)))
    L += ["- PROBLEM %s" % p for p in d["meta"].get("problems", [])] + ["", "## Failed", ""]
    for r in sorted(d["results"], key=lambda r: r["case"]):
        if r["faults"]:
            L.append("- %s (%s, %d bots, %s): %s" % (r["case"], r["session"], r["bots"], " ".join("%s=%s" % kv for kv in CASES[r["case"]]["args"].items()), " | ".join(r["faults"])))
    text = "\n".join(L) + "\n"
    open(os.path.join(ROOT, name, "report.md"), "w", encoding="utf-8").write(text)
    return text


def compare(old, new):
    a, b = ({r["case"]: r for r in load(n)["results"]} for n in (old, new))
    print("%-12s %5s %9s %9s  blocks per bot-minute" % ("case", "bots", old[:9], new[:9]))
    for n in CASES:
        if n in a and n in b:
            x, y = speed(a[n]), speed(b[n])
            print("%-12s %5d %9.0f %9.0f  %5.2fx%s" % (n, b[n]["bots"], x, y, y / max(x, 0.01), "" if not b[n]["faults"] else "  FAILED"))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["list", "run", "report", "compare", "status"])
    ap.add_argument("name", nargs="*")
    ap.add_argument("--run")
    ap.add_argument("--group")
    ap.add_argument("--only")
    ap.add_argument("--failed", metavar="RUN", help="the cases that failed or have no result in that run")
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--max-bots", type=int, default=512)
    ap.add_argument("--servers", type=int, default=16)
    ap.add_argument("--per-server", type=int, default=1, help="cases that share a server run one after the other")
    ap.add_argument("--seconds", type=int, help="end every case after this long (a quick look: a bot that is stuck shows soon)")
    ap.add_argument("--cpus", type=int, default=4, help="processors each server takes the machine to have; 0: all of them")
    ap.add_argument("--engine")
    ap.add_argument("--java")
    a = ap.parse_args()
    cases()
    for c in CASES.values():
        c["seconds"] = min(c["seconds"], a.seconds or c["seconds"])
    if a.cmd == "report":
        d = load(a.name[0])
        for r in d["results"]:
            r["faults"] = faults(r)
        json.dump(d, open(os.path.join(ROOT, a.name[0], "results.json"), "w"), indent=1)
        return print(report(a.name[0]))
    if a.cmd == "compare":
        return compare(*a.name)
    if a.cmd == "status":
        p = os.path.join(ROOT, "rounds.jsonl")
        rs = [json.loads(x) for x in open(p, encoding="utf-8")] if os.path.isfile(p) else []
        for r in rs:
            print("%-14s %s %-9s %d/%d  %.0f min %s" % (r["run"], r["started"], r["git"], r["pass"], r["total"], r["minutes"], "CLEAN" if r["clean"] else ""))
        return print("clean in a row: %d" % rounds.streak(rs))
    names = [n for n, c in CASES.items() if (not a.group or c["group"] in a.group.split(",")) and (not a.only or re.search(a.only, n)) and (not a.smoke or n in SMOKE)]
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

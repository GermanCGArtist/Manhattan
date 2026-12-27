"""Measures Manhattan on real Fleet jobs: speed, combat, recovery and the rest (docs/EXPERIMENTS.md).

    python tests/suite/experiments.py list
    python tests/suite/experiments.py run --run NAME [--category speed,combat] [--only REGEX] [--reps N]
                                          [--engine A.exe [--engine-b B.exe]] [--servers 3]
                                          [--arm NAME[:setting=value,...] ...] [--profile]
    python tests/suite/experiments.py report NAME
    python tests/suite/experiments.py compare NAME_A NAME_B        (or one run made with --engine-b)
    python tests/suite/experiments.py accuracy PREDICTED ACTUAL    (dry-run folder or json, json of the real job)

Unlike the suite these cases do not only pass or fail: each runs several times, and the report gives rates, medians and
95 % intervals. Results are in tmp/suite/experiments/<run>; every run adds a line per result to history.jsonl there.
"""
import argparse, collections, ctypes, hashlib, json, os, random, re, shutil, socket, statistics, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import job_check  # noqa: E402
import server_run  # noqa: E402

ROOT = os.path.join(REPO, "tmp", "suite", "experiments")
G = job_check.G
SPACING = 400  # blocks between two cases' ground (a multiple of 16: sections)
PICK = "diamond_pickaxe[unbreakable={},enchantments={efficiency:5}]"
TOOLS = ["give @a " + PICK, "give @a diamond_shovel[unbreakable={},enchantments={efficiency:5}]",
         "give @a diamond_axe[unbreakable={}]", "give @a cooked_beef 32", "give @a dirt 64"]
REPS = {"speed": 5, "combat": 20, "endurance": 10}
CASES = collections.OrderedDict()


def exp(category, name, bots=2, seconds=300, delay=0, reps=None, **args):
    """Registers a case: the decorated function gets its Ground and these args, and describes it with ground.job()."""
    def reg(f):
        assert name not in CASES, name
        CASES[name] = {"category": category, "bots": bots, "seconds": seconds, "delay": delay,
                       "reps": reps or REPS.get(category, 3), "f": f, "args": args}
        return f
    return reg


class Ground(job_check.At):
    def __init__(self, name, slot, bots, seconds):
        self.name, self.x, self.bots, self.seconds, self.case = name, SPACING * (slot + 1), bots, seconds, None

    def fill(self, a, b, block):
        assert abs((b[0] - a[0] + 1) * (b[1] - a[1] + 1) * (b[2] - a[2] + 1)) <= 32768, "too big for one fill"
        return super().fill(a, b, block)

    def job(self, task, setup, work, tools=True, places=None, survival=None, sections=None, night=False, difficulty="peaceful",
            gear=(), actions=(), mobs=False, checks=(), start=(3, 0, -7), size=(48, 48), **project):
        """work: boxes ((x, y, z), (x, y, z)) the job must empty. The rest is as in job_check, and ExperimentBridge."""
        boxes = [self.box(*b) for b in work]
        x0, z0 = min(b[0] for b in boxes), min(b[2] for b in boxes)
        x1, z1 = max(b[3] for b in boxes), max(b[5] for b in boxes)
        if sections is None:
            sections = sorted({(cx, cz) for b in boxes for cx in range(b[0] // 16, b[3] // 16 + 1) for cz in range(b[2] // 16, b[5] // 16 + 1)})
        pl = {"areas": {"a": boxes}}
        pl.update(places or {})
        sv = {"want": {"diamond_pickaxe": 1}, "sleepEnabled": False}
        sv.update(survival or {})
        spawn = self.p(*start)
        before = ["tick rate 20", "difficulty " + difficulty, "gamerule keep_inventory true", "gamerule block_drops true", "gamerule spawn_mobs false", "gamerule advance_time false",
                  "gamerule random_tick_speed 0", "time set " + ("midnight" if night else "noon"), "weather clear", "?kill @e[type=!player]",
                  "?forceload remove all", "forceload add %d -48 %d %d" % (self.x - 32, self.x + size[0] + 16, size[1] + 16), "?clear @a",
                  "?effect clear @a", "effect give @a instant_health 1 5", "tp @a %d.5 %d %d.5" % (self.x + start[0], G + start[1], start[2]),
                  "spawnpoint @a " + spawn]
        if self.bots > 4:
            before.append("spreadplayers %d %d 1 10 false @a" % (self.x + start[0], start[2] - 8))
        self.case = {"name": self.name, "seconds": self.seconds, "work": boxes, "checks": list(checks),
                     "watch": [x0 - 12, G - 3, z0 - 20, x1 + 12, min(G + 30, max(b[4] for b in boxes) + 12), z1 + 12],
                     "setup": before + setup + (TOOLS if tools else []) + list(gear), "actions": list(actions),
                     "sections": ["t/%d,%d" % (16 * cx, 16 * cz) for cx, cz in sections],
                     "project": dict({"id": self.name, "chunkSize": 16, "places": pl, "survival": sv,
                                      "tasks": [dict({"id": "t", "areaName": "a"}, **task)]}, **project)}
        if mobs:
            self.case["mobs"] = True

    def dig(self, w, h, d, block="stone", setup=(), at=(0, 0, 0), **more):
        a, b = at, (at[0] + w - 1, at[1] + h - 1, at[2] + d - 1)
        self.job({"kind": "CLEAR_AREA"}, [self.fill(a, b, block)] + list(setup), [(a, b)], size=(w, d), **more)

    def summon(self, mob, x, y, z):
        """A mob that stays and that the case waits for; an archer gets its weapon (a summoned one has none)."""
        hand = {"skeleton": "bow", "pillager": "crossbow"}.get(mob)
        nbt = 'Tags:["exp"],PersistenceRequired:1b' + (',equipment:{mainhand:{id:"minecraft:%s",count:1}}' % hand if hand else "")
        return "summon %s %d.5 %d %d.5 {%s}" % (mob, self.x + x, G + y, z, nbt)

    def near(self, mob, x=0, z=10):
        """The same beside the bot, wherever it is (one too far away never sees it), over the layer it digs."""
        return "execute at @a[limit=1] run " + re.sub(r"^(summon \w+) \S+ \S+ \S+", r"\1 ~%d ~1 ~%d" % (x, z), self.summon(mob, 0, 0, 0))


# ---- speed: how fast is each kind of work ----------------------------------------------------------------------------

@exp("speed", "dig_open", bots=4, seconds=600)
def _(g):
    g.dig(32, 3, 32)


@exp("speed", "dig_deep", bots=4, seconds=600)
def _(g):
    """32 x 8 x 32 of stone."""
    g.dig(32, 8, 32)


@exp("speed", "dig_top", bots=4, seconds=600)
def _(g):
    """The same from its top, as a trench is dug."""
    g.dig(32, 8, 32, start=(8, 9, 8))


@exp("speed", "dig_mixed", bots=4, seconds=600)
def _(g):
    """The same, half of it dirt (a pickaxe and a shovel take turns) in blobs of 2 x 2 x 2."""
    rnd = random.Random(3)
    blobs = [(x, y, z) for x in range(0, 32, 2) for y in range(0, 8, 2) for z in range(0, 32, 2) if rnd.random() < 0.5]
    g.dig(32, 8, 32, setup=[g.fill((x, y, z), (x + 1, y + 1, z + 1), "dirt") for x, y, z in blobs])


@exp("speed", "dig_tail", bots=2, seconds=300)
def _(g):
    """The last blocks of a job: 100 strewn over an emptied floor."""
    rnd = random.Random(1)
    spots = rnd.sample([(x, z) for x in range(32) for z in range(32)], 100)
    g.job({"kind": "CLEAR_AREA"}, [g.fill((x, 0, z), (x, 0, z), "stone") for x, z in spots], [((0, 0, 0), (31, 2, 31))])


@exp("speed", "travel", bots=1, seconds=400)
def _(g):
    """Five small digs 96 blocks apart: nearly all of the time is the way."""
    boxes = [((4, 0, z), (6, 1, z + 2)) for z in range(0, 480, 96)]
    g.job({"kind": "CLEAR_AREA"}, [g.fill(*b, "stone") for b in boxes], boxes, size=(16, 440))


@exp("speed", "restock", bots=2, seconds=300)
def _(g):
    """No pickaxe at the start, the chest 40 blocks from the dig."""
    g.dig(32, 1, 16, setup=g.chest(3, 0, -40, *[PICK] * 4), tools=False, places={"toolChest": g.xyz(3, 0, -40)})


@exp("speed", "fill_water", bots=1, seconds=300)
def _(g):
    pool = ((1, -2, 1), (12, -1, 12))
    g.job({"kind": "FILL_WATER"}, [g.fill(*pool, "water")] + ["give @a dirt 64"] * 6, [pool])
    g.case["build"] = "dirt"
    g.case["checks"] = ["execute unless block %s water" % g.p(x, y, z) for x in range(1, 13, 3) for y in (-2, -1) for z in range(1, 13, 3)]


@exp("speed", "build_hut", bots=1, seconds=300)
def _(g):
    org = (4, 0, 4)
    tmp = os.path.join(ROOT, "tmp")
    os.makedirs(tmp, exist_ok=True)
    data = job_check.schem(tmp, job_check.HUT, (5, 4, 5))
    g.job({"kind": "SCHEM_BUILD", "placement": "hut", "areaName": None}, g.chest(3, 0, -9, *job_check.STOCK, *job_check.STOCK[:10]),
          [(org, (org[0] + 4, org[1] + 3, org[2] + 4))], places={"areas": {}, "materialChests": [g.xyz(3, 0, -9)]},
          checks=["execute if block %s %s" % (g.p(org[0] + x, org[1] + y, org[2] + z), b) for (x, y, z), b in job_check.HUT.items()],
          embeddedSchematics=[{"name": "hut", "origin": g.xyz(*org), "rotation": "NONE", "mirror": "NONE", "enabled": True, "dataBase64": data}])
    g.case["build"] = "hut"


@exp("speed", "mine_ore", bots=2, seconds=300)
def _(g):
    """60 single iron ores in 32 x 3 x 32 of stone."""
    rnd = random.Random(2)
    ores = [(p, p) for p in rnd.sample([(x, y, z) for x in range(1, 31) for y in range(3) for z in range(1, 31)], 60)]
    g.job({"kind": "MINE", "mineBlocks": ["iron_ore"]}, [g.fill((0, 0, 0), (31, 2, 31), "stone")] + [g.fill(*o, "iron_ore") for o in ores], ores,
          places={"areas": {"a": [g.box((0, 0, 0), (31, 2, 31))]}}, sections=[(cx + g.x // 16, cz) for cx in (0, 1) for cz in (0, 1)])


@exp("speed", "fell_trees", bots=2, seconds=300)
def _(g):
    """25 oaks, 6 logs high."""
    at = [(x, z) for x in range(3, 30, 6) for z in range(3, 30, 6)]
    trunks = [((x, 0, z), (x, 5, z)) for x, z in at]
    leaves = [g.fill((x - 2, 4, z - 2), (x + 2, 6, z + 2), "oak_leaves[persistent=true]") for x, z in at]
    g.job({"kind": "CLEAR_TREES"}, leaves + [g.fill(*t, "oak_log") for t in trunks], trunks,
          places={"areas": {"a": [g.box((0, 0, 0), (31, 7, 31))]}}, sections=[(cx + g.x // 16, cz) for cx in (0, 1) for cz in (0, 1)])


# ---- crowding and server load: the same dig, and one chest, with more bots ---------------------------------------------

@exp("crowding", "scale_4", bots=4, seconds=1800)
@exp("crowding", "scale_16", bots=16, seconds=600)
@exp("crowding", "scale_64", bots=64, seconds=600)
def _(g):
    """64 sections: work for every bot from the start."""
    g.dig(128, 1, 128)


@exp("crowding", "scale_64_no_drops", bots=64, seconds=600)
def _(g):
    """Whether the items lying about are what slows the server."""
    g.dig(128, 1, 128, setup=["gamerule block_drops false"])


@exp("crowding", "one_chest_4", bots=4, seconds=300)
@exp("crowding", "one_chest_16", bots=16, seconds=300)
@exp("crowding", "one_chest_64", bots=64, seconds=600)
def _(g):
    """Every bot needs its pickaxe from the same place first, then has a section of its own."""
    side = int(16 * g.bots ** 0.5)
    n = -(-g.bots // 27)
    chests = [c for i in range(n) for c in g.chest(3 + 3 * i, 0, -12, *[PICK] * 27)]
    g.dig(side, 1, side, setup=chests, tools=False, start=(3, 0, -16),
          places={"toolChest": g.xyz(3, 0, -12), "extraToolChests": [g.xyz(3 + 3 * i, 0, -12) for i in range(1, n)]})


# ---- combat: a working bot is attacked ---------------------------------------------------------------------------------

ARMOR = {"none": [], "iron": ["iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots"],
         "diamond": ["diamond_helmet", "diamond_chestplate", "diamond_leggings", "diamond_boots"]}


def gear(armor="iron", bow=True, sword="diamond_sword"):
    out = ["item replace entity @a armor.%s with %s" % (s, i) for s, i in zip(("head", "chest", "legs", "feet"), ARMOR[armor])]
    return out + ["give @a " + sword] + (["give @a bow[unbreakable={}]", "give @a arrow 64"] if bow else [])


def fight(g, mobs, w=16, d=16, h=1, setup=(), kit=None, after=6, **more):
    """A dig with mobs ((name, x, y, z) or, beside the bot, (name, dx, dz), ...) that appear after some seconds; it ends when the work and the mobs are gone."""
    g.dig(w, h, d, setup=setup, night=True, difficulty="normal", gear=kit or gear(), mobs=True,
          actions=[{"after": after, "run": [g.near(*m) if len(m) < 4 else g.summon(*m) for m in mobs]}], **more)


for _mob in ("zombie", "husk", "skeleton", "spider", "creeper", "pillager", "enderman"):
    exp("combat", "duel_" + _mob, bots=1, seconds=180, mob=_mob)(lambda g, mob: fight(g, [(mob,)]))
for _n in (3, 5, 8):
    exp("combat", "zombies_%d" % _n, bots=1, seconds=180, n=_n)(lambda g, n: fight(g, [("zombie", i - n // 2, 10) for i in range(n)]))
for _a in ("none", "diamond"):
    exp("combat", "zombies_3_" + _a, bots=1, seconds=180, a=_a)(
        lambda g, a: fight(g, [("zombie", i - 1, 10) for i in range(3)], kit=gear(a)))
exp("combat", "skeleton_no_bow", bots=1, seconds=180)(lambda g: fight(g, [("skeleton",)], kit=gear(bow=False)))


@exp("combat", "skeleton_on_rim", bots=1, seconds=180)
def _(g):
    """The dig is a pit's floor, the archer stands on its rim seven blocks up."""
    fight(g, [("skeleton", 8, 8, 18)], setup=[g.fill((-3, 0, -3), (18, 7, 18), "stone_bricks"), g.fill((0, 0, 0), (15, 7, 15), "air"),
                                              g.fill((0, 0, 0), (15, 0, 15), "stone")], start=(8, 1, 8))


@exp("combat", "skeleton_over_water", bots=1, seconds=180)
def _(g):
    fight(g, [("skeleton", 8, 0, 27)], setup=[g.fill((-10, -2, 18), (26, -1, 24), "water")])


@exp("combat", "zombies_in_tunnel", bots=1, seconds=180)
def _(g):
    """A tunnel one block wide: both zombies come from the only way out."""
    a = [g.fill((0, 0, -10), (8, 5, 30), "stone_bricks"), g.fill((4, 0, -10), (4, 1, 30), "air"), g.fill((4, 0, 4), (4, 1, 27), "stone")]
    g.job({"kind": "CLEAR_AREA"}, a, [((4, 0, 4), (4, 1, 27))], start=(4, 0, 0), night=True, difficulty="normal", gear=gear(), mobs=True,
          actions=[{"after": 4, "run": [g.summon("zombie", 4, 0, -9), g.summon("zombie", 4, 0, -7)]}])


@exp("combat", "zombies_on_ledge", bots=1, seconds=180)
def _(g):
    """A path three blocks wide, twelve up: a knock over the edge costs health."""
    a = [g.fill((4, 0, 0), (6, 11, 30), "stone_bricks"), g.fill((4, 12, 6), (6, 12, 28), "stone")]
    g.job({"kind": "CLEAR_AREA"}, a, [((4, 12, 6), (6, 12, 28))], start=(5, 12, 2), night=True, difficulty="normal", gear=gear(), mobs=True,
          actions=[{"after": 4, "run": [g.summon("zombie", 5, 12, 0), g.summon("zombie", 5, 13, 26)]}])


@exp("combat", "creeper_at_chest", bots=1, seconds=180)
def _(g):
    """The chest beside the dig must outlive the creeper (see 'outside changed')."""
    fight(g, [("creeper", 8, 0, 22)], setup=g.chest(8, 0, 18, "diamond 3"), checks=["execute if block %s chest" % g.p(8, 0, 18)])


WAVE = [(m, x, 0, z) for m, x, z in (("zombie", -8, 10), ("zombie", -8, 20), ("skeleton", 40, 10), ("zombie", 40, 20), ("spider", 16, 40), ("skeleton", 16, 42))]


@exp("combat", "wave_calm", bots=4, seconds=600, reps=5, wave=False)
@exp("combat", "wave", bots=4, seconds=600, reps=5, wave=True)
def _(g, wave):
    """The same dig with and without a wave of six mobs: the difference is what the mobs cost."""
    if wave:
        fight(g, WAVE, w=32, d=32, h=2, after=15)
    else:
        g.dig(32, 2, 32, night=True, difficulty="normal", gear=gear())


# ---- recovery: something breaks in the middle of the job ---------------------------------------------------------------

def broken(g, **action):
    g.dig(32, 3, 32, actions=[dict({"left": 0.6}, **action)])


exp("recovery", "engine_restart", bots=4, seconds=600)(lambda g: broken(g, do="engine"))
exp("recovery", "server_restart", bots=4, seconds=600)(lambda g: broken(g, do="server"))
exp("recovery", "all_kicked", bots=4, seconds=600)(lambda g: broken(g, kick=True))


# ---- damage: nothing outside the job may change --------------------------------------------------------------------------

@exp("damage", "beside_house", bots=2, seconds=300)
def _(g):
    """A dirt mound against the walls of a house with windows, a door, a torch and a chest."""
    g.dig(16, 3, 32, "dirt", setup=[g.fill((16, 0, 0), (24, 4, 15), "oak_planks"), g.fill((17, 0, 1), (23, 3, 14), "air"),
                                    g.fill((16, 1, 4), (16, 2, 6), "glass"), g.fill((18, 0, 3), (18, 0, 3), "chest"),
                                    g.fill((17, 2, 8), (17, 2, 8), "wall_torch[facing=east]"), g.fill((-1, 0, 0), (-1, 3, 15), "cobblestone_wall")])


@exp("damage", "tower", bots=1, seconds=400)
def _(g):
    """Twelve high: the bots must climb, and take their pillars down again."""
    g.dig(8, 12, 8)


@exp("damage", "gravel_on_farm", bots=1, seconds=300)
def _(g):
    g.dig(12, 4, 12, "gravel", setup=[g.fill((12, -1, 0), (18, -1, 11), "farmland[moisture=7]"), g.fill((12, 0, 0), (18, 0, 11), "wheat[age=7]")])


# ---- supplies: chests and tools let the bots down --------------------------------------------------------------------------

@exp("supplies", "chest_filled_late", bots=2, seconds=400)
def _(g):
    """Empty for the first 40 s: the bots must come back to it."""
    g.dig(32, 1, 16, setup=g.chest(3, 0, -9), tools=False, places={"toolChest": g.xyz(3, 0, -9)},
          actions=[{"after": 40, "run": ["item replace block %s container.%d with %s" % (g.p(3, 0, -9), i, PICK) for i in range(4)]}])


@exp("supplies", "pickaxe_breaks", bots=2, seconds=400)
def _(g):
    """Twenty uses left on each pickaxe, new ones in the chest."""
    g.dig(32, 1, 16, setup=g.chest(3, 0, -9, *[PICK] * 6) + ["give @a diamond_pickaxe[damage=1541]", "give @a cooked_beef 16"], tools=False,
          places={"toolChest": g.xyz(3, 0, -9)})


@exp("supplies", "bed_missing", bots=2, seconds=300)
def _(g):
    g.dig(32, 1, 16, places={"bed": g.xyz(-6, 0, -9)}, night=True, survival={"sleepEnabled": True})


@exp("supplies", "dump_chest_full", bots=2, seconds=300)
def _(g):
    g.dig(32, 1, 16, setup=g.chest(3, 0, -9, *["dirt 64"] * 27) + ["give @a cobblestone 64"] * 30, places={"dumpChest": g.xyz(3, 0, -9)},
          survival={"dumpEnabled": True, "dumpFreeSlotsBelow": 4})


# ---- conditions: a slow server, a slow line ----------------------------------------------------------------------------------

exp("conditions", "server_8_tps", bots=4, seconds=600)(lambda g: g.dig(32, 3, 32, gear=["tick rate 8"]))
exp("conditions", "ping_100", bots=4, seconds=600, delay=100)(lambda g: g.dig(32, 3, 32))
exp("conditions", "ping_300", bots=4, seconds=1200, delay=300)(lambda g: g.dig(32, 3, 32))

# ---- endurance: the same job again and again on one server with one Engine -----------------------------------------------------

exp("endurance", "same_job_again", bots=8, seconds=300)(lambda g: g.dig(64, 1, 32))


# ==== runner ==========================================================================================================

class SlowLine:
    """A TCP proxy that holds every byte back by delay_ms in each direction (a ping of twice that is one round trip)."""

    def __init__(self, port, delay_ms):
        self.target, self.delay = port, delay_ms / 1000.0
        self.sock = socket.socket()
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(512)
        self.port = self.sock.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                a, _ = self.sock.accept()
            except OSError:
                return
            try:
                b = socket.create_connection(("127.0.0.1", self.target))
            except OSError:
                a.close()
                continue
            for s, d in ((a, b), (b, a)):
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                self.pipe(s, d)

    def pipe(self, src, dst):
        q, ready = collections.deque(), threading.Condition()

        def read():
            while True:
                try:
                    data = src.recv(65536)
                except OSError:
                    data = b""
                with ready:
                    q.append((time.perf_counter() + self.delay, data))
                    ready.notify()
                if not data:
                    return

        def write():
            while True:
                with ready:
                    while not q:
                        ready.wait()
                    due, data = q.popleft()
                time.sleep(max(0, due - time.perf_counter()))
                try:
                    if not data:
                        raise OSError
                    dst.sendall(data)
                except OSError:
                    for s in (src, dst):
                        try:
                            s.close()
                        except OSError:
                            pass
                    return
        threading.Thread(target=read, daemon=True).start()
        threading.Thread(target=write, daemon=True).start()

    def close(self):
        self.sock.close()


def memory_mb(process):
    """The working set of a child process, or None."""
    if os.name != "nt":
        return None
    class Counters(ctypes.Structure):
        _fields_ = [("cb", ctypes.c_ulong), ("faults", ctypes.c_ulong)] + [(n, ctypes.c_size_t) for n in (
            "peak", "now", "a", "b", "c", "d", "pagefile", "peak_pagefile")]
    c = Counters(cb=ctypes.sizeof(Counters))
    ok = ctypes.windll.psapi.GetProcessMemoryInfo(ctypes.c_void_p(int(process._handle)), ctypes.byref(c), c.cb)
    return round(c.now / 1048576.0, 1) if ok else None


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()[:12]


class Session:
    """One server and one Engine that run a list of (case name, repeat) one after the other."""

    def __init__(self, root, number, arm, engine, todo, java, template, env, settings=None, libs=None, profile=False):
        first = CASES[todo[0][0]]
        self.bots, self.delay, self.arm, self.engine, self.java, self.env = first["bots"], first["delay"], arm, engine, java, env
        self.todo, self.dir = todo, os.path.join(root, "s%02d" % number)
        self.names = ["E%02d%03d" % (number, b) for b in range(self.bots)]
        self.spec, self.port, self.results, self.memory = [], server_run.free_port(), [], []
        for slot, (name, rep) in enumerate(todo):
            c = CASES[name]
            g = Ground(name, slot, c["bots"], c["seconds"])
            c["f"](g, **c["args"])
            self.spec.append(dict(g.case, rep=rep))
        server_run.prepare_server(self.dir, template, self.port, os.path.join(self.dir, "none.json"), libs=libs)
        if settings:
            os.makedirs(os.path.join(self.dir, "config"), exist_ok=True)
            json.dump(settings, open(os.path.join(self.dir, "config", "manhattan-fleet.json"), "w"))
        self.profile = profile
        path = os.path.join(self.dir, "experiment.json")
        json.dump({"bots": self.bots, "cases": self.spec}, open(path, "w"))
        with open(os.path.join(self.dir, "server.properties"), "a") as f:
            f.write("manhattan-experiment=%s\n" % path.replace("\\", "/").replace(":", "\\:"))
        self.limit = 300 + sum(c["seconds"] + 90 for c in self.spec)
        self.problems = []
        # (an Engine whose runner was killed goes away by itself)
        self.env = dict(env, MANHATTAN_WORKER_TIMEOUT_SECS=str(self.limit + 120))
        if profile:
            self.env["JDK_JAVA_OPTIONS"] = "-XX:StartFlightRecording=filename=server.jfr,dumponexit=true -XX:FlightRecorderOptions=stackdepth=128"

    def start_server(self):
        self.server = subprocess.Popen([self.java, "-Xmx3G", "-Djdk.net.unixdomain.tmpdir=" + self.env["TMP"], "-Djava.io.tmpdir=" + self.env["TMP"],
                                        "-jar", "server.jar", "nogui"], cwd=self.dir, env=self.env, stdin=subprocess.PIPE,
                                       stdout=open(os.path.join(self.dir, "server.log"), "a"), stderr=subprocess.STDOUT, text=True)

    def start_engine(self, port):
        self.worker = subprocess.Popen([self.engine, "worker", str(port)] + self.names, cwd=self.dir, env=self.env,
                                       stdout=open(os.path.join(self.dir, "engine.log"), "a"), stderr=subprocess.STDOUT)

    def stop_server(self):
        if self.server.poll() is None:
            try:
                self.server.stdin.write("stop\n")
                self.server.stdin.flush()
                self.server.wait(90)
            except (OSError, subprocess.TimeoutExpired):
                self.server.kill()
                self.server.wait()

    def run(self):
        line = SlowLine(self.port, self.delay / 2) if self.delay else None
        self.worker = None
        began, crashes, sampled = time.time(), 0, 0
        self.start_server()
        try:
            while not os.path.isfile(os.path.join(self.dir, "server.log")):
                time.sleep(0.2)
            log = open(os.path.join(self.dir, "server.log"), encoding="utf-8", errors="replace")
            rest = ""
            while True:
                rest += log.read()
                *lines, rest = rest.split("\n")
                for text in lines:
                    if "Done (" in text and self.worker is None:
                        self.start_engine(line.port if line else self.port)
                    elif "EXP_RESULT " in text:
                        self.results.append(dict(json.loads(text.split("EXP_RESULT ", 1)[1]), arm=self.arm, session=os.path.basename(self.dir)))
                        r = self.results[-1]
                        print("%s %-20s #%-2d %-7s %4d s  left %d  deaths %d" % (
                            self.arm, r["case"], r["rep"], r["ended"], (r["end_ms"] - r["start_ms"]) / 1000, r["left"], len(r["deaths"])), flush=True)
                    elif "EXP_DO engine" in text:
                        self.worker.kill()
                        self.worker.wait()
                        self.start_engine(line.port if line else self.port)
                    elif "EXP_DO server" in text:
                        self.stop_server()
                        self.start_server()
                    elif "EXP_LOST" in text:
                        self.problems.append(text.split("]: ", 1)[-1])
                    elif "EXP_END" in text:
                        time.sleep(6)  # the bots' last ledger lines
                        return
                if self.server.poll() is not None:
                    self.problems.append("the server ended by itself")
                    return
                if self.worker and self.worker.poll() is not None:
                    crashes += 1
                    self.problems.append("the Engine ended by itself (exit code %s)" % self.worker.returncode)
                    if crashes > 5:
                        return
                    self.start_engine(line.port if line else self.port)
                if time.time() > began + self.limit:
                    self.problems.append("out of time")
                    return
                if self.worker and time.time() >= sampled + 5:
                    sampled = time.time()
                    self.memory.append((int(sampled * 1000), memory_mb(self.worker)))
                time.sleep(0.5)
        finally:
            if self.worker and self.worker.poll() is None:
                self.worker.kill()
            self.stop_server()
            if line:
                line.close()
            self.attach()

    def attach(self):
        """Adds what the Engine wrote to each result: the time ledger, the fights and the memory."""
        events = []
        path = os.path.join(self.dir, "engine.log")
        for text in open(path, encoding="utf-8", errors="replace") if os.path.isfile(path) else ():
            if text.startswith('{"') and '"v":1' in text:
                try:
                    events.append(json.loads(text))
                except ValueError:
                    pass
        for r in self.results:
            a, b = r["start_ms"], r["end_ms"]
            ticks, fights = collections.Counter(), []
            for e in events:
                if e["event"] == "ledger":
                    # a line covers the span before it: the part inside this case
                    end, span = e["ts_ms"], max(1, e["span_ms"])
                    share = max(0, min(end, b) - max(end - span, a)) / span
                    for k, n in e["ticks"].items():
                        ticks[k] += n * share
                elif e["event"] == "fight" and a <= e["ts_ms"] <= b + 3000:  # (a mob falls for a second)
                    fights.append({k: e[k] for k in ("worker", "mob", "outcome", "health_lost", "ticks")})
            r["ledger"] = {k: round(v) for k, v in ticks.items() if round(v)}
            r["fights"] = fights
            mem = [m for t, m in self.memory if a <= t <= b and m is not None]
            r["engine_mb"] = mem[-1] if mem else None
        if self.profile and self.results:
            for r, share in zip(self.results, tick_shares(self.java, os.path.join(self.dir, "server.jfr"), self.results)):
                r["shares"] = share


SHARES = {"tracking": ("ChunkMap$TrackedEntity.", "ChunkMap.tick()", "ServerEntity."), "items": ("ItemEntity.tick()",),
          "fleet": ("dev.manhattan.fleet.",)}


def tick_shares(java, path, results):
    """For each result the share of the server thread's samples whose stack holds a frame of each kind (a sample can
    count for two kinds: they do not add up to 100 %)."""
    jfr = os.path.join(os.path.dirname(java), "jfr" + os.path.splitext(java)[1])
    p = subprocess.Popen([jfr, "print", "--events", "jdk.ExecutionSample", "--stack-depth", "128", path], stdout=subprocess.PIPE,
                         text=True, encoding="utf-8", errors="replace")
    counts, event = [collections.Counter() for _ in results], []
    for line in p.stdout:
        event.append(line)
        if line.rstrip() != "}":
            continue
        text, event = "".join(event), []
        at = re.search(r"startTime = (\d+):(\d+):(\d+)\.(\d+) \((\d+)-(\d+)-(\d+)\)", text)
        if not at or not re.search(r'sampledThread = "Server thread"', text):
            continue
        h, mi, s, ms, y, mo, d = map(int, at.groups())
        ms += 1000 * time.mktime((y, mo, d, h, mi, s, 0, 0, -1))
        for r, c in zip(results, counts):
            if r["start_ms"] <= ms <= r["end_ms"]:
                c["samples"] += 1
                c.update(k for k, frames in SHARES.items() if any(f in text for f in frames))
    p.wait()
    return [dict({k: round(100 * c[k] / max(1, c["samples"]), 1) for k in SHARES}, samples=c["samples"]) for c in counts]


def machine():
    out = {"cpus": os.cpu_count()}
    try:
        q = "(Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average; [math]::Round((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory/1MB)"
        a = subprocess.run(["powershell", "-NoProfile", "-Command", q], capture_output=True, text=True, timeout=60).stdout.split()
        out.update(cpu_load=float(a[0].replace(",", ".")), free_gb=float(a[1]))
    except Exception:
        pass
    return out


def sessions(names, reps, arms, per_server=0):
    """[(arm, [(case, repeat), ...])]. A session has one number of bots and one line. With several arms each repeat runs all
    of them on fresh servers, each time starting with the next one (A B, B A, A B...): what drifts falls on all alike."""
    groups = collections.OrderedDict()
    for n in names:
        c = CASES[n]
        key = (c["bots"], c["delay"], n if c["category"] in ("endurance", "recovery", "supplies") else "")
        groups.setdefault(key, []).append(n)
    out = []
    if len(arms) > 1:
        for i in range(max(reps(n) for n in names)):
            for g in groups.values():
                todo = [(n, i) for n in g if i < reps(n)]
                if todo:
                    k = i % len(arms)
                    out += [(arm, todo) for arm in arms[k:] + arms[:k]]
        return out
    for g in groups.values():
        todo = [(n, i) for i in range(max(reps(n) for n in g)) for n in g if i < reps(n)]
        # an Engine that found a chest empty avoids it for ten minutes, into the next case: a fresh one each time
        size = per_server or {"endurance": len(todo), "supplies": 1}.get(CASES[g[0]]["category"], 24)
        out += [(arms[0], todo[i:i + size]) for i in range(0, len(todo), size)]
    return out


def run(a):
    names = [n for n, c in CASES.items() if (not a.category or c["category"] in a.category.split(",")) and (not a.only or re.search(a.only, n))]
    if not names:
        sys.exit("no case fits")
    root = os.path.join(ROOT, a.run)
    if os.path.exists(root):
        sys.exit("%s exists: take another name" % root)
    os.makedirs(root)
    engines = {}
    for arm, path in (("A", server_run.engine_binary(a.engine)), ("B", a.engine_b)):
        if path:
            engines[arm] = os.path.join(root, "engine-%s.exe" % arm)
            shutil.copy2(path, engines[arm])
    how = {arm: {} for arm in engines}
    if a.arm:
        if a.engine_b:
            sys.exit("--arm compares server settings, --engine-b Engines: one at a time")
        how = collections.OrderedDict(map(parse_arm, a.arm))
        engines = {arm: engines["A"] for arm in how}
    java, template = server_run.find_java(a.java), server_run.find_template()
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    env = dict(os.environ, TMP=tmp, TEMP=tmp)
    git = lambda *x: subprocess.run(["git", "-C", REPO] + list(x), capture_output=True, text=True).stdout.strip()
    meta = {"run": a.run, "started": time.strftime("%Y-%m-%d %H:%M:%S"), "commit": git("rev-parse", "--short", "HEAD"),
            "changed": bool(git("status", "--porcelain", "-uno")), "engines": {k: sha(v) for k, v in engines.items()},
            "servers": a.servers, "arms": how, "machine": machine(), "cases": {n: {k: CASES[n][k] for k in ("category", "bots", "delay", "seconds")} for n in names}}
    settings = {k: dict(x.split("=", 1) for x in v or []) for k, v in (("A", a.env_a), ("B", a.env_b))}
    meta["settings"] = settings
    plan = sessions(names, lambda n: a.reps or CASES[n]["reps"], list(engines), a.per_server)
    print("%d cases, %d runs of a case on %d servers, %d at a time" % (len(names), sum(len(t) for _, t in plan), len(plan), a.servers), flush=True)
    results, problems, lock, queue = [], [], threading.Lock(), collections.deque(enumerate(plan))

    def work():
        while True:
            with lock:
                if not queue:
                    return
                i, (arm, todo) = queue.popleft()
            try:
                s = Session(root, i, arm, engines[arm], todo, java, template, dict(env, **settings.get(arm, settings["A"])), profile=a.profile, **how[arm])
                s.run()
                found, bad = s.results, s.problems
            except Exception as e:  # one server's trouble must not take the others' results
                found, bad = [], ["%s: %s" % (type(e).__name__, e)]
            missing = set(todo) - {(r["case"], r["rep"]) for r in found}
            with lock:
                results.extend(found)
                problems.extend("s%02d: %s" % (i, b) for b in bad)
                problems.extend("s%02d: %s #%d has no result" % (i, n, k) for n, k in sorted(missing))
                meta["problems"] = problems
                json.dump({"meta": meta, "results": results}, open(os.path.join(root, "results.json"), "w"), indent=1)
    threads = [threading.Thread(target=work) for _ in range(a.servers)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    meta["finished"] = time.strftime("%Y-%m-%d %H:%M:%S")
    json.dump({"meta": meta, "results": results}, open(os.path.join(root, "results.json"), "w"), indent=1)
    with open(os.path.join(ROOT, "history.jsonl"), "a", encoding="utf-8") as f:
        for r in results:
            f.write(json.dumps(dict(r, run=a.run, commit=meta["commit"], changed=meta["changed"], engine=meta["engines"][r["arm"]],
                                    machine=meta["machine"], category=CASES[r["case"]]["category"])) + "\n")
    print(report(a.run))
    names = list(engines)
    for b in names[1:]:
        print(compare([r for r in results if r["arm"] == names[0]], [r for r in results if r["arm"] == b], names[0], b))
    if a.arm or a.profile:
        print(server_load(results, names))
    sys.exit(bool(problems))


# ==== reports =========================================================================================================

def parse_arm(text):
    """"off:botEntityFilter=false" -> the arm's name and its Fleet settings; "libs=FOLDER" takes the server jars from there"""
    name, _, rest = text.partition(":")
    out = {"settings": {}}
    for part in filter(None, rest.split(",")):
        k, v = part.split("=", 1)
        if k == "libs":
            out["libs"] = os.path.abspath(v)
        else:
            out["settings"][k] = json.loads(v)
    return name, out


def server_load(results, arms):
    """What each arm cost the server: medians over the runs, with the lowest and the highest."""
    L = ["", "## Server load", "", "| case | arm | runs | tick ms | 95th percentile ms | tracking | items | Fleet mod | items lying about | job s |",
         "|---|---|---|---|---|---|---|---|---|---|"]

    def cell(rs, f, form="%.1f"):
        v = [x for x in map(f, rs) if x is not None]
        return (form + " (" + form + "-" + form + ")") % (statistics.median(v), min(v), max(v)) if v else "-"
    for n, rs in by_case(results).items():
        for arm in arms:
            mine = [r for r in rs if r["arm"] == arm]
            if mine:
                share = lambda k: cell(mine, lambda r: r.get("shares", {}).get(k), "%.0f") + (" %" if "shares" in mine[0] else "")
                L.append("| %s | %s | %d | %s | %s | %s | %s | %s | %s | %s |" % (n, arm, len(mine), cell(mine, lambda r: r.get("tick_mean")),
                         cell(mine, lambda r: r.get("tick_p95")), share("tracking"), share("items"), share("fleet"),
                         cell(mine, lambda r: r.get("items_mean"), "%.0f"), cell(mine, seconds, "%.0f")))
    return "\n".join(L)


def load(name):
    p = name if os.path.isfile(name) else os.path.join(ROOT, name, "results.json")
    return json.load(open(p, encoding="utf-8"))


def interval(xs, stat=statistics.median, n=2000):
    """The 95 % bootstrap interval of a statistic; None below five values (it would only look sure)."""
    if len(xs) < 5:
        return None
    rnd = random.Random(1)
    v = sorted(stat(rnd.choices(xs, k=len(xs))) for _ in range(n))
    return v[int(n * 0.025)], v[int(n * 0.975)]


def rate_interval(k, n, z=1.96):
    """Wilson's interval of a rate: honest for 20 of 20 too."""
    p, d = k / n, 1 + z * z / n
    m, w = (p + z * z / (2 * n)) / d, z * ((p * (1 - p) / n + z * z / (4 * n * n)) ** 0.5) / d
    return max(0.0, m - w), min(1.0, m + w)


def seconds(r):
    """How long the job took (a fight may go on after it), None where the case did not end."""
    return r["job_ms"] / 1000 if r["ended"] == "done" else None


def tick_rate(r):
    """The ticks a second the server managed: under 20 it was overloaded (or told to be slow)."""
    return r["ticks"] / ((r["end_ms"] - r["start_ms"]) / 1000)


def good(r):
    build = CASES.get(r["case"], {}).get("category") == "speed" and r["case"] in ("fill_water", "build_hut")
    return r["ended"] == "done" and not r["sections_not_done"] and not r["failed_checks"] and (build or r["left"] == 0)


def span(iv, f="%.0f"):
    return "" if iv is None else " (" + f % iv[0] + "-" + f % iv[1] + ")"


def by_case(results):
    out = collections.OrderedDict()
    for n in list(CASES) + sorted({r["case"] for r in results} - set(CASES)):
        rs = [r for r in results if r["case"] == n]
        if rs:
            out[n] = rs
    return out


def report(name):
    d = load(name)
    meta, L = d["meta"], []
    L += ["# Experiments: %s" % meta["run"], "",
          "Commit %s%s, Engine %s, %s to %s, machine %s." % (meta["commit"], " with changes" if meta["changed"] else "",
           ", ".join("%s=%s" % kv for kv in meta["engines"].items()), meta["started"], meta.get("finished", "-"), meta["machine"]), ""]
    for p in meta.get("problems", []):
        L.append("- PROBLEM: %s" % p)
    for arm in sorted({r["arm"] for r in d["results"]}):
        cases = by_case([r for r in d["results"] if r["arm"] == arm])
        L += ["", "## Engine %s" % arm, "", "| case | done | seconds (95 %) | to 90 % / 99 % | blocks per bot-minute | deaths per run | health lost | "
              "outside changed | breaks per block | extra leases | mspt | ticks a second |", "|---|---|---|---|---|---|---|---|---|---|---|---|"]
        med = lambda rs, k: (lambda v: "%.0f" % (statistics.median(v) / 1000) if v else "-")([r[k] for r in rs if r.get(k) is not None])
        for n, rs in cases.items():
            t = [seconds(r) for r in rs if good(r)]
            pace = [r["work"] / r["bots"] / (seconds(r) / 60) for r in rs if good(r) and r["work"]]
            out = [r["outside_changed"] for r in rs if r["outside_changed"] is not None]
            again = [(r["broken_inside"]) / r["work"] for r in rs if r["work"] and r["broken_inside"]]
            L.append("| %s | %d/%d | %s | %s / %s | %s | %.2f | %.1f | %s | %s | %.1f | %.1f | %.1f |" % (
                n, sum(map(good, rs)), len(rs), "%.0f%s" % (statistics.median(t), span(interval(t))) if t else "-", med(rs, "t90_ms"), med(rs, "t99_ms"),
                "%.0f" % statistics.median(pace) if pace else "-", statistics.mean(len(r["deaths"]) for r in rs),
                statistics.mean(sum(r["health_lost"].values()) for r in rs), "%.0f" % statistics.median(out) if out else "-",
                "%.2f" % statistics.median(again) if again else "-", statistics.mean(r["leases"] - r["sections"] for r in rs),
                statistics.mean(r["mspt_mean"] for r in rs), statistics.mean(map(tick_rate, rs))))
        L += ["", "### Where the bots' time went (% of bot time)", ""]
        for n, rs in cases.items():
            c = collections.Counter()
            for r in rs:
                c.update(r["ledger"])
            tot = sum(c.values())
            want = sum((r["end_ms"] - r["start_ms"]) / 50 * r["bots"] for r in rs)
            if tot:
                L.append("- **%s**: %s (the ledger covers %.0f %% of the time)" % (
                    n, ", ".join("%s %.0f" % (k, 100 * v / tot) for k, v in c.most_common() if v >= tot / 200), 100 * tot / want))
        fights = {n: rs for n, rs in cases.items() if CASES.get(n, {}).get("category") == "combat"}
        if fights:
            L += ["", "### Combat", "", "| case | no death (95 %) | mobs killed by bots | died otherwise | left alive | seconds per kill | hits on other bots | causes of death |",
                  "|---|---|---|---|---|---|---|---|"]
            for n, rs in fights.items():
                ok = sum(not r["deaths"] for r in rs)
                lo, hi = rate_interval(ok, len(rs))
                kills = [f["ticks"] / 20 for r in rs for f in r["fights"] if f["outcome"] == "killed"]
                why = collections.Counter("%s by %s" % (x.get("cause"), x.get("killer")) for r in rs for x in r["deaths"])
                L.append("| %s | %d/%d (%.0f-%.0f %%) | %d | %d | %d | %s | %d | %s |" % (
                    n, ok, len(rs), 100 * lo, 100 * hi, sum(r["mob_deaths"].get("by_bots", 0) for r in rs), sum(r["mob_deaths"].get("other", 0) for r in rs),
                    sum(r["mobs_left"] for r in rs), "%.1f" % statistics.median(kills) if kills else "-", sum(r["friendly_hits"] for r in rs),
                    ", ".join("%s: %d" % kv for kv in why.most_common(3)) or "-"))
        L += pairs(cases)
        bad = [(n, r) for n, rs in cases.items() for r in rs if not good(r) or r["failed_commands"] or r["outside_changed"]]
        if bad:
            L += ["", "### To look at", ""]
        for n, r in bad:
            why = [] if good(r) else ["%s, %d left" % (r["ended"], r["left"])] + r["sections_not_done"][:2] + r["failed_checks"][:2]
            if r["failed_commands"]:
                why.append("setup command failed: %s" % r["failed_commands"][0])
            if r["outside_changed"]:
                why.append("%d blocks outside the job: %s" % (r["outside_changed"], ", ".join("%s x%d" % kv for kv in list(r["outside_kinds"].items())[:4])))
            L.append("- %s #%d (%s): %s" % (n, r["rep"], r["session"], "; ".join(why)))
    text = "\n".join(L) + "\n"
    if not os.path.isfile(name):
        open(os.path.join(ROOT, name, "report.md"), "w", encoding="utf-8").write(text)
    return text


def pairs(cases):
    """Questions that take two cases, or the first and the last runs of one."""
    L, t = [], {n: [seconds(r) for r in rs if good(r)] for n, rs in cases.items()}
    def more(a, b, what):
        if t.get(a) and t.get(b):
            x, y = statistics.median(t[a]), statistics.median(t[b])
            L.append("- %s: %s takes %.0f s, %s %.0f s (%+.0f %%)" % (what, b, y, a, x, 100 * (y / x - 1)))
    more("wave_calm", "wave", "Work time lost to mobs")
    for n in ("engine_restart", "server_restart", "all_kicked"):
        more("dig_open", n, "Cost of the break")
    for n in ("server_8_tps", "ping_100", "ping_300"):
        more("dig_open", n, "Cost of the condition")
    for n in (16, 64):
        if t.get("scale_4") and t.get("scale_%d" % n):
            up = statistics.median(t["scale_4"]) / statistics.median(t["scale_%d" % n])
            L.append("- Speed-up from 4 to %d bots: %.1f of %d (%.0f %%)" % (n, up, n // 4, 100 * up / (n / 4)))
    more("scale_64_no_drops", "scale_64", "Cost of the dropped items")
    rs = sorted(cases.get("same_job_again", []), key=lambda r: r["start_ms"])
    if len(rs) >= 6:
        k = len(rs) // 3
        mean = lambda xs: statistics.mean([x for x in xs if x is not None] or [0])
        L.append("- Endurance, first %d jobs against the last %d: %.0f s and %.0f s, Engine memory %.0f MB and %.0f MB" % (
            k, k, mean(map(seconds, rs[:k])), mean(map(seconds, rs[-k:])), mean(r["engine_mb"] for r in rs[:k]), mean(r["engine_mb"] for r in rs[-k:])))
    return ["", "### Comparisons", ""] + L if L else []


def compare(a, b, na, nb):
    """B against A for every case both have. A difference counts only where the interval of the ratio leaves out 1."""
    L = ["", "## %s against %s" % (nb, na), "", "| case | %s s | %s s | change (95 %%) | verdict | deaths per run | done |" % (na, nb), "|---|---|---|---|---|---|---|"]
    ca, cb, rnd = by_case(a), by_case(b), random.Random(1)
    for n in ca:
        if n not in cb:
            continue
        x, y = [seconds(r) for r in ca[n] if good(r)], [seconds(r) for r in cb[n] if good(r)]
        dead = "%.2f -> %.2f" % tuple(statistics.mean(len(r["deaths"]) for r in rs) for rs in (ca[n], cb[n]))
        done = "%d/%d -> %d/%d" % (sum(map(good, ca[n])), len(ca[n]), sum(map(good, cb[n])), len(cb[n]))
        if not x or not y:
            L.append("| %s | - | - | - | no finished run | %s | %s |" % (n, dead, done))
            continue
        mx, my = statistics.median(x), statistics.median(y)
        if min(len(x), len(y)) < 5:
            iv, verdict = "", "too few runs"
        else:
            v = sorted(statistics.median(rnd.choices(y, k=len(y))) / statistics.median(rnd.choices(x, k=len(x))) for _ in range(4000))
            lo, hi = v[100], v[3899]
            iv = " (%+.0f to %+.0f %%)" % (100 * (lo - 1), 100 * (hi - 1))
            verdict = "faster" if hi < 1 else "slower" if lo > 1 else "no clear difference"
        L.append("| %s | %.0f | %.0f | %+.0f %%%s | %s | %s | %s |" % (n, mx, my, 100 * (my / mx - 1), iv, verdict, dead, done))
    return "\n".join(L) + "\n"


def dry_run(path):
    """{minutes, deaths} of a real_run.py / dryrun.py folder, or any numbers from a json file."""
    if os.path.isfile(path):
        return json.load(open(path, encoding="utf-8"))
    rows = [json.loads(x) for x in open(os.path.join(path, "real-progress.jsonl"), encoding="utf-8")]
    return {"minutes": rows[-1]["min"], "deaths": rows[-1]["deaths"], "blocks_left": rows[-1]["solid_left"], "sections_failed": rows[-1]["failed"]}


def accuracy(predicted, actual):
    p, q = dry_run(predicted), dry_run(actual)
    L = ["| value | dry run | real | real / dry run |", "|---|---|---|---|"]
    for k in p:
        if isinstance(p[k], (int, float)) and isinstance(q.get(k), (int, float)):
            L.append("| %s | %s | %s | %s |" % (k, p[k], q[k], "%.2f" % (q[k] / p[k]) if p[k] else "-"))
    L += ["Only in one of the two: %s" % ", ".join(sorted(set(p) ^ set(q)))] if set(p) ^ set(q) else []
    return "\n".join(L)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list")
    r = sub.add_parser("run")
    r.add_argument("--run", required=True)
    r.add_argument("--category")
    r.add_argument("--only", help="regular expression on the case name")
    r.add_argument("--reps", type=int, help="runs of each case (default by category)")
    r.add_argument("--servers", type=int, default=3, help="servers at a time; 1 for the steadiest times")
    r.add_argument("--per-server", type=int, default=0, help="runs of a case on one server, then a fresh one; 1 with --servers 8 and --reps 8 is 8 servers at once (without it one server takes up to 24 in a row)")
    r.add_argument("--engine")
    r.add_argument("--engine-b", help="a second Engine to compare with the first, in alternating order")
    r.add_argument("--env-a", action="append", metavar="NAME=VALUE", help="an environment setting for the first Engine only")
    r.add_argument("--env-b", action="append", metavar="NAME=VALUE", help="and for the second")
    r.add_argument("--arm", action="append", metavar="NAME[:setting=value,...]", help="one set of Fleet server settings; several are "
                   "compared in alternating order. libs=FOLDER takes the server jars from there")
    r.add_argument("--profile", action="store_true", help="a flight recording of each server: the share of tracking, items and the Fleet mod")
    r.add_argument("--java")
    sub.add_parser("report").add_argument("name")
    for n in ("compare", "accuracy"):
        q = sub.add_parser(n)
        q.add_argument("a")
        q.add_argument("b", nargs="?" if n == "compare" else None)
    a = ap.parse_args()
    if a.cmd == "list":
        for n, c in CASES.items():
            print("%-11s %-20s %3d bots  %2d runs  %4d s at most" % (c["category"], n, c["bots"], c["reps"], c["seconds"]))
    elif a.cmd == "run":
        run(a)
    elif a.cmd == "report":
        print(report(a.name))
    elif a.cmd == "accuracy":
        print(accuracy(a.a, a.b))
    elif a.b:
        print(compare(load(a.a)["results"], load(a.b)["results"], os.path.basename(a.a), os.path.basename(a.b)))
    else:
        rs = load(a.a)["results"]
        print(compare([r for r in rs if r["arm"] == "A"], [r for r in rs if r["arm"] == "B"], "A", "B"))


if __name__ == "__main__":
    main()

"""Writes the schematics build_check.py calls "made": blocks no collected schematic has, in every direction and setting.

    python tests/suite/build_made.py            # -> tmp/schem/made/*.litematic

Each block stands by itself on a floor (or on the post, wall or beam it needs), two apart, so that a wrong one is
that block's own fault and not its neighbour's.
"""
import os, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(os.path.dirname(HERE), "ingame"))
import litematic  # noqa: E402

OUT = os.path.join(REPO, "tmp", "schem", "made")
FLAT = ("north", "east", "south", "west")
ALL = FLAT + ("up", "down")
STEP = {"north": (0, 0, -1), "south": (0, 0, 1), "west": (-1, 0, 0), "east": (1, 0, 0), "up": (0, 1, 0), "down": (0, -1, 0)}
BACK = {"north": "south", "south": "north", "west": "east", "east": "west", "up": "down", "down": "up"}


class Sheet:
    """Places things in rows of cells three wide; y 0 is the floor."""

    def __init__(self, wide=8, each=3):
        self.wide, self.each, self.n, self.blocks = wide, each, 0, {}

    def put(self, *parts):
        """parts: (dx, dy, dz, block) round the middle of the next cell, one over the floor"""
        cx, cz = 1 + self.each * (self.n % self.wide), 1 + self.each * (self.n // self.wide)
        self.n += 1
        for dx, dy, dz, b in parts:
            self.blocks[cx + dx, 1 + dy, cz + dz] = b

    def on_floor(self, b):
        self.put((0, 0, 0, b))

    def on_wall(self, b, facing):
        """hangs on the block behind it"""
        d = STEP[BACK[facing]]
        self.put((0, 0, 0, b), (d[0], d[1], d[2], "smooth_stone"))

    def under(self, b):
        """hangs under a beam on a post"""
        self.put((0, 1, 0, b), (0, 2, 0, "smooth_stone"), (1, 0, 0, "smooth_stone"), (1, 1, 0, "smooth_stone"), (1, 2, 0, "smooth_stone"))

    def write(self, name):
        w, d = self.each * self.wide, self.each * -(-self.n // self.wide)
        for x in range(w):
            for z in range(d):
                self.blocks[x, 0, z] = "smooth_stone"
        h = 1 + max(y for _, y, _ in self.blocks)
        litematic.write(os.path.join(OUT, name + ".litematic"), name, (w, h, d), {k: "minecraft:" + v for k, v in self.blocks.items()})
        print("%-12s %5d blocks, %d x %d x %d" % (name, len(self.blocks), w, h, d))


def directions():
    s = Sheet()
    for b in ("observer", "piston", "sticky_piston", "dispenser", "dropper", "barrel"):
        for f in ALL:
            s.on_floor("%s[facing=%s]" % (b, f))
    for f in ("north_up", "east_up", "south_up", "west_up", "up_north", "up_east", "down_south", "down_west"):
        s.on_floor("crafter[orientation=%s]" % f)
    for b in ("furnace", "lectern", "anvil", "carved_pumpkin", "calibrated_sculk_sensor", "loom", "stonecutter", "ender_chest", "end_portal_frame"):
        if b != "end_portal_frame":
            for f in FLAT:
                s.on_floor("%s[facing=%s]" % (b, f))
    for f in FLAT:
        for half in ("bottom", "top"):
            s.on_floor("oak_stairs[facing=%s,half=%s]" % (f, half))
    for f in ("down",) + FLAT:
        s.on_floor("hopper[facing=%s]" % f)
    for a in "xyz":
        s.on_floor("oak_log[axis=%s]" % a)
        s.on_floor("iron_chain[axis=%s]" % a) if a == "y" else None
    for t in ("bottom", "double"):
        s.on_floor("oak_slab[type=%s]" % t)
    for r in range(0, 16, 3):
        s.on_floor("oak_sign[rotation=%d]" % r)
        s.on_floor("white_banner[rotation=%d]" % r)
        s.on_floor("skeleton_skull[rotation=%d]" % r)
    for b in ("slime_block", "honey_block", "sculk_sensor", "copper_bulb", "cauldron", "composter", "flower_pot", "decorated_pot", "target", "redstone_lamp",
              "enchanting_table", "crafting_table"):
        s.on_floor(b)
    s.write("directions")


def hanging():
    s = Sheet()
    for b in ("ladder", "wall_torch", "redstone_wall_torch", "tripwire_hook", "oak_wall_sign", "white_wall_banner", "skeleton_wall_skull"):
        for f in FLAT:
            s.on_wall("%s[facing=%s]" % (b, f), f)
    for b in ("lever", "stone_button", "grindstone"):
        for f in FLAT:
            s.on_wall("%s[face=wall,facing=%s]" % (b, f), f)
            s.on_floor("%s[face=floor,facing=%s]" % (b, f))
            s.under("%s[face=ceiling,facing=%s]" % (b, f))
    for f in ALL:
        d = STEP[BACK[f]]
        for b in ("lightning_rod", "end_rod", "amethyst_cluster"):
            if f == "up":
                s.on_floor("%s[facing=up]" % b)
            elif f == "down":
                s.under("%s[facing=down]" % b)
            else:
                s.on_wall("%s[facing=%s]" % (b, f), f)
    s.on_floor("lantern[hanging=false]")
    s.under("lantern[hanging=true]")
    s.under("pointed_dripstone[vertical_direction=down,thickness=tip]")
    s.on_floor("pointed_dripstone[vertical_direction=up,thickness=tip]")
    s.on_floor("bell[attachment=floor,facing=north]")
    s.under("bell[attachment=ceiling,facing=east]")
    for n in range(1, 5):
        s.on_floor("candle[candles=%d]" % n)
    for b in ("torch", "redstone_torch", "white_carpet", "oak_pressure_plate", "snow[layers=1]", "snow[layers=5]"):
        s.on_floor(b)
    s.write("hanging")


def settings():
    s = Sheet()
    for f in FLAT:
        for d in range(1, 5):
            s.on_floor("repeater[facing=%s,delay=%d]" % (f, d))
        for m in ("compare", "subtract"):
            s.on_floor("comparator[facing=%s,mode=%s]" % (f, m))
        for o in ("false", "true"):
            s.on_floor("oak_fence_gate[facing=%s,open=%s]" % (f, o))
            for half in ("bottom", "top"):
                s.on_wall("oak_trapdoor[facing=%s,half=%s,open=%s]" % (f, half, o), f)
        for half in ("bottom", "top"):
            s.on_wall("iron_trapdoor[facing=%s,half=%s]" % (f, half), f)
        for b, opens in (("oak_door", ("false", "true")), ("iron_door", ("false",))):
            for h in ("left", "right"):
                for o in opens:
                    p = "[facing=%s,hinge=%s,open=%s,half=" % (f, h, o)
                    s.put((0, 0, 0, b + p + "lower]"), (0, 1, 0, b + p + "upper]"))
        s.on_wall("lever[face=wall,facing=%s,powered=true]" % f, f)
        # the half chests: left has its other half clockwise of the front
        x, _, z = STEP[f]
        for b in ("chest", "trapped_chest"):
            s.put((0, 0, 0, "%s[facing=%s,type=left]" % (b, f)), (-z, 0, x, "%s[facing=%s,type=right]" % (b, f)))
        s.put((0, 0, 0, "chest[facing=%s,type=single]" % f), (-z, 0, x, "chest[facing=%s,type=single]" % f))
    for n in range(0, 25, 4):
        s.on_floor("note_block[instrument=basedrum,note=%d,powered=false]" % n)
    for i in ("false", "true"):
        s.on_floor("daylight_detector[inverted=%s]" % i)
    s.write("settings")


def rails():
    # (rails join their neighbours: room between them)
    s = Sheet(6, 5)
    for b in ("rail", "powered_rail", "detector_rail", "activator_rail"):
        for a in ("north_south", "east_west"):
            s.on_floor("%s[shape=%s]" % (b, a))
        for f in FLAT:
            x, _, z = STEP[f]
            along = "east_west" if x else "north_south"
            s.put((0, 0, 0, "%s[shape=ascending_%s]" % (b, f)), (x, 0, z, "smooth_stone"), (x, 1, z, "%s[shape=%s]" % (b, along)),
                  (-x, 0, -z, "%s[shape=%s]" % (b, along)))
    for a, b in (("south", "east"), ("south", "west"), ("north", "west"), ("north", "east")):
        (ax, _, az), (bx, _, bz) = STEP[a], STEP[b]
        s.put((0, 0, 0, "rail[shape=%s_%s]" % (a, b)), (ax, 0, az, "rail[shape=north_south]"), (bx, 0, bz, "rail[shape=east_west]"))
    s.write("rails")


def fluids():
    """Basins with sources, a fall between two of them, and blocks full of water."""
    s = Sheet(4)
    ring = [(x, 0, z, "stone_bricks") for x in (-1, 0, 1) for z in (-1, 0, 1) if x or z]
    for f in ("water", "lava"):
        for _ in range(4):
            s.put(*ring, (0, 0, 0, f + "[level=0]"))
    for b in ("oak_leaves[persistent=true,", "oak_stairs[facing=east,", "oak_slab[type=bottom,", "oak_fence[", "copper_grate[", "iron_bars[", "ladder[facing=west,", "oak_trapdoor[facing=west,"):
        s.put(*ring, (0, 0, 0, b + "waterlogged=true]"))
    s.write("fluids")
    p = {}
    for x in range(12):
        for z in range(9):
            p[x, 0, z] = "smooth_stone"
            for y in (1, 2, 3):
                if x in (0, 11) or z in (0, 8):
                    p[x, y, z] = "stone_bricks"
                else:
                    p[x, y, z] = "water[level=0]" if y < 3 else "air"
    litematic.write(os.path.join(OUT, "pool.litematic"), "pool", (12, 4, 9), {k: "minecraft:" + v for k, v in p.items()})


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    for f in (directions, hanging, settings, rails, fluids):
        f()

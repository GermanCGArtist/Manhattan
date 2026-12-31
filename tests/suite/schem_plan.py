"""The blocks a project's SCHEM_BUILD task has to end with, read from the schematics the project carries.

    import schem_plan
    p = schem_plan.plan(project, task.get("placement"))   -> Plan; ValueError says why there is none
    p.cells                                               {(x, y, z): "oak_stairs[facing=east,...]"}, air included
    schem_plan.same(world_block, wanted)                  the same block, but for what neighbours or use set
    schem_plan.item(wanted)                               the item that places it, or None (fluids)

Same rules as the Engine (rust/engine/src/schem.rs) and the bridge's end check (SchemPlan.java). Block defaults,
bodies and items come from the Engine's 26.3 tables. Python 3.9, standard library only.
"""
import base64
import gzip
import os
import re

import mca

DATA = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))), "rust", "engine", "data")
AIR = ("air", "cave_air", "void_air")


def _rows(name):
    with open(os.path.join(DATA, name), encoding="utf-8") as f:
        return [line.rstrip("\n").split("\t") for line in f if line.strip()]


# name -> flags: 1 air, 2 no body, 4 water, 8 lava
FLAGS = {r[2]: int(r[4]) for r in _rows("mc26_3_blocks.tsv")}
ITEMS = {r[1] for r in _rows("mc26_3_items.tsv")}
DEFAULTS = {}
for _r in _rows("mc26_3_states.tsv"):
    _i, _d = int(_r[1]), {}
    for _p in reversed(_r[2:]):  # the last property counts fastest
        _k, _v = _p.split("=")
        _v = _v.split(",")
        _d[_k] = _v[_i % len(_v)]
        _i //= len(_v)
    DEFAULTS[_r[0]] = _d


def split(block):
    """("oak_slab", {"type": "top", ...}) with every property, the missing ones at their default"""
    name, _, props = block.partition("[")
    d = dict(DEFAULTS.get(name, {}))
    d.update(p.split("=") for p in props.rstrip("]").split(",") if p)
    return name, d


def join(name, props):
    return name + ("[" + ",".join("%s=%s" % kv for kv in sorted(props.items())) + "]" if props else "")


def solid(block):
    """a block with a body, as the Engine sees it"""
    return FLAGS.get(mca.base(block), 0) & 15 == 0


def item(block):
    name = mca.base(block)
    if name in ITEMS:
        return name
    n = {"redstone_wire": "redstone", "tripwire": "string"}.get(name) or name.replace("wall_hanging_", "hanging_").replace("wall_", "")
    return n if n in ITEMS else None


def half_of_another(block):
    """a door's top or a bed's head: comes with the other half, takes no item of its own"""
    n, p = split(block)
    return (p.get("half") == "upper") or (n.endswith("_bed") and p.get("part") == "head")


def _derived(n, p):
    if p in ("waterlogged", "distance", "persistent", "snowy", "lit", "triggered", "enabled", "occupied", "power", "powered"):
        return True
    connects = n == "redstone_wire" or n.endswith(("fence", "_pane", "_bars", "_wall"))
    config = n in ("repeater", "comparator", "note_block") or "door" in n or n.endswith(("chest", "fence_gate"))
    return ((connects and p in ("north", "east", "south", "west", "up")) or (n.endswith("stairs") and p == "shape")
            or (n.endswith("chest") and p == "type") or (n.endswith("fence_gate") and p == "in_wall")
            or (config and p in ("delay", "locked", "mode", "note", "instrument", "hinge", "open")))


def same(is_, want):
    if is_ == want:
        return True
    if mca.base(is_) != mca.base(want):
        return False
    (n, a), (_, b) = split(is_), split(want)
    return all(a.get(k) == v for k, v in b.items() if not _derived(n, k))


def in_the_way(is_, want):
    """another block where the schematic wants one, which an "add" build leaves (more slabs, snow layers or candles
    can still be added to the same block)"""
    if not solid(is_):
        return False
    if mca.base(is_) != mca.base(want):
        return True
    a, b = split(is_)[1], split(want)[1]
    if mca.base(want).endswith("_slab") and b.get("type") == "double":
        return False
    return not any(int(a[k]) < int(b[k]) for k in ("layers", "candles", "pickles", "eggs", "flower_amount", "segment_amount") if k in b)


# ---- turns and mirrors: mirror first, then turn -------------------------------------------------------------

RING = ("north", "east", "south", "west")
QUARTERS = {"CLOCKWISE_90": 1, "CLOCKWISE_180": 2, "COUNTERCLOCKWISE_90": 3}
PAIRS = {frozenset(p.split("_")): p for p in ("north_south", "east_west", "south_east", "south_west", "north_west", "north_east")}


class Turn:
    def __init__(self, o):
        self.q = QUARTERS.get(str(o.get("rotation") or "").strip().upper(), 0)
        self.m = str(o.get("mirror") or "").strip().upper()

    def xz(self, x, z):
        if self.m == "LEFT_RIGHT":
            z = -z
        if self.m == "FRONT_BACK":
            x = -x
        return ((x, z), (-z, x), (-x, -z), (z, -x))[self.q]

    def word(self, w):
        if w not in RING:
            return w
        i = RING.index(w)
        if (self.m == "LEFT_RIGHT" and i % 2 == 0) or (self.m == "FRONT_BACK" and i % 2 == 1):
            i += 2
        return RING[(i + self.q) % 4]

    def state(self, block):
        if not self.q and self.m not in ("LEFT_RIGHT", "FRONT_BACK"):
            return block
        name, props = split(block)
        out = {}
        for k, v in props.items():
            if k == "axis" and self.q % 2:
                v = {"x": "z", "z": "x"}.get(v, v)
            elif k == "rotation":
                r = {"LEFT_RIGHT": 8 - int(v), "FRONT_BACK": 16 - int(v)}.get(self.m, int(v))
                v = str((r + 4 * self.q) % 16)
            elif k == "facing":
                v = self.word(v)
            elif k == "orientation":
                v = "_".join(self.word(p) for p in v.split("_"))
            elif k == "shape" and name.endswith("rail"):
                w = [self.word(p) for p in v.split("_")]
                v = PAIRS.get(frozenset(w)) or "_".join(w)
            out[self.word(k)] = v
        return join(name, out)


# ---- the project's side -------------------------------------------------------------------------------------


def _on(o):
    return o.get("enabled", True)


def _select(project, placement):
    every = project.get("embeddedSchematics") or []
    sel = (placement or "").strip()
    if not sel or sel.lower() == "all":
        out = [o for o in every if _on(o)]
        if not out:
            raise ValueError("the job carries no enabled schematic")
        return out

    def plain(s):
        return "".join(c for c in re.sub(r"(\.litematic)+$", "", s or "") if c.isalnum()).lower()

    def hits(test):
        found = [o for o in every if test(o)]
        return [o for o in found if _on(o)] or found
    out = []
    for tok in filter(None, (t.strip() for t in sel.split(","))):
        if tok.isdigit():
            if not 1 <= int(tok) <= len(every):
                raise ValueError("there is no placement %s (the job carries %d)" % (tok, len(every)))
            found = [every[int(tok) - 1]]
        else:
            want = tok.rstrip("*").lower()
            if tok.endswith("*"):
                found = hits(lambda o: (o.get("name") or "").lower().startswith(want))
            else:
                found = hits(lambda o: (o.get("name") or "").lower() == want) or hits(
                    lambda o: plain(tok) in (plain(o.get("name")), plain(o.get("fileName"))))
            if not found:
                raise ValueError("the job carries no schematic '%s'" % tok)
        out += [o for o in found if not any(o is p for p in out)]
    return out


class Plan:
    def __init__(self):
        self.cells, self.unknown = {}, set()

    def bounds(self):
        return [f(c[i] for c in self.cells) for f in (min, max) for i in range(3)]

    def place(self, r, name, pl, sub):
        size = [r["Size"][k] for k in "xyz"]
        low = [s + 1 if s < 0 else 0 for s in size]
        ax, ay, az = map(abs, size)
        inner, outer = Turn(sub or {}), Turn(pl)
        at = (sub or {}).get("pos") or ([0, 0, 0] if sub else [r["Position"][k] for k in "xyz"])
        org = pl.get("origin") or [0, 0, 0]
        pal = []
        for e in r["BlockStatePalette"]:
            b = mca._name(e)
            if mca.base(b) not in FLAGS:
                self.unknown.add(b)
                pal.append(None)
            else:
                pal.append(outer.state(inner.state(b)))
        bits = max(2, (max(2, len(pal)) - 1).bit_length())
        data = [w & 0xFFFFFFFFFFFFFFFF for w in r.get("BlockStates") or []]
        i = -1
        for y in range(ay):
            for z in range(az):
                for x in range(ax):
                    i += 1
                    v = 0
                    if data:
                        a, off = divmod(i * bits, 64)
                        w = data[a] >> off
                        if off + bits > 64:
                            w |= data[a + 1] << (64 - off)
                        v = w & ((1 << bits) - 1)
                    b = pal[v] if v < len(pal) else None
                    if b is None:
                        continue
                    px, pz = inner.xz(x + low[0], z + low[2])
                    px, pz = outer.xz(px + at[0], pz + at[2])
                    c = (px + org[0], org[1] + at[1] + low[1] + y, pz + org[2])
                    # later placements win where they overlap, but air never overwrites a block
                    if mca.base(b) not in AIR or c not in self.cells:
                        self.cells[c] = b


def plan(project, placement=None):
    out, files = Plan(), {}
    for pl in _select(project, placement):
        data = pl.get("dataBase64") or (project.get("embeddedSchematicFiles") or {}).get(pl.get("fileHash") or "")
        if not data:
            raise ValueError("the job does not carry the file of schematic '%s'" % pl.get("name"))
        if data not in files:
            files[data] = mca.parse_nbt(gzip.decompress(base64.b64decode(data)))["Regions"]
        subs = pl.get("subs") or []
        for name, r in sorted(files[data].items()):
            sub = next((s for s in subs if s.get("name") == name), None)
            if subs and (sub is None or not _on(sub)):
                continue
            out.place(r, name, pl, sub)
    if not out.cells:
        raise ValueError("there is nothing to build in the schematic")
    return out

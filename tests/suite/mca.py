"""Small reader for Minecraft saves: NBT (level.dat), Anvil region files and block lookups.

    import mca
    mca.read_level(world)                 -> level.dat's Data compound as a dict
    w = mca.World(world)                  # caches chunks
    w.block(x, y, z)                      -> "stone", "water", "oak_stairs[facing=east,...]" or None (not generated)
    w.fluid(x, y, z)                      -> True when the cell holds water/lava or is waterlogged

Python 3.9, standard library only. Reads 1.18+ chunks (sections with block_states palettes).
"""
import gzip
import io
import math
import os
import struct
import zlib

# ---- NBT --------------------------------------------------------------------------------------------------


def _read(f, tag):
    if tag == 1:
        return struct.unpack(">b", f.read(1))[0]
    if tag == 2:
        return struct.unpack(">h", f.read(2))[0]
    if tag == 3:
        return struct.unpack(">i", f.read(4))[0]
    if tag == 4:
        return struct.unpack(">q", f.read(8))[0]
    if tag == 5:
        return struct.unpack(">f", f.read(4))[0]
    if tag == 6:
        return struct.unpack(">d", f.read(8))[0]
    if tag == 7:
        n = struct.unpack(">i", f.read(4))[0]
        return f.read(n)
    if tag == 8:
        n = struct.unpack(">H", f.read(2))[0]
        return f.read(n).decode("utf-8", "replace")
    if tag == 9:
        t, n = struct.unpack(">bi", f.read(5))
        return [_read(f, t) for _ in range(n)]
    if tag == 10:
        out = {}
        while True:
            t = f.read(1)[0]
            if t == 0:
                return out
            n = struct.unpack(">H", f.read(2))[0]
            key = f.read(n).decode("utf-8", "replace")  # before the value: out[k] = v evaluates v first
            out[key] = _read(f, t)
    if tag == 11:
        n = struct.unpack(">i", f.read(4))[0]
        return list(struct.unpack(">%di" % n, f.read(4 * n)))
    if tag == 12:
        n = struct.unpack(">i", f.read(4))[0]
        return list(struct.unpack(">%dq" % n, f.read(8 * n)))
    raise ValueError("bad NBT tag %d" % tag)


def parse_nbt(data):
    """The root compound of uncompressed NBT bytes."""
    f = io.BytesIO(data)
    t = f.read(1)[0]
    n = struct.unpack(">H", f.read(2))[0]
    f.read(n)
    return _read(f, t)


def read_level(world):
    """level.dat's Data compound."""
    with open(os.path.join(world, "level.dat"), "rb") as fh:
        raw = fh.read()
    try:
        raw = gzip.decompress(raw)
    except OSError:
        pass
    root = parse_nbt(raw)
    return root.get("Data", root)


def read_gamerules(world):
    """The world's game rules (26.x keeps them in data/minecraft/game_rules.dat, older saves in level.dat)."""
    p = os.path.join(world, "data", "minecraft", "game_rules.dat")
    if os.path.isfile(p):
        raw = open(p, "rb").read()
        try:
            raw = gzip.decompress(raw)
        except OSError:
            pass
        root = parse_nbt(raw)
        d = root.get("data", root)
        return d.get("GameRules", d)
    return find(read_level(world), "GameRules") or {}


def find(d, key):
    """The first value under key anywhere in nested dicts/lists, or None."""
    if isinstance(d, dict):
        if key in d:
            return d[key]
        for v in d.values():
            r = find(v, key)
            if r is not None:
                return r
    elif isinstance(d, list):
        for v in d:
            r = find(v, key)
            if r is not None:
                return r
    return None

# ---- regions ----------------------------------------------------------------------------------------------


def read_chunk(region_path, cx, cz):
    """The chunk's root compound, or None when it is not in the file."""
    if not os.path.isfile(region_path):
        return None
    with open(region_path, "rb") as fh:
        i = 4 * ((cx & 31) + (cz & 31) * 32)
        fh.seek(i)
        loc = fh.read(4)
        if len(loc) < 4:
            return None
        off = (loc[0] << 16 | loc[1] << 8 | loc[2]) * 4096
        if off == 0:
            return None
        fh.seek(off)
        length, comp = struct.unpack(">ib", fh.read(5))
        data = fh.read(length - 1)
    if comp & 0x80:  # stored in an external .mcc file
        mcc = os.path.join(os.path.dirname(region_path), "c.%d.%d.mcc" % (cx, cz))
        if not os.path.isfile(mcc):
            return None
        data = open(mcc, "rb").read()
        comp &= 0x7F
    if comp == 1:
        data = gzip.decompress(data)
    elif comp == 2:
        data = zlib.decompress(data)
    elif comp == 4:
        raise ValueError("LZ4 chunk compression is not supported")
    return parse_nbt(data)


def _name(entry):
    if isinstance(entry, str):  # 26.x palettes may hold plain ids
        return entry[10:] if entry.startswith("minecraft:") else entry
    # older saves: {Name, Properties}; 26.x lists mix plain ids, {"": id} and {id, properties}
    n = entry.get("Name") or entry.get("id") or entry.get("") or "minecraft:air"
    if n.startswith("minecraft:"):
        n = n[10:]
    props = entry.get("Properties") or entry.get("properties")
    if props:
        n += "[" + ",".join("%s=%s" % kv for kv in sorted(props.items())) + "]"
    return n


class World:
    def __init__(self, world, dimension="overworld"):
        # 26.x: dimensions/minecraft/<dim>/region; older saves: region, DIM-1/region, DIM1/region
        new = os.path.join(world, "dimensions", "minecraft", {"nether": "the_nether", "end": "the_end"}.get(
            dimension, dimension), "region")
        old = os.path.join(world, {"overworld": "", "nether": "DIM-1", "end": "DIM1"}[dimension], "region")
        self.region_dir = new if os.path.isdir(new) else old
        self._chunks = {}

    def _sections(self, cx, cz):
        key = (cx, cz)
        if key not in self._chunks:
            path = os.path.join(self.region_dir, "r.%d.%d.mca" % (cx >> 5, cz >> 5))
            root = read_chunk(path, cx, cz)
            secs = None
            if root is not None:
                root = root.get("Level", root)
                status = root.get("Status", "minecraft:full")
                if status.replace("minecraft:", "") in ("full", "spawn", "heightmaps", "light", "initialize_light",
                                                         "features", "carvers", "liquid_carvers", "surface"):
                    secs = {}
                    for s in root.get("sections", []):
                        bs = s.get("block_states")
                        if bs is None:
                            continue
                        pal = [_name(e) for e in bs.get("palette", [])]
                        secs[s.get("Y")] = (pal, bs.get("data"))
            if len(self._chunks) > 4096:
                self._chunks.clear()
            self._chunks[key] = secs
        return self._chunks[key]

    def block(self, x, y, z):
        """The block's id (no namespace, with properties), or None when the chunk is not generated."""
        secs = self._sections(x >> 4, z >> 4)
        if secs is None:
            return None
        s = secs.get(y >> 4)
        if s is None:
            return "air"
        pal, data = s
        if len(pal) == 1 or not data:
            return pal[0] if pal else "air"
        bits = max(4, math.ceil(math.log2(len(pal))))
        per = 64 // bits
        i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15)
        word = data[i // per] & 0xFFFFFFFFFFFFFFFF
        v = (word >> ((i % per) * bits)) & ((1 << bits) - 1)
        return pal[v] if v < len(pal) else "air"

    def fluid(self, x, y, z):
        b = self.block(x, y, z)
        return b is not None and is_fluid(b)


def is_fluid(b):
    base = b.split("[")[0]
    return base in ("water", "lava", "bubble_column") or "waterlogged=true" in b or base in (
        "kelp", "kelp_plant", "seagrass", "tall_seagrass")


def base(block):
    return block.split("[")[0] if block else block


def boxes(project, kinds=None, enabled_only=True):
    """(task, kind, (x0, y0, z0, x1, y1, z1)) for every box of the project's tasks."""
    areas = project["places"]["areas"]
    out = []
    for t in project["tasks"]:
        if enabled_only and not t.get("enabled", True):
            continue
        if kinds and t.get("kind", "").upper() not in kinds:
            continue
        if "areaName" not in t or t["areaName"] not in areas:
            continue
        # as the bridge counts them: the areas as drawn (a task's "expand" only widens its sections)
        for b in areas[t["areaName"]]:
            out.append((t, t.get("kind", "").upper(), (min(b[0], b[3]), min(b[1], b[4]), min(b[2], b[5]),
                                                      max(b[0], b[3]), max(b[1], b[4]), max(b[2], b[5]))))
    return out

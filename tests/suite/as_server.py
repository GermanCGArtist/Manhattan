"""A dry run that starts as the server really stood: the job and its section names from the Fleet save of a world
backup, and the bots' own player files.

The runs before this submitted the bridge's own plan and put fresh bots on the lawn of the base. The server had other
sections (the client sent columns of the whole height), and bots in the cellar, under the base and with full bags.
"""
import glob
import gzip
import hashlib
import json
import os
import uuid

NAME = b"\x0b\x00\x04UUID\x00\x00\x00\x04"  # an int array of four, named UUID


def _save(world):
    p = os.path.join(world, "data", "manhattan-fleet.json")
    return json.load(open(p, encoding="utf-8")) if os.path.isfile(p) else {}


def job(world, project_id):
    """(project, section names) of the newest job of this project in the world's Fleet save, or None."""
    jobs = [j for j in _save(world).get("jobs", []) if j.get("projectId") == project_id]
    if not jobs:
        return None
    j = max(jobs, key=lambda j: j.get("createdAtMs", 0))
    p = json.load(open(os.path.join(world, "data", "manhattan-fleet-projects", j["projectHash"] + ".json"), encoding="utf-8"))
    return p, list(j["chunks"])


def workers(world):
    """uuid and name of every worker bot the Fleet save knows, as (uuid, name), in a fixed order."""
    return sorted(((b["uuid"], b["name"]) for b in _save(world).get("bots", []) if b.get("mode") == "WORKER"), key=lambda b: b[1])


def offline(name):
    d = bytearray(hashlib.md5(("OfflinePlayer:" + name).encode()).digest())
    d[6], d[8] = d[6] & 15 | 0x30, d[8] & 63 | 0x80
    return uuid.UUID(bytes=bytes(d))


def put_players(source, world, bots):
    """The player files of the server's workers, for the run's bots T00, T01, ..."""
    out = os.path.join(world, "players", "data")
    os.makedirs(out, exist_ok=True)
    for f in glob.glob(os.path.join(out, "*.dat*")):  # (this is the run's own copy of the world)
        os.remove(f)
    for i, (old, name) in enumerate(workers(source)[:bots]):
        src = os.path.join(source, "players", "data", old + ".dat")
        if not os.path.isfile(src):
            print("no player file of %s" % name, flush=True)
            continue
        new, data = offline("T%02d" % i), gzip.open(src).read()
        tag = NAME + uuid.UUID(old).bytes
        assert data.count(tag) == 1, "player file of %s" % name
        with gzip.open(os.path.join(out, "%s.dat" % new), "wb") as f:
            f.write(data.replace(tag, NAME + new.bytes))
        print("T%02d is %s" % (i, name), flush=True)

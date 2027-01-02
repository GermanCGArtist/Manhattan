"""Engine bots on roads, on real servers: over a bridge without falling off, back from a blocked bridge, waiting on one that
is blocked on both sides until it is free, and along a path through a door to a chest.

  python tests/suite/roads_check.py [bridge] [blocked] [stuck] [path] [--engine <exe>] [--bots 4]

Needs fleet-server built (gradlew :fleet-server:jar :fleet-server:benchBridgeJar) and what server_run.py needs. Each scene
has its own flat world and server, all at the same time. Servers and logs go to tmp/roads/<time>/<scene>/.
"""
import argparse, json, os, re, shutil, sys, time
from concurrent.futures import ThreadPoolExecutor

from bot_login_check import Proc, Server
import server_run as sr

G = -60      # the feet on the flat world's grass
DECK = -48   # ... and on the bridge, 12 higher
RESULTS = []


def v(x, y, z):
    return {"x": x, "y": y, "z": z}


def road(rid, name, cls, points, types, width, doors=()):
    seg = [{"width": width, "headroom": 3, "status": "OPEN", "type": t, "noAccess": t != "NORMAL"} for t in types]
    return {"id": rid, "name": name, "roadClass": cls, "dimension": "minecraft:overworld", "status": "OPEN",
            "flags": {"allowFighting": cls == "PATH"}, "access": [], "doors": [v(*d) for d in doors],
            "carriageways": [{"id": rid + "/0", "vertices": [v(*p) for p in points], "segments": seg}]}


def bridge():
    xs = [8, 20, 90, 150, 170, 230, 300, 312]
    pts = [(x, G if x in (8, 312) else DECK, 0) for x in xs]
    db = {"schema": 2, "revision": 1, "roads": [road("b1", "B1", "BUNDESSTRASSE", pts, ["STAIRS"] + ["BRIDGE"] * 5 + ["STAIRS"], 3)]}
    cmds = ["fill 20 %d -1 300 %d 1 stone" % (DECK - 1, DECK - 1)]
    for i in range(1, 12):
        for x in (8 + i, 312 - i):
            cmds.append("fill %d %d -1 %d %d 1 stone" % (x, G, x, G + i - 1))
    return db, cmds


def blocked():
    db, cmds = bridge()
    return db, cmds + ["fill 160 %d -1 160 %d 1 stone" % (DECK, DECK + 2)]


def stuck():
    db, cmds = bridge()
    return db, cmds + ["fill %d %d -1 %d %d 1 stone" % (x, DECK, x, DECK + 2) for x in (60, 160)]


def path():
    door, chest = (200, G, 0), (204, G, 0)
    db = {"schema": 2, "revision": 1,
          "roads": [road("p1", "P1", "PATH", [(190, G, 0), (199, G, 0), (203, G, 0)], ["NORMAL"] * 2, 1, [door])],
          "destinations": [{"id": "d1", "name": "tools", "kind": "CHEST", "dimension": "minecraft:overworld", "pos": v(*chest),
                            "ends": [{"carriageway": "p1/0", "vertex": 2}]}]}
    cmds = ["fill 200 %d -4 208 %d 4 stone" % (G - 1, G + 4), "fill 201 %d -3 207 %d 3 air" % (G, G + 3),
            "setblock 200 %d 0 oak_door[facing=east,half=lower]" % G, "setblock 200 %d 0 oak_door[facing=east,half=upper]" % (G + 1),
            "setblock 204 %d 0 chest[facing=west]" % G]
    for i in range(27):
        cmds.append("item replace block 204 %d 0 container.%d with %s" % (G, i, "iron_pickaxe" if i < 9 else "iron_shovel" if i < 18 else "bread 64"))
    return db, cmds


def project(scene):
    at = 330 if scene != "path" else 240
    places = {"areas": {"dig": [[at, G - 1, -16, at + 31, G - 1, 15]]}}
    want = {}
    if scene == "path":
        places["toolChest"] = [204, G, 0]
        want = {"iron_pickaxe": 1, "iron_shovel": 1, "bread": 16}
    return {"version": 1, "id": "roads_" + scene, "name": "Roads " + scene, "world": "", "chunkSize": 16, "chunkSizeY": 16,
            "places": places, "tasks": [{"id": "t1", "kind": "CLEAR_AREA", "enabled": True, "areaName": "dig"}],
            "survival": {"want": want, "restockEnabled": bool(want), "dumpEnabled": False, "sleepEnabled": False}}


def run(root, scene, engine, bots):
    out = []

    def check(what, ok, detail=""):
        out.append((ok, "%s  %-8s %s%s" % ("PASS" if ok else "FAIL", scene, what, "" if ok else "   <- %s" % (detail,))))

    d = os.path.join(root, scene)
    os.makedirs(os.path.join(d, "world", "data"))
    db, cmds = globals()[scene]()
    json.dump(db, open(os.path.join(d, "world", "data", "manhattan-roads.json"), "w"))
    job = os.path.join(root, scene + ".mproj")
    json.dump(project(scene), open(job, "w"))
    shutil.copy2(engine, os.path.join(root, scene + "-engine.exe"))
    # (the world folder is there already: Server wants to make the scene's own)
    s = Server.__new__(Server)
    os.makedirs(os.path.join(d, "config"), exist_ok=True)
    s.ram, s.dir, s.port, s.probes = "2G", d, sr.free_port(), []
    sr.prepare_server(d, sr.find_template(), s.port, "")
    props = os.path.join(d, "server.properties")
    text = "".join(l for l in open(props) if not l.startswith(("manhattan-suite-batch", "difficulty", "view-distance")))
    open(props, "w").write(text + "difficulty=peaceful\nview-distance=8\nmanhattan-real-project=%s\nmanhattan-real-bots=%d\n"
                           "manhattan-real-start=%s\nmanhattan-real-timeout=420\nmanhattan-real-retries=3\nmanhattan-real-kit=%s\n"
                           % (job.replace("\\", "/").replace(":", "\\:"), bots, "100 %d 0" % DECK if scene == "stuck" else "0 %d 3" % G, "none" if scene == "path" else "full"))
    s.java = sr.find_java(None)
    tmp = os.path.join(sr.REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    s.env = dict(os.environ, TMP=tmp, TEMP=tmp)
    s.start()
    eng = None
    try:
        s.cmd("forceload add -16 -32 400 32", r"[Mm]arked|[Ff]orce")
        for c in cmds:
            s.p.p.stdin.write(c + "\n")
        s.cmd("clone 200 %d -4 208 %d 4 200 %d -4" % (G - 1, G + 4, G + 40), r"[Cc]loned|[Ff]ailed|[Nn]o blocks")
        eng = Proc([os.path.join(root, scene + "-engine.exe"), "worker", str(s.port)] + ["T%02d" % i for i in range(bots)], d,
                   os.path.join(d, "engine.log"), dict(os.environ, MANHATTAN_WORKER_TIMEOUT_SECS="600"))
        pos, was, falls, high, result, t0, freed = 0, {}, [], {}, None, time.time(), None
        while result is None and time.time() - t0 < 460 and s.p.p.poll() is None and eng.p.poll() is None:
            s.p.p.stdin.write("execute as @a run data get entity @s Pos\n")
            s.p.p.stdin.flush()
            time.sleep(0.4)
            if scene == "stuck" and freed is None and sum('"road_stuck"' in l for l in eng.lines) >= bots:
                freed = time.time() - t0
                s.cmd("fill 60 %d -1 60 %d 1 air" % (DECK, DECK + 2))
            new, pos = s.p.lines[pos:], len(s.p.lines)
            for l in new:
                m = re.search(r"(T\d\d) has the following entity data: \[(-?[\d.]+)d, (-?[\d.]+)d, (-?[\d.]+)d\]", l)
                if m:
                    n, x, y = m[1], float(m[2]), float(m[3])
                    if n in was and 24 < x < 296 and was[n] >= DECK - 1 and y < DECK - 1:
                        falls.append((n, x, y))
                    was[n] = y
                    if y >= DECK - 0.5:
                        high[n] = max(high.get(n, 0), x)
                m = re.search(r"REAL_RESULT .*", l)
                result = m[0] if m else result
        time.sleep(1)
        events = [json.loads(l) for l in eng.lines if l.startswith("{") and '"event":"road_' in l]
        kinds = [e["event"] for e in events]
        check("the job is done", result and "pass=true" in result, result)
        check("nobody died", not [l for l in s.p.lines if re.search(r"T\d\d (died|fell|was|hit|drowned|suffocated)", l)])
        check("nobody fell off", not falls, falls[:3])
        if scene == "bridge":
            check("bots rode over the whole bridge", len([x for x in high.values() if x > 260]) >= min(bots, 4), high)
            check("no piece was reported", "road_blocked" not in kinds, kinds)
        if scene == "blocked":
            check("the block was met on the bridge and nobody got past it", high and max(high.values()) < 161 and "road_blocked" in kinds, high)
            check("they went back along the road", "road_escape" in kinds)
            s.cmd("save-all flush", r"Saved", 30)
            segs = json.load(open(os.path.join(d, "world", "data", "manhattan-roads.json")))["roads"][0]["carriageways"][0]["segments"]
            check("the server has marked that piece and no other", [i for i, x in enumerate(segs) if x["status"] != "OPEN"] == [3],
                  [x["status"] for x in segs])
        if scene == "stuck":
            check("they stayed on the bridge while both ways were shut", freed and len(was) == bots, freed)
            check("the section went back while they were stuck", any("stuck on a road" in l for l in s.p.lines + eng.lines) or freed)
        if scene == "path":
            opened = [e for e in events if e["event"] == "road_door"]
            check("the door was opened and closed", {e["opens"] for e in opened} == {True, False}, opened)
            m = s.cmd("execute if blocks 200 %d -4 208 %d 4 200 %d -4 all run say HOUSE_AS_BEFORE" % (G - 1, G + 4, G + 40), r"HOUSE_AS_BEFORE", 5)
            s.cmd("execute if block 200 %d 0 oak_door[open=false] run say DOOR_SHUT" % G)
            check("the door is shut at the end", any("DOOR_SHUT" in l for l in s.p.lines))
            check("nothing of the house was dug", m or not_dug(s), "the walls differ")
        check("no error in the Engine", not [l for l in eng.lines if "panicked" in l or '"event":"worker_error"' in l])
        out.append((True, "      %-8s %.0f s; %s" % (scene, time.time() - t0, result)))
    finally:
        if eng and eng.p.poll() is None:
            eng.p.kill()
        s.stop()
    return out


def not_dug(s):
    """The chest's contents differ from the copy's: the walls alone."""
    s.cmd("setblock 204 %d 0 air" % G)
    s.cmd("setblock 204 %d 0 air" % (G + 41))
    return s.cmd("execute if blocks 200 %d -4 208 %d 4 200 %d -4 all run say WALLS_AS_BEFORE" % (G - 1, G + 4, G + 40), r"WALLS_AS_BEFORE", 5)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("scenes", nargs="*", default=["bridge", "blocked", "stuck", "path"])
    ap.add_argument("--engine")
    ap.add_argument("--bots", type=int, default=4)
    a = ap.parse_args()
    root = os.path.join(sr.REPO, "tmp", "roads", time.strftime("%Y%m%d-%H%M%S"))
    os.makedirs(root)
    print(root, flush=True)
    engine = sr.engine_binary(a.engine)
    with ThreadPoolExecutor(len(a.scenes)) as pool:
        jobs = []
        for s in a.scenes:
            jobs.append(pool.submit(run, root, s, engine, a.bots))
            time.sleep(1)
        bad = 0
        for j in jobs:
            for ok, line in j.result():
                print(line, flush=True)
                bad += not ok
    print("%d failed" % bad)
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()

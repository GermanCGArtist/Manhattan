"""Checks the dry run itself: a small flat world with one task of every kind, run through tests/suite/dryrun.py.

    python tests/suite/dryrun_kinds.py --run k1 [--engine EXE] [--bots 4] [--only good|bad|shared]

Three jobs run side by side on copies of the same world:
  good   every kind once: must pass
  bad    every kind in a way the bots cannot finish (protected land, blocks or buckets no chest has, an unknown block, a
         schematic the job does not carry) beside one task they can: must fail, and name the right tasks
  shared areas that two tasks share, cleared and then flooded or built in: must pass (the Fleet server must not open the
         clear again once the later task has worked there)
Each task's result (REAL_TASK in the bridge's log) is compared with what is expected, and its count of cells left with
the census read from the saved world. Output in tmp/suite/dryrun-kinds/<run>/. Takes 2-4 minutes.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import job_check  # noqa: E402
import server_run  # noqa: E402

G = job_check.G  # the first free layer
# not the default distance=7: a leaf saved like that can decay before the game has worked out its real distance
LEAVES = "oak_leaves[distance=1]"
STOCK = {(0, -9): ["diamond_pickaxe"] * 6 + ["diamond_shovel"] * 5 + ["diamond_axe"] * 5 + ["cooked_beef 64"] * 5 + ["water_bucket"] * 6,
         (2, -9): ["dirt 64"] * 27, (4, -9): job_check.STOCK * 2}
STOCK[6, -9] = STOCK[0, -9][:-6]  # the bad job's tool chest: no buckets


def box(x, a, b):
    return [x + a[0], G + a[1], a[2], x + b[0], G + b[1], b[2]]


def fill(b, block):
    return "fill %d %d %d %d %d %d %s" % (tuple(b) + (block,))


def layout(tmp):
    """(setup commands, good, bad and shared project)"""
    cmds = ["difficulty peaceful", "time set noon", "gamerule advance_time false", "gamerule spawn_mobs false",
            "forceload add -32 -32 319 47"]
    for (x, z), items in STOCK.items():
        cmds.append("setblock %d %d %d chest" % (x, G, z))
        cmds += ["item replace block %d %d %d container.%d with %s" % (x, G, z, i, it) for i, it in enumerate(items)]
    places = {"toolChest": [0, G, -9], "scaffoldChest": [2, G, -9], "materialChests": [[4, G, -9]]}
    survival = {"want": {"diamond_pickaxe": 1, "diamond_shovel": 1, "diamond_axe": 1, "food": 16}, "sleepEnabled": False}

    def project(pid):
        return {"version": 1, "id": pid, "name": pid, "chunkSize": 16, "chunkSizeY": 16, "survival": survival, "tasks": [],
                "places": dict(places, areas={}, protectedAreas={}), "embeddedSchematics": []}

    def task(p, tid, kind, area=None, **more):
        if area:
            p["places"]["areas"][tid] = [area]
            more["areaName"] = tid
        p["tasks"].append(dict({"id": tid, "kind": kind, "waitForPrevious": False}, **more))

    def schem(p, name, origin, blocks, size, rot="NONE"):
        p["embeddedSchematics"].append({"name": name, "origin": origin, "rotation": rot, "mirror": "NONE", "enabled": True,
                                        "dataBase64": job_check.schem(tmp, blocks, size)})
    pool = ((1, -2, 1), (5, -1, 5))
    cube = {(x, y, z): "stone_bricks" for x in range(3) for y in range(2) for z in range(3)}

    good = project("kinds_good")
    b = box(0, (1, 0, 1), (5, 1, 5))
    cmds.append(fill(b, "stone"))
    task(good, "clear", "CLEAR_AREA", b)
    b = box(20, (0, 0, 0), (6, 7, 6))
    cmds += [fill(box(20, (1, 3, 1), (5, 4, 5)), LEAVES), fill(box(20, (2, 5, 2), (4, 5, 4)), LEAVES),
             fill(box(20, (3, 0, 3), (3, 4, 3)), "oak_log")]
    task(good, "trees", "CLEAR_TREES", b)
    for x, tid in ((40, "fill"), (60, "drain")):
        cmds.append(fill(box(x, *pool), "water"))
        task(good, tid, "FILL_WATER" if tid == "fill" else "DRAIN", box(x, *pool))
    cmds.append(fill(box(80, *pool), "air"))
    task(good, "flood", "FLOOD", box(80, *pool))
    cmds += [fill(box(100, (1, 0, 1), (5, 2, 5)), "stone"), fill(box(100, (3, 1, 3), (3, 1, 4)), "iron_ore")]
    task(good, "mine", "MINE", box(100, (1, 0, 1), (5, 2, 5)), mineBlocks=["minecraft:iron_ore"])
    schem(good, "hut", [126, G, 2], job_check.HUT, (5, 4, 5), "CLOCKWISE_90")
    task(good, "build", "SCHEM_BUILD", placement="hut")
    shared = project("kinds_shared")
    b = box(140, *pool)  # solid ground
    task(shared, "pit_dig", "CLEAR_AREA", b)
    b2 = box(160, (1, 0, 1), (5, 2, 5))
    cmds.append(fill(b2, "stone"))
    task(shared, "site_dig", "CLEAR_AREA", b2)
    task(shared, "pit_flood", "FLOOD", b, waitForPrevious=True)
    schem(shared, "cube", [162, G, 2], cube, (3, 2, 3))
    task(shared, "site_build", "SCHEM_BUILD", placement="cube")

    bad = project("kinds_bad")
    bad["places"]["toolChest"] = [6, G, -9]
    keep = bad["places"]["protectedAreas"]
    task(bad, "clear", "CLEAR_AREA", box(0, (1, 0, 1), (5, 1, 5)))
    for x, tid, kind in ((40, "fill", "FILL_WATER"), (60, "drain", "DRAIN"), (80, "flood", "FLOOD")):
        task(bad, tid, kind, box(x, *pool))
        if kind != "FLOOD":
            keep[tid] = [box(x, (-2, -3, -2), (8, 3, 8))]
    task(bad, "mine", "MINE", box(100, (1, 0, 1), (5, 2, 5)), mineBlocks=["iron_ore"])
    keep["mine"] = [box(100, (1, 0, 1), (5, 2, 5))]
    task(bad, "mine_typo", "MINE", box(100, (1, 0, 1), (5, 2, 5)), mineBlocks=["iron_orre"])
    schem(bad, "gold", [122, G, 2], {(0, 0, 0): "gold_block", (1, 0, 0): "stone_bricks"}, (2, 1, 1))
    task(bad, "build", "SCHEM_BUILD", placement="gold")
    task(bad, "build_lost", "SCHEM_BUILD", placement="tower")
    return cmds, good, bad, shared


# what each task of the bad job must end with (all tasks of the others pass)
BAD = {"clear": 0, "fill": 50, "drain": 50, "flood": 50, "mine": 2, "mine_typo": 0, "build": 1}


def make_world(root, java, cmds):
    d = os.path.join(root, "make")
    server_run.prepare_server(d, server_run.find_template(), server_run.free_port(), os.path.join(d, "none.json"))
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    out = os.path.join(d, "stdout.log")
    sp = subprocess.Popen([java, "-Xmx2G", "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"],
                          cwd=d, stdin=subprocess.PIPE, stdout=open(out, "w"), stderr=subprocess.STDOUT, text=True)

    def wait(text, seconds):
        end = time.time() + seconds
        while text not in open(out, errors="replace").read():
            if time.time() > end or sp.poll() is not None:
                sp.kill()
                sys.exit("the world server did not get to '%s': %s" % (text, out))
            time.sleep(0.5)
    wait("Done (", 180)
    sp.stdin.write(cmds[4] + "\n")
    sp.stdin.flush()
    time.sleep(5)
    sp.stdin.write("\n".join(cmds) + "\nforceload remove all\nsave-all flush\nsay world made\n")
    sp.stdin.flush()
    wait("world made", 60)
    sp.stdin.write("stop\n")
    sp.stdin.flush()
    sp.wait(60)
    return os.path.join(d, "world")


def check(run, good):
    """problems of a finished run"""
    out = []
    log = open(os.path.join(run, "logs", "latest.log"), encoding="utf-8", errors="replace").read()
    s = json.load(open(os.path.join(run, "summary.json")))
    end = {e["task"]: e for e in json.load(open(os.path.join(run, "census-end.json")))}
    start = {e["task"]: e for e in json.load(open(os.path.join(run, "preflight.json")))["census"]}
    tasks = {m["task"]: m for m in (dict(re.findall(r"(\w+)=(\S+)", x)) for x in re.findall(r"\[Real\] REAL_TASK (.*)", log))}
    print("%s: %s" % (os.path.basename(run), s.get("result") or s.get("end_reason")))
    for t, m in tasks.items():
        want = 0 if good else BAD.get(t)
        ok = int(m["left"]) == want and m["pass"] == ("false" if want or t == "mine_typo" else "true")
        print("  %-10s %-12s start %-4s left %-4s pass=%s%s" % (t, m["kind"], m["start"], m["left"], m["pass"], "" if ok else "   <- expected %s left" % want))
        if not ok:
            out.append("task %s: %s left, expected %s" % (t, m["left"], want))
        for when, n, c in (("start", m["start"], start), ("end", m["left"], end)):
            if int(n) != c[t]["left"]:
                out.append("task %s: the bridge counts %s at the %s, the census %d" % (t, n, when, c[t]["left"]))
    expect = {e["id"] for e in json.load(open(os.path.join(run, "job.mproj")))["tasks"]} - ({"build_lost"} if not good else set())
    if set(tasks) != expect:
        out.append("tasks judged: %s, expected %s" % (sorted(tasks), sorted(expect)))
    if s.get("pass") != ("true" if good else "false"):
        out.append("the run says pass=%s" % s.get("pass"))
    if not good and "REAL_SKIP kind=SCHEM_BUILD task=build_lost" not in log:
        out.append("build_lost was not skipped")
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--run", required=True)
    ap.add_argument("--bots", type=int, default=4)
    ap.add_argument("--only", choices=["good", "bad", "shared"])
    ap.add_argument("--engine")
    ap.add_argument("--java")
    a = ap.parse_args()
    root = os.path.join(REPO, "tmp", "suite", "dryrun-kinds", a.run)
    if os.path.exists(root):
        shutil.rmtree(root)
    os.makedirs(root)
    java = server_run.find_java(a.java)
    cmds, good, bad, shared = layout(root)
    world = make_world(root, java, cmds)
    procs = []
    for name, p, minutes in (("good", good, 8), ("bad", bad, 3), ("shared", shared, 8)):
        if a.only and name != a.only:
            continue
        job = os.path.join(root, name + ".mproj")
        json.dump(p, open(job, "w"), indent=1)
        procs.append((name, p, subprocess.Popen(
            [sys.executable, os.path.join(HERE, "dryrun.py"), "--world", world, "--job", job, "--bots", str(a.bots), "--start", "2.5 %d -5.5" % G,
             "--minutes", str(minutes), "--out", root, "--name", name, "--server-ram-mb", "3072", "--java", java]
            + (["--engine", os.path.abspath(a.engine)] if a.engine else []),
            stdout=open(os.path.join(root, name + ".out"), "w"), stderr=subprocess.STDOUT)))
    problems = []
    for name, p, proc in procs:
        code = proc.wait()
        run = os.path.join(root, p["id"], name)
        if code or not os.path.isfile(os.path.join(run, "census-end.json")):
            problems.append("%s: dryrun.py ended with %s, see %s.out" % (name, code, name))
            continue
        problems += ["%s: %s" % (name, x) for x in check(run, name != "bad")]
    for x in problems:
        print("PROBLEM", x)
    print("dry run of every kind: %s" % ("FAIL" if problems else "PASS"))
    sys.exit(bool(problems))


if __name__ == "__main__":
    main()

"""Does redstone that bots built work? Compares it with the same schematic pasted beside it (docs/TEST_SUITE.md).

    python tests/suite/build_logic.py RUN [--only REGEX] [--at-once 6]

For each redstone schematic of a build_check.py run: a server on a copy of the run's world pastes the schematic beside
the build, clones that copy so that every block in it gets its updates, gives build and clone the same inputs (each lever flipped; without levers a redstone block at each wire that ends at
the rim) and compares the power of every wire, torch, repeater and lamp after each. "moved" counts the cells an input
changed in the pasted one: with 0 the test says nothing. Results: tmp/suite/build/<run>/logic.json.
"""
import argparse, json, os, re, shutil, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import build_check as bc  # noqa: E402
import mca  # noqa: E402
import schem_plan  # noqa: E402
import server_run  # noqa: E402

POWER = ("power", "powered", "lit", "extended", "open", "triggered", "locked")
STEPS = 12


class Server:
    def __init__(self, d, java, env):
        self.dir, self.log = d, os.path.join(d, "server.log")
        self.p = subprocess.Popen([java, "-Xmx2G", "-Djdk.net.unixdomain.tmpdir=" + env["TMP"], "-Djava.io.tmpdir=" + env["TMP"], "-jar", "server.jar", "nogui"],
                                  cwd=d, env=env, stdin=subprocess.PIPE, stdout=open(self.log, "w"), stderr=subprocess.STDOUT, text=True)
        self.seen, self.marks = 0, 0
        self.until("Done (", 180)

    def until(self, text, seconds):
        end = time.time() + seconds
        while time.time() < end:
            s = open(self.log, encoding="utf-8", errors="replace").read()
            if text in s[self.seen:]:
                self.seen = s.index(text, self.seen) + len(text)
                return
            if self.p.poll() is not None:
                raise RuntimeError("the server ended")
            time.sleep(0.1)
        raise RuntimeError("no '%s' in %d s" % (text, seconds))

    def do(self, *commands):
        for c in commands:
            self.p.stdin.write(c + "\n")
        self.p.stdin.flush()

    def settle(self, ticks=80):
        """so many ticks later, with the world on the disk"""
        self.do("tick sprint %d" % ticks)
        self.until("Sprint completed", 120)
        self.do("save-all flush")
        self.until("Saved the game", 120)

    def stop(self):
        if self.p.poll() is None:
            self.do("stop")
            try:
                self.p.wait(60)
            except subprocess.TimeoutExpired:
                self.p.kill()


def live(block):
    n, p = schem_plan.split(block or "air")
    return n, tuple((k, p[k]) for k in POWER if k in p)


def check(r, run_dir, d, java, template, env):
    spec = next(c for c in json.load(open(os.path.join(run_dir, r["session"], "experiment.json"), encoding="utf-8"))["cases"] if c["name"] == r["case"])
    plan = schem_plan.plan(spec["project"])
    b = plan.bounds()
    dz = (b[5] - b[2] + 96) // 16 * 16
    os.makedirs(d)
    server_run.prepare_server(d, template, server_run.free_port(), os.path.join(d, "none.json"))
    shutil.copytree(os.path.join(run_dir, r["session"], "world"), os.path.join(d, "world"))
    s = Server(d, java, env)
    try:
        s.do("forceload add %d %d %d %d" % (b[0] - 8, b[2] - 8, b[3] + 8, b[5] + 2 * dz + 8), "gamerule random_tick_speed 0",
             "gamerule max_block_modifications 2000000")
        solid = sorted((c for c, x in plan.cells.items() if mca.base(x) not in schem_plan.AIR), key=lambda c: (c[1], c[2], c[0]))
        s.do(*("setblock %d %d %d minecraft:%s strict" % (x, y, z + 2 * dz, plan.cells[x, y, z]) for x, y, z in solid))
        # (set without updates nothing in the copy knows its neighbours: the measure is a clone of it, which tells them all)
        s.do("clone %d %d %d %d %d %d %d %d %d" % (b[0], b[1], b[2] + 2 * dz, b[3], b[4], b[5] + 2 * dz, b[0], b[1], b[2] + dz))
        s.settle(200)

        def look():
            w = mca.World(os.path.join(d, "world"))
            return {c: (live(w.block(*c)), live(w.block(c[0], c[1], c[2] + dz))) for c in solid}
        inputs = [c for c in solid if mca.base(plan.cells[c]) == "lever"]
        flips = [(c, c) for c in inputs]
        if not inputs:
            for c in solid:
                if mca.base(plan.cells[c]) == "redstone_wire":
                    for x, z in ((-1, 0), (1, 0), (0, -1), (0, 1)):
                        o = (c[0] + x, c[1], c[2] + z)
                        if o not in plan.cells:
                            flips.append((c, o))
        step = max(1, len(flips) // STEPS)
        out = {"case": r["case"], "file": bc.CASES[r["case"]]["file"], "inputs": len(flips), "steps": []}
        was = look()
        out["steps"].append(result("at rest", was, was))
        for c, at in flips[::step][:STEPS]:
            for z in (0, dz):
                here = "%d %d %d" % (at[0], at[1], at[2] + z)
                if at == c:
                    # (as a hand does it: the block the lever hangs on tells its neighbours)
                    n, p = schem_plan.split(plan.cells[c])
                    p["powered"] = "false" if p["powered"] == "true" else "true"
                    s.do("setblock %s air" % here, "setblock %s minecraft:%s" % (here, schem_plan.join(n, p)))
                    f = {"floor": (0, -1, 0), "ceiling": (0, 1, 0)}.get(p["face"]) or {"north": (0, 0, 1), "south": (0, 0, -1), "west": (1, 0, 0), "east": (-1, 0, 0)}[p["facing"]]
                    on = (at[0] + f[0], at[1] + f[1], at[2] + f[2])
                    held = plan.cells.get(on)
                    if held and mca.base(held) not in schem_plan.AIR:
                        s.do("setblock %d %d %d air strict" % (on[0], on[1], on[2] + z), "setblock %d %d %d minecraft:%s" % (on[0], on[1], on[2] + z, held))
                else:
                    s.do("setblock %s redstone_block" % here)
            s.settle()
            now = look()
            out["steps"].append(result("%s %s" % ("lever" if at == c else "power", c), was, now))
            was = now
        out["same"] = all(not x["differ"] for x in out["steps"])
        out["moved"] = sum(x["moved"] for x in out["steps"])
        return out
    finally:
        s.stop()


def result(what, was, now):
    differ = [(c, a, b) for c, (a, b) in now.items() if a != b]
    return {"input": what, "moved": sum(now[c][1] != was[c][1] for c in now), "differ": len(differ), "first": [str(x) for x in differ[:3]]}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("run")
    ap.add_argument("--only", default="^r-")
    ap.add_argument("--at-once", type=int, default=6)
    a = ap.parse_args()
    d = bc.load(a.run)
    bc.cases([s for s in d["meta"]["sets"].split(",") if os.path.isdir(bc.SETS[s])], [int(t) for t in d["meta"]["turns"].split(",")])
    run_dir = os.path.join(bc.ROOT, a.run)
    todo = [r for r in d["results"] if re.search(a.only, r["case"])]
    java, template = server_run.find_java(None), server_run.find_template()
    tmp = os.path.join(bc.REPO, "tmp", "jt")
    env = dict(os.environ, TMP=tmp, TEMP=tmp, JDK_JAVA_OPTIONS="-XX:ActiveProcessorCount=2")
    env.pop("JAVA_TOOL_OPTIONS", None)
    gate, out = threading.Semaphore(a.at_once), []
    root = os.path.join(run_dir, "logic-%s" % time.strftime("%H%M%S"))

    def work(r):
        with gate:
            try:
                o = check(r, run_dir, os.path.join(root, r["case"]), java, template, env)
            except Exception as e:
                o = {"case": r["case"], "same": False, "moved": 0, "error": "%s: %s" % (type(e).__name__, e), "steps": []}
        out.append(o)
        bad = next((x for x in o["steps"] if x["differ"]), None)
        print("%s %-40s %d steps, %d cells moved %s" % ("ok  " if o["same"] and o["moved"] else "FAIL", o["case"], len(o["steps"]), o["moved"], o.get("error") or (
            "" if not bad else "%s: %d differ: %s" % (bad["input"], bad["differ"], bad["first"][0]))), flush=True)
    threads = [threading.Thread(target=work, args=(r,)) for r in todo]
    [t.start() for t in threads]
    [t.join() for t in threads]
    json.dump(out, open(os.path.join(run_dir, "logic.json"), "w"), indent=1)
    print("%d of %d circuits work like the original" % (sum(o["same"] and o["moved"] > 0 for o in out), len(todo)))
    sys.exit(any(not o["same"] or not o["moved"] for o in out))


if __name__ == "__main__":
    main()

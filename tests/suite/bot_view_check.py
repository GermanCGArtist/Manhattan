"""Checks what the server sends Engine bots, and that everyone else and the dupers notice nothing (docs/FLEET.md).

  python tests/suite/bot_view_check.py --old-engine EXE [--engine EXE] [--mods FOLDER]

16 Engine bots stand beside a client that does not say it is an Engine (--old-engine: an Engine from before that field)
and beside mobs, animals and items. The server itself says whom it sends what, with the switches on, off and on again.
Then the same blocks are broken with the switches on and off: a bot's drops may only change place, not number.
Then TNT, carpet and rail dupers run for 1,000 ticks each way. --mods adds jars such as VMP and Lithium in a second
server at the same time. Logs: tmp/botview/<time>/.
"""
import argparse, glob, json, os, re, shutil, subprocess, sys, time
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server_run as sr  # noqa: E402
from bot_login_check import Proc  # noqa: E402

BOTS = ["View%02d" % i for i in range(16)]
SWITCHES = ("botEntityFilter", "botLeanSnapshots", "botDropsToInventory")
RESULTS = []


class World:
    def __init__(self, root, name, a, mods=None):
        self.name, self.dir = name, os.path.join(root, name)
        os.makedirs(os.path.join(self.dir, "config"))
        port = sr.free_port()
        sr.prepare_server(self.dir, sr.find_template(), port, "none.json")
        for jar in glob.glob(os.path.join(mods, "*.jar")) if mods else ():
            if re.match(r"(vmp|lithium|krypton)", os.path.basename(jar)):
                shutil.copy(jar, os.path.join(self.dir, "mods"))
        self.config(True)
        tmp = os.path.join(sr.REPO, "tmp", "jt")
        os.makedirs(tmp, exist_ok=True)
        env = dict(os.environ, TMP=tmp, TEMP=tmp, MANHATTAN_WORKER_TIMEOUT_SECS="600")
        self.server = Proc([sr.find_java(None), "-Xmx2G", "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar",
                            "server.jar", "nogui"], self.dir, os.path.join(self.dir, "console.log"), env)
        self.engines = []
        try:
            assert self.server.wait_for(r"Done \(", 240), "the server did not start: " + self.dir
            for exe, names in ((os.path.abspath(sr.engine_binary(a.engine)), BOTS), (os.path.abspath(a.old_engine), ["Person"])):
                self.engines.append(Proc([exe, "worker", str(port)] + names, self.dir, os.path.join(self.dir, "engine-%s.log" % names[0]), env))
            self.run()
        finally:
            for e in self.engines:
                e.p.kill()
            if self.server.p.poll() is None:
                self.server.p.stdin.write("stop\n")
                self.server.p.stdin.flush()
                try:
                    self.server.p.wait(60)
                except subprocess.TimeoutExpired:
                    self.server.p.kill()

    def config(self, on):
        json.dump({k: on for k in SWITCHES}, open(os.path.join(self.dir, "config", "manhattan-fleet.json"), "w"))

    def check(self, what, ok, detail=""):
        RESULTS.append(bool(ok))
        print("%s  %-8s %s%s" % ("PASS" if ok else "FAIL", self.name, what, "" if ok else "   <- %s" % (detail,)), flush=True)

    def cmd(self, text, pattern=None, timeout=60):
        n = len(self.server.lines)
        self.server.p.stdin.write(text + "\n")
        self.server.p.stdin.flush()
        return self.server.wait_for(pattern, timeout, n) if pattern else None

    def view(self):
        return json.loads(self.cmd("botview", r"BOTVIEW (.*)").group(1))

    def until(self, what, good):
        """what the server sends settles within a second or two"""
        end = time.time() + 10
        while True:
            v = self.view()
            if good(v) or time.time() > end:
                break
            time.sleep(0.5)
        self.check(what, good(v), json.dumps({k: v.get(k) for k in (BOTS[0], "Person")}))

    def switch(self, on):
        self.config(on)
        self.cmd("fleet reload", "Reloaded")

    def run(self):
        end = time.time() + 60
        while len(self.view()) < 17 and time.time() < end:
            time.sleep(1)
        for c in ("difficulty peaceful", "gamerule spawn_mobs false", "gamerule mob_griefing false", "gamerule advance_time false", "time set midnight",
                  "effect give @a resistance infinite 5 true", "forceload add -16 0 176 95", "forceload add -16 96 176 191", "tp @a 80 -60 4"):
            self.cmd(c)
        time.sleep(1)   # peaceful takes the slimes away; killed ones would split
        self.cmd("kill @e[type=!player]")
        self.cmd("difficulty normal")
        still = "NoGravity:1b,NoAI:1b,Invulnerable:1b,PersistenceRequired:1b"
        for kind, more in (("cow", still), ("zombie", still), ("armor_stand", still), ("minecart", still), ("arrow", still),
                           ("item", 'NoGravity:1b,PickupDelay:32767,Item:{id:"minecraft:stone"}'),
                           ("falling_block", 'NoGravity:1b,Time:1,BlockState:{Name:"minecraft:sand"}')):
            self.cmd("summon %s 76 -56 12 {%s}" % (kind, more))
        every = {"cow": 1, "zombie": 1, "armor_stand": 1, "minecart": 1, "arrow": 1, "item": 1, "falling_block": 1, "player": 16}
        used = {k: 1 for k in ("zombie", "item", "falling_block")}
        want = lambda bot: lambda v: len(v) == 17 and v["Person"] == every and all(v[b] == bot for b in BOTS)
        self.until("on: bots get item, mob and falling block; the person gets everything and all 16 bots", want(used))
        self.switch(False)
        self.until("off without a restart: bots get everything again", want(every))
        self.switch(True)
        self.until("on again: the rest is taken away at once", want(used))
        self.cmd("effect clear " + BOTS[0])
        self.cmd("kill " + BOTS[0])
        time.sleep(4)
        self.cmd("tp %s 80 -60 4" % BOTS[0])
        self.until("a bot that died and respawned is still a bot", want(used))
        perf = self.cmd("fleet perf", r"\[Fleet\] (.*Engine bot.*)")
        self.check("/fleet perf counts 16 Engine bots", perf and "16 Engine bots" in perf.group(1), perf and perf.group(1))
        self.drops()
        self.dupers()

    def drops(self):
        """with botDropsToInventory only the breaks of the bot that holds the lease go to the inventory"""
        on, off = [], []
        for state, into in ((True, on), (False, off)):
            self.switch(state)
            into.append(json.loads(self.cmd("dropcheck", r"DROPCHECK (.*)").group(1)))
        on, off = on[0], off[0]
        self.switch(True)
        self.check("the bot and the person hold a lease", on["lease View00"] and on["lease Person"], on)
        add = lambda r: {k: r["inventory"].get(k, 0) + r["ground"].get(k, 0) for k in set(r["inventory"]) | set(r["ground"])}
        rest = lambda r: {k: r[k] for k in ("broken", "experience", "wear", "hunger", "mined", "left")}
        # what stays on the ground although the switch is on: what does not fit, and what was in the chest
        ground = {"redstone ore, room for 1": None, "stone, inventory full": {"cobblestone": 1}, "chest with contents": {"gold_ingot": 7},
                  "outside the area": {"cobblestone": 1}, "no lease": {"cobblestone": 1}, "no Engine": {"cobblestone": 1},
                  "lease over": {"cobblestone": 1}}
        for name in off:
            if name.startswith("lease ") and name != "lease over":
                continue
            a, b = on[name], off[name]
            ok = add(a) == add(b) and rest(a) == rest(b) and not b["inventory"] and b["picked up"] == 0
            ok = ok and a["picked up"] == sum(a["inventory"].values())
            if name == "redstone ore, room for 1":
                ok = ok and a["inventory"] == {"redstone": 1} and a["ground"]["redstone"] >= 1
            else:
                ok = ok and a["ground"] == ground.get(name, {})
            self.check("broken: %s: %s to the inventory, %s to the ground" % (name, a["inventory"] or "nothing", a["ground"] or "nothing"), ok, (a, b))

    def dupers(self):
        self.cmd("kill @e[type=!player]")
        self.cmd("tick rate 60")   # 1,000 ticks each way, in less time
        for kind in ("tnt", "carpet", "rail"):
            found = json.loads(self.cmd("dupers %s 0 40" % kind, r"DUPERS (.*)", 120).group(1))
            seeds = ",".join(str(s) for s, _ in found["seeds"][:64])
            self.check("%s dupers found among %d contraptions: %d" % (kind, found["tried"], len(found["seeds"])), seeds)
            if not seeds:
                continue
            got = []
            for on in (True, False):
                self.switch(on)
                got.append(json.loads(self.cmd("dupers %s again 125 %s" % (kind, seeds), r"DUPERS (.*)", 180).group(1)))
            # (a broken block flies off at random: now and then one lands outside the space that is counted)
            self.check("%s dupers give the same in %d ticks with the switches on and off: %d and %d" % (
                kind, got[0]["ticks"], got[0]["gained"], got[1]["gained"]), abs(got[0]["gained"] - got[1]["gained"]) <= got[0]["gained"] / 1000 > 0,
                "more than 0.1 % apart")
        self.switch(True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--engine")
    ap.add_argument("--old-engine", required=True)
    ap.add_argument("--mods")
    a = ap.parse_args()
    root = os.path.join(sr.REPO, "tmp", "botview", time.strftime("%m%d-%H%M%S"))
    todo = [("plain", None)] + ([("mods", a.mods)] if a.mods else [])
    with ThreadPoolExecutor() as pool:
        for f in [pool.submit(World, root, name, a, mods) for name, mods in todo]:
            f.result()
    print("%d of %d passed, logs in %s" % (sum(RESULTS), len(RESULTS), root))
    sys.exit(not all(RESULTS))


if __name__ == "__main__":
    main()

"""Checks botSimulationDistance and botViewDistance on a dedicated server: how many chunks tick and are loaded around
players and bots that come, go, share a chunk or turn out to be bots only later.

    python tests/suite/bot_distance_check.py                              # Minecraft's own chunk loading
    python tests/suite/bot_distance_check.py --mods path/to/c2me.jar      # also with these mods

Needs fleet-server built (gradlew :fleet-server:assemble) and what server_run.py needs.
"""
import argparse, os, re, shutil, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server_run as sr  # noqa: E402
import bot_login_check as bl  # noqa: E402

SIM, VIEW, BOT_SIM, BOT_VIEW = 10, 16, 4, 6
X, Z = 1000, 1000


def square(r):
    return (2 * r + 1) ** 2


class Check:
    def __init__(self, server):
        self.s, self.failed, self.edge = server, 0, None

    def do(self, text):
        self.s.cmd("botdist " + text, None)

    def count(self):
        m = self.s.cmd("botdist count %d %d" % (X, Z), r"BOTDIST ticking=(\d+) loaded=(\d+)")
        return (int(m.group(1)), int(m.group(2))) if m else None

    def settled(self, want=None, timeout=60):
        """The counts once they are the wanted ones, or else once they stay the same, for 2 s."""
        end, last, since = time.time() + timeout, None, time.time()
        while time.time() < end:
            now = self.count()
            if now != last:
                last, since = now, time.time()
            if time.time() - since > (2 if now == want else 12):
                break
            time.sleep(0.3)
        return last

    def expect(self, what, sim, view):
        # what ticks is loaded with 2 chunks around it, also where C2ME loads the rest with only 1
        want = (square(sim), square(max(view + self.edge, sim + 2))) if view else (0, 0)
        got = self.settled(want)
        self.failed += got != want
        print("%-4s %-62s ticking, loaded = %s%s" % ("ok" if got == want else "FAIL", what, got,
                                                      "" if got == want else ", expected %s" % (want,)), flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mods", nargs="*", default=[])
    a = ap.parse_args()
    root = os.path.join(sr.REPO, "tmp", "bot-distance", "%d-%d" % (time.time(), os.getpid()))
    real = sr.prepare_server

    def prepare(sdir, *args, **kw):
        real(sdir, *args, **kw)
        for m in a.mods:
            shutil.copy(m, os.path.join(sdir, "mods"))
    sr.prepare_server = prepare
    s = bl.Server(root, "server", **{"online-mode": "false", "view-distance": VIEW, "simulation-distance": SIM})
    try:
        c = Check(s)
        c.do("use %d %d" % (BOT_SIM, BOT_VIEW))
        c.do("put p %d %d" % (X, Z))
        ticking, loaded = c.settled()
        c.edge = round((loaded ** 0.5 - 1) / 2) - VIEW   # chunks beyond the view distance that come along
        print("     a player: %d ticking, %d loaded (%d chunks beyond the view distance)" % (ticking, loaded, c.edge))
        c.failed += ticking != square(SIM) or loaded != square(VIEW + c.edge) or not 0 <= c.edge <= 4
        c.do("hello p engine")
        c.expect("it says it is a bot", BOT_SIM, BOT_VIEW)
        c.do("put p %d %d" % (X + 1, Z))
        c.expect("the bot walks a chunk", BOT_SIM, BOT_VIEW)
        c.do("put human %d %d" % (X + 1, Z))
        c.expect("a player steps into its chunk", SIM, VIEW)
        c.do("put human %d %d" % (X + 3, Z))
        c.expect("the player stands 2 chunks away: covers the bot's ground", SIM, VIEW)
        c.do("put human %d %d" % (X + 1, Z))
        c.do("gone human")
        c.expect("the player was back in its chunk and left the server", BOT_SIM, BOT_VIEW)
        c.do("put q %d %d" % (X + 1, Z))
        c.expect("another player comes into the chunk", SIM, VIEW)
        c.do("hello q engine")
        c.expect("and is a bot too", BOT_SIM, BOT_VIEW)
        c.do("gone p")
        c.expect("the first bot leaves", BOT_SIM, BOT_VIEW)
        c.do("server 3 5")
        c.expect("the server's distances go below the bots'", 3, 5)
        c.do("server %d %d" % (SIM, VIEW))
        c.expect("and back", BOT_SIM, BOT_VIEW)
        c.do("use 8 2")
        c.expect("a view distance below the simulation distance", 8, 8)
        c.do("use 0 0")
        c.expect("both turned off", SIM, VIEW)
        c.do("use %d 0" % BOT_SIM)
        c.expect("only the simulation distance", BOT_SIM, VIEW)
        c.do("use %d %d" % (BOT_SIM, BOT_VIEW))
        c.do("hello q java")
        c.expect("it says it is no bot", SIM, VIEW)
        c.do("hello q engine")
        c.do("gone q")
        c.expect("everybody left: nothing stays", 0, 0)
        bad = [l.rstrip() for l in s.p.lines if re.search(r"Mixin apply|InvalidInjection|has no effect on the chunks|at .*(fleet\$|dev\.manhattan)", l)]
        for l in bad[:10]:
            print("log: " + l)
        c.failed += len(bad)
    finally:
        s.stop()
    print("%s  (%s)" % ("FAILED" if c.failed else "PASSED", root))
    return 1 if c.failed else 0


if __name__ == "__main__":
    sys.exit(main())

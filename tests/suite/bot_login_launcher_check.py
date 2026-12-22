"""Checks that the launcher's bots (Mods und Bots, `mub`) log in to a real online-mode server as Fleet bots.

  python tests/suite/bot_login_launcher_check.py <path to mub.exe>

Same needs as bot_login_check.py. The launcher runs with its own MUB_HOME, so no real account is touched.
"""
import os, re, subprocess, sys

from bot_login_check import Proc, Server, check, run_parts


NAMES = ["+bot%03d" % i for i in range(1, 5)]


class Launcher:
    """One server and one launcher home of its own."""

    def __init__(self, root, name):
        self.root, self.runs = os.path.join(root, name), []
        self.home = os.path.join(root, name + "-mub")
        os.makedirs(self.home)
        self.env = dict(os.environ, MUB_HOME=self.home)
        self.s = Server(root, name, **{"max-players": "0", "white-list": "true", "enforce-whitelist": "true"})
        self.addr = "127.0.0.1:%d" % self.s.port

    def __enter__(self):
        return self

    def __exit__(self, *_):
        for p in self.runs:
            if p.p.poll() is None:
                p.p.kill()
        self.s.stop()

    def imp(self):
        pairing = os.path.join(self.s.dir, "config", "manhattan-fleet-bots-pairing.json")
        r = subprocess.run([MUB, "account", "import-fleet-bots", pairing, "--server", self.addr], env=self.env, cwd=self.home,
                           capture_output=True, text=True, encoding="utf-8", timeout=30)
        return r.stdout + r.stderr

    def run(self, *who, server=None):
        p = Proc([MUB, "manhattan", "run", "--server", server or self.addr, *who], self.home, self.root + "-launcher.log", self.env)
        self.runs.append(p)
        return p


def welcomed(p, name, start=0, timeout=40):
    return p.wait_for(r"^\[%s\] Fleet welcome" % re.escape(name), timeout, start)


def check_logins(root):
    with Launcher(root, "logins") as l:
        s = l.s
        s.cmd("fleet bots add 4", r"Registered")
        old = s.secret()
        out = l.imp()
        check("import adds the four bots", "4 added" in out, out)
        text = open(os.path.join(l.home, "accounts.json"), encoding="utf-8").read()
        check("the secret is not in the account list", old not in text)
        p = l.run(NAMES[0])
        check("bot login off on the server: a clear error, no join",
              p.wait_for(r"Error: The server does not know \+bot001 as a Fleet bot", 40), p.lines[-3:])

        s.cmd("fleet bots enable", r"Bot login is on")
        t = len(s.p.lines)
        bots = l.run("--all-bots")
        ok = [n for n in NAMES if welcomed(bots, n)]
        check("all four join a full, whitelisted server and get the Fleet welcome", ok == NAMES, (ok, bots.lines[-6:]))
        joined = [x for x in s.p.lines[t:] if "joined the game" in x]
        secs = [sum(int(v) * f for v, f in zip(re.search(r"(\d+):(\d+):(\d+)", x).groups(), (3600, 60, 1))) for x in joined]
        check("they come in one after another", len(secs) == 4 and 4 <= (secs[-1] - secs[0]) % 86400 <= 9, joined)
        p = l.run(NAMES[0], server="localhost:%d" % s.port)
        check("a Fleet bot does not start against another address", p.wait_for(r"can only join that server", 20), p.lines[-3:])

        n = len(bots.lines)
        s.cmd("fleet bots rotate", r"New secret, 4 bot")
        gone = bots.wait_for(r"Bot login refused", 15, n)
        try:
            bots.p.wait(20)
        except subprocess.TimeoutExpired:
            pass
        check("a replaced secret ends the bots, none tries again", gone and bots.p.poll() is not None and
              not any("reconnecting" in x for x in bots.lines[n:]), bots.lines[n:][-6:])
        p = l.run(NAMES[0])
        check("the old secret is refused", p.wait_for(r"Bot login refused: wrong or missing secret", 40), p.lines[-3:])
        out = l.imp()
        check("importing again keeps the accounts", "0 added, 4 already there" in out, out)
        p = l.run(NAMES[0])
        check("and logs in with the new secret", welcomed(p, NAMES[0]), p.lines[-3:])
        logs = "\n".join("\n".join(r.lines) for r in l.runs)
        check("no secret in the launcher's output", old not in logs and s.secret() not in logs)


def check_restart(root):
    with Launcher(root, "restart") as l:
        l.s.cmd("fleet bots add 4", r"Registered")
        l.s.cmd("fleet bots enable", r"Bot login is on")
        l.imp()
        bots = l.run("--all-bots")
        all(welcomed(bots, b) for b in NAMES)
        n = len(bots.lines)
        l.s.stop()
        lost = bots.wait_for(r"reconnecting in", 20, n)
        l.s.start()
        ok = [b for b in NAMES if welcomed(bots, b, n, 90)]
        check("after a server restart all four are back", lost and ok == NAMES, (ok, bots.lines[-6:]))


if __name__ == "__main__":
    MUB = os.path.abspath(sys.argv[1])
    run_parts("-launcher", check_logins, check_restart)

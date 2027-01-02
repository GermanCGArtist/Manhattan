"""Checks Fleet bot login on real servers with online-mode=true (no Mojang account needed).

  python tests/suite/bot_login_check.py                     (SUITE_MC=26.4.1 in the environment: on that version)

Needs fleet-server built (gradlew :fleet-server:assemble) and what server_run.py needs. Servers and logs go to
tmp/botlogin/<time>/. A person's login is asked of the player list through the test bridge (/botlogincheck).
"""
import base64, glob, json, os, queue, re, subprocess, sys, threading, time
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server_run as sr  # noqa: E402

RESULTS = []
PROTOCOL = {"26.3": 777, "26.4": 778, "26.4.1": 779}


def check(what, ok, detail=""):
    RESULTS.append(bool(ok))
    print("%s  %s%s" % ("PASS" if ok else "FAIL", what, "" if ok else "   <- %s" % (detail,)), flush=True)


class Proc:
    def __init__(self, cmd, cwd, log, env=None):
        self.lines, self.q = [], queue.Queue()
        self.p = subprocess.Popen(cmd, cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
        threading.Thread(target=self._read, args=(open(log, "a", encoding="utf-8"),), daemon=True).start()

    def _read(self, log):
        for line in self.p.stdout:
            log.write(line)
            log.flush()
            self.lines.append(line.rstrip())
            self.q.put(line.rstrip())

    def wait_for(self, pattern, timeout, start=0):
        end = time.time() + timeout
        while time.time() < end:
            for l in self.lines[start:]:
                m = re.search(pattern, l)
                if m:
                    return m
            time.sleep(0.05)
        return None


class Server:
    def __init__(self, root, name, ram="2G", **props):
        self.ram = ram
        self.dir = os.path.join(root, name)
        os.makedirs(os.path.join(self.dir, "config"))
        self.port = sr.free_port()
        sr.prepare_server(self.dir, sr.find_template(), self.port, "")
        path = os.path.join(self.dir, "server.properties")
        text = "".join(l for l in open(path) if not l.startswith("manhattan-suite-batch"))
        for k, v in dict({"online-mode": "true"}, **props).items():
            text = re.sub(r"(?m)^%s=.*\n?" % re.escape(k), "", text) + "%s=%s\n" % (k, v)
        open(path, "w").write(text)
        json.dump({"editors": ["+bot001"]}, open(os.path.join(self.dir, "config", "manhattan-fleet.json"), "w"))
        self.java = sr.find_java(None)
        tmp = os.path.join(sr.REPO, "tmp", "jt")
        os.makedirs(tmp, exist_ok=True)
        self.env = dict(os.environ, TMP=tmp, TEMP=tmp)
        self.probes = []
        self.start()

    def start(self):
        tmp = self.env["TMP"]
        self.p = Proc([self.java, "-Xmx" + self.ram, "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar",
                       "server.jar", "nogui"], self.dir, os.path.join(self.dir, "console.log"), self.env)
        if not self.p.wait_for(r"Done \(", 240):
            self.stop()
            sys.exit("server did not start: " + self.dir)

    def cmd(self, text, pattern=None, timeout=15):
        n = len(self.p.lines)
        self.p.p.stdin.write(text + "\n")
        self.p.p.stdin.flush()
        return self.p.wait_for(pattern, timeout, n) if pattern else time.sleep(0.5)

    def human(self):
        m = self.cmd("botlogincheck Notch", r"BOTLOGIN Notch (.*)")
        return m and m.group(1)

    def secret(self):
        return json.load(open(os.path.join(self.dir, "config", "manhattan-fleet-bots-pairing.json")))["secret"]

    def probe(self, name, secret, mode="ok", *more):
        jars = [j for j in glob.glob(os.path.join(sr.LIBS, "manhattan-fleet-server-*.jar")) if "sources" not in j]
        p = Proc([self.java, "-Dprotocol=%d" % PROTOCOL[sr.MC],
                  "-cp", max(jars, key=os.path.getmtime), os.path.join(HERE, "BotLoginProbe.java"), str(self.port), name, secret, mode, *more],
                 self.dir, os.path.join(self.dir, "probes.log"), self.env)
        self.probes.append(p)
        return p

    def stop(self):
        for p in self.probes:
            if p.p.poll() is None:
                p.p.kill()
        if self.p.p.poll() is None:
            try:
                self.p.p.stdin.write("stop\n")
                self.p.p.stdin.flush()
                self.p.p.wait(60)
            except Exception:
                self.p.p.kill()


END = r"^(JOINED|REFUSED|KICKED|CLOSED|Exception).*"


def outcome(p, timeout=40):
    m = p.wait_for(END, timeout)
    return m.group(0) if m else "nothing: %s" % p.lines[-3:]


def check_main(root):
    s = Server(root, "main", **{"max-players": "1", "white-list": "true", "enforce-whitelist": "true"})
    try:
        o = outcome(s.probe("+bot001", "AAAA"))
        check("off by default: a + name is asked for Mojang like anyone", "JOINED" not in o and
              any("mojang=true" in l for l in s.probes[-1].lines), o)
        s.cmd("fleet bots add 3", r"Registered")
        s.cmd("fleet bots enable", r"Bot login is on")
        s.cmd("fleet bots cap 2", r"Up to 2")
        key = s.secret()
        check("the secret is in no log", key not in "\n".join(s.p.lines))

        one = s.probe("+bot001", key)
        o = outcome(one)
        check("registered bot joins past the whitelist, encrypted, no Mojang", o == "JOINED" and
              any("mojang=false" in l for l in one.lines), o)
        m = one.wait_for(r"WELCOME editor=(\w+)", 20)
        check("Fleet welcomes it, never as editor (it is in editors)", m and m.group(1) == "false", one.lines[-3:])

        wrong = base64.b64encode(b"x" * 32).decode()
        answer = next(l.split()[1] for l in one.lines if l.startswith("ANSWER"))
        for what, name, sec, mode, more in (("wrong secret", "+bot002", wrong, "ok", ()),
                                            ("challenge not understood", "+bot002", key, "noanswer", ()),
                                            ("replayed answer", "+bot001", key, "replay", (answer,)),
                                            ("unregistered + name", "+bot009", key, "ok", ()),
                                            ("upper-case variant", "+BOT001", key, "ok", ())):
            o = outcome(s.probe(name, sec, mode, *more))
            check(what + " is refused", "Bot login refused" in o, o)
        check("the failed logins did not kick the real +bot001", one.p.poll() is None and
              not any(l.startswith(("KICKED", "CLOSED")) for l in one.lines), one.lines[-2:])
        p = s.probe("Notch", key)
        o = outcome(p)
        check("a normal name still needs Mojang", "JOINED" not in o and any("mojang=true" in l for l in p.lines), o)

        two = s.probe("+bot002", key)
        check("second bot joins with one player slot", outcome(two) == "JOINED", two.lines[-2:])
        o = outcome(s.probe("+bot003", key))
        check("one over the cap is refused", "bot slots are taken" in o, o)
        again = s.probe("+bot002", key)
        check("a reconnect replaces its own old session at a full cap", outcome(again) == "JOINED", again.lines[-2:])

        h = s.human()
        check("a person not on the whitelist stays out", h and h.startswith("REFUSED"), h)
        s.cmd("whitelist off", r"[Ww]hitelist")
        h = s.human()
        check("two bots online leave the one player slot free", h == "ALLOWED", h)

        s.cmd("op +bot001", r"NOT made an operator")
        ops = json.load(open(os.path.join(s.dir, "ops.json"))) if os.path.isfile(os.path.join(s.dir, "ops.json")) else []
        check("/op on a bot does nothing", ops == [], ops)
        s.cmd("fleet bots cap 5", r"Up to 5")
        three = s.probe("+bot003", key)
        check("a raised cap lets the next bot in", outcome(three) == "JOINED", three.lines[-2:])
        s.cmd("ban +bot003", r"Banned \+bot003")
        three.wait_for(r"^KICKED", 10)
        o = outcome(s.probe("+bot003", key))
        check("a banned bot stays out", "JOINED" not in o and "banned" in o.lower(), o)

        s.cmd("fleet bots rotate", r"New secret, 2 bot")
        check("rotate kicks every bot", one.wait_for(r"^KICKED.*Bot login refused", 10) and again.wait_for(r"^KICKED.*Bot login refused", 10),
              (one.lines[-2:], again.lines[-2:]))
        o = outcome(s.probe("+bot001", key))
        check("the old secret is dead", "Bot login refused" in o, o)
        key = s.secret()
        one = s.probe("+bot001", key)
        check("the new secret works", outcome(one) == "JOINED", one.lines[-2:])
        s.cmd("fleet bots remove +bot001", r"Removed")
        check("removing a bot kicks it", one.wait_for(r"^KICKED", 10), one.lines[-2:])
        quiet = s.probe("+bot002", key, "silent")
        o = outcome(quiet, 60)
        check("a bot that never answers is dropped", "JOINED" not in o and "nothing" not in o, o)
        two = s.probe("+bot002", key)
        outcome(two)
        s.cmd("fleet bots disable", r"1 bot\(s\) kicked")
        check("disable kicks the bots", two.wait_for(r"^KICKED", 10), two.lines[-2:])
        p = s.probe("+bot002", key)
        o = outcome(p)
        check("off again: vanilla login", "JOINED" not in o and any("mojang=true" in l for l in p.lines), o)
        # vanilla logs these on every test server, and one for each login that Mojang does not know
        known = ("Perflib", "No key layers", "tried to join with an invalid session")
        bad = [l for l in s.p.lines if ("/ERROR]" in l or "InvalidMixin" in l or "InjectionError" in l) and not any(k in l for k in known)]
        check("no errors on the server", not bad, bad[:3])
    finally:
        s.stop()


def check_full(root):
    s = Server(root, "full", **{"max-players": "0"})
    try:
        s.cmd("fleet bots add 1", r"Registered")
        s.cmd("fleet bots enable", r"Bot login is on")
        h = s.human()
        check("no free player slot: a person stays out", h and h.startswith("REFUSED"), h)
        p = s.probe("+bot001", s.secret())
        check("no free player slot: a bot joins", outcome(p) == "JOINED", p.lines[-2:])
    finally:
        s.stop()


def check_offline(root):
    s = Server(root, "offline", **{"online-mode": "false", "white-list": "true"})
    try:
        s.cmd("fleet bots add 1", r"Registered")
        s.cmd("fleet bots enable", r"offline mode")
        o = outcome(s.probe("+bot001", s.secret()))
        check("offline-mode server: no exemption from the whitelist", "JOINED" not in o and "white" in o.lower(), o)
        s.cmd("whitelist off", r"[Ww]hitelist")
        p = s.probe("Plain", "AAAA")
        check("offline-mode server: logins as before", outcome(p) == "JOINED", p.lines[-2:])
    finally:
        s.stop()


def run_parts(suffix, *parts):
    """Each part has its own server, so they run at the same time."""
    root = os.path.join(sr.REPO, "tmp", "botlogin", time.strftime("%Y%m%d-%H%M%S") + "-" + sr.MC + suffix)
    os.makedirs(root)
    print(root, flush=True)
    with ThreadPoolExecutor(len(parts)) as pool:
        for f in [pool.submit(part, root) for part in parts]:
            f.result()
    print("%d of %d passed" % (sum(RESULTS), len(RESULTS)))
    sys.exit(0 if all(RESULTS) else 1)


if __name__ == "__main__":
    run_parts("", check_main, check_full, check_offline)

"""One qualifying round: the full suite, then the job checks, on one Engine build. Keeps the record and the clean streak.

    python tests/suite/round.py --run NAME [--engine EXE]     # 512 bots: 8 servers at a time, 64 bots each
    python tests/suite/round.py --status                      # every round, the bot-hours and the streak

A round is clean when every suite case and every job check passes on its first try. Rounds count toward one streak only
while the Engine, the server jars, the cases and the test tools stay the same. The two parts run one after the other: beside a full suite the
job checks fail for load. The record is tmp/suite/rounds.jsonl.
"""
import argparse, glob, hashlib, json, os, re, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
SUITE = os.path.join(REPO, "tmp", "suite")
RECORD = os.path.join(SUITE, "rounds.jsonl")


def digest(paths):
    h = hashlib.sha256()
    for p in sorted(paths):
        h.update(os.path.basename(p).encode())
        h.update(open(p, "rb").read())
    return h.hexdigest()[:12]


def build(engine):
    """What was tested: a change to any of it starts the streak again."""
    return {"engine": digest([engine]),
            "jars": digest(j for j in glob.glob(os.path.join(REPO, "fleet-server", "build", "libs", "*.jar")) if "sources" not in j),
            "cases": digest(glob.glob(os.path.join(SUITE, "cases", "*.json"))),
            "tools": digest(os.path.join(HERE, f) for f in ("server_run.py", "server_cases.py", "job_check.py"))}


def rounds():
    return [json.loads(l) for l in open(RECORD, encoding="utf-8")] if os.path.isfile(RECORD) else []


def streak(rs):
    n = 0
    for r in reversed(rs):
        if not r["clean"] or r["build"] != rs[-1]["build"]:
            break
        n += 1
    return n


def call(args, log):
    t = time.time()
    with open(log, "w", encoding="utf-8") as f:
        code = subprocess.run([sys.executable, "-u"] + args, cwd=REPO, stdout=f, stderr=subprocess.STDOUT).returncode
    return code, time.time() - t, open(log, encoding="utf-8", errors="replace").read()


def bot_seconds(text):
    bots = {m[0]: int(m[1]) for m in re.findall(r"server (\w+): port \d+, (\d+) slots", text)}
    return sum(bots.get(s, 0) * int(t) for s, t in re.findall(r"server (\w+) finished \(.*?\) after (\d+) s", text))


def status():
    rs = rounds()
    for r in rs:
        print("%-14s %s %s  suite %d/%d  jobs %d/%d  restarts %d  %.0f min  %.1f bot-h  %s" % (
            r["run"], r["started"], r["git"], r["suite_pass"], r["suite_total"], r["jobs_pass"], r["jobs_total"], r["restarts"], r["minutes"],
            r["bot_hours"], "CLEAN" if r["clean"] else ""))
    print("rounds %d, %.1f h, %.0f bot-hours, clean in a row: %d" % (len(rs), sum(r["minutes"] for r in rs) / 60, sum(r["bot_hours"] for r in rs), streak(rs)))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--run")
    ap.add_argument("--status", action="store_true")
    ap.add_argument("--engine", default=os.path.join(REPO, "rust", "target", "release", "manhattan-engine.exe"))
    ap.add_argument("--servers", type=int, default=7, help="flat servers for the day cases; the night cases get one more")
    ap.add_argument("--slots", type=int, default=64)
    ap.add_argument("--parallel", type=int, default=8)
    a = ap.parse_args()
    if a.status:
        return status()
    if not a.run:
        ap.error("--run NAME")
    os.makedirs(os.path.join(SUITE, "logs"), exist_ok=True)
    git = lambda *x: subprocess.run(["git"] + list(x), cwd=REPO, capture_output=True, text=True).stdout.strip()
    rec = {"run": a.run, "started": time.strftime("%Y-%m-%d %H:%M"), "build": build(a.engine), "max_bots": a.parallel * a.slots,
           "git": git("rev-parse", "--short", "HEAD") + ("+" if git("status", "--porcelain", "--untracked-files=no") else "")}
    log = lambda part: os.path.join(SUITE, "logs", "%s-%s.log" % (a.run, part))
    code, t1, text = call(["tests/suite/server_run.py", "--run", a.run, "--servers", str(a.servers), "--slots", str(a.slots), "--parallel", str(a.parallel),
                           "--engine", a.engine], log("suite"))
    path = os.path.join(SUITE, "server-runs", a.run, "results.jsonl")
    results = [json.loads(l) for l in open(path, encoding="utf-8")] if os.path.isfile(path) else []
    bot_s = bot_seconds(text)
    restarts = text.count("Engine exited")
    code2, t2, text = call(["tests/suite/job_check.py", "--run", a.run, "--servers", "18", "--engine", a.engine], log("jobs"))
    m = re.search(r"(\d+) of (\d+) job checks passed, Engine restarts: (\d+)", text)
    jp, jt, jr = map(int, m.groups()) if m else (0, 36, 0)
    rec.update(suite_pass=sum(r["pass"] for r in results), suite_total=len(glob.glob(os.path.join(SUITE, "cases", "*.json"))), jobs_pass=jp, jobs_total=jt,
               restarts=restarts + jr, suite_min=round(t1 / 60, 1), minutes=round((t1 + t2) / 60, 1),
               bot_hours=round((bot_s + 36 * t2) / 3600, 1))
    rec["clean"] = (code == 0 and code2 == 0 and rec["restarts"] == 0 and rec["suite_pass"] == rec["suite_total"] and jp == jt)
    with open(RECORD, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec) + "\n")
    status()
    fails = [r for r in results if not r["pass"]]
    fam = {}
    for r in fails:
        fam.setdefault(r["family"], []).append(r["id"].split("/")[1])
    for k, v in sorted(fam.items(), key=lambda kv: -len(kv[1])):
        print("  %-14s %3d  %s" % (k, len(v), " ".join(v[:8])))
    print("  job checks failed: %s" % (", ".join(re.findall(r"^FAIL (\S+)", text, re.M)) or "none"))


if __name__ == "__main__":
    main()

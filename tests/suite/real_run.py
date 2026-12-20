"""Runs a real project (the autobahn trench) with Manhattan Engine workers on a fresh copy of a real world.

    python tests/suite/real_run.py --bots 4 --run t4 --minutes 60
    python tests/suite/real_run.py --bots 64 --run t64 --minutes 60 --world F:/workflow/realjob-rust/world-base

One Fabric dedicated server (fabric-api, manhattan-fleet-server, the bench bridge jar with RealJobBridge) on a copy
of --world, and one Engine process with --bots worker bots. The bridge equips the bots at --start, submits the
project's CLEAR_AREA tasks as one Fleet job to all of them and logs REAL_PROGRESS every minute and REAL_RESULT at the
end (job done, or --minutes passed). The run directory keeps the server log, engine.log, real-progress.jsonl and a
summary.json.

The world copy needs only the region files under the job (the bridge force-loads the job's boxes). Remove
data/manhattan-fleet*.json and data/manhattan-roads.json* from it, or the server picks up old jobs.
"""
import argparse, json, os, re, shutil, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import server_run  # noqa: E402

PROPERTIES = """online-mode=false
server-ip=127.0.0.1
server-port=%(port)d
level-name=world
view-distance=%(view)d
simulation-distance=%(sim)d
spawn-protection=0
max-players=500
enforce-secure-profile=false
pause-when-empty-seconds=0
max-tick-time=-1
difficulty=normal
gamemode=survival
white-list=false
enforce-whitelist=false
sync-chunk-writes=false
manhattan-real-project=%(project)s
manhattan-real-bots=%(bots)d
manhattan-real-start=%(start)s
manhattan-real-timeout=%(timeout)d
manhattan-real-retries=%(retries)d
manhattan-real-drops=%(drops)s
manhattan-real-raid=%(raid)d
manhattan-real-kit=%(kit)s
entity-broadcast-range-percentage=%(entity_range)d
"""


def esc(path):
    return path.replace("\\", "/").replace(":", "\\:")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--bots", type=int, default=4)
    ap.add_argument("--run", required=True)
    ap.add_argument("--minutes", type=int, default=60, help="job time limit")
    ap.add_argument("--world", default=r"F:\workflow\realjob-rust\world-base")
    ap.add_argument("--project", default=r"F:\workflow\realjob\autobahn_trench_a_97_dig.mproj")
    ap.add_argument("--start", default="3460.5 69 1055.5")
    ap.add_argument("--retries", type=int, default=3)
    ap.add_argument("--entity-range", type=int, default=100,
                    help="entity-broadcast-range-percentage: players track each other up to 512 blocks; every move "
                         "of 64 bots goes to 63 others. 10 keeps it to ~50 blocks")
    ap.add_argument("--no-drops", action="store_true",
                    help="dug blocks drop nothing (gamerule): thousands of item entities slow the server with many bots")
    ap.add_argument("--raid", type=int, default=0,
                    help="every N seconds a skeleton or pillager appears near a working bot (tests the defence)")
    ap.add_argument("--kit", default="full", choices=["full", "bare"],
                    help="bare: armour only, the bots fetch tools, food and dirt from the project's chests")
    ap.add_argument("--view", type=int, default=8)
    ap.add_argument("--sim", type=int, default=6)
    ap.add_argument("--server-ram-mb", type=int, default=8192)
    ap.add_argument("--java")
    ap.add_argument("--engine", help="Engine exe (default: the release build); the run uses a copy")
    a = ap.parse_args()

    run_dir = os.path.join(REPO, "tmp", "suite", "real-runs", a.run)
    if os.path.exists(run_dir):
        shutil.rmtree(run_dir)
    os.makedirs(run_dir)
    java, template, engine = server_run.find_java(a.java), server_run.find_template(), server_run.engine_binary(a.engine)
    shutil.copy2(engine, os.path.join(run_dir, "manhattan-engine.exe"))
    engine = os.path.join(run_dir, "manhattan-engine.exe")
    shutil.copytree(a.world, os.path.join(run_dir, "world"))
    for pat in ("manhattan-fleet", "manhattan-roads"):
        for root, _, files in os.walk(os.path.join(run_dir, "world")):
            for f in files:
                if f.startswith(pat):
                    os.remove(os.path.join(root, f))
    port = server_run.free_port()
    # mods, libraries and launcher as for the suite servers; then our own properties
    server_run.prepare_server(run_dir, template, port, os.path.join(run_dir, "none.json"))
    open(os.path.join(run_dir, "server.properties"), "w").write(PROPERTIES % {
        "port": port, "view": a.view, "sim": a.sim, "project": esc(os.path.abspath(a.project)), "bots": a.bots,
        "start": a.start, "timeout": a.minutes * 60, "retries": a.retries, "drops": "false" if a.no_drops else "true",
        "entity_range": a.entity_range, "raid": a.raid, "kit": a.kit})
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    senv = dict(os.environ, TMP=tmp, TEMP=tmp)
    log = open(os.path.join(run_dir, "server-stdout.log"), "w")
    t0 = time.time()
    sp = subprocess.Popen([java, "-Xmx%dM" % a.server_ram_mb, "-Djdk.net.unixdomain.tmpdir=" + tmp,
                           "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"], cwd=run_dir, env=senv,
                          stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, text=True)
    names = ["T%02d" % i for i in range(a.bots)]
    ep = None
    restarts = 0
    latest = os.path.join(run_dir, "logs", "latest.log")
    result = None
    deadline = t0 + a.minutes * 60 + 900
    print("server on port %d, %d bots -> %s" % (port, a.bots, run_dir), flush=True)
    last = ""
    while time.time() < deadline:
        text = open(latest, encoding="utf-8", errors="replace").read() if os.path.isfile(latest) else ""
        if ep is None and "Done (" in text:
            env = dict(os.environ, MANHATTAN_WORKER_TIMEOUT_SECS=str(a.minutes * 60 + 1800))
            ep = subprocess.Popen([engine, "worker", str(port)] + names, cwd=run_dir, env=env,
                                  stdout=open(os.path.join(run_dir, "engine.log"), "a"), stderr=subprocess.STDOUT)
            print("server up after %.0f s, Engine started" % (time.time() - t0), flush=True)
        elif ep is not None and ep.poll() is not None and "REAL_RESULT" not in text and restarts < 10:
            restarts += 1
            print("Engine exited (%s), restart %d" % (ep.returncode, restarts), flush=True)
            ep = None
        prog = re.findall(r"REAL_PROGRESS .*", text)
        if prog and prog[-1] != last:
            last = prog[-1]
            print(time.strftime("%H:%M:%S"), last, flush=True)
        m = re.search(r"REAL_RESULT .*", text)
        if m:
            result = m.group(0)
            print(result, flush=True)
            break
        if sp.poll() is not None:
            print("server exited", flush=True)
            break
        time.sleep(15)
    if ep and ep.poll() is None:
        ep.kill()
    if sp.poll() is None:
        try:
            sp.stdin.write("stop\n")
            sp.stdin.flush()
            sp.wait(120)
        except Exception:
            sp.kill()
    summary = {"bots": a.bots, "minutes": a.minutes, "result": result, "wall_s": round(time.time() - t0),
               "engine_restarts": restarts,
               "git": subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=REPO, capture_output=True,
                                     text=True).stdout.strip()}
    if result:
        summary.update({k: v for k, v in re.findall(r"(\w+)=(\S+)", result)})
    json.dump(summary, open(os.path.join(run_dir, "summary.json"), "w"), indent=1)
    print(json.dumps(summary), flush=True)


if __name__ == "__main__":
    main()

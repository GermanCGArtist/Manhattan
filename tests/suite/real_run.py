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
import as_server  # noqa: E402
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
difficulty=%(difficulty)s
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
manhattan-real-keep-inventory=%(keep)s
manhattan-real-restock=%(restock)s
manhattan-real-beds=%(beds)s
entity-broadcast-range-percentage=%(entity_range)d
"""


def esc(path):
    return path.replace("\\", "/").replace(":", "\\:")


def run_job(run_dir, world, project, bots, start, minutes, engine=None, java=None, retries=3, drops=True,
            raid=0, kit="full", entity_range=100, view=8, sim=6, server_ram_mb=8192, difficulty="normal",
            keep_inventory=True, extra_mods=(), status=None, clean=True, restock=False, beds=False,
            keys=None, players=None, libs=None):
    """One real-job run in run_dir (created fresh): a copy of world, a server with the bridge, an Engine with
    bots workers. extra_mods: jar paths copied into the server's mods. status(dict) is called every loop with
    the run's state (phase, last REAL_PROGRESS line, result). clean=False keeps files already in run_dir.
    Returns the summary dict, also in summary.json."""
    if clean and os.path.exists(run_dir):
        shutil.rmtree(run_dir)
    os.makedirs(run_dir, exist_ok=True)
    report = status or (lambda d: None)
    report({"phase": "copying world"})
    java, template, engine = server_run.find_java(java), server_run.find_template(), server_run.engine_binary(engine)
    shutil.copy2(engine, os.path.join(run_dir, "manhattan-engine.exe"))
    engine_src = engine
    engine = os.path.join(run_dir, "manhattan-engine.exe")
    shutil.copytree(world, os.path.join(run_dir, "world"))
    for pat in ("manhattan-fleet", "manhattan-roads"):
        for root, _, files in os.walk(os.path.join(run_dir, "world")):
            for f in files:
                if f.startswith(pat):
                    os.remove(os.path.join(root, f))
    for f in ("session.lock",):
        q = os.path.join(run_dir, "world", f)
        if os.path.isfile(q):
            os.remove(q)
    if players:
        as_server.put_players(players, os.path.join(run_dir, "world"), bots)
    port = server_run.free_port()
    # mods, libraries and launcher as for the suite servers; then our own properties
    server_run.prepare_server(run_dir, template, port, os.path.join(run_dir, "none.json"), libs=libs)
    for m in extra_mods:
        shutil.copy(m, os.path.join(run_dir, "mods"))
    open(os.path.join(run_dir, "server.properties"), "w").write(PROPERTIES % {
        "port": port, "view": view, "sim": sim, "project": esc(os.path.abspath(project)), "bots": bots,
        "start": start, "timeout": minutes * 60, "retries": retries, "drops": "true" if drops else "false",
        "entity_range": entity_range, "raid": raid, "kit": kit, "difficulty": difficulty,
        "keep": "true" if keep_inventory else "false", "restock": "true" if restock else "false",
        "beds": "true" if beds else "false"}
        + ("manhattan-real-keys=%s\n" % esc(os.path.abspath(keys)) if keys else ""))
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    senv = dict(os.environ, TMP=tmp, TEMP=tmp)
    log = open(os.path.join(run_dir, "server-stdout.log"), "w")
    t0 = time.time()
    sp = subprocess.Popen([java, "-Xmx%dM" % server_ram_mb, "-Djdk.net.unixdomain.tmpdir=" + tmp,
                           "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"], cwd=run_dir, env=senv,
                          stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, text=True)
    names = ["T%02d" % i for i in range(bots)]
    ep = None
    restarts = 0
    latest = os.path.join(run_dir, "logs", "latest.log")
    result = None
    end_reason = None
    deadline = t0 + minutes * 60 + 900
    print("server on port %d, %d bots -> %s" % (port, bots, run_dir), flush=True)
    last = ""
    phase = "starting server"
    while time.time() < deadline:
        text = open(latest, encoding="utf-8", errors="replace").read() if os.path.isfile(latest) else ""
        if ep is None and "Done (" in text:
            env = dict(os.environ, MANHATTAN_WORKER_TIMEOUT_SECS=str(minutes * 60 + 1800))
            ep = subprocess.Popen([engine, "worker", str(port)] + names, cwd=run_dir, env=env,
                                  stdout=open(os.path.join(run_dir, "engine.log"), "a"), stderr=subprocess.STDOUT)
            phase = "bots joining"
            print("server up after %.0f s, Engine started" % (time.time() - t0), flush=True)
        elif ep is not None and ep.poll() is not None and "REAL_RESULT" not in text and "REAL_SETTLE" not in text and restarts < 10:
            restarts += 1
            print("Engine exited (%s), restart %d" % (ep.returncode, restarts), flush=True)
            ep = None
        if "REAL_START" in text:
            phase = "running"
        prog = re.findall(r"REAL_PROGRESS .*", text)
        if prog and prog[-1] != last:
            last = prog[-1]
            print(time.strftime("%H:%M:%S"), last, flush=True)
        report({"phase": phase, "progress": last, "wall_s": round(time.time() - t0), "engine_restarts": restarts})
        m = re.search(r"REAL_RESULT .*", text)
        if m:
            result = m.group(0)
            print(result, flush=True)
            break
        if sp.poll() is not None:
            end_reason = "server exited"
            print("server exited", flush=True)
            break
        time.sleep(15)
    else:
        end_reason = "harness deadline"
    if ep and ep.poll() is None:
        ep.kill()
    if sp.poll() is None:
        try:
            sp.stdin.write("stop\n")
            sp.stdin.flush()
            sp.wait(120)
        except Exception:
            sp.kill()
    summary = {"bots": bots, "minutes": minutes, "kit": kit, "result": result, "end_reason": end_reason,
               "wall_s": round(time.time() - t0), "engine_restarts": restarts, "engine": engine_src,
               "engine_mtime": time.strftime("%Y-%m-%d %H:%M", time.localtime(os.path.getmtime(engine_src))),
               "git": subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=REPO, capture_output=True,
                                     text=True).stdout.strip()}
    added = re.findall(r"REAL_RESTOCK job=\d+ added=\{(.*)\}", text)
    if beds:
        summary["beds_placed"] = len(re.findall(r"REAL_BED at .* placed", text))
    if restock:
        summary["restocked"] = added[-1] if added else ""
    if result:
        summary.update({k: v for k, v in re.findall(r"(\w+)=(\S+)", result)})
    json.dump(summary, open(os.path.join(run_dir, "summary.json"), "w"), indent=1)
    report({"phase": "finished", "progress": last, "result": result, "end_reason": end_reason,
            "wall_s": summary["wall_s"]})
    print(json.dumps(summary), flush=True)
    return summary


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
    ap.add_argument("--kit", default="full", choices=["full", "bare", "none"],
                    help="bare: armour only, the bots fetch tools, food and dirt from the project's chests; none: nothing at all")
    ap.add_argument("--view", type=int, default=8)
    ap.add_argument("--sim", type=int, default=6)
    ap.add_argument("--server-ram-mb", type=int, default=8192)
    ap.add_argument("--java")
    ap.add_argument("--engine", help="Engine exe (default: the release build); the run uses a copy")
    a = ap.parse_args()

    run_job(os.path.join(REPO, "tmp", "suite", "real-runs", a.run), a.world, a.project, a.bots, a.start, a.minutes,
            engine=a.engine, java=a.java, retries=a.retries, drops=not a.no_drops, raid=a.raid, kit=a.kit,
            entity_range=a.entity_range, view=a.view, sim=a.sim, server_ram_mb=a.server_ram_mb)


if __name__ == "__main__":
    main()

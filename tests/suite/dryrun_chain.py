"""Dry run of several jobs one after another on ONE server and ONE world copy, with up to a few hundred Engine bots.

    python tests/suite/dryrun_chain.py --world <folder> --job trees.mproj --job mine.mproj --bots 256 \
        --start "3460.5 69 1055.5" --name b256 [--extra-mods <folder>] [--supply] [--minutes 240] [--detach]

Between two jobs the bridge waits until the count stands still (leaves decay), saves the world and holds; this script
then copies the region files under the jobs to snap-<n>/, runs tree_scan on them and lets the next job start.
Writes <out>/<name>/: status.json, chain.json (results and scans), engine-<k>.log, logs/latest.log, world/, snap-<n>/.
"""
import argparse
import collections
import glob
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
import mca  # noqa: E402
import real_run  # noqa: E402
import server_run  # noqa: E402
import tree_scan  # noqa: E402

JVM = ["-XX:+UseZGC", "-XX:+AlwaysPreTouch", "-XX:+UseStringDeduplication"]


def hull(project):
    bs = [b for _, _, b in mca.boxes(project)]
    return tuple(min(b[i] for b in bs) for i in range(3)) + tuple(max(b[i] for b in bs) for i in range(3, 6))


def clear_left(world, project):
    """Blocks left (not air, not bedrock) in a clear job's hull, by id; the job's boxes must fill their hull."""
    cells, missing = tree_scan.find_cells(mca.World(world), hull(project),
                                          lambda b: b not in ("air", "cave_air", "void_air", "bedrock"))
    return {"left": len(cells), "missing_chunks": len(missing),
            "by_block": dict(collections.Counter(mca.base(n) for n in cells.values()).most_common()),
            "by_y": dict(sorted(collections.Counter(c[1] for c in cells).items())),
            "first": [[list(c), n] for c, n in sorted(cells.items())[:200]]}


def scans(world, projects):
    out = {}
    for p in projects:
        kinds = {t["kind"] for t in p["tasks"] if t.get("enabled", True)}
        if "CLEAR_TREES" in kinds:
            out[p["id"]] = tree_scan.scan(world, p)
        if "CLEAR_AREA" in kinds:
            out[p["id"]] = clear_left(world, p)
    return out


def snapshot(src, dst, projects):
    """The region files under the jobs (and 48 around), as a world folder mca can read."""
    rel = os.path.join("dimensions", "minecraft", "overworld", "region")
    os.makedirs(os.path.join(dst, rel), exist_ok=True)
    want = set()
    for p in projects:
        h = hull(p)
        for rx in range((h[0] - 48) >> 9, ((h[3] + 48) >> 9) + 1):
            for rz in range((h[2] - 48) >> 9, ((h[5] + 48) >> 9) + 1):
                want.add("r.%d.%d.mca" % (rx, rz))
    for f in want:
        q = os.path.join(src, rel, f)
        if os.path.isfile(q):
            shutil.copy2(q, os.path.join(dst, rel, f))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--world", required=True)
    ap.add_argument("--job", action="append", required=True)
    ap.add_argument("--bots", type=int, required=True)
    ap.add_argument("--start", required=True)
    ap.add_argument("--name", required=True)
    ap.add_argument("--out", default=r"F:\workflow\dryruns\supersmelter")
    ap.add_argument("--minutes", type=int, default=240, help="cap per job")
    ap.add_argument("--extra-mods", help="folder of performance mods")
    ap.add_argument("--supply", action="store_true", help="stock and refill the base's chests")
    ap.add_argument("--kit", default="none", choices=["none", "want", "bare", "full"])
    ap.add_argument("--per-engine", type=int, default=32)
    ap.add_argument("--server-ram-mb", type=int, default=24576)
    ap.add_argument("--view", type=int, default=8)
    ap.add_argument("--sim", type=int, default=6)
    ap.add_argument("--entity-range", type=int, default=20)
    ap.add_argument("--difficulty", default="hard")
    ap.add_argument("--engine")
    ap.add_argument("--join-gap", type=int, default=8, help="seconds between the bot groups' joins")
    ap.add_argument("--setting", action="append", default=[], metavar="NAME=VALUE", help="a Fleet server setting, e.g. botDropsToInventory=true")
    ap.add_argument("--paste", help="JSON of a building to put into the world first (MineReport.paste)")
    ap.add_argument("--tools", default="efficiency:2,unbreaking:2", help="enchantments of the tools handed out")
    ap.add_argument("--fast", type=int, default=1, help="0: the bots move, dig and place like the normal client")
    ap.add_argument("--detach", action="store_true")
    a = ap.parse_args()
    run = os.path.join(a.out, a.name)
    if os.path.exists(run):
        sys.exit("run %s exists" % run)
    if a.detach:
        args = [sys.executable, os.path.abspath(__file__)] + [x for x in sys.argv[1:] if x != "--detach"]

        def q(x):
            return "'" + x.replace("'", "''") + "'"
        subprocess.run(["powershell", "-NoProfile", "-Command",
                        "Start-Process -WindowStyle Hidden -FilePath %s -WorkingDirectory %s -RedirectStandardOutput %s"
                        " -RedirectStandardError %s -ArgumentList %s" % (
                            q(args[0]), q(REPO), q(run + ".out"), q(run + ".err"),
                            ",".join(q('"%s"' % x if " " in x else x) for x in args[1:]))], check=True)
        print(json.dumps({"run_dir": run}))
        return
    projects = [json.load(open(j, encoding="utf-8")) for j in a.job]
    os.makedirs(run)
    chain = {"args": vars(a), "git": subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=REPO,
                                                    capture_output=True, text=True).stdout.strip(),
             "before": scans(a.world, projects), "jobs": []}

    def save(phase, **kw):
        for name, d in (("chain.json", chain), ("status.json", dict(kw, phase=phase, results=chain["jobs"],
                                                                    updated=time.strftime("%H:%M:%S")))):
            json.dump(d, open(os.path.join(run, name + ".tmp"), "w"), indent=1)
            os.replace(os.path.join(run, name + ".tmp"), os.path.join(run, name))
    save("copying world")
    shutil.copytree(a.world, os.path.join(run, "world"), ignore=lambda d, names: [
        n for n in names if n.startswith(("manhattan-fleet", "manhattan-roads")) or n == "session.lock"])
    java, engine = server_run.find_java(None), server_run.engine_binary(a.engine)
    shutil.copy2(engine, os.path.join(run, "manhattan-engine.exe"))
    exe = os.path.join(run, "manhattan-engine.exe")
    port = server_run.free_port()
    server_run.prepare_server(run, server_run.find_template(), port, os.path.join(run, "none.json"))
    for m in glob.glob(os.path.join(a.extra_mods or "-", "*.jar")):
        shutil.copy(m, os.path.join(run, "mods"))
    props = real_run.PROPERTIES % {
        "port": port, "view": a.view, "sim": a.sim, "bots": a.bots, "start": a.start, "timeout": a.minutes * 60,
        "project": ";".join(real_run.esc(os.path.abspath(j)) for j in a.job), "retries": 3, "drops": "true",
        "entity_range": a.entity_range, "raid": 0, "kit": a.kit, "difficulty": a.difficulty, "keep": "true", "restock": "false"}
    props += "network-compression-threshold=-1\nallow-flight=true\nmanhattan-real-supply=%s\n" % str(a.supply).lower()
    props += "manhattan-real-tools=%s\n" % a.tools
    if a.paste:
        props += "manhattan-real-paste=%s\n" % real_run.esc(os.path.abspath(a.paste))
    open(os.path.join(run, "server.properties"), "w").write(props)
    if a.setting:
        os.makedirs(os.path.join(run, "config"), exist_ok=True)
        json.dump({k: json.loads(v) for k, v in (s.split("=", 1) for s in a.setting)},
                  open(os.path.join(run, "config", "manhattan-fleet.json"), "w"))
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    t0 = time.time()
    sp = subprocess.Popen([java, "-Xms8G", "-Xmx%dM" % a.server_ram_mb] + JVM +
                          ["-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar",
                           "nogui"], cwd=run, env=dict(os.environ, TMP=tmp, TEMP=tmp), stdin=subprocess.PIPE,
                          stdout=open(os.path.join(run, "server-stdout.log"), "w"), stderr=subprocess.STDOUT, text=True)
    names = ["T%03d" % i for i in range(a.bots)]
    groups = [names[i:i + a.per_engine] for i in range(0, a.bots, a.per_engine)]
    eps, restarts, pos, tail, last, phase = {}, 0, 0, "", "", "starting server"
    latest = os.path.join(run, "logs", "latest.log")
    up = False
    end = None
    env = dict(os.environ, MANHATTAN_FAST=str(a.fast), MANHATTAN_WORKER_TIMEOUT_SECS=str((a.minutes * 60 + 1800) * len(a.job)))
    while end is None:
        time.sleep(5)
        if os.path.isfile(latest):
            with open(latest, "rb") as fh:
                fh.seek(pos)
                data = fh.read()
            cut = data.rfind(b"\n") + 1
            pos += cut
            tail = data[:cut].decode("utf-8", "replace")
        else:
            tail = ""
        if not up and "Done (" in tail:
            up = True
            # per-bot costs that grow with the square of the bots, and checks that kick bots of a lagging server
            for rule in ("locator_bar", "player_movement_check"):
                sp.stdin.write("gamerule %s false\n" % rule)
            sp.stdin.flush()
        if up:
            for k, g in enumerate(groups):
                if k in eps and eps[k].poll() is None:
                    continue
                if k in eps:
                    restarts += 1
                    if restarts > 200:
                        end = "engines keep exiting"
                eps[k] = subprocess.Popen([exe, "worker", str(port)] + g, cwd=run, env=env, stderr=subprocess.STDOUT,
                                          stdout=open(os.path.join(run, "engine-%d.log" % k), "a"))
                if phase == "starting server":
                    time.sleep(a.join_gap)  # groups join one after another: 256 at once stalled the server for 50 s
            if phase == "starting server":
                phase = "bots joining"
        for m in re.finditer(r"(REAL_PROGRESS|REAL_MINE|REAL_STORE|REAL_SETTLE|REAL_HOLD|REAL_RESULT|REAL_SUPPLY|workers ready|\] submitted) ?(.*)", tail):
            if m.group(1) == "REAL_PROGRESS":
                last, phase = m.group(2), "running job %d" % (len(chain["jobs"]) + 1)
            elif m.group(1) == "REAL_SUPPLY":
                chain["supply"] = m.group(2)
                continue
            elif m.group(1) == "REAL_RESULT":
                r = dict(re.findall(r"(\w+)=(\S+)", m.group(2)))
                if any(x.get("job") == r.get("job") for x in chain["jobs"]):
                    continue  # the bridge writes each result twice: its own log line and stdout
                chain["jobs"].append(r)
                if len(chain["jobs"]) == len(projects):
                    end = "all jobs ended"
                phase = "settling after job %d" % len(chain["jobs"])
            elif m.group(1) == "REAL_HOLD":
                n = len(chain["jobs"])
                snap = os.path.join(run, "snap-%d" % n)
                time.sleep(5)
                snapshot(os.path.join(run, "world"), snap, projects)
                chain["after_%d" % n] = scans(snap, projects)
                open(os.path.join(run, "continue-%d" % n), "w").close()
            print(time.strftime("%H:%M:%S"), m.group(0)[:400], flush=True)
        save(phase, progress=last, wall_s=round(time.time() - t0), engine_restarts=restarts,
             server_pid=sp.pid)
        if sp.poll() is not None and end is None:
            end = "server exited"
    for e in eps.values():
        if e.poll() is None:
            e.kill()
    if sp.poll() is None:
        try:
            sp.stdin.write("stop\n")
            sp.stdin.flush()
            sp.wait(300)
        except Exception:  # noqa: BLE001
            sp.kill()
    chain.update(end=end, wall_s=round(time.time() - t0), engine_restarts=restarts)
    chain["after_end"] = scans(os.path.join(run, "world"), projects)
    save("finished", end=end, wall_s=chain["wall_s"], engine_restarts=restarts)
    print("finished:", end, flush=True)


if __name__ == "__main__":
    main()

"""Runs suite cases on dedicated servers with Manhattan Engine bots instead of one full game per case.

    python tests/suite/server_run.py --servers 1 --slots 4 --total 8          # smoke: 8 cases, 4 at once
    python tests/suite/server_run.py --servers 8 --slots 32                   # every Engine-runnable case
    python tests/suite/server_run.py --replay tmp/suite/server-runs/<run>     # its failed cases, same slots
    python tests/suite/server_run.py --report tmp/suite/server-runs/<run>     # report again

Each server is a Fabric dedicated server (fabric-api, manhattan-fleet-server, the bench bridge jar with
SlotSuiteBridge) on one world split into --slots slots: the flat world, or for terrain cases one world per seed. Day
and night cases get separate servers (the time is the world's). One Engine process per server runs one worker bot per
slot. tests/suite/server_cases.py shifts each case into its slot; the bridge runs them one after another per slot,
sends each script as Engine suite steps, checks the world and writes suite-results.jsonl. Cases the Engine cannot run
whole are not started: they fail as "unsupported". Results go to <run>/results.jsonl in the format
tests/suite/run.py writes, so report.py works on them.

Needs: fleet-server built (gradlew :fleet-server:assemble), the Engine built (cargo build --release -p
manhattan-engine), and one Deming-provisioned 26.3 Fabric server under %LOCALAPPDATA%/deming/servers (its
libraries and server jar are copied, so nothing is downloaded).

SUITE_MC=26.4.1 in the environment runs any of these scripts on that version instead: with the jars of
`gradlew -Pmc=26.4.1 :fleet-server:assemble` and a server template in tmp/suite/templates/26.4.1, a folder where the
Fabric server launcher (server.jar) ran once, with that version's fabric-api in mods/.
"""
import argparse, glob, hashlib, json, math, os, random, shutil, socket, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import server_cases  # noqa: E402
import report  # noqa: E402

DEMING = os.path.join(os.environ.get("LOCALAPPDATA", ""), "deming")
MC = os.environ.get("SUITE_MC", "26.3")
TEMPLATE = os.path.join(REPO, "tmp", "suite", "templates", MC)
LAUNCHER = (os.path.join(DEMING, "cache", "loaders", "fabric", "fabric-server-mc.26.3-loader.0.20.1-launcher.1.1.2.jar")
            if MC == "26.3" else os.path.join(TEMPLATE, "server.jar"))
JAVA_DEFAULT = os.path.join(os.path.dirname(REPO), "..", "tools", "jdk-25.0.5+8", "bin", "java.exe")

PROPERTIES = """online-mode=false
server-ip=127.0.0.1
server-port=%(port)d
level-type=%(level_type)s
level-seed=%(seed)s
level-name=world
view-distance=%(view)d
simulation-distance=4
spawn-protection=0
max-players=500
enforce-secure-profile=false
pause-when-empty-seconds=0
max-tick-time=-1
difficulty=easy
white-list=false
enforce-whitelist=false
spawn-monsters=false
generate-structures=%(structures)s
sync-chunk-writes=false
manhattan-suite-batch=%(batch)s
"""


def find_java(arg):
    for p in (arg, os.path.join(REPO, "tools", "jdk-25.0.5+8", "bin", "java.exe"),
              r"F:\workflow\Manhattan\tools\jdk-25.0.5+8\bin\java.exe"):
        if p and os.path.isfile(p):
            return p
    j = shutil.which("java")
    if not j:
        sys.exit("no Java 25 found: pass --java")
    return j


def find_template():
    """A Deming-provisioned 26.3 server whose libraries and server jar we can copy; for another SUITE_MC its template."""
    if MC != "26.3":
        if not os.path.isfile(os.path.join(TEMPLATE, "versions", MC, "server-%s.jar" % MC)):
            sys.exit("no %s server in %s (see the head of server_run.py)" % (MC, TEMPLATE))
        return TEMPLATE
    best = None
    for d in glob.glob(os.path.join(DEMING, "servers", "*")):
        if os.path.isfile(os.path.join(d, "versions", "26.3", "server-26.3.jar")) and os.path.isdir(os.path.join(d, "libraries")):
            if best is None or os.path.getmtime(d) > os.path.getmtime(best):
                best = d
    if not best:
        sys.exit("no provisioned 26.3 server under %s: run one Deming server job first" % DEMING)
    return best


GIVEN_PORTS = set()


def free_port():
    """A port outside the range the system gives to outgoing connections: the server opens it only seconds later, and
    one from that range was taken by another program meanwhile (a server of a job check run never started)."""
    for _ in range(1000):
        port = random.randrange(30000, 48000)
        if port in GIVEN_PORTS:
            continue
        try:
            with socket.socket() as s:
                s.bind(("", port))
        except OSError:
            continue
        GIVEN_PORTS.add(port)
        return port
    raise RuntimeError("no free port between 30000 and 48000")


def engine_binary(path=None):
    """--engine, else the newest release/debug build (a running suite locks its exe: build into another
    --target-dir and pass that one)."""
    if path:
        return path
    for kind in ("release", "debug"):
        p = os.path.join(REPO, "rust", "target", kind, "manhattan-engine.exe")
        if os.path.isfile(p):
            return p
    sys.exit("build the Engine first: cargo build --release --manifest-path rust/Cargo.toml -p manhattan-engine")


# where the server jars come from (a long run keeps its own copy, so the next build can start beside it)
LIBS = os.path.join(REPO, "fleet-server", "build", *([] if MC == "26.3" else ["mc" + MC]), "libs")


def link(src, dst):
    """A jar becomes a second name of the shared copy, anything else a copy of its own."""
    if src.endswith(".jar"):
        try:
            return os.link(src, dst)
        except OSError:  # another drive, or one without hard links
            pass
    shutil.copy2(src, dst)


def shared_files(template):
    """This checkout's one copy of the server's own files. (Each server had 145 MB of its own, and the runs that were kept
    filled the disk with 1.2 TB of them.)"""
    key = "%s-%d" % (os.path.basename(template), os.path.getmtime(template))
    kept = os.path.join(REPO, "tmp", "suite", "server-files", key)
    if not os.path.isdir(kept):
        part = "%s.%d.%d.part" % (kept, os.getpid(), threading.get_ident())
        for sub in SERVER_FILES:
            if os.path.isdir(os.path.join(template, sub)):
                shutil.copytree(os.path.join(template, sub), os.path.join(part, sub))
        try:
            os.rename(part, kept)
        except OSError:  # another run was first
            shutil.rmtree(part, ignore_errors=True)
            if not os.path.isdir(kept):
                raise
    return kept


SERVER_FILES = ("libraries", "versions", os.path.join(".fabric", "server"))


def prepare_server(sdir, template, port, batch_path, seed=None, libs=None):
    os.makedirs(os.path.join(sdir, "mods"), exist_ok=True)
    kept = shared_files(template)
    for sub in SERVER_FILES:
        if os.path.isdir(os.path.join(kept, sub)) and not os.path.isdir(os.path.join(sdir, sub)):
            shutil.copytree(os.path.join(kept, sub), os.path.join(sdir, sub), copy_function=link)
    for m in glob.glob(os.path.join(template, "mods", "fabric-api-*.jar")):
        shutil.copy(m, os.path.join(sdir, "mods"))
    libs = libs or LIBS
    for name in ("manhattan-fleet-server-*.jar", "manhattan-fleet-benchbridge-*.jar"):
        jars = [j for j in glob.glob(os.path.join(libs, name)) if not j.endswith("-sources.jar")]
        if not jars:
            sys.exit("no %s in %s: build fleet-server first" % (name, libs))
        shutil.copy(max(jars, key=os.path.getmtime), os.path.join(sdir, "mods"))
    shutil.copy(LAUNCHER, os.path.join(sdir, "server.jar"))
    open(os.path.join(sdir, "eula.txt"), "w").write("eula=true\n")
    open(os.path.join(sdir, "server.properties"), "w").write(
        PROPERTIES % {"port": port, "batch": batch_path.replace("\\", "/").replace(":", "\\:"),
                      "level_type": "minecraft\\:normal" if seed is not None else "minecraft\\:flat",
                      "seed": "" if seed is None else seed, "view": 6 if seed is not None else 4,
                      "structures": "true" if seed is not None else "false"})


def terrain_cache(batch):
    """Where the generated world of a terrain batch is kept: the seed and the spots its cases look for ground at.
    A replay of some of a run's cases uses that run's world."""
    if batch.get("terrain"):
        return batch["terrain"]
    spots = sorted(e for s in batch["slots"] for c in s["cases"] for e in c["setup"] if e.startswith("suite:surface "))
    key = hashlib.sha256(json.dumps([batch["seed"], spots, PROPERTIES] + ([] if MC == "26.3" else [MC])).encode()).hexdigest()[:16]
    return os.path.join(REPO, "tmp", "suite", "terrain", key)


def generate_terrain(batches, java, template, tmp, at_once=4):
    """Generates the terrain worlds that are not kept yet, before any bot plays. Generated beside running cases they
    took the whole CPU and the other servers fell 38 s behind. A kept world is the untouched one: no bot was in it."""
    todo = [(b, terrain_cache(b)) for b in batches if b["seed"] is not None]
    todo, running = [(b, c) for b, c in todo if not os.path.isdir(c)], []
    while todo or running:
        while todo and len(running) < at_once:
            b, cache = todo.pop(0)
            d = "%s.%d.part" % (cache, os.getpid())  # (two runs may generate the same world at once)
            shutil.rmtree(d, ignore_errors=True)
            os.makedirs(d)
            json.dump(b, open(os.path.join(d, "batch.json"), "w"))
            prepare_server(d, template, free_port(), os.path.join(d, "batch.json"), b["seed"])
            p = subprocess.Popen([java, "-Xmx3G", "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"],
                                 cwd=d, env=dict(os.environ, TMP=tmp, TEMP=tmp), stdin=subprocess.PIPE, text=True,
                                 stdout=open(os.path.join(d, "server-stdout.log"), "w"), stderr=subprocess.STDOUT)
            running.append([p, d, cache, b["seed"], time.time(), False])
        for r in list(running):
            p, d, cache, seed, t0, told = r
            log = os.path.join(d, "logs", "latest.log")
            if not told and os.path.isfile(log) and "[Suite] world set up" in open(log, encoding="utf-8", errors="replace").read():
                p.stdin.write("stop\n")
                p.stdin.flush()
                r[5] = told = True
            if p.poll() is not None or time.time() - t0 > 900:
                running.remove(r)
                if p.poll() != 0 or not told:
                    p.kill()
                    sys.exit("terrain world of seed %s was not generated, see %s" % (seed, d))
                new = d[:-5] + ".new"
                os.makedirs(new)
                shutil.move(os.path.join(d, "world"), os.path.join(new, "world"))
                try:
                    os.rename(new, cache)
                except OSError:
                    if not os.path.isdir(cache):
                        raise
                    shutil.rmtree(new, ignore_errors=True)  # another run was first
                shutil.rmtree(d, ignore_errors=True)
                print("terrain of seed %s generated in %.0f s" % (seed, time.time() - t0), flush=True)
        time.sleep(1)


def plan(cases, servers, slots):
    """Server batches. Cases share a server when they share its world: the flat world or one terrain seed, and the
    time of day. Flat groups get servers in proportion to their size (at least one each), every terrain group one
    server (its slots are TERRAIN_SLOT apart). Within a server cases go round-robin over the slots, longest first."""
    groups = {}
    for c in cases:
        groups.setdefault((c.get("world_seed"), server_cases.is_night(c)), []).append(c)
    flat = {k: v for k, v in groups.items() if k[0] is None}
    terrain = {k: v for k, v in groups.items() if k[0] is not None}
    # terrain servers start first; the flat ones follow and get the whole --servers between them (with as many
    # terrain seeds as servers the flat cases went to 3 servers and 64 of the 256 bots ran for most of the run)
    n_flat_total = max(len(flat), servers)
    n_flat = sum(len(v) for v in flat.values())
    batches = []
    for key, group in sorted(groups.items(), key=lambda kv: str(kv[0])):
        n = 1 if key[0] is not None else max(1, math.ceil(n_flat_total * len(group) / n_flat))
        n = min(n, len(group))
        per = [[] for _ in range(n)]
        for k, c in enumerate(sorted(group, key=lambda c: -c["limit_s"])):
            per[k % n].append(c)
        for chunk in per:
            batches.append((key, chunk))
    out = []
    for si, ((seed, is_night), chunk) in enumerate(batches):
        k = min(slots, len(chunk))
        bots = ["S%02dB%02d" % (si, b) for b in range(k)]
        slot_cases = [[] for _ in range(k)]
        for j, c in enumerate(chunk):
            slot_cases[j % k].append(server_cases.server_case(c, j % k, bots[j % k]))
        out.append({"night": is_night, "seed": seed, "slots": [{"bot": bots[b], "cases": slot_cases[b]} for b in range(k)]})
    return out


def replay_plan(run_dir, ids):
    """Batches with only the cases `ids`, each in the slot an earlier run gave it: a terrain case's ground is its
    slot's, so in another slot it is another case."""
    out = []
    for f in sorted(glob.glob(os.path.join(run_dir, "servers", "*", "batch.json"))):
        b = json.load(open(f, encoding="utf-8"))
        if b["seed"] is not None:
            b["terrain"] = terrain_cache(b)
        b["slots"] = [dict(s, cases=[c for c in s["cases"] if c["id"] in ids]) for s in b["slots"]]
        b["slots"] = [s for s in b["slots"] if s["cases"]]
        if b["slots"]:
            out.append(b)
    return out


def failed_ids(run_dir):
    return {r["id"] for r in (json.loads(l) for l in open(os.path.join(run_dir, "results.jsonl"), encoding="utf-8"))
            if not r["pass"]}


def run(a):
    cases = []
    for p in sorted(glob.glob(os.path.join(a.cases, "*.json"))):
        c = json.load(open(p, encoding="utf-8"))
        c["_path"] = os.path.abspath(p)
        cases.append(c)
    if a.family:
        cases = [c for c in cases if c["family"] in a.family.split(",")]
    if a.only:
        cases = [c for c in cases if any(o in c["id"] for o in a.only.split(","))]
    unsupported = {c["id"]: server_cases.classify(c) for c in cases if server_cases.classify(c) is not None}
    runnable = [c for c in cases if c["id"] not in unsupported]
    if a.rerun_infra:
        # the cases an earlier run could not judge (bot offline, server never reached them)
        prev = [json.loads(l) for l in open(os.path.join(a.rerun_infra, "results.jsonl"), encoding="utf-8")]
        again = {r["id"] for r in prev if report.is_infra(r) or "never reached" in r["reason"]}
        runnable = [c for c in runnable if c["id"] in again]
        unsupported = {}
    if a.replay:
        again = {c["id"] for c in runnable} if a.only or a.family else failed_ids(a.replay)
        runnable = [c for c in runnable if c["id"] in again]
        unsupported = {}
    if a.total:
        # spread over families: every n-th case
        step = max(1, len(runnable) // a.total)
        runnable = runnable[::step][:a.total]
    if a.total:
        keep = {c["id"] for c in runnable}
        unsupported = {k: v for k, v in unsupported.items() if k in keep}
    if not runnable and not unsupported:
        sys.exit("no cases")
    run_dir = os.path.join(REPO, "tmp", "suite", "server-runs", a.run or time.strftime("%Y%m%d-%H%M%S"))
    os.makedirs(run_dir, exist_ok=True)
    by_id = {c["id"]: c for c in runnable}
    all_by_id = dict(by_id, **{c["id"]: c for c in cases if c["id"] in unsupported})
    batches = replay_plan(a.replay, set(by_id)) if a.replay else plan(runnable, a.servers, a.slots)
    java, template, engine = find_java(a.java), find_template(), engine_binary(a.engine)
    # run a copy: a running Engine locks its exe, which would stop the next cargo build
    os.makedirs(run_dir, exist_ok=True)
    shutil.copy2(engine, os.path.join(run_dir, "manhattan-engine.exe"))
    engine = os.path.join(run_dir, "manhattan-engine.exe")
    meta = {"started": time.strftime("%Y-%m-%d %H:%M:%S"), "cases": len(runnable) + len(unsupported),
            "unsupported": len(unsupported), "servers": len(batches),
            "slots": a.slots, "engine": engine, "mode": "server/engine",
            "git": subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=REPO, capture_output=True, text=True).stdout.strip()}
    json.dump(meta, open(os.path.join(run_dir, "meta.json"), "w"), indent=1)
    print("%d cases on %d server(s), up to %d slots each (%d more unsupported, not run) -> %s"
          % (len(runnable), len(batches), a.slots, len(unsupported), run_dir), flush=True)

    procs = []
    for si, b in enumerate(batches):
        sdir = os.path.join(run_dir, "servers", "s%02d" % si)
        os.makedirs(sdir, exist_ok=True)
        batch_path = os.path.join(sdir, "batch.json")
        json.dump(b, open(batch_path, "w"), indent=0)
        procs.append({"dir": sdir, "batch": b, "batch_path": os.path.abspath(batch_path), "server": None,
                      "engine": None, "bots": [s["bot"] for s in b["slots"]],
                      "n": sum(len(s["cases"]) for s in b["slots"]), "done": False, "t0": 0, "restarts": 0})
    # the JDK's loopback pipe fails under long temp paths (the session temp dir is one): keep it short
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)

    generate_terrain(batches, java, template, tmp)

    def start_server(p):
        b = p["batch"]
        if b["seed"] is not None and not os.path.isdir(os.path.join(p["dir"], "world")):
            shutil.copytree(os.path.join(terrain_cache(b), "world"), os.path.join(p["dir"], "world"))
        p["port"] = free_port()
        prepare_server(p["dir"], template, p["port"], p["batch_path"], b["seed"])
        log = open(os.path.join(p["dir"], "server-stdout.log"), "w")
        senv = dict(os.environ, TMP=tmp, TEMP=tmp)
        # a flat server with 32 bots uses ~1.4 GB; Windows counts every -Xmx against the commit limit
        ram = a.server_ram_mb or (3072 if b["seed"] is not None else 2048)
        p["server"] = subprocess.Popen([java, "-Xmx%dM" % ram, "-Djdk.net.unixdomain.tmpdir=" + tmp,
                                        "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"], cwd=p["dir"],
                                       env=senv, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT,
                                       text=True, creationflags=getattr(subprocess, "BELOW_NORMAL_PRIORITY_CLASS", 0))
        p["t0"] = time.time()
        print("server %s: port %d, %d slots, %d cases%s" % (os.path.basename(p["dir"]), p["port"], len(b["slots"]),
              p["n"], "" if b["seed"] is None else ", seed %s" % b["seed"]), flush=True)

    def stop(p):
        if p["engine"] and p["engine"].poll() is None:
            p["engine"].kill()
        if p["server"] and p["server"].poll() is None:
            try:
                p["server"].stdin.write("stop\n")
                p["server"].stdin.flush()
                p["server"].wait(60)
            except Exception:
                p["server"].kill()

    parallel = a.parallel or len(procs)
    # terrain servers first: they are few, slow to set up and each needs its own world
    order = sorted(procs, key=lambda p: p["batch"]["seed"] is None)
    deadline = time.time() + a.timeout_min * 60
    while time.time() < deadline:
        running = [p for p in procs if p["server"] is not None and not p["done"]]
        for p in order:
            if len(running) >= parallel:
                break
            if p["server"] is None and not p["done"]:
                if a.max_bots and running and sum(len(r["bots"]) for r in running) + len(p["bots"]) > a.max_bots:
                    continue
                start_server(p)
                running.append(p)
        for p in running:
            log = os.path.join(p["dir"], "logs", "latest.log")
            text = open(log, encoding="utf-8", errors="replace").read() if os.path.isfile(log) else ""
            dead = p["engine"] is not None and p["engine"].poll() is not None and "SUITE_BATCH_DONE" not in text
            if dead and p["restarts"] < 5:
                # the Engine exited (or was killed) with cases left: start it again, the bridge waits for its bots
                p["restarts"] += 1
                print("server %s: Engine exited (code %s), restart %d" % (os.path.basename(p["dir"]), p["engine"].returncode, p["restarts"]), flush=True)
                p["engine"] = None
            if p["engine"] is None and "[Suite] world set up" in text:
                env = dict(os.environ, MANHATTAN_WORKER_TIMEOUT_SECS=str(a.timeout_min * 60 + 600))
                elog = open(os.path.join(p["dir"], "engine.log"), "a")
                p["engine"] = subprocess.Popen([engine, "worker", str(p["port"])] + p["bots"], cwd=p["dir"], env=env,
                                               stdout=elog, stderr=subprocess.STDOUT)
                print("server %s up after %.0f s, Engine started with %d bots" % (os.path.basename(p["dir"]), time.time() - p["t0"], len(p["bots"])), flush=True)
            if "SUITE_BATCH_DONE" in text or p["server"].poll() is not None:
                p["done"] = True
                # free its memory at once: the next batch may need it
                stop(p)
                print("server %s finished (%s) after %.0f s" % (os.path.basename(p["dir"]), "batch done" if "SUITE_BATCH_DONE" in text else "server exited", time.time() - p["t0"]), flush=True)
        n = sum(_count(p) for p in procs)
        busy = sum(1 for p in procs if p["server"] is not None and not p["done"])
        waiting = sum(1 for p in procs if p["server"] is None)
        print("%s  %d/%d cases done, %d server(s) running, %d waiting" % (time.strftime("%H:%M:%S"), n, len(runnable), busy, waiting), flush=True)
        if busy == 0 and waiting == 0:
            break
        time.sleep(a.poll_s)
    for p in procs:
        stop(p)
    collect(run_dir, all_by_id, unsupported)
    meta["finished"] = time.strftime("%Y-%m-%d %H:%M:%S")
    json.dump(meta, open(os.path.join(run_dir, "meta.json"), "w"), indent=1)
    print("report: %s" % report.write(run_dir), flush=True)


def _count(p):
    f = os.path.join(p["dir"], "suite-results.jsonl")
    return sum(1 for _ in open(f, encoding="utf-8")) if os.path.isfile(f) else 0


def collect(run_dir, by_id, unsupported=None):
    """Every server's suite-results.jsonl, in run.py's results.jsonl format; unsupported cases fail with their reason,
    cases with no result count as infra."""
    seen = set()
    unsupported = unsupported or {}
    with open(os.path.join(run_dir, "results.jsonl"), "w", encoding="utf-8") as out:
        for cid, why in sorted(unsupported.items()):
            c = by_id[cid]
            seen.add(cid)
            out.write(json.dumps({"id": cid, "pass": False, "script_pass": False, "checks": "none", "elapsed_ms": -1,
                                  "blocks_moved": -1, "stuck_count": None, "interrupts_handled": None, "deaths": 0,
                                  "reason": why, "problems": [], "family": c["family"], "area": c["area"],
                                  "params": c["params"], "seed": c["seed"], "attempt": 1, "game_dir": "",
                                  "case_file": c["_path"], "est_s": c["est_s"], "limit_s": c["limit_s"]}) + "\n")
        for f in sorted(glob.glob(os.path.join(run_dir, "servers", "*", "suite-results.jsonl"))):
            for line in open(f, encoding="utf-8"):
                r = json.loads(line)
                c = by_id.get(r["id"])
                if not c or r["id"] in seen:
                    continue
                seen.add(r["id"])
                r.update({"blocks_moved": r.get("blocks_moved", -1), "stuck_count": None, "interrupts_handled": None, "problems": [],
                          "family": c["family"], "area": c["area"], "params": c["params"], "seed": c["seed"],
                          "attempt": 1, "game_dir": os.path.dirname(f), "case_file": c["_path"], "est_s": c["est_s"],
                          "limit_s": c["limit_s"]})
                out.write(json.dumps(r) + "\n")
        for cid, c in by_id.items():
            if cid not in seen:
                out.write(json.dumps({"id": cid, "pass": False, "script_pass": False, "checks": "none", "elapsed_ms": -1,
                                      "blocks_moved": -1, "stuck_count": None, "interrupts_handled": None, "deaths": -1,
                                      "reason": "no SUITE_RESULT (server never reached the case)", "problems": [],
                                      "family": c["family"], "area": c["area"], "params": c["params"], "seed": c["seed"],
                                      "attempt": 1, "game_dir": "", "case_file": c["_path"], "est_s": c["est_s"],
                                      "limit_s": c["limit_s"]}) + "\n")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", default=os.path.join(REPO, "tmp", "suite", "cases"))
    ap.add_argument("--servers", type=int, default=1)
    ap.add_argument("--slots", type=int, default=32, help="bots (cases at once) per server")
    ap.add_argument("--parallel", type=int, help="servers running at once (default all); the rest wait their turn")
    ap.add_argument("--max-bots", type=int, help="bots at once over all servers: a server waits until its bots fit")
    ap.add_argument("--server-ram-mb", type=int, help="heap per server (default 2048, 3072 for terrain worlds)")
    ap.add_argument("--total", type=int, help="only this many cases, spread over the families")
    ap.add_argument("--family", help="only these families (comma separated)")
    ap.add_argument("--only", help="only cases whose id contains one of these (comma separated)")
    ap.add_argument("--rerun-infra", metavar="RUN_DIR", help="only the cases that run could not judge")
    ap.add_argument("--replay", metavar="RUN_DIR",
                    help="rerun that run's failed cases (or the --only / --family ones) in the slots it gave them")
    ap.add_argument("--timeout-min", type=int, default=240)
    ap.add_argument("--poll-s", type=int, default=15)
    ap.add_argument("--java")
    ap.add_argument("--engine", help="Engine exe (default rust/target/release)")
    ap.add_argument("--run")
    ap.add_argument("--report")
    a = ap.parse_args()
    if a.report:
        print(report.write(a.report))
        return
    run(a)


if __name__ == "__main__":
    main()

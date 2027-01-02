"""Dry run of a real job: a whole copy of the server's world, a local Fabric server with the real-job bridge and the
real server's mods, and Rust Engine bots that start with nothing, before the job runs on the real server.

    python tests/suite/dryrun.py --world F:/backups/world.zip --job F:/jobs/trench.mproj --bots 16 \
        --start "3460.5 69 1055.5" [--mods F:/server/mods] [--minutes 120] [--detach]

Writes F:/workflow/dryruns/<job id>/<run>/:
  preflight.json   tasks by kind (simulated or not), the world's difficulty and game rules, mods used/skipped,
                   the census of what each task has to do (tests/suite/job_census.py)
  status.json      phase, last progress line, result; rewritten every 15 s while the run goes
  summary.json     the run's result (as tests/suite/real_run.py)
  real-audit.jsonl the bridge's chest, bot-item and stall lines
  real-progress.jsonl, logs/latest.log, engine.log, world/
  census-end.json  the census again on the world after the run (what is really left)
The /manhattan-dryrun skill reads these and writes report.md and setup.xlsx.

--detach starts the same command in a hidden process of its own (PowerShell Start-Process) that outlives the
Claude session, prints the run directory and returns at once.
"""
import argparse
import base64
import datetime
import glob
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import as_server  # noqa: E402
import job_census  # noqa: E402
import mca  # noqa: E402
import real_run  # noqa: E402

MC_VERSION = "26.3"
# mods the run brings itself (the build under test): a copy from the real server is skipped
OWN_MODS = ("fabric-api", "fabricloader", "manhattan-fleet-server", "manhattan-fleet-benchbridge")


def unpack_world(src, cache_root):
    """The world folder (the one holding level.dat) for a zip or a folder; a zip is unpacked once into the cache."""
    if os.path.isdir(src):
        root = src
    else:
        st = os.stat(src)
        key = hashlib.sha1(("%s|%d|%d" % (os.path.abspath(src), st.st_size, int(st.st_mtime))).encode()).hexdigest()[:12]
        root = os.path.join(cache_root, key)
        if not os.path.isfile(os.path.join(root, ".unpacked")):
            if os.path.isdir(root):
                shutil.rmtree(root)
            os.makedirs(root)
            print("unpacking %s -> %s" % (src, root), flush=True)
            with zipfile.ZipFile(src) as z:
                for m in z.infolist():
                    # no paths out of the cache folder
                    target = os.path.abspath(os.path.join(root, m.filename))
                    if not target.startswith(os.path.abspath(root) + os.sep) and target != os.path.abspath(root):
                        continue
                    z.extract(m, root)
            open(os.path.join(root, ".unpacked"), "w").write(src)
    found = []
    for dirpath, _, files in os.walk(root):
        if "level.dat" in files:
            found.append(dirpath)
    if not found:
        sys.exit("no level.dat in %s" % src)
    # the overworld save: the shallowest level.dat (a Bukkit server zip also has world_nether/ and world_the_end/)
    found.sort(key=lambda d: (d.count(os.sep), not os.path.basename(d) == "world"))
    return found[0]


def check_mods(folder):
    """(jars to use, notes): Fabric mods for this Minecraft version; plugins, client mods, other versions and the
    mods the run brings itself are skipped with a reason."""
    use, notes = [], []
    if not folder:
        return use, notes
    for jar in sorted(glob.glob(os.path.join(folder, "*.jar"))):
        name = os.path.basename(jar)
        try:
            with zipfile.ZipFile(jar) as z:
                names = set(z.namelist())
                if "fabric.mod.json" not in names:
                    kind = "Bukkit/Paper plugin" if ("plugin.yml" in names or "paper-plugin.yml" in names) else \
                        "Forge/NeoForge mod" if ("META-INF/mods.toml" in names or "META-INF/neoforge.mods.toml" in names) \
                        else "not a Fabric mod"
                    notes.append({"jar": name, "used": False, "reason": kind + ": cannot load on the Fabric test server"})
                    continue
                meta = json.loads(z.read("fabric.mod.json").decode("utf-8", "replace"), strict=False)
        except Exception as e:  # noqa: BLE001
            notes.append({"jar": name, "used": False, "reason": "unreadable: %s" % e})
            continue
        mid = meta.get("id", "?")
        if mid in OWN_MODS or mid.startswith("fabric-"):
            notes.append({"jar": name, "id": mid, "used": False, "reason": "the run brings its own build of this mod"})
            continue
        if meta.get("environment") == "client":
            notes.append({"jar": name, "id": mid, "used": False, "reason": "client-only mod"})
            continue
        dep = (meta.get("depends") or {}).get("minecraft")
        deps = dep if isinstance(dep, list) else [dep] if dep else []
        ok = not deps or any(d in ("*", "") or MC_VERSION in d or d.startswith((">=", ">", "~26", "^26"))
                             for d in deps)
        if not ok:
            notes.append({"jar": name, "id": mid, "used": False,
                          "reason": "made for Minecraft %s, the test server is %s" % (", ".join(deps), MC_VERSION)})
            continue
        use.append(jar)
        notes.append({"jar": name, "id": mid, "used": True, "minecraft": deps})
    return use, notes


def embed_files(project):
    """Schematics a project names by path only are packed into it, as the client's Submit does."""
    files = project.setdefault("embeddedSchematicFiles", {}) if project.get("embeddedSchematics") else {}
    changed = False
    for s in project.get("embeddedSchematics") or []:
        path = s.get("filePath")
        if s.get("dataBase64") or s.get("fileHash") in files or not path or not os.path.isfile(path):
            continue
        data = open(path, "rb").read()
        s["fileHash"] = hashlib.sha256(data).hexdigest()[:12]
        files[s["fileHash"]] = base64.b64encode(data).decode()
        changed = True
    return changed


def slug(s):
    return "".join(c if c.isalnum() or c in "-_." else "_" for c in s)[:80]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--world", required=True, help="the server's world: a .zip or a folder")
    ap.add_argument("--job", required=True, help="the .mproj to run (a script or K sheet is compiled to one first)")
    ap.add_argument("--bots", type=int, required=True)
    ap.add_argument("--start", required=True, help='where the bots spawn: "x y z"')
    ap.add_argument("--mods", help="the real server's mods folder")
    ap.add_argument("--minutes", type=int, default=120, help="cap: the run ends after this long if not done")
    ap.add_argument("--kit", default="none", choices=["none", "bare", "full"])
    ap.add_argument("--out", default=r"F:\workflow\dryruns")
    ap.add_argument("--name", help="run name (default: <date>-b<bots>)")
    ap.add_argument("--script-map", help="script-map.json from the compile step, copied into the run")
    ap.add_argument("--engine", help="Engine exe (default: the newest release build)")
    ap.add_argument("--java")
    ap.add_argument("--server-ram-mb", type=int, default=8192)
    ap.add_argument("--view", type=int, default=8)
    ap.add_argument("--sim", type=int, default=6)
    ap.add_argument("--entity-range", type=int, default=100)
    ap.add_argument("--restock", action="store_true", help="add wanted items to the chests when they nearly run out (counted)")
    ap.add_argument("--beds", action="store_true", help="place the beds the project names where the world has none")
    ap.add_argument("--as-server", metavar="WORLD", help="a backup of the server's world that holds the job in its Fleet save: the "
                    "project and the section names exactly as the server had them, and the bots as they stood there (place, things, bed)")
    ap.add_argument("--keys", help="JSON list of section names to submit instead of the bridge's own plan")
    ap.add_argument("--libs", help="folder with the Fleet server and bridge jars (default: this checkout's build)")
    ap.add_argument("--detach", action="store_true", help="run in a process of its own and return at once")
    a = ap.parse_args()

    project = json.load(open(a.job, encoding="utf-8"))
    job_id = slug(project.get("id") or os.path.splitext(os.path.basename(a.job))[0])
    name = a.name or "%s-b%d" % (datetime.datetime.now().strftime("%Y%m%d-%H%M"), a.bots)
    run_dir = os.path.join(a.out, job_id, name)
    if os.path.exists(run_dir):
        sys.exit("run %s exists: pick another --name" % run_dir)

    if a.detach:
        os.makedirs(os.path.join(a.out, job_id), exist_ok=True)
        args = [sys.executable, os.path.abspath(__file__)] + [x for x in sys.argv[1:] if x != "--detach"]
        if not a.name:
            args += ["--name", name]
        out = os.path.join(a.out, job_id, name + ".out")
        err = os.path.join(a.out, job_id, name + ".err")

        def q(s):
            return "'" + s.replace("'", "''") + "'"
        ps = "Start-Process -WindowStyle Hidden -FilePath %s -WorkingDirectory %s -RedirectStandardOutput %s " \
             "-RedirectStandardError %s -ArgumentList %s" % (
                 q(args[0]), q(REPO), q(out), q(err), ",".join(q('"%s"' % x if " " in x else x) for x in args[1:]))
        subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True)
        print(json.dumps({"run_dir": run_dir, "stdout": out, "stderr": err}))
        return

    world = unpack_world(a.world, os.path.join(a.out, "_worlds"))
    os.makedirs(run_dir)
    status_path = os.path.join(run_dir, "status.json")

    def status(d):
        d = dict(d, updated=time.strftime("%Y-%m-%d %H:%M:%S"), run_dir=run_dir)
        tmp = status_path + ".tmp"
        with open(tmp, "w") as f:
            json.dump(d, f, indent=1)
        for _ in range(20):
            try:
                os.replace(tmp, status_path)
                return
            except PermissionError:  # Windows: somebody is reading status.json right now
                time.sleep(0.25)
        print("status.json is locked, this update is skipped", flush=True)

    status({"phase": "preflight"})
    level = mca.read_level(world)
    rules = mca.read_gamerules(world)
    ds = level.get("difficulty_settings") or {}
    difficulty = ds.get("difficulty") or {0: "peaceful", 1: "easy", 2: "normal", 3: "hard"}.get(level.get("Difficulty"), "normal")

    def rule(key, default):
        v = rules.get("minecraft:" + key, rules.get(key, default))
        return str(v).lower() in ("1", "true")
    keep_inventory = rule("keep_inventory", rule("keepInventory", False))
    drops = rule("block_drops", rule("doTileDrops", True))
    mods, mod_notes = check_mods(a.mods)
    job = a.job
    keys = a.keys
    if a.as_server:
        real = as_server.job(a.as_server, project["id"])
        if real is None:
            sys.exit("no job of project %s in the Fleet save of %s" % (project["id"], a.as_server))
        a.start, a.kit = "spawn", "own"
        if not keys:
            project, names = real
            job = os.path.join(run_dir, "job.mproj")
            json.dump(project, open(job, "w", encoding="utf-8"), indent=1)
            keys = os.path.join(run_dir, "keys.json")
            json.dump(names, open(keys, "w"))
    if embed_files(project):
        job = os.path.join(run_dir, "job.mproj")
        json.dump(project, open(job, "w", encoding="utf-8"), indent=1)
    print("census of the job on the world ...", flush=True)
    census = job_census.census(world, project)
    # why a task does not run (its kind, no area, a schematic the project does not carry), as the bridge decides it
    why = {e["task"]: e.get("why") for e in census}
    tasks = []
    for t in project.get("tasks", []):
        tasks.append({"task": t.get("id"), "label": t.get("label", ""), "kind": (t.get("kind") or "").upper(),
                      "area": t.get("areaName"), "enabled": t.get("enabled", True),
                      "simulated": t.get("enabled", True) and not why.get(t.get("id", "?")), "why": why.get(t.get("id", "?"))})
    preflight = {
        "job": os.path.abspath(a.job), "job_id": job_id, "job_name": project.get("name"), "world": a.world,
        "world_folder": world, "world_version": (level.get("Version") or {}).get("Name"),
        "level_name": level.get("LevelName"), "difficulty": difficulty, "keep_inventory": keep_inventory,
        "block_drops": drops, "game_rules": rules, "bots": a.bots, "start": a.start, "kit": a.kit,
        "minutes": a.minutes, "mods_folder": a.mods, "mods": mod_notes, "tasks": tasks,
        "survival": project.get("survival"), "census": census,
        "simulated_tasks": sum(1 for t in tasks if t["enabled"] and t["simulated"]),
        "not_simulated_tasks": [t for t in tasks if t["enabled"] and not t["simulated"]],
    }
    json.dump(preflight, open(os.path.join(run_dir, "preflight.json"), "w"), indent=1)
    if job == a.job:
        shutil.copy(a.job, os.path.join(run_dir, "job.mproj"))
    if a.script_map:
        shutil.copy(a.script_map, os.path.join(run_dir, "script-map.json"))
    if preflight["world_version"] and preflight["world_version"] != MC_VERSION:
        print("warning: world saved by %s, the test server is %s" % (preflight["world_version"], MC_VERSION))
    if not preflight["simulated_tasks"]:
        status({"phase": "finished", "result": None, "end_reason": "nothing to simulate"})
        json.dump({"result": None, "end_reason": "nothing to simulate"}, open(os.path.join(run_dir, "summary.json"), "w"))
        print("no enabled task can run (kinds that do: %s): preflight only" % ", ".join(job_census.SIMULATED))
        return

    real_run.run_job(run_dir, world, job, a.bots, a.start, a.minutes, engine=a.engine, java=a.java, drops=drops,
                     kit=a.kit, entity_range=a.entity_range, view=a.view, sim=a.sim, server_ram_mb=a.server_ram_mb,
                     difficulty=difficulty, keep_inventory=keep_inventory, extra_mods=mods, status=status, clean=False, restock=a.restock, beds=a.beds,
                     keys=keys, players=a.as_server, libs=a.libs)
    status({"phase": "census after the run"})
    try:
        json.dump(job_census.census(os.path.join(run_dir, "world"), project, world),
                  open(os.path.join(run_dir, "census-end.json"), "w"), indent=1)
    except Exception as e:  # noqa: BLE001
        print("census after the run failed: %s" % e)
    s = json.load(open(os.path.join(run_dir, "summary.json")))
    status({"phase": "finished", "result": s.get("result"), "end_reason": s.get("end_reason"),
                     "wall_s": s.get("wall_s")})


if __name__ == "__main__":
    main()

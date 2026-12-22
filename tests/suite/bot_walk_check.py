"""16 launcher bots without Minecraft accounts start with nothing at world spawn, walk to the base, equip themselves
from its chests and do a small real job. One bot is killed on the way and has to come back.

  python tests/suite/bot_walk_check.py <mub.exe> --world <world folder> --job <x.mproj> [--bots 16] [--minutes 60]

The world is only read: the regions around spawn, base and job are copied. Everything goes to tmp/botlogin/<time>-walk/;
walk.json there is rewritten as the run goes on.
"""
import argparse, json, os, re, shutil, sys, time

import bot_login_check as blc
from bot_login_check import check
from bot_login_launcher_check import Launcher
import server_run as sr


def copy_world(src, dst, box):
    """The save without other dimensions and far regions; box = x1, z1, x2, z2 in blocks."""
    over = os.path.join("dimensions", "minecraft", "overworld")
    for d, _, files in os.walk(src):
        rel = os.path.relpath(d, src)
        if rel.startswith(("dimensions", "players")) and not over.startswith(rel) and not rel.startswith(over):
            continue
        for f in files:
            m = re.match(r"r\.(-?\d+)\.(-?\d+)\.mca$", f)
            if m:
                x, z = int(m[1]) * 512, int(m[2]) * 512
                if x > box[2] or x + 511 < box[0] or z > box[3] or z + 511 < box[1]:
                    continue
            elif f.startswith(("manhattan-fleet", "manhattan-roads", "session.lock")) or os.path.getsize(os.path.join(d, f)) > 50e6:
                continue
            os.makedirs(os.path.join(dst, rel), exist_ok=True)
            shutil.copy2(os.path.join(d, f), os.path.join(dst, rel, f))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mub")
    ap.add_argument("--world", required=True)
    ap.add_argument("--job", required=True)
    ap.add_argument("--bots", type=int, default=16)
    ap.add_argument("--minutes", type=int, default=60)
    a = ap.parse_args()
    job = json.load(open(a.job, encoding="utf-8"))
    base = job["places"]["bed"]
    boxes = [b for area in job["places"]["areas"].values() for b in area]
    xs = [v for b in boxes for v in (b[0], b[3])] + [base[0]]
    zs = [v for b in boxes for v in (b[2], b[5])] + [base[2]]
    root = os.path.join(sr.REPO, "tmp", "botlogin", time.strftime("%Y%m%d-%H%M%S") + "-walk")
    print(root, flush=True)
    copy_world(a.world, os.path.join(root, "walk", "world"), (min(xs) - 600, min(zs) - 600, max(xs) + 600, max(zs) + 600))
    names = ["+bot%03d" % (i + 1) for i in range(a.bots)]
    seen = {k: {} for k in ("joined", "base", "pickaxe", "food", "job", "back")}
    state = {"phase": "start", "seen": seen}

    def save():
        json.dump(state, open(os.path.join(root, "walk.json"), "w"), indent=1)

    with Launcher(root, "walk", mub=os.path.abspath(a.mub), ram="8G", difficulty="hard", **{
            "level-type": "minecraft\\:normal", "view-distance": 8, "simulation-distance": 6,
            "manhattan-real-project": os.path.abspath(a.job).replace("\\", "/").replace(":", "\\:"),
            "manhattan-real-bots": a.bots, "manhattan-real-start": "spawn", "manhattan-real-kit": "none",
            "manhattan-real-timeout": a.minutes * 60, "manhattan-real-retries": 3}) as l:
        s = l.s
        s.cmd("fleet bots add %d" % a.bots, r"Registered")
        s.cmd("fleet bots cap %d" % a.bots, r"Up to")
        s.cmd("fleet bots enable", r"Bot login is on")
        print(l.imp().strip(), flush=True)
        t0 = time.time()
        bots = l.run("--all-bots")
        near = "execute as @a at @s if entity @s[x=%d,y=%d,z=%d,distance=..30] run say AT_base"
        probes = [near % tuple(base),
                  "execute as @a if items entity @s container.* #minecraft:pickaxes run say AT_pickaxe",
                  "execute as @a if items entity @s container.* *[food] run say AT_food",
                  "execute as @a at @s if entity @s[x=%d,y=50,z=%d,dx=%d,dy=60,dz=%d] run say AT_job" % (
                      min(xs[:-1]) - 3, min(zs[:-1]) - 3, max(xs[:-1]) - min(xs[:-1]) + 6, max(zs[:-1]) - min(zs[:-1]) + 6)]
        pos, victim, killed_at, result, tick = 0, None, None, None, 0
        while result is None and time.time() - t0 < a.minutes * 60 + 300 and s.p.p.poll() is None and bots.p.poll() is None:
            for c in probes:
                s.cmd(c)
            time.sleep(3)
            now = round(time.time() - t0)
            new, pos = s.p.lines[pos:], len(s.p.lines)
            for x in new:
                m = re.search(r"\[(\+bot\d+)\] AT_(\w+)", x)
                if m:
                    seen[m[2]].setdefault(m[1], now)
                    if m[1] == victim and m[2] == "job" and victim not in seen["back"] and now - killed_at > 10:
                        seen["back"][victim] = now - killed_at
                m = re.search(r"(\+bot\d+) starts with nothing at (.*)", x)
                if m:
                    seen["joined"][m[1]] = m[2]
                m = re.search(r"REAL_PROGRESS .*", x)
                if m:
                    state["progress"] = m[0]
                    print(time.strftime("%H:%M:%S"), m[0], {k: len(v) for k, v in seen.items()}, flush=True)
                m = re.search(r"REAL_RESULT .*", x)
                if m:
                    result = m[0]
            if victim is None and len(seen["job"]) >= a.bots // 2:
                # one that is at work now
                victim = next((re.search(r"\[(\+bot\d+)\] AT_job", x)[1] for x in reversed(new) if "AT_job" in x), None)
                if victim:
                    s.cmd("kill " + victim)
                    killed_at = now
                    print("killed %s after %d s" % (victim, now), flush=True)
            state.update(phase="running", seconds=now, victim=victim)
            save()
        lines = s.p.lines
        state.update(phase="finished", result=result)
        save()
        print(result, flush=True)
        check("all bots started with nothing at world spawn", len(seen["joined"]) == a.bots, seen["joined"])
        check("all got a pickaxe from the base", len(seen["pickaxe"]) == a.bots, sorted(set(names) - set(seen["pickaxe"])))
        check("all got to the job", len(seen["job"]) == a.bots, sorted(set(names) - set(seen["job"])))
        check("the killed bot walked back to the job", victim in seen["back"], victim)
        check("the job is done, nothing left", result and "pass=true" in result, result)
        check("no bot was disconnected", not [x for x in lines if re.search(r"\+bot\d+ lost connection|\+bot\d+ left the game", x)],
              [x for x in lines if "lost connection" in x][:3])
        lag = [x for x in lines if "Can't keep up" in x]
        first = {k: sorted(v.values()) for k, v in seen.items() if k not in ("joined", "back")}
        print("seconds until the first / the last bot: " + ", ".join("%s %d/%d" % (k, v[0], v[-1]) for k, v in first.items() if v))
        print("back after the kill: %s s; deaths: %d; lag warnings: %d" % (
            seen["back"].get(victim), sum(" died: " in x for x in lines), len(lag)))
    print("%d of %d passed" % (sum(blc.RESULTS), len(blc.RESULTS)))
    sys.exit(0 if all(blc.RESULTS) else 1)


if __name__ == "__main__":
    main()

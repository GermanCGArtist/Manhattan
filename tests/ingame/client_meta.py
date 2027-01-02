"""Puts what a client of another Minecraft version needs into tmp/ingame/meta, for MANHATTAN_MC (see mc.py):

  python tests/ingame/client_meta.py 26.4.1

The game and Fabric Loader come from Mojang and Fabric, Litematica and MaLiLib from Modrinth. Files the Modrinth App has
already are copied from there (that folder is only read). Standard library only (Python 3.9+).
"""
import hashlib
import json
import os
import shutil
import sys
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

import mc

LOADER = "0.20.1"
OUT = os.path.join(mc.REPO, "tmp", "ingame", "meta")


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "test-client-setup"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read()


def put(rel, url, digest=None, algorithm="sha1"):
    """Fetches one file unless it is there. What comes is checked against its digest."""
    dst = os.path.join(OUT, *rel.split("/"))
    if os.path.isfile(dst):
        return
    data, have = None, os.path.join(mc.MODRINTH, "meta", *rel.split("/"))
    if digest and os.path.isfile(have):
        with open(have, "rb") as f:
            data = f.read()
        if hashlib.new(algorithm, data).hexdigest() != digest:
            data = None
    if data is None:
        data = get(url)
        if digest and hashlib.new(algorithm, data).hexdigest() != digest:
            raise RuntimeError("wrong digest: " + url)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    with open(dst + ".part", "wb") as f:
        f.write(data)
    os.replace(dst + ".part", dst)


def main(version):
    manifest = json.loads(get("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))
    entry = next(v for v in manifest["versions"] if v["id"] == version)
    game = json.loads(get(entry["url"]))
    fabric = json.loads(get("https://meta.fabricmc.net/v2/versions/loader/%s/%s/profile/json" % (version, LOADER)))
    name = "%s-%s" % (version, LOADER)
    jobs = [("versions/%s/%s.jar" % (name, name), game["downloads"]["client"]["url"], game["downloads"]["client"]["sha1"])]
    fabric_names = {l["name"].rsplit(":", 1)[0] for l in fabric["libraries"]}
    game["libraries"] = [l for l in game["libraries"] if l["name"].rsplit(":", 1)[0] not in fabric_names] + fabric["libraries"]
    game["mainClass"] = fabric["mainClass"]
    for lib in game["libraries"]:
        if mc._rules_allow(lib.get("rules")):
            path, art = mc._lib_path(lib), lib.get("downloads", {}).get("artifact")
            jobs.append(("libraries/" + path, art["url"], art["sha1"]) if art else ("libraries/" + path, lib["url"] + path, lib.get("sha1")))
    log = game["logging"]["client"]["file"]
    jobs.append(("log_configs/" + log["id"], log["url"], log["sha1"]))
    index = game["assetIndex"]
    put("assets/indexes/%s.json" % index["id"], index["url"], index["sha1"])
    with open(os.path.join(OUT, "assets", "indexes", index["id"] + ".json"), encoding="utf-8") as f:
        for h in {o["hash"] for o in json.load(f)["objects"].values()}:
            jobs.append(("assets/objects/%s/%s" % (h[:2], h), "https://resources.download.minecraft.net/%s/%s" % (h[:2], h), h))
    for mod in ("litematica", "malilib"):
        q = urllib.parse.urlencode({"game_versions": json.dumps([version]), "loaders": '["fabric"]'})
        found = json.loads(get("https://api.modrinth.com/v2/project/%s/version?%s" % (mod, q)))
        if found:
            f = next((f for f in found[0]["files"] if f["primary"]), found[0]["files"][0])
            jobs.append(("mods/%s/%s" % (version, os.path.basename(f["filename"])), f["url"], f["hashes"]["sha512"], "sha512"))
    with ThreadPoolExecutor(16) as pool:
        list(pool.map(lambda j: put(*j), jobs))
    os.makedirs(os.path.join(OUT, "natives", name), exist_ok=True)   # (the game unpacks its own)
    with open(os.path.join(OUT, "versions", name, name + ".json"), "w", encoding="utf-8") as f:
        json.dump(game, f)
    print("%d files for %s in %s" % (len(jobs), name, OUT))


if __name__ == "__main__":
    main(sys.argv[1])

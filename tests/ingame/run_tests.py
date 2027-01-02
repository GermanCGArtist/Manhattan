"""In-game smoke tests for Manhattan on the "Manhatten Testing" profile.

  python tests/ingame/run_tests.py                 install, launch, run every test (parallel games), close them
  python tests/ingame/run_tests.py fill_water eat  only these tests
  python tests/ingame/run_tests.py --tick 20       vanilla tick speed (default: see TICK_RATE / MANHATTAN_TICK), for debugging
  python tests/ingame/run_tests.py -j 1            one game (still a copy, tmp/ingame/w1)
  python tests/ingame/run_tests.py --keep-open     leave the game running afterwards (drive it with bridge.py)
  python tests/ingame/run_tests.py --attach        use the copy game (tmp/ingame/w1) that is already running

Every game is a copy of the testing setup under tmp/ingame/wN (own mods, saves, logs, bridge port 25700+N).
The user's "Manhatten Testing" profile is never started, installed into or saved to.
Exit code 0 = every test passed. Never touches any other Minecraft instance.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import traceback

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import litematic  # noqa: E402
import mc  # noqa: E402
from mc import BridgeError, log  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
SCEN = os.path.join(HERE, "scenarios")

# the flat test world: bedrock -64, dirt -63..-62, grass -61, the player stands at -60
HOME = (100, -60, 100)
# game ticks per second of the test worlds (/tick rate; the client follows the server): --tick N, 20 = vanilla speed
TICK_RATE = int(os.environ.get("MANHATTAN_TICK", "20"))
# a failed test is run again this many times (--retries N, 0 = never) before it counts as failed
RETRIES = int(os.environ.get("MANHATTAN_RETRIES", "2"))
POOL = [(x, y, z) for y in (-62, -61) for x in (103, 104, 105) for z in (99, 100, 101)]
DEEP_POOL = [(x, y, z) for y in range(-62, -56) for x in range(103, 108) for z in range(99, 104)]
DEEP_BOX = (103, -62, 99, 107, -57, 103)


class Fail(Exception):
    pass


class Ctx:
    def __init__(self, b):
        self.b = b
        self.mark = 0

    def cmd(self, *commands):
        """Sends chat commands and returns once the server has run all of them (not after a fixed wait: under load,
        with many games at once, the server thread lags behind and a test would start on a half-built setup)."""
        for c in commands:
            self.b.cmd(c)
        self.sync()

    def sync(self, timeout=60):
        """The server runs a player's commands in order: when the answer to a later `/time query` is in the chat,
        every earlier command has been run. (Client-side commands answer at once, which is harmless.)"""
        mark = self.b("chatlog 0")["next"]
        self.b.cmd("/time query gametime")
        try:
            self.b.wait(lambda: any("The game time is" in l for l in self.b("chatlog %d" % mark)["lines"]), timeout, step=0.05,
                        what="the server to answer")
        except BridgeError:
            log("  warning: the server did not answer a sync command within %d s" % timeout)
        time.sleep(0.15)   # the inventory/block updates go out in the same tick as the answer

    def start_log(self):
        self.mark = self.b("chatlog 0")["next"]

    def lines(self):
        return self.b("chatlog %d" % self.mark)["lines"]

    def wait_chat(self, text, timeout):
        return self.b.wait(lambda: next((l for l in self.lines() if text in l), None), timeout, what="chat '%s'" % text)

    def run(self, scenario):
        self.b("runfile " + os.path.join(SCEN, scenario))

    def state(self):
        return self.b("state")

    def block(self, p):
        return self.b("block %d %d %d" % p)["block"]

    def count(self, item):
        return self.b("count " + item)["count"]

    def script_done(self, timeout):
        self.b.wait(lambda: not self.b("script")["running"], timeout, what="the script to end")


def reset_area(t, gamemode="survival"):
    """Clean ground around HOME, nothing else alive, daylight that stays, the player there with an empty inventory."""
    t.cmd("/gamemode " + gamemode, "/effect clear @s", "/clear @s",
          "/time set noon", "/weather clear",
          "/kill @e[type=!player]",
          "/queue reset",   # the shared world's job ledger: chunks done by an earlier test (or try) are not done here
          "/fill 92 -63 92 112 -62 112 dirt", "/fill 92 -61 92 112 -61 112 grass_block",
          "/fill 92 -60 92 112 -50 112 air",
          "/tp @s %d %d %d 0 0" % HOME)
    time.sleep(1)


# ------------------------------------------------------------------ tests

def test_smoke(t):
    """The script language runs, and the workspace opens on the Scripts page."""
    t.run("smoke.txt")
    t.wait_chat("TEST smoke n=3 names=2", 15)
    t.script_done(10)
    t.b("editor")
    st = t.b.wait(lambda: (lambda s: s if s["shellOpen"] and s["page"] == "scripts" else None)(t.b("imgui")), 5, what="the workspace")
    if t.state()["screen"] != "":
        raise Fail("the editor opened a vanilla screen: %s" % t.state()["screen"])
    t.b("imgui close")
    return "script printed, workspace opened (%s)" % st["page"]


def ui_reset(t):
    t.b("screen close")
    t.b("imgui close")
    t.b("imgui scale 1.0")
    t.b("imgui guiscale 0")


def test_phase_protection(t):
    reset_area(t)
    ui_reset(t)
    t.b("imgui phasecheck")
    t.b("imgui open jobs")
    try:
        t.b.wait(lambda: t.b("imgui")["page"] == "jobs", 5, what="Jobs page on open")
        time.sleep(2)
        out = os.path.join(mc.REPO, "tmp", "ingame", "screens")
        os.makedirs(out, exist_ok=True)
        t.b("imgui shot " + os.path.join(out, "phase-monitor.png"))
        t.b.wait(lambda: t.b("imgui")["lastShot"].endswith("phase-monitor.png"), 10, what="phase monitor screenshot")
        t.b("imgui phasepreview")
        time.sleep(1)
        state = t.b("imgui")
        if state["page"] != "new_job" or state["phaseStep"] != 0:
            raise Fail("Expected the New job page before the click: %s" % state)
        point = "%.1f %.1f" % (state["phaseX"], state["phaseZ"])
        t.b("imgui move " + point)
        time.sleep(0.2)
        t.b("imgui press " + point + " 0")
        time.sleep(0.2)
        t.b("imgui release " + point + " 0")
        time.sleep(0.2)
        t.b("imgui shot " + os.path.join(out, "phase-editor.png"))
        t.b.wait(lambda: t.b("imgui")["lastShot"].endswith("phase-editor.png"), 10, what="phase editor screenshot")
        if t.b("imgui")["phaseSelection"] != 1:
            raise Fail("Expected one selected phase after clicking " + point + ", step %s" % t.b("imgui")["phaseStep"])
    finally:
        t.b("imgui close")
    return "scope, action, Y boundary, active lock, Jobs page, section selection"


def test_workspace(t):
    """J opens and closes the workspace; keys do not leak to the game while the panels have them; Ctrl+P palette;
    page switches; overlay while closed; resize; the Stop button stops the script."""
    ui_reset(t)
    t.run("imgui-spike.txt")
    t.wait_chat("TEST imgui started", 15)
    time.sleep(1.5)

    # closed + running: the overlay draws, but nothing takes input
    st = t.b.wait(lambda: (lambda s: s if s["overlayVisible"] and s["framesRendered"] >= 3 else None)(t.b("imgui")),
                  10, step=0.2, what="the closed-state overlay to render while the script runs")
    if st["shellOpen"] or st["focused"] or not st["gameFocused"]:
        raise Fail("closed workspace must not take input: %s" % st)

    # J opens it (on the last page)
    t.b("imgui key 13 1 0")
    t.b("imgui key 13 0 0")
    st = t.b.wait(lambda: (lambda s: s if s["shellOpen"] else None)(t.b("imgui")), 5, step=0.2, what="J to open the workspace")
    if st["gameFocused"]:
        raise Fail("the panels should have the keyboard right after opening: %s" % st)

    # E must not reach the game while the panels have the keyboard
    t.b("imgui key 8 1 0")
    t.b("imgui key 8 0 0")
    time.sleep(0.3)
    if t.state()["screen"] != "":
        raise Fail("E leaked into the game while the panels had the keyboard (opened %s)" % t.state()["screen"])

    # Ctrl+Shift+P opens the Manhattan command palette (26.3 SDL scancodes), Esc closes it
    t.b("imgui key 19 1 195")
    t.b("imgui key 19 0 195")
    t.b.wait(lambda: t.b("imgui")["paletteOpen"], 5, step=0.2, what="Ctrl+Shift+P to open the command palette")
    t.b("imgui key 41 1 0")
    t.b("imgui key 41 0 0")
    t.b.wait(lambda: not t.b("imgui")["paletteOpen"], 5, step=0.2, what="Esc to close the command palette")

    # palette commands: pages
    t.b("imgui palette open monitor")
    st = t.b.wait(lambda: (lambda s: s if s["page"] == "monitor" else None)(t.b("imgui")), 5, step=0.2, what="palette: Open Monitor")
    if st["uiLastPage"] != "monitor":
        raise Fail("the page J opens was not remembered: %s" % st)
    t.b("imgui palette open log")
    t.b.wait(lambda: t.b("imgui")["page"] == "log", 5, step=0.2, what="palette: Open Log")
    t.b("imgui palette open scripts")
    t.b.wait(lambda: t.b("imgui")["page"] == "scripts", 5, step=0.2, what="palette: Open Scripts")

    # resize while the workspace renders
    w0, h0 = st["displayW"], st["displayH"]
    t.b("imgui resize 960 540")
    st = t.b.wait(lambda: (lambda s: s if s["displayW"] == 960 and s["displayH"] == 540 else None)(t.b("imgui")),
                  10, step=0.2, what="display size 960x540 after resize")
    if st["vpX"] + st["vpW"] > 960.5 or st["vpW"] < 100:
        raise Fail("game area does not fit the 960x540 window: %s" % st)
    t.b("imgui resize %d %d" % (w0, h0))
    st = t.b.wait(lambda: (lambda s: s if s["displayW"] == w0 and s["displayH"] == h0 else None)(t.b("imgui")),
                  10, step=0.2, what="display size restored")

    # UI scale: fonts are rebuilt, rendering carries on
    f0 = st["framesRendered"]
    t.b("imgui scale 1.25")
    t.b.wait(lambda: t.b("imgui")["framesRendered"] > f0 + 5, 5, step=0.2, what="frames after UI scale 125%")
    t.b("imgui scale 1.0")
    time.sleep(0.5)

    # the Stop button on the Monitor page
    t.b("imgui open monitor")
    st = t.b.wait(lambda: (lambda s: s if s["page"] == "monitor" and s["stopW"] > 0 and s["stopY"] < 100 else None)(t.b("imgui")), 5,
                  step=0.2, what="the Stop button in the Monitor page's header")
    sx, sy = st["stopX"] + st["stopW"] / 2.0, st["stopY"] + st["stopH"] / 2.0
    t.b("imgui move %.1f %.1f" % (sx, sy))
    time.sleep(0.15)
    t.b("imgui press %.1f %.1f 0" % (sx, sy))
    time.sleep(0.15)
    t.b("imgui release %.1f %.1f 0" % (sx, sy))
    t.script_done(10)
    t.wait_chat("Script stopped", 30)

    # J (panels have the keyboard, no text field) closes it again
    t.b("imgui click 420 12 0")   # the page header: nothing there takes the click
    t.b("imgui key 13 1 0")
    t.b("imgui key 13 0 0")
    st = t.b.wait(lambda: (lambda s: s if not s["shellOpen"] else None)(t.b("imgui")), 5, step=0.2, what="J to close the workspace")
    if st["vpX"] != 0.0 or st["vpW"] != float(w0):
        raise Fail("closed workspace should give the game the whole window: %s" % st)
    return "J open/close, no key leaks, Ctrl+Shift+P palette (pages), resize, scale 125%, Stop button ok"


def test_viewport(t):
    """The game inside the workspace: letterboxed game area, focus gating, walking, Midtown, Pick block, chest clicks, resize."""
    reset_area(t)
    ui_reset(t)
    t.b("imgui open scripts")
    st = t.b.wait(lambda: (lambda s: s if s["dockedActive"] and s["framesRendered"] > 0 else None)(t.b("imgui")),
                  10, step=0.2, what="the workspace to render")
    dw, dh = st["displayW"], st["displayH"]

    # 1. Scripts page: the game sits at the top right; the fitted image keeps the window's aspect ratio
    if not (st["vpX"] > dw * 0.45 and st["vpY"] == 0.0 and st["vpX"] + st["vpW"] <= dw + 0.5):
        raise Fail("unexpected game area on the Scripts page: %s" % st)
    if abs(st["fitW"] / st["fitH"] - dw / float(dh)) > 0.02:
        raise Fail("the game image is stretched: fit %sx%s for a %sx%s window" % (st["fitW"], st["fitH"], dw, dh))

    # 2. focus gating: a click on the panels keeps keys away from the game; a click on the game gives them back
    t.b("imgui click %d %d 0" % (dw - 60, dh - 60))
    st = t.b("imgui")
    if st["gameFocused"]:
        raise Fail("clicking the panels did not take the keyboard from the game: %s" % st)
    t.b("imgui key 8 1 0")
    t.b("imgui key 8 0 0")
    time.sleep(0.25)
    if t.state()["screen"] != "":
        raise Fail("E leaked to the game while the panels had the keyboard: screen=%s" % t.state()["screen"])
    vcx = st["fitX"] + st["fitW"] * 0.5
    vcy = st["fitY"] + st["fitH"] * 0.5
    t.b("imgui click %.1f %.1f 0" % (vcx, vcy))
    st = t.b("imgui")
    if not st["gameFocused"]:
        raise Fail("clicking the game did not give it the keyboard: %s" % st)
    t.b("imgui key 8 1 0")
    t.b("imgui key 8 0 0")
    t.b.wait(lambda: t.state()["screen"].endswith("InventoryScreen"), 5, step=0.2, what="InventoryScreen to open")
    t.b("screen close")
    t.b.wait(lambda: t.state()["screen"] == "", 5, step=0.2, what="InventoryScreen to close")

    # 3. walking in the small game view
    t.cmd("/tp @s 100.5 -60 100.5 0 0")
    time.sleep(0.3)
    z0 = t.state()["z"]
    t.b("imgui key 26 1 0")
    time.sleep(0.6)
    t.b("imgui key 26 0 0")
    time.sleep(0.2)
    z1 = t.state()["z"]
    if z1 - z0 < 0.8:
        raise Fail("walking forward in the game view did not move the player: z0=%.2f z1=%.2f" % (z0, z1))

    # 4. Midtown mining while the workspace is open
    t.cmd("/tp @s 100.5 -60 100.5 0 0", "/setblock 102 -60 100 coal_ore", "/give @s diamond_pickaxe 1")
    time.sleep(0.3)
    t.run("viewport-mine.txt")
    t.wait_chat("TEST viewport mine done", 30)
    t.script_done(10)
    if "air" not in t.block((102, -60, 100)):
        raise Fail("Midtown mining with the workspace open failed: block=%s" % t.block((102, -60, 100)))

    # 5. Pick block: middle-click in the game view, and the editor's Pick block button (inserts at the cursor)
    t.cmd("/clear @s", "/setblock 100 -60 102 gold_block", "/item replace entity @s inventory.0 with minecraft:gold_block 1",
          "/tp @s 100.5 -60 100.5 0 25")
    time.sleep(0.4)
    t.b("imgui click %.1f %.1f 2" % (vcx, vcy))
    t.b.wait(lambda: t.b("held")["item"] == "minecraft:gold_block", 5, step=0.2, what="middle-click Pick block to select gold_block")
    t.b("panels setscript let target = pos(")
    t.b("panels cursor 17")
    p = t.b("panels")
    if p["pickW"] <= 0:
        raise Fail("Pick block button rect not recorded: %s" % p)
    t.b("imgui click %.1f %.1f 0" % (p["pickX"] + p["pickW"] / 2.0, p["pickY"] + p["pickH"] / 2.0))
    p = t.b.wait(lambda: (lambda s: s if "pos(100, -60, 102)" in s["scriptText"] else None)(t.b("panels")), 5, step=0.2,
                 what="Pick block button to insert the looked-at position")
    if not p["scriptText"].startswith("let target = pos(100, -60, 102)"):
        raise Fail("Pick block did not insert pos(...) at the cursor: %r" % p["scriptText"])

    # 6. a chest opened and its slots clicked through the game view
    t.cmd("/clear @s", "/setblock 100 -60 102 chest",
          "/item replace block 100 -60 102 container.0 with minecraft:diamond 16",
          "/tp @s 100.5 -60 100.5 0 25")
    time.sleep(0.4)
    t.b("imgui click %.1f %.1f 1" % (vcx, vcy))
    t.b.wait(lambda: t.state()["screen"].endswith("ContainerScreen"), 5, step=0.2, what="ContainerScreen to open")
    time.sleep(0.25)
    st = t.b("imgui")
    gw, gh = st["guiScaledW"], st["guiScaledH"]
    c_left = (gw - 176) // 2
    c_top = (gh - 168) // 2
    t.b("imgui clickgui %.1f %.1f 0" % (c_left + 16, c_top + 26))
    time.sleep(0.2)
    t.b("imgui clickgui %.1f %.1f 0" % (c_left + 16, c_top + 150))
    time.sleep(0.2)
    t.b("screen close")
    t.b.wait(lambda: t.count("diamond") == 16, 5, step=0.2, what="16 diamonds moved from the chest by clicks through the game view")

    # 7. resize, GUI scale, Monitor page, closed
    t.b("imgui resize 1024 600")
    st = t.b.wait(lambda: (lambda s: s if s["displayW"] == 1024 and s["displayH"] == 600 else None)(t.b("imgui")), 5, step=0.2, what="window resize 1024x600")
    if st["vpX"] + st["vpW"] > 1024.5 or st["vpX"] + st["vpW"] < 940:
        raise Fail("game area did not follow the 1024x600 resize: %s" % st)
    t.b("imgui guiscale 1")
    t.b.wait(lambda: t.b("imgui")["guiScale"] == 1, 5, step=0.2, what="guiScale=1")
    t.b("imgui guiscale 0")
    t.b("imgui resize %d %d" % (dw, dh))
    t.b.wait(lambda: t.b("imgui")["displayW"] == dw and t.b("imgui")["displayH"] == dh, 5, step=0.2, what="window resize restore")
    t.b("imgui open monitor")
    st = t.b.wait(lambda: (lambda s: s if s["page"] == "monitor" else None)(t.b("imgui")), 5, step=0.2, what="Monitor page")
    if not (st["vpY"] > 0 and st["vpX"] > 0 and st["vpX"] + st["vpW"] < dw):
        raise Fail("the Monitor page should have margins around the game: %s" % st)
    t.b("imgui close")
    st = t.b.wait(lambda: (lambda s: s if not s["shellOpen"] else None)(t.b("imgui")), 5, step=0.2, what="workspace closed")
    if (st["vpX"], st["vpY"], st["vpW"], st["vpH"]) != (0.0, 0.0, float(dw), float(dh)):
        raise Fail("closed workspace should give the game the whole window: %s" % st)
    t.b("imgui open scripts")
    t.b("imgui close")
    return "Scripts game area %.0fx%.0f (fitted, not stretched), focus gating, walking, Midtown, Pick block at cursor, chest clicks, resize, Monitor, closed ok" % (st["vpW"], st["vpH"])


def test_monitor(t):
    """Monitor page while a multi-step script with an on-block runs: steps, handlers, telemetry; Stop in the page header."""
    reset_area(t)
    ui_reset(t)
    t.b("imgui open monitor")
    time.sleep(0.3)
    st = t.b("imgui")
    if not st["shellOpen"] or st["page"] != "monitor":
        raise Fail("Monitor page not open: %s" % st)

    t.run("docked-shell.txt")
    t.wait_chat("TEST docked_shell started", 10)
    st = t.b.wait(lambda: (lambda s: s if s["runnerRunning"] and s["segRunning"] == 1 and s["segDone"] >= 1 else None)(t.b("imgui")),
                  10, step=0.2, what="ProgressModel running step segment")
    if st["totalSteps"] < 3 or st["currentStep"] < 2:
        raise Fail("unexpected step counts in ProgressModel: %s" % st)
    if st["handlerCount"] < 1 or st["interruptCount"] < 1:
        raise Fail("expected the 'on food < 14' handler in the Handlers tile: %s" % st)
    if "100" not in st["posText"]:
        raise Fail("expected player position near 100 in posText: %s" % st)

    st = t.b.wait(lambda: (lambda s: s if s["stopW"] > 0 and s["stopY"] < 100 else None)(t.b("imgui")), 5, step=0.2, what="Stop in the top strip")
    t.b("imgui click %.1f %.1f 0" % (st["stopX"] + st["stopW"] / 2.0, st["stopY"] + st["stopH"] / 2.0))
    t.b.wait(lambda: not t.b("script")["running"], 10, step=0.2, what="top strip Stop to stop the script")
    t.b("imgui close")
    return "Monitor: %d/%d steps (done=%d, running=%d), %d handler(s), Stop ok" % (
        st["currentStep"], st["totalSteps"], st["segDone"], st["segRunning"], st["handlerCount"])


def test_panels(t):
    """Editor (tabs, completion at the cursor, Ctrl+/, live check / Test, Pick block, Run),
    Places: finding items and the capture sheet (Fetch looked-at, Aim in world closes and J brings the workspace back), Log."""
    reset_area(t)
    ui_reset(t)
    t.b("imgui open scripts")
    time.sleep(0.3)

    # 1. editor
    p = t.b("panels addtab panel-test.txt // header")
    if p["tabCount"] < 2 or p["activeTab"] != "panel-test.txt":
        raise Fail("Script Editor did not create/switch to 'panel-test.txt' tab: %s" % p)

    p = t.b("panels setscript fill_wa")
    if p["suggestionCount"] < 1 or p["topSuggestion"] != "fill_water(":
        raise Fail("Suggest completion did not offer 'fill_water(' for 'fill_wa': %s" % p)
    p = t.b("panels complete")
    if p["scriptText"] != "fill_water(":
        raise Fail("Tab completion did not replace 'fill_wa' with 'fill_water(': %s" % p)

    # completion in the middle of the script: only the word at the cursor changes
    t.b("panels setscript wait 1\\nfill_wa\\nwait 2")
    t.b("panels cursor 14")
    p = t.b("panels complete")
    if p["scriptText"] != "wait 1\nfill_water(\nwait 2":
        raise Fail("completion at the cursor changed the wrong place: %r" % p["scriptText"])

    # Ctrl+/ comment toggle (on the cursor line)
    t.b("panels setscript wait 1\\nwait 2")
    t.b("panels cursor 9")
    p = t.b("panels comment")
    if p["scriptText"] != "wait 1\n// wait 2":
        raise Fail("comment toggle did not comment the cursor line: %r" % p["scriptText"])
    p = t.b("panels comment")
    if p["scriptText"] != "wait 1\nwait 2":
        raise Fail("comment toggle did not uncomment: %r" % p["scriptText"])

    # Test button
    t.b("panels setscript unknown_fn_xyz()")
    time.sleep(0.2)
    p = t.b("panels")
    if p["testW"] > 0 and p["testH"] > 0:
        t.b("imgui click %.1f %.1f 0" % (p["testX"] + p["testW"] / 2.0, p["testY"] + p["testH"] / 2.0))
        p = t.b.wait(lambda: (lambda s: s if s["errorCount"] >= 1 else None)(t.b("panels")), 5, step=0.2, what="ScriptCheck Test button error")
    else:
        p = t.b("panels check")
    if p["errorCount"] != 1:
        raise Fail("expected 1 ScriptCheck error for unknown_fn_xyz(): %s" % p)

    # Pick block with no cursor: a named position line at the end
    t.cmd("/setblock 100 -60 102 emerald_block", "/tp @s 100.5 -60 100.5 0 25")
    time.sleep(0.3)
    t.b("panels setscript ")
    p = t.b("panels pick")
    if "pos(100, -60, 102)" not in p["scriptText"]:
        raise Fail("ImGui Pick block did not insert pos(100, -60, 102): %s" % p)

    # Run button + running line
    t.b("panels setscript print(\"TEST panel editor run\")\\nwait 20")
    time.sleep(0.2)
    p = t.b("panels")
    if p["runW"] > 0 and p["runH"] > 0:
        t.b("imgui click %.1f %.1f 0" % (p["runX"] + p["runW"] / 2.0, p["runY"] + p["runH"] / 2.0))
    else:
        t.b("chat /queue run")
    t.wait_chat("TEST panel editor run", 10)
    t.b.wait(lambda: t.b("imgui")["runnerRunning"] and t.b("imgui")["runnerLine"] == 2, 5, step=0.2, what="running line highlight on line 2")
    t.b("stopscript")
    t.b.wait(lambda: not t.b("script")["running"], 5, step=0.2, what="script to stop")
    t.b("panels selecttab 0")

    # 2. Chests
    t.b("imgui places FIND")
    t.b("panels clearchests")
    t.b("panels indexchest 102 -60 100 dirt:128,diamond_pickaxe:1,bread:8")
    p = t.b("panels chestsort COUNT false")
    if p["chestRowCount"] != 3 or p["firstChestItem"] != "dirt" or p["firstChestCount"] != 128:
        raise Fail("ChestIndexView sort by COUNT desc failed: %s" % p)
    p = t.b("panels chestfilter - TOOLS false")
    if p["chestRowCount"] != 1 or p["firstChestItem"] != "diamond_pickaxe":
        raise Fail("ChestIndexView TOOLS category filter failed: %s" % p)
    p = t.b("panels chestfilter - ALL true")
    if p["chestRowCount"] != 2:
        raise Fail("ChestIndexView lowStockOnly filter expected 2 rows (pickaxe, bread): %s" % p)
    t.b("panels chestfilter - ALL false")
    p = t.b("panels chestshow 102 -60 100")
    if p["highlightedChest"] != "102,-60,100":
        raise Fail("ChestIndexView Show in world did not set highlightedChest: %s" % p)
    p = t.b("panels chestcopy 102 -60 100")
    if p["lastCopiedPos"] != "pos(102, -60, 100)":
        raise Fail("ChestIndexView Copy pos did not copy pos(102, -60, 100): %s" % p)
    t.cmd("/setblock 106 -60 100 chest", "/tp @s 100.5 -60 100.5 0 0")
    time.sleep(0.3)
    t.b("panels chestgoto 106 -60 100")
    t.b.wait(lambda: t.state()["x"] > 103.0, 15, step=0.2, what="Midtown #goto from Chests detail pane")
    t.cmd("/setblock 106 -60 100 air", "/tp @s 100.5 -60 100.5 0 25")

    # 3. Capture: Fetch looked-at; Aim in world closes the workspace, J captures and brings it back
    t.b("imgui places SHEET")
    t.cmd("/setblock 100 -60 102 chest")
    time.sleep(0.3)
    p0 = t.b("panels capturerole dump")
    entries0 = p0["captureEntryCount"]
    p1 = t.b("panels capturefetch")
    if p1["captureEntryCount"] <= entries0:
        raise Fail("Capture Fetch looked-at did not add an entry to the capture sheet: %s -> %s" % (entries0, p1))
    p2 = t.b("panels captureaim")
    if not p2["captureAiming"]:
        raise Fail("Capture Aim in world did not enter aiming mode: %s" % p2)
    st_im = t.b.wait(lambda: (lambda s: s if not s["shellOpen"] and s["overlayVisible"] else None)(t.b("imgui")), 5, step=0.2,
                     what="Aim in world to close the workspace and show the aiming hint")
    t.b("imgui key 13 1 0")
    t.b("imgui key 13 0 0")
    t.b.wait(lambda: (lambda s: s if not s["captureAiming"] else None)(t.b("panels")), 5, step=0.2, what="J to capture and end aiming")
    st_im = t.b.wait(lambda: (lambda s: s if s["shellOpen"] and s["page"] == "places" and s["placesTab"] == "SHEET" else None)(t.b("imgui")), 5, step=0.2,
                     what="the workspace to come back on the capture sheet")
    if t.state()["screen"] != "":
        raise Fail("Capture aiming opened a vanilla screen: %s" % t.state()["screen"])

    # 4. Log
    t.b("imgui open log")
    p_log = t.b("panels logfilter ALL")
    if p_log["logTotal"] < 3 or p_log["logErrors"] < 1 or p_log["logMidtown"] < 1:
        raise Fail("expected LogBuffer to have INFO, ERROR, and MIDTOWN entries: %s" % p_log)
    p_sel = t.b("panels logselect 0,1")
    if p_sel.get("selectedLogCount") != 2:
        raise Fail("expected selectedLogCount == 2 after logselect 0,1: %s" % p_sel)
    p_cp = t.b("panels logcopyselected")
    if not p_cp.get("lastCopiedLog") or "\n" not in p_cp.get("lastCopiedLog", ""):
        raise Fail("expected logcopyselected to copy 2 selected lines: %s" % p_cp)
    p_err = t.b("panels logfilter ERRORS")
    if p_err["logFiltered"] != p_err["logErrors"]:
        raise Fail("LogBuffer ERRORS filter count mismatch: %s" % p_err)
    p_bar = t.b("panels logfilter MIDTOWN")
    if p_bar["logFiltered"] != p_bar["logMidtown"]:
        raise Fail("LogBuffer MIDTOWN filter count mismatch: %s" % p_bar)
    t.b("panels logcopy")
    p_clr = t.b("panels logclear")
    if p_clr["logTotal"] != 0:
        raise Fail("LogBuffer clear did not empty the ring buffer: %s" % p_clr)
    t.b("panels logfilter ALL")
    t.b("imgui close")
    return "Editor (tabs, completion at cursor, Ctrl+/, Test, Pick, Run) ok, Chests ok, Capture aim/J/back ok, Log ok"


def test_ui_screens(t):
    """PNGs of every page and the closed workspace at 1920x1080 while a script runs (tmp/ingame/screens), to look at."""
    reset_area(t)
    ui_reset(t)
    out = os.path.join(mc.REPO, "tmp", "ingame", "screens")
    os.makedirs(out, exist_ok=True)
    t.cmd("/give @s diamond_pickaxe[damage=1100] 1", "/give @s diamond_shovel[damage=1500] 1", "/give @s diamond_sword 1",
          "/give @s bread 15", "/give @s dirt 192", "/give @s cobblestone 100", "/give @s torch 31",
          "/setblock 104 -60 104 chest", "/setblock 96 -60 104 red_bed")
    t.b("chat /queue area set 100 -61 106 110 -61 116")
    t.b("chat /queue area save pond")
    time.sleep(0.5)
    t.b("imgui resize 1920 1080")
    t.b.wait(lambda: t.b("imgui")["displayW"] >= 1600, 10, step=0.2, what="a large window")
    t.run("ui-screens.txt")
    t.wait_chat("TEST ui screens started", 15)
    time.sleep(4)
    shots = []
    for name, cmds in (("scripts", ["imgui open scripts"]),
                       ("monitor", ["imgui open monitor"]),
                       ("monitor-chunks", ["imgui maplayer on"]),
                       ("log", ["imgui maplayer off", "imgui open log"]),
                       ("jobs", ["imgui open jobs"]),
                       ("job-step", ["imgui jobview step"]),
                       ("job-base", ["imgui jobview base"]),
                       ("job-fleet", ["imgui jobview fleet"]),
                       ("new-job", ["imgui jobview overview", "imgui open new_job"]),
                       ("fleet", ["imgui open fleet"]),
                       ("quick-tasks", ["imgui open quick"]),
                       ("quick-trade", ["imgui quicknew villager_trade"]),
                       ("places", ["imgui places ALL"]),
                       ("places-find", ["imgui places FIND"]),
                       ("roads", ["imgui places ROADS"]),
                       ("capture-sheet", ["imgui places SHEET"]),
                       ("settings", ["imgui open settings"]),
                       ("closed", ["imgui close"])):
        for cmd in cmds:
            t.b(cmd)
        time.sleep(1.5)
        path = os.path.join(out, "%s.png" % name)
        t.b("imgui shot %s" % path)
        st = t.b.wait(lambda: (lambda s: s if s["lastShot"] else None)(t.b("imgui")), 10, step=0.2, what="screenshot %s" % name)
        if st["lastShot"] != path or not os.path.isfile(path):
            raise Fail("screenshot failed: %s" % st["lastShot"])
        shots.append(path)
    t.b("stopscript")
    t.b("chat /queue area delete pond")
    return "screens: " + ", ".join(shots)



def test_fill_water(t):
    """fill_water("dirt") fills a 3x3, 2-deep pool, never a cell above water."""
    reset_area(t)
    t.cmd("/fill 103 -62 99 105 -61 101 water", "/give @s dirt 64")
    time.sleep(1)
    wet = [p for p in POOL if "water" in t.block(p)]
    if len(wet) != len(POOL):
        raise Fail("pool setup failed: %d of %d cells hold water" % (len(wet), len(POOL)))
    dirt0 = t.count("dirt")
    t.run("fill-water.txt")
    violations, end = [], time.time() + 180
    done_at = None
    while time.time() < end:
        cells = {p: t.block(p) for p in POOL}
        for (x, y, z), bl in cells.items():
            if y == -61 and "water" not in bl and "water" in cells[(x, -62, z)]:
                v = "(%d %d %d) filled while (%d -62 %d) below was still wet" % (x, y, z, x, z)
                if v not in violations:
                    violations.append(v)
        if not t.b("script")["running"]:
            done_at = time.time()
            break
        time.sleep(0.5)
    if done_at is None:
        t.b("stopscript")
        raise Fail("fill_water did not finish within 180 s; still wet: %s"
                   % [p for p in POOL if "water" in t.block(p)])
    still = [p for p in POOL if "water" in t.block(p)]
    msg = next((l for l in t.lines() if "TEST fill_water" in l), None)
    if still:
        raise Fail("cells still wet: %s (%s)" % (still, msg))
    if violations:
        raise Fail("not bottom-up: " + "; ".join(violations))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s" % msg)
    used = dirt0 - t.count("dirt")
    if used < 1:
        raise Fail("no dirt was used from the inventory")
    return "18 cells filled bottom-up, %d dirt used" % used


def test_fill_water_deep(t):
    """fill_water("dirt") in a 5x5, 6-deep pool: bot must dive (SWIM -> SINK -> UNDER -> RISE) to fill bottom layers."""
    reset_area(t)
    t.cmd("/fill 101 -63 97 109 -57 105 stone",
          "/fill 103 -62 99 107 -57 103 water",
          "/fill 101 -56 97 109 -45 105 air",
          "/give @s dirt 64", "/give @s dirt 64", "/give @s dirt 64", "/give @s dirt 64",
          "/tp @s 102 -56 101 90 0")
    time.sleep(1)
    init_layers = layers(t, [DEEP_BOX])
    wet_count = sum(init_layers["water"])
    if wet_count != len(DEEP_POOL):
        raise Fail("deep pool setup failed: %d of %d cells hold water" % (wet_count, len(DEEP_POOL)))
    dirt0 = t.count("dirt")
    t.run("fill-water-deep.txt")
    end = time.time() + 240
    done_at = None
    while time.time() < end:
        if not t.b("script")["running"]:
            done_at = time.time()
            break
        time.sleep(0.5)
    if done_at is None:
        t.b("stopscript")
        still = sum(layers(t, [DEEP_BOX])["water"])
        raise Fail("fill_water_deep did not finish within 240 s; still wet: %d cells" % still)
    final_water = sum(layers(t, [DEEP_BOX])["water"])
    msg = next((l for l in t.lines() if "TEST fill_water_deep" in l), None)
    if final_water > 0:
        raise Fail("cells still wet: %d cells hold water (%s)" % (final_water, msg))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s" % msg)
    used = dirt0 - t.count("dirt")
    if used < len(DEEP_POOL):
        raise Fail("not enough dirt was used: %d used, expected at least %d" % (used, len(DEEP_POOL)))
    return "filled 5x5x6 deep pool (150 cells, %d dirt used)" % used


def test_fill_water_shaft(t):
    """fill_water("dirt") in a 1x1x6 shaft: bot must dive and pillar up in a single trip."""
    reset_area(t)
    shaft_box = (105, -62, 101, 105, -57, 101)
    t.cmd("/fill 103 -63 99 107 -57 103 stone",
          "/fill 105 -62 101 105 -57 101 water",
          "/fill 103 -56 99 107 -45 103 air",
          "/give @s dirt 64",
          "/tp @s 104 -56 101 90 0")
    time.sleep(1)
    init_layers = layers(t, [shaft_box])
    wet_count = sum(init_layers["water"])
    if wet_count != 6:
        raise Fail("shaft setup failed: %d of 6 cells hold water" % wet_count)
    dirt0 = t.count("dirt")
    t.run("fill-water-shaft.txt")
    end = time.time() + 120
    done_at = None
    while time.time() < end:
        if not t.b("script")["running"]:
            done_at = time.time()
            break
        time.sleep(0.5)
    if done_at is None:
        t.b("stopscript")
        still = sum(layers(t, [shaft_box])["water"])
        raise Fail("fill_water_shaft did not finish within 120 s; still wet: %d cells" % still)
    final_water = sum(layers(t, [shaft_box])["water"])
    msg = next((l for l in t.lines() if "TEST fill_water_shaft" in l), None)
    if final_water > 0:
        raise Fail("cells still wet: %d cells hold water (%s)" % (final_water, msg))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s" % msg)
    used = dirt0 - t.count("dirt")
    if used < 6:
        raise Fail("not enough dirt was used: %d used, expected at least 6" % used)
    return "filled 1x1x6 shaft (%d dirt used)" % used


def test_fill_water_submerged_shaft(t):
    """fill_water("dirt") in a 3x3x2 basin over a 1x1x4 submerged shaft."""
    reset_area(t)
    basin_box = (104, -58, 100, 106, -57, 102)
    shaft_box = (105, -62, 101, 105, -59, 101)
    t.cmd("/fill 102 -63 98 108 -57 104 stone",
          "/fill 104 -58 100 106 -57 102 water",
          "/fill 105 -62 101 105 -59 101 water",
          "/fill 102 -56 98 108 -45 104 air",
          "/give @s dirt 64",
          "/tp @s 103 -56 101 90 0")
    time.sleep(1)
    wet_count = sum(layers(t, [basin_box])["water"]) + sum(layers(t, [shaft_box])["water"])
    if wet_count != 22:
        raise Fail("submerged shaft setup failed: %d of 22 cells hold water" % wet_count)
    dirt0 = t.count("dirt")
    t.run("fill-water-submerged-shaft.txt")
    end = time.time() + 150
    done_at = None
    while time.time() < end:
        if not t.b("script")["running"]:
            done_at = time.time()
            break
        time.sleep(0.5)
    if done_at is None:
        t.b("stopscript")
        still = sum(layers(t, [basin_box])["water"]) + sum(layers(t, [shaft_box])["water"])
        raise Fail("fill_water_submerged_shaft did not finish within 150 s; still wet: %d cells" % still)
    final_water = sum(layers(t, [basin_box])["water"]) + sum(layers(t, [shaft_box])["water"])
    msg = next((l for l in t.lines() if "TEST fill_water_submerged_shaft" in l), None)
    if final_water > 0:
        raise Fail("cells still wet: %d cells hold water (%s)" % (final_water, msg))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s" % msg)
    used = dirt0 - t.count("dirt")
    if used < 22:
        raise Fail("not enough dirt was used: %d used, expected at least 22" % used)
    return "filled submerged 1x1x4 shaft + 3x3x2 basin (%d dirt used)" % used


def test_fill_water_submerged_pocket(t):
    """fill_water("dirt") above a submerged air pocket under a solid roof must fill the top without stalling in SINK."""
    reset_area(t)
    top_box = (104, -58, 100, 106, -57, 102)
    bottom_box = (104, -62, 100, 106, -61, 102)
    t.cmd("/fill 102 -63 98 108 -57 104 stone",
          "/fill 104 -62 100 106 -61 102 water",
          "/fill 104 -60 100 106 -60 102 air",
          "/fill 104 -59 100 106 -59 102 dirt",
          "/fill 104 -58 100 106 -57 102 water",
          "/fill 102 -56 98 108 -45 104 air",
          "/give @s dirt 64",
          "/tp @s 103 -56 101 90 0")
    time.sleep(1)
    top_wet = sum(layers(t, [top_box])["water"])
    bot_wet = sum(layers(t, [bottom_box])["water"])
    if top_wet != 18 or bot_wet != 18:
        raise Fail("submerged pocket setup failed: top=%d/18 bot=%d/18" % (top_wet, bot_wet))
    dirt0 = t.count("dirt")
    t.run("fill-water-submerged-pocket.txt")
    end = time.time() + 120
    done_at = None
    while time.time() < end:
        if not t.b("script")["running"]:
            done_at = time.time()
            break
        time.sleep(0.5)
    if done_at is None:
        t.b("stopscript")
        raise Fail("fill_water_submerged_pocket did not finish within 120 s")
    top_final = sum(layers(t, [top_box])["water"])
    if top_final > 0:
        raise Fail("reachable top water still wet: %d/18" % top_final)
    if any("sink stalled:" in l for l in t.lines()):
        raise Fail("sink stalled on submerged air pocket!")
    msg = next((l for l in t.lines() if "TEST fill_water_submerged_pocket" in l), None)
    if not msg or "left=18" not in msg:
        raise Fail("expected left=18 (sealed bottom), got: %s" % msg)
    used = dirt0 - t.count("dirt")
    if used < 18:
        raise Fail("not enough dirt was used: %d used, expected at least 18" % used)
    return "filled 18 reachable top cells without sink stall (%d dirt used)" % used


def _fill_narrow(t, scenario, tag, cells, timeout=150):
    """Runs a fill_water scenario and waits for it; returns (still-wet cells of `cells`, the TEST line)."""
    dirt0 = t.count("dirt")
    t.start_log()
    t.run(scenario)
    end = time.time() + timeout
    while time.time() < end and t.b("script")["running"]:
        time.sleep(0.5)
    if t.b("script")["running"]:
        t.b("stopscript")
        raise Fail("%s did not finish within %d s; still wet: %s" % (tag, timeout, [c for c in cells if "water" in t.block(c)]))
    wet = [c for c in cells if "water" in t.block(c)]
    msg = next((l for l in t.lines() if "TEST " + tag in l), None)
    done = next((l for l in t.lines() if "Water fill done" in l), "")
    if any("stays there, sealed in" in l for l in t.lines()):
        raise Fail("false warning about water sealed in under the selection: %s" % [l for l in t.lines() if "stays there, sealed in" in l][0])
    return wet, msg, done, dirt0 - t.count("dirt")


def test_fill_water_floor_shaft(t):
    """U1 East Airport 2026-12-11: a 1x1 water shaft, 3 deep, going down from the pit floor (its top is in the selection's
    floor layer, the rest below it); the bot stands on the floor beside it. All three cells are filled."""
    reset_area(t)
    t.cmd("/fill 100 -63 96 110 -57 106 stone", "/fill 100 -56 96 110 -45 106 air",
          "/fill 105 -59 101 105 -57 101 water", "/give @s dirt 64", "/tp @s 103 -56 101 -90 0")
    time.sleep(1)
    cells = [(105, y, 101) for y in (-59, -58, -57)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("shaft setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-floor-shaft.txt", "fill_water_floor_shaft", cells)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    return "1x1x3 shaft under the floor filled (%d dirt)" % used


def test_fill_water_floor_shaft_l(t):
    """An L-shaped hole under the pit floor (as at 2843,49,1241): the top cell in the floor layer, a 3-long row of water
    under the floor and one cell deeper. The cells of the selection's column (and the one under it) are filled."""
    reset_area(t)
    t.cmd("/fill 100 -63 96 110 -57 106 stone", "/fill 100 -56 96 110 -45 106 air",
          "/setblock 105 -57 101 water", "/fill 104 -58 101 106 -58 101 water", "/setblock 104 -59 101 water",
          "/give @s dirt 64", "/tp @s 103 -56 101 -90 0")
    time.sleep(1)
    cells = [(105, -57, 101), (105, -58, 101)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("shaft setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-floor-shaft.txt", "fill_water_floor_shaft", cells)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    return "L-shaped hole under the floor: its column filled (%d dirt)" % used


def test_fill_water_floor_shaft_cross(t):
    """Diving off: under a 1x1 hole in the pit floor the water spreads into a cross (all of it outside the selection
    but the middle), so the middle cell has one face to place against, at the bottom of the hole. Looking down the
    hole from beside it, the middle of that face is behind the hole's rim; its far edge is not."""
    reset_area(t)
    t.cmd("/fill 100 -63 96 110 -57 106 stone", "/fill 100 -56 96 110 -45 106 air",
          "/setblock 105 -57 101 water", "/fill 104 -58 101 106 -58 101 water", "/fill 105 -58 100 105 -58 102 water",
          "/give @s dirt 64", "/tp @s 103 -56 101 -90 0")
    time.sleep(1)
    cells = [(105, -57, 101), (105, -58, 101)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("shaft setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-floor-shaft-nodive.txt", "fill_water_floor_shaft", cells)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    return "hole over a cross of water, diving off: filled from the floor (%d dirt)" % used


def _corridor_shaft(t, scenario):
    reset_area(t)
    t.cmd("/fill 100 -63 96 110 -57 106 stone", "/fill 100 -56 96 110 -45 106 air",
          "/fill 100 -56 100 110 -52 100 stone", "/fill 100 -56 102 110 -52 102 stone",
          "/setblock 105 -57 101 water", "/fill 104 -58 101 106 -58 101 water", "/fill 105 -58 100 105 -58 102 water",
          "/give @s dirt 64", "/tp @s 102 -56 101 -90 0")
    time.sleep(1)
    cells = [(105, -57, 101), (105, -58, 101)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("shaft setup failed")
    wet, msg, done, used = _fill_narrow(t, scenario, "fill_water_floor_shaft", cells)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    return used


def test_fill_water_corridor_shaft(t):
    """A 1x1 hole in the floor of a 1-wide corridor, water spreading in a cross under it: the one face to place against
    is at the bottom of the hole, and the bot can stand only beside the hole, along the corridor. Arriving there, its
    eye is short of where the stand was judged from (U1 East Airport 2026-12-11: "0 cells filled" with the bot right
    next to the water): it edges up to the hole, sneaking, and fills it."""
    return "corridor hole filled (%d dirt)" % _corridor_shaft(t, "fill-water-floor-shaft.txt")


def test_fill_water_corridor_shaft_nodive(t):
    """As fill_water_corridor_shaft, diving off: only placing from the floor can do it."""
    return "corridor hole filled without diving (%d dirt)" % _corridor_shaft(t, "fill-water-floor-shaft-nodive.txt")


def test_fill_water_sealed_pocket(t):
    """Water sealed in the pit wall (3 cells) and under its floor (2 cells), no open face (U1 East Airport 2026-12-11):
    the fill opens the wall beside each cell (the floor over it), fills the cell through the hole and closes the hole
    again. The pit stays empty; its wall and floor are whole afterwards."""
    reset_area(t)
    t.cmd("/fill 100 -63 96 110 -55 106 stone", "/fill 100 -54 96 110 -45 106 air",
          "/fill 102 -58 98 106 -55 104 air",
          "/fill 108 -58 101 108 -57 101 water", "/setblock 108 -58 102 water", "/fill 103 -60 99 103 -60 100 water",
          "/give @s dirt 64", "/give @s diamond_pickaxe 1", "/tp @s 104 -58 101 -90 0")
    time.sleep(1)
    cells = [(108, -58, 101), (108, -57, 101), (108, -58, 102), (103, -60, 99), (103, -60, 100)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("pocket setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-sealed-pocket.txt", "fill_water_sealed_pocket", cells, timeout=200)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    holes = [(107, y, z) for y in (-58, -57, -56) for z in (100, 101, 102, 103) if "air" in t.block((107, y, z)) or "water" in t.block((107, y, z))]
    if holes:
        raise Fail("the wall was left open at %s" % holes)
    floor = [(x, -59, z) for x in range(102, 107) for z in range(98, 105) if "air" in t.block((x, -59, z)) or "water" in t.block((x, -59, z))]
    if floor:
        raise Fail("the floor was left open at %s" % floor)
    pit = [(x, y, z) for x in range(102, 107) for y in range(-58, -55) for z in range(98, 105)
           if not t.block((x, y, z)).startswith("minecraft:air")]
    if pit:
        raise Fail("%d cells of the dug pit are not air any more, e.g. %s" % (len(pit), [(c, t.block(c)) for c in pit[:3]]))
    return "5 sealed-in cells filled through the wall and the floor, both closed again (%d dirt)" % used


def _solid(b):
    return not any(k in b for k in ("air", "water"))


def test_fill_water_pocket_buried(t):
    """U1 East Airport 2026-12-11, 3403,1233: two cells of water sealed in the ground, the only stands beside them in an
    air bubble sealed in the ground as well; the bot stands on the surface 13 blocks above. v2.36.0 announced the
    opening, found no path to the bubble and gave up ("0 cells filled"). Now the walk to the stand may dig (never next
    to water): both cells are filled through the holes and the holes closed again."""
    reset_area(t)
    t.cmd("/fill 98 -45 94 112 -40 108 air", "/fill 100 -63 96 110 -46 106 stone",
          "/fill 105 -58 101 106 -58 101 water", "/fill 105 -57 102 106 -56 102 air",
          "/give @s dirt 64", "/give @s diamond_pickaxe 1", "/tp @s 103 -45 101 -90 0")
    time.sleep(1)
    cells = [(105, -58, 101), (106, -58, 101)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("pocket setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-pocket-buried.txt", "fill_water_pocket_buried", cells, timeout=240)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    holes = [c for c in [(105, -58, 102), (106, -58, 102), (105, -57, 101), (106, -57, 101)] if not _solid(t.block(c))]
    if holes:
        raise Fail("left open next to the filled cells: %s" % holes)
    return "2 cells sealed in the ground filled from a bubble dug down to (%d dirt)" % used


def test_fill_water_pocket_ledge(t):
    """U1 East Airport 2026-12-11, 3259,1249: water sealed in the pit wall behind a ledge 6 blocks above the pit floor;
    the only stands are on the ledge. v2.36.0 could not walk there ("0 cells filled, 13 still water"). Now the walk may
    pillar up (as the player allows placing): the cell is filled and the wall closed again."""
    reset_area(t)
    t.cmd("/fill 98 -45 94 112 -40 108 air", "/fill 100 -63 96 110 -46 106 stone", "/fill 102 -59 98 106 -45 104 air",
          "/fill 103 -54 104 105 -54 104 stone", "/setblock 104 -54 105 water",
          "/give @s dirt 64", "/give @s diamond_pickaxe 1", "/tp @s 104 -59 101 0 0")
    time.sleep(1)
    cells = [(104, -54, 105)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("pocket setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-pocket-ledge.txt", "fill_water_pocket_ledge", cells, timeout=240)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    holes = [c for c in [(104, -54, 104), (104, -53, 105), (103, -54, 105), (105, -54, 105)] if not _solid(t.block(c))]
    if holes:
        raise Fail("left open next to the filled cell: %s" % holes)
    return "a cell sealed in the wall behind a ledge 6 up filled (%d dirt)" % used


def test_fill_water_under_rim(t):
    """U1 East Airport 2026-12-11, 2843,1233: a 3x3 block of water under the pit's rim (its top row in the selection's
    floor layer, the rest under it), the rim over it solid. v2.36.0 tried no opening at all ("0 cells filled, 14 still
    water" in 0 s). Now the rim block over each column is broken, the column filled from the bottom up through it and
    the rim put back."""
    reset_area(t)
    t.cmd("/fill 98 -45 94 112 -40 108 air", "/fill 100 -63 96 110 -46 106 stone", "/fill 102 -59 98 106 -45 104 air",
          "/fill 103 -62 105 105 -60 105 water",
          "/give @s dirt 64", "/give @s diamond_pickaxe 1", "/tp @s 104 -59 102 0 0")
    time.sleep(1)
    cells = [(x, y, 105) for x in (103, 104, 105) for y in (-62, -61, -60)]
    if any("water" not in t.block(c) for c in cells):
        raise Fail("pocket setup failed")
    wet, msg, done, used = _fill_narrow(t, "fill-water-under-rim.txt", "fill_water_under_rim", cells, timeout=300)
    if wet:
        raise Fail("cells still wet: %s (%s / %s)" % (wet, msg, done))
    if not msg or "left=0" not in msg:
        raise Fail("script did not report left=0: %s / %s" % (msg, done))
    rim = [(x, -59, 105) for x in (103, 104, 105) if not _solid(t.block((x, -59, 105)))]
    if rim:
        raise Fail("the rim was left open at %s" % rim)
    return "3x3 water under the rim filled column by column, the rim closed again (%d dirt)" % used


def test_fill_water_tunnel_rise(t):
    """U1 East Airport 2026-12-11, 2443,1249 (bots drowned there ~20 times): in a water tunnel under the pit floor, a
    block over the head, the way up one block aside behind a solid block at the feet. v2.36.0 pushed against that block
    until it drowned. Now, not getting anywhere, it breaks what is in the way and comes up."""
    reset_area(t)
    t.cmd("/fill 98 -45 94 112 -40 108 air", "/fill 100 -63 96 110 -46 106 stone", "/fill 102 -59 98 106 -45 104 air",
          "/setblock 104 -60 101 water", "/fill 104 -61 102 104 -60 104 water", "/fill 104 -59 102 104 -59 104 stone",
          "/give @s dirt 64", "/give @s diamond_pickaxe 1", "/tp @s 104.5 -61 102.5 180 0")
    time.sleep(1)
    deaths0 = sum(1 for l in t.b("chatlog 0")["lines"] if "drowned" in l)
    cells = [(104, -60, 101), (104, -61, 102), (104, -60, 102)]
    wet, msg, done, used = _fill_narrow(t, "fill-water-tunnel-rise.txt", "fill_water_tunnel_rise", cells, timeout=150)
    if any("Could not come up" in l for l in t.lines()) or sum(1 for l in t.b("chatlog 0")["lines"] if "drowned" in l) > deaths0:
        raise Fail("did not come up from the tunnel: %s" % done)
    if t.state().get("health", 20) <= 0:
        raise Fail("dead")
    return "came up out of the tunnel (%s)" % done.split("Water fill done:")[-1].strip()


def test_eat(t):
    """on food < 14 ... eat() fires and eats bread."""
    reset_area(t)
    t.cmd("/give @s bread 8")
    t.run("eat.txt")
    t.wait_chat("TEST eat armed", 10)
    t.cmd("/effect give @s minecraft:hunger 60 50 true")
    t.b.wait(lambda: t.state()["food"] < 14, 60, what="food < 14")
    t.cmd("/effect clear @s minecraft:hunger")
    line = t.wait_chat("TEST ate", 40)
    t.b("stopscript")
    bread = t.count("bread")
    if bread >= 8:
        raise Fail("the handler ran but no bread was eaten (%s)" % line)
    return "%s, %d bread left" % (line.split("TEST ", 1)[1], bread)


def test_trade_iron(t, screen="chat", expect_screen="ChatScreen"):
    """Iron blocks from a chest -> ingots (2x2) -> a villager -> an emerald block (table) -> the dump chest, inside a
    walk boundary, without breaking anything and without ever showing a container screen: chat stays open meanwhile.
    The trade's experience orbs are picked up."""
    reset_area(t)
    villager = ('{NoAI:1b,PersistenceRequired:1b,VillagerData:{profession:"minecraft:armorer",level:2,type:"minecraft:plains"},'
                'Offers:{Recipes:[{buy:{id:"minecraft:iron_ingot",count:4},sell:{id:"minecraft:emerald",count:1},maxUses:12,uses:0}]}}')
    t.cmd('/setblock 96 -60 96 chest{Items:[{Slot:0b,id:"minecraft:iron_block",count:6}]}',
          "/setblock 98 -60 96 crafting_table",
          "/setblock 100 -60 96 chest",
          "/fill 108 -60 103 108 -58 105 glass",          # the villager's cell: glass on three sides, open to the west
          "/fill 106 -60 103 107 -58 103 glass", "/fill 106 -60 105 107 -58 105 glass",
          "/summon minecraft:villager 107 -60 104 " + villager)
    before = {(x, y, z): t.block((x, y, z)) for x in range(94, 111, 4) for y in (-61, -60) for z in range(94, 111, 4)}
    t.b("screen " + screen)
    t.run("trade-iron.txt")
    t.wait_chat("TEST trade armed", 15)
    screens = set()

    def done():
        s = t.state()["screen"]
        if s:
            screens.add(s.rsplit(".", 1)[-1])
        return next((l for l in t.lines() if "TEST done" in l), None)
    line = t.b.wait(done, 240, step=0.25, what="chat 'TEST done'")
    traded = next((l for l in t.lines() if "TEST traded" in l), "")
    t.b("screen close")
    if "got=12" not in traded or "soldout=true" not in traded:
        raise Fail("trading went wrong: %s" % traded)
    if "blocks=1" not in line or "in_chest=1" not in line:
        raise Fail("compacting or putting away went wrong: %s" % line)
    bad = {s for s in screens if s != expect_screen}
    if bad:
        raise Fail("another screen was shown: %s" % sorted(bad))
    if expect_screen not in screens:
        raise Fail("the %s did not stay open (seen: %s)" % (expect_screen, sorted(screens)))
    if "xp=0" in traded:
        raise Fail("no experience was picked up: %s" % traded)
    after = {p: t.block(p) for p in before}
    changed = {p: (before[p], after[p]) for p in before if before[p] != after[p]}
    if changed:
        raise Fail("blocks changed: %s" % changed)
    if t.count("iron_ingot") != 6 or t.count("emerald") != 3:
        raise Fail("left over: %d iron ingots, %d emeralds (expected 6 and 3)" % (t.count("iron_ingot"), t.count("emerald")))
    return "%s; %s" % (traded.split("TEST ", 1)[1], line.split("TEST ", 1)[1])


def test_compact_many(t):
    """207 emeralds in four stacks -> 23 emerald blocks on a crafting table in one round (23 per grid slot)."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table",
          "/item replace entity @s inventory.0 with minecraft:emerald 64",
          "/item replace entity @s inventory.1 with minecraft:emerald 64",
          "/item replace entity @s inventory.2 with minecraft:emerald 64",
          "/item replace entity @s inventory.3 with minecraft:emerald 15")
    t.b.wait(lambda: t.count("emerald") == 207, 5, step=0.2, what="207 emeralds in the inventory")
    t.run("compact-many.txt")
    t.wait_chat("TEST compact armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    if "blocks=23" not in line or "left=0" not in line or "have=23" not in line:
        raise Fail("compacting went wrong: %s" % line)
    return line.split("TEST ", 1)[1]


def test_unpack_many(t):
    """42 iron blocks -> 378 ingots in the 2x2 grid with 20 slots full of dirt: must not crawl (it took a minute)."""
    reset_area(t)
    cmds = ["/clear @s", "/item replace entity @s inventory.0 with minecraft:iron_block 42"]
    cmds += ["/item replace entity @s inventory.%d with minecraft:dirt 64" % i for i in range(1, 21)]
    t.cmd(*cmds)
    t.b.wait(lambda: t.count("iron_block") == 42, 5, step=0.2, what="42 iron blocks in the inventory")
    t.run("unpack-many.txt")
    t.wait_chat("TEST unpack armed", 15)
    start = time.time()
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    took = time.time() - start
    if "made=378" not in line or "left=0" not in line or "have=378" not in line:
        raise Fail("unpacking went wrong: %s" % line)
    if took > 15:
        raise Fail("unpacking took %.0f s (expected well under 15 s): %s" % (took, line))
    return "%s in %.1f s" % (line.split("TEST ", 1)[1], took)


def test_compact_rounds(t):
    """600 emeralds -> 66 blocks on a table over two rounds, 6 left over."""
    reset_area(t)
    cmds = ["/clear @s", "/setblock 98 -60 96 crafting_table"]
    cmds += ["/item replace entity @s inventory.%d with minecraft:emerald 64" % i for i in range(9)]
    cmds += ["/item replace entity @s inventory.9 with minecraft:emerald 24"]
    t.cmd(*cmds)
    t.b.wait(lambda: t.count("emerald") == 600, 5, step=0.2, what="600 emeralds in the inventory")
    t.run("compact-rounds.txt")
    t.wait_chat("TEST compact armed", 15)
    start = time.time()
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    took = time.time() - start
    if "blocks=66" not in line or "left=6" not in line or "have=66" not in line:
        raise Fail("compacting went wrong: %s" % line)
    return "%s in %.1f s" % (line.split("TEST ", 1)[1], took)


def test_craft_pistons(t):
    """Planks from logs, ingots and dust from blocks, then 64 pistons from three kinds of planks (one kind per slot)."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table",
          "/item replace entity @s inventory.0 with minecraft:oak_planks 64",
          "/item replace entity @s inventory.1 with minecraft:oak_planks 36",
          "/item replace entity @s inventory.2 with minecraft:spruce_planks 30",
          "/item replace entity @s inventory.3 with minecraft:birch_log 16",
          "/item replace entity @s inventory.4 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.5 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.6 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.7 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.8 with minecraft:iron_block 8",
          "/item replace entity @s inventory.9 with minecraft:redstone_block 8")
    t.b.wait(lambda: t.count("redstone_block") == 8, 5, step=0.2, what="the piston materials in the inventory")
    t.b("own_all")   # Westside only uses owned items: these came from /item
    t.run("craft-pistons.txt")
    t.wait_chat("TEST piston armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    for want in ("planks=64", "ingots=72", "dust=72", "made=64", "have=64", "cobble=0", "wood=2", "iron=8"):
        if want not in line:
            raise Fail("crafting pistons went wrong (%s expected): %s" % (want, line))
    return line.split("TEST ", 1)[1]


def test_craft_note_blocks(t):
    """Planks from logs, dust from blocks, then note blocks from two kinds of planks (8 slots, one kind each)."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table",
          "/item replace entity @s inventory.0 with minecraft:spruce_planks 64",
          "/item replace entity @s inventory.1 with minecraft:spruce_planks 36",
          "/item replace entity @s inventory.2 with minecraft:oak_log 15",
          "/item replace entity @s inventory.3 with minecraft:redstone_block 3")
    t.b.wait(lambda: t.count("redstone_block") == 3, 5, step=0.2, what="the note block materials in the inventory")
    t.b("own_all")   # Westside only uses owned items: these came from /item
    t.run("craft-note-blocks.txt")
    t.wait_chat("TEST noteblock armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    # 100 spruce + 60 oak planks: per slot 20 (5 spruce slots, 3 oak slots), = 20 note blocks; 27 dust - 20 = 7
    for want in ("planks=60", "dust=27", "made=20", "have=20", "wood=0", "red=7"):
        if want not in line:
            raise Fail("crafting note blocks went wrong (%s expected): %s" % (want, line))
    return line.split("TEST ", 1)[1]


def test_craft_observers(t):
    """Dust from blocks, then 40 observers from cobblestone, redstone and quartz over one round."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table",
          "/item replace entity @s inventory.0 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.1 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.2 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.3 with minecraft:cobblestone 64",
          "/item replace entity @s inventory.4 with minecraft:redstone_block 9",
          "/item replace entity @s inventory.5 with minecraft:quartz 40")
    t.b.wait(lambda: t.count("quartz") == 40, 5, step=0.2, what="the observer materials in the inventory")
    t.b("own_all")   # Westside only uses owned items: these came from /item
    t.run("craft-observers.txt")
    t.wait_chat("TEST observer armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 120, step=0.25, what="chat 'TEST done'")
    # 81 dust; 256 cobblestone / 6 slots = 42, quartz 40 -> 40 observers; 16 cobblestone and 1 dust left
    for want in ("dust=81", "made=40", "have=40", "cobble=16", "red=1", "quartz=0"):
        if want not in line:
            raise Fail("crafting observers went wrong (%s expected): %s" % (want, line))
    return line.split("TEST ", 1)[1]


def test_westside_dispensers(t):
    """craft("dispenser", 16, table) with craft_storage/craft_output: fetches logs, string, cobblestone and redstone,
    crafts planks, sticks and bows on the way, puts 16 dispensers into the output chest; the player's own bow stays."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table", "/setblock 100 -60 96 chest",
          '/setblock 96 -60 96 chest{Items:[{Slot:0b,id:"minecraft:cobblestone",count:64},'
          '{Slot:1b,id:"minecraft:cobblestone",count:64},{Slot:2b,id:"minecraft:redstone",count:16},'
          '{Slot:3b,id:"minecraft:string",count:64},{Slot:4b,id:"minecraft:oak_log",count:16}]}',
          "/item replace entity @s inventory.0 with minecraft:bow 1")
    t.b.wait(lambda: t.count("bow") == 1, 5, step=0.2, what="the player's own bow")
    t.run("westside-dispensers.txt")
    t.wait_chat("TEST dispenser armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 180, step=0.25, what="chat 'TEST done'")
    for want in ("made=16", "out=16", "inv=0", "bows=1", "missing=0"):
        if want not in line:
            raise Fail("Westside dispensers went wrong (%s expected): %s" % (want, line))
    return line.split("TEST ", 1)[1]

def test_westside_chain(t):
    """A drawn chain (craft_chain) crafts 9 sticky pistons from iron and redstone blocks in rounds of 4, storing each
    round; the iron nuggets in the supply chest are not in the chain and stay there."""
    reset_area(t)
    t.cmd("/clear @s", "/setblock 98 -60 96 crafting_table", "/setblock 100 -60 96 chest",
          '/setblock 96 -60 96 chest{Items:[{Slot:0b,id:"minecraft:iron_block",count:2},'
          '{Slot:1b,id:"minecraft:redstone_block",count:2},{Slot:2b,id:"minecraft:oak_planks",count:64},'
          '{Slot:3b,id:"minecraft:cobblestone",count:64},{Slot:4b,id:"minecraft:slime_ball",count:16},'
          '{Slot:5b,id:"minecraft:iron_nugget",count:64}]}')
    t.run("westside-chain.txt")
    t.wait_chat("TEST chain armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 240, step=0.25, what="chat 'TEST done'")
    for want in ("made=9", "out=9", "nuggets=64", "inv=0", "missing=0"):
        if want not in line:
            raise Fail("Westside chain went wrong (%s expected): %s" % (want, line))
    return line.split("TEST ", 1)[1]

def test_task_progress(t):
    """progress(25, 100, "widgets"): the bar shows 25 % and "25 / 100 widgets", not how far the script lines are."""
    t.run("task-progress.txt")
    t.wait_chat("TEST progress armed", 15)
    st = t.b.wait(lambda: (lambda s: s if s["runnerRunning"] and s["taskText"] else None)(t.b("imgui")), 5, step=0.2,
                  what="the task progress in the snapshot")
    if st["overallPercent"] != 25 or st["taskText"] != "25 / 100 widgets":
        raise Fail("task progress wrong: %s%% %r" % (st["overallPercent"], st["taskText"]))
    t.wait_chat("TEST done", 15)
    return "%s%% %s" % (st["overallPercent"], st["taskText"])


def test_take_food(t):
    """take(chest, "food", 20) takes any good food (beef, then carrots), never rotten flesh; bread is missing."""
    reset_area(t)
    t.cmd("/clear @s",
          '/setblock 96 -60 96 chest{Items:[{Slot:0b,id:"minecraft:rotten_flesh",count:30},'
          '{Slot:1b,id:"minecraft:cooked_beef",count:12},{Slot:2b,id:"minecraft:carrot",count:30}]}')
    t.run("take-food.txt")
    t.wait_chat("TEST food armed", 15)
    line = t.b.wait(lambda: next((l for l in t.lines() if "TEST done" in l), None), 60, step=0.25, what="chat 'TEST done'")
    if "got=20" not in line or "flesh=0" not in line or "beef=12" not in line or "carrot=8" not in line:
        raise Fail("taking food went wrong: %s" % line)
    if "has no bread" not in line:
        raise Fail("a missing food should fail with 'has no bread': %s" % line)
    return line.split("TEST ", 1)[1]


def test_bot_chat(t):
    """Bot messages go to the bot chat box, not the normal chat; a screenshot shows the box with chat closed."""
    ui_reset(t)
    t.cmd("/say hello from the server chat")
    t.run("bot-chat.txt")
    t.wait_chat("TEST botchat printed", 15)
    shots = []
    for name, screen in (("closed", "close"), ("open", "chat")):
        t.b("screen " + screen)
        time.sleep(1.0)
        fname = "bot-chat-%s.png" % name
        import glob
        for old in glob.glob(os.path.join(mc.REPO, "tmp", "ingame", "w*", "screenshots", fname)):
            os.remove(old)
        t.b("vshot " + fname)
        found = t.b.wait(lambda: (glob.glob(os.path.join(mc.REPO, "tmp", "ingame", "w*", "screenshots", fname)) or [None])[0],
                         10, step=0.25, what="the %s screenshot" % name)
        shots.append(found)
    t.b("screen close")
    return "screenshots " + ", ".join(shots)


def test_trade_iron_inventory(t):
    """The same with the player's inventory open the whole time: the bot keeps working (it does not wait for it)."""
    return test_trade_iron(t, "inventory", "InventoryScreen")


def test_trade_iron_menu(t):
    """The same with the options menu open: single-player does not pause while the bot works."""
    return test_trade_iron(t, "options", "OptionsScreen")


def test_defend(t):
    """on mobs > 0 ... defend() kills a zombie."""
    reset_area(t)
    t.cmd("/give @s diamond_sword 1", "/effect give @s minecraft:resistance 120 4 true", "/time set midnight")
    t.run("defend.txt")
    t.wait_chat("TEST defend armed", 10)
    t.cmd("/summon minecraft:zombie 104 -60 100 {PersistenceRequired:1b}")
    t.b.wait(lambda: t.b("entities zombie 20")["count"] > 0, 5, what="the zombie to appear")
    line = t.wait_chat("TEST defended", 60)
    t.b.wait(lambda: t.b("entities zombie 20")["count"] == 0, 10, what="the zombie to die")
    t.b("stopscript")
    t.cmd("/time set noon")
    return "zombie killed (%s)" % line.split("TEST ", 1)[1]


def test_spawn_at_bed(t):
    """/survival spawn now (what a fleet bot does when it takes a job): walks to the saved bed 14 blocks away, clicks
    it in daylight, and after a death respawns at that bed instead of the old spawn point."""
    reset_area(t)
    bed = (HOME[0] + 10, HOME[1], HOME[2] + 10)
    t.cmd("/spawnpoint @s %d %d %d" % HOME, "/survival respawn on",
          "/setblock %d %d %d red_bed[facing=south,part=foot]" % bed,
          "/setblock %d %d %d red_bed[facing=south,part=head]" % (bed[0], bed[1], bed[2] + 1),
          "/survival bed set %d %d %d" % bed)
    t.start_log()
    t.cmd("/survival spawn now")
    line = t.wait_chat("Respawn point set at the bed", 90)
    st = t.state()
    if abs(st["x"] - bed[0]) > 4 or abs(st["z"] - bed[2]) > 4:
        raise Fail("said set but stands at %.1f, %.1f" % (st["x"], st["z"]))
    t.cmd("/tp @s %d %d %d" % HOME, "/kill @s")
    t.b.wait(lambda: t.state().get("health", 0) > 0, 30, what="the respawn")
    time.sleep(1)
    st = t.state()
    d = max(abs(st["x"] - bed[0]), abs(st["z"] - bed[2]))
    if d > 3:
        t.cmd("/spawnpoint @s %d %d %d" % HOME, "/survival bed clear")
        raise Fail("respawned at %.1f, %.1f, not at the bed %s" % (st["x"], st["z"], bed))
    # Already the respawn point: the server only answers "you can sleep only at night", which also counts.
    t.cmd("/tp @s %d %d %d" % HOME)
    t.start_log()
    t.cmd("/survival spawn now")
    t.wait_chat("Respawn point set at the bed", 90)
    # At night the click puts the bot to bed: it must wake up again at once.
    t.cmd("/spawnpoint @s %d %d %d" % HOME, "/tp @s %d %d %d" % HOME, "/time set midnight")
    t.start_log()
    t.cmd("/survival spawn now")
    t.wait_chat("Respawn point set at the bed", 90)
    time.sleep(2)
    sleeping = t.state()["screen"]   # the in-bed chat screen stays open while the player lies in bed
    sleeping = sleeping if "InBed" in sleeping else None
    t.cmd("/time set noon", "/tp @s %d %d %d" % HOME, "/kill @s")
    t.b.wait(lambda: t.state().get("health", 0) > 0, 30, what="the night respawn")
    time.sleep(1)
    st2 = t.state()
    t.cmd("/spawnpoint @s %d %d %d" % HOME, "/survival bed clear")
    d2 = max(abs(st2["x"] - bed[0]), abs(st2["z"] - bed[2]))
    if sleeping or d2 > 3:
        raise Fail("night click: %s, respawned %.1f blocks from the bed" % (sleeping, d2))
    return "%s; respawned %.1f blocks from the bed; again when already set; at night %.1f" % (line.strip(), d, d2)


def test_death_recover(t):
    """With SurvivalKit's own eat/defence off (the script fights through 'on mobs > 0'), a death pauses the script:
    after the respawn SurvivalKit fights the zombie itself, does not wait for a calm enderman, and the queue carries on."""
    reset_area(t)
    t.cmd("/survival defence off", "/survival eat off", "/survival respawn on", "/survival resume on",
          "/spawnpoint @s %d %d %d" % HOME, "/time set midnight")
    t.run("death-recover.txt")
    t.wait_chat("TEST recover armed", 10)
    t.start_log()
    # the mobs appear while the player is dead (the respawn comes 2 s later), so they are there when recovery checks
    t.cmd("/kill @s",
          "/summon minecraft:zombie %d %d %d {PersistenceRequired:1b}" % (HOME[0] + 4, HOME[1], HOME[2]),
          "/summon minecraft:enderman %d %d %d {PersistenceRequired:1b,NoAI:1b}" % (HOME[0] + 9, HOME[1], HOME[2] + 3))
    t.wait_chat("Once you are healthy", 20)
    t.b.wait(lambda: t.state().get("health", 0) > 0, 30, what="the respawn")
    t.cmd("/give @s diamond_sword 1", "/effect give @s minecraft:resistance 120 4 true")
    line = t.wait_chat("the queue carries on", 90)
    zombies = t.b("entities zombie 20")["count"]
    stopped = next((l for l in t.lines() if "script stopped" in l.lower()), None)
    running = t.b("script")["running"]
    t.b("stopscript")
    t.cmd("/kill @e[type=enderman]", "/kill @e[type=zombie]", "/time set noon",
          "/survival defence on", "/survival eat on")
    if stopped or not running:
        raise Fail("the script stopped instead of carrying on: %s" % stopped)
    if zombies:
        raise Fail("resumed while the zombie was still alive (%s)" % line)
    return "zombie fought after the respawn, enderman ignored, queue carried on"


def test_death_unlimited(t):
    """/survival maxdeaths 0 (keep-inventory servers): four deaths in a row never stop the script."""
    reset_area(t)
    t.cmd("/survival maxdeaths 0", "/survival respawn on", "/survival resume on", "/spawnpoint @s %d %d %d" % HOME)
    t.run("death-recover.txt")
    t.wait_chat("TEST recover armed", 10)
    t.start_log()
    try:
        for i in range(4):
            mark = len([l for l in t.lines() if "the queue carries on" in l])
            t.cmd("/kill @s")
            t.b.wait(lambda: len([l for l in t.lines() if "the queue carries on" in l]) > mark, 30,
                     what="the queue to carry on after death %d" % (i + 1))
        loop = next((l for l in t.lines() if "times within 10 minutes" in l), None)
        running = t.b("script")["running"]
    finally:
        t.b("stopscript")
        t.cmd("/survival maxdeaths 2")
    if loop or not running:
        raise Fail("the script stopped after repeated deaths: %s" % loop)
    return "4 deaths, resumed after each one"


def roads_setup(t, wall=False):
    """A stone strip from x 104 to 404 (z 99..103) as the A1 test road, loaded into Harlem; optionally an obsidian wall
    across it at x 250 that the road may not break through."""
    reset_area(t)
    # the road runs far beyond the loaded area: without forceload the fills there fail ("not loaded")
    t.cmd("/forceload add 96 88 424 112")
    t.cmd("/fill 104 -61 99 404 -61 103 stone", "/fill 104 -60 95 420 -55 107 air",
          "/fill 405 -61 92 420 -61 107 grass_block")
    if wall:
        t.cmd("/fill 250 -60 97 250 -57 105 obsidian")
        if t.block((250, -59, 101)) != "minecraft:obsidian":
            raise Fail("the wall was not built: %s" % t.block((250, -59, 101)))
    t.cmd("/tp @s %d %d %d 0 0" % HOME)
    r = t.b("roads load " + os.path.join(SCEN, "roads-a1.json"))
    if not r.get("ok"):
        raise Fail("could not load the test roads: %s" % r)


def roads_run(t, timeout=240):
    """Runs the trip; returns the road state seen while riding and at the end."""
    t.start_log()
    before = t.b("roads state")
    t.run("roads-ride.txt")
    seen_active = False
    plan = ""
    end = time.time() + timeout
    while time.time() < end:
        st = t.b("roads state")
        if st.get("active"):
            seen_active = True
            plan = plan or st.get("plan", "")
        if any("TEST roads arrived" in l for l in t.lines()):
            break
        time.sleep(0.5)
    else:
        raise Fail("the trip did not end within %d s (road state %s)" % (timeout, t.b("roads state")))
    line = next(l for l in t.lines() if "TEST roads arrived" in l)
    after = t.b("roads state")
    s = t.state()
    dist = ((s["x"] - 410.5) ** 2 + (s["z"] - 96.5) ** 2) ** 0.5
    return before, after, seen_active, plan, line, dist


def test_roads_ride(t):
    """Harlem: goto 310 blocks along an Autobahn takes the road (on ramp, ride, off ramp) and arrives."""
    roads_setup(t)
    before, after, seen, plan, line, dist = roads_run(t)
    if after["trips"] <= before["trips"] or after["entries"] <= before["entries"]:
        raise Fail("the bot did not take the road (state %s, plan %r)" % (after, plan))
    if dist > 3:
        raise Fail("ended %.1f blocks from the goal (%s)" % (dist, line))
    if after["blocked"] != before["blocked"]:
        raise Fail("the free road was reported blocked: %s" % after)
    return "rode A1 (%s), arrived %.1f blocks from the goal" % (plan, dist)


def test_roads_blocked(t):
    """Harlem: a wall across the road (no breaking on it) is reported, the piece degraded, and the bot still arrives."""
    roads_setup(t, wall=True)
    before, after, seen, plan, line, dist = roads_run(t, timeout=300)
    if after["blocked"] <= before["blocked"] or after["reports"] < 1 or after["degraded"] < 1:
        raise Fail("the wall was not reported (state %s)" % after)
    if dist > 3:
        raise Fail("ended %.1f blocks from the goal (%s)" % (dist, line))
    return "wall reported (%d degraded), arrived %.1f blocks from the goal" % (after["degraded"], dist)


def test_roads_bridge(t):
    """Harlem: on a bridge 12 blocks up, blocked ahead and then behind too, the bot stays on the deck; once the
    way back is free it goes back to the ramp, takes the ground and arrives. It never falls and loses no health."""
    reset_area(t)
    deck = -48
    t.cmd("/forceload add 96 88 424 112", "/fill 104 -61 88 420 -61 112 grass_block")
    for y in range(-60, -40, 6):
        t.cmd("/fill 104 %d 90 420 %d 111 air" % (y, min(y + 5, -41)))
    t.cmd("/fill 116 %d 100 392 %d 102 stone" % (deck - 1, deck - 1))
    for i in range(1, 12):
        for x in (104 + i, 404 - i):
            t.cmd("/fill %d -60 100 %d %d 102 stone" % (x, x, -61 + i))
    wall = "/fill %d %d 100 %d %d 102 %s"
    t.cmd(wall % (190, deck, 190, deck + 3, "obsidian"), "/tp @s %d %d %d 0 0" % HOME)
    if t.block((190, deck, 101)) != "minecraft:obsidian" or t.block((300, deck - 1, 101)) != "minecraft:stone":
        raise Fail("the bridge was not built")
    xs = [104, 116, 180, 200, 300, 392, 404]
    pts = [{"x": x, "y": -60 if x in (104, 404) else deck, "z": 101} for x in xs]
    seg = [{"width": 3, "headroom": 3, "status": "OPEN", "type": k, "noAccess": True} for k in ["STAIRS"] + ["BRIDGE"] * 4 + ["STAIRS"]]
    db = {"schema": 2, "revision": 1, "roads": [{
        "id": "b1", "name": "B1", "roadClass": "BUNDESSTRASSE", "dimension": "minecraft:overworld", "status": "OPEN", "flags": {},
        "access": [], "carriageways": [{"id": "b1/0", "vertices": pts, "segments": seg}]}]}
    path = os.path.abspath(os.path.join("tmp", "ingame", "roads-bridge-%d.json" % os.getpid()))
    with open(path, "w", encoding="utf-8") as out:
        json.dump(db, out)
    if not t.b("roads load " + path).get("ok"):
        raise Fail("could not load the bridge")
    t.start_log()
    t.run("roads-ride.txt")
    shut = None      # when the way back was shut
    stuck = opened = back = False
    far = 0
    end = time.time() + 300
    while time.time() < end and not any("TEST roads arrived" in l for l in t.lines()):
        s = t.state()
        x, y = s["x"], s["y"]
        far = max(far, x if not back else 0)
        if shut is None and x > 150:
            t.cmd(wall % (130, deck, 130, deck + 3, "obsidian"))
            shut = time.time()
        if shut and not back and 117 < x < 391 and y < deck - 0.9:
            raise Fail("left the bridge over its side at x %.1f, y %.1f" % (x, y))
        stuck = stuck or t.b("roads state")["stuck"]
        if stuck and not opened and time.time() - shut > 25:
            if not 130 < x < 190:
                raise Fail("not between the two walls: x %.1f" % x)
            t.cmd(wall % (130, deck, 130, deck + 3, "air"))
            opened = True
        back = back or opened and x < 117
        time.sleep(0.15)
    s = t.state()
    dist = ((s["x"] - 410.5) ** 2 + (s["z"] - 96.5) ** 2) ** 0.5
    state = t.b("roads state")
    if not (stuck and opened and back):
        raise Fail("stuck %s, freed %s, back at the ramp %s; at %.0f %.0f %.0f, state %s" % (stuck, opened, back, s["x"], s["y"], s["z"], state))
    if dist > 3 or s["health"] < 20:
        raise Fail("%.1f blocks from the goal, health %.0f" % (dist, s["health"]))
    return "waited between two walls, went back to the ramp, arrived unhurt (%d reported)" % state["degraded"]


def test_roads_draw(t):
    """Roads are drawn with the pen in the world: a click never hits a block, points snap to the middle, the finder follows
    the surface, a bridge is painted, a path leads through a door to a chest, the draft survives leaving the world, and a
    bot then uses what was published (opens the door and closes it again)."""
    reset_area(t, "creative")
    t.cmd("/forceload add 96 88 224 180",
          "/fill 104 -61 99 200 -61 103 stone", "/fill 196 -61 99 200 -61 160 stone",      # a road with a corner
          "/fill 104 -60 90 210 -57 165 air", "/fill 108 -61 104 108 -61 120 stone_bricks",  # a path to a small house
          "/fill 104 -61 112 114 -57 122 oak_planks hollow", "/setblock 108 -60 112 oak_door[facing=south,half=lower]",
          "/setblock 108 -59 112 oak_door[facing=south,half=upper]", "/fill 105 -61 113 113 -61 121 stone_bricks",
          "/setblock 112 -60 120 chest", "/tp @s 110 -52 96 0 0")
    b = t.b
    b("roads clear")
    b("roads fly")

    def draft():
        return b("roads draft")

    def press(key, alt=False):
        before = draft()
        b("roads press %s%s" % (key, " alt" if alt else ""))
        time.sleep(0.3)
        return before

    def click(x, z, y=-61, alt=False, block=False):
        b("roads look %d %d %d%s" % (x, y, z, " block" if block else ""))
        time.sleep(0.15)
        press("left", alt)
        d = draft()
        log("   click %d %d: %s" % (x, z, d["message"]))
        return d

    def road(d, name):
        r = next((r for r in d["roads"] if r["name"] == name), None)
        if r is None:
            raise Fail("no road %s in the draft: %s" % (name, d))
        return r

    b.cmd("/roads pen")
    time.sleep(1.5)   # the chunks around are looked at
    d = click(110, 102)
    if not d["on"] or "110 -60 101" not in road(d, "S1")["points"]:
        raise Fail("the first point did not snap to the middle: %s" % d)
    if t.block((110, -61, 102)) != "minecraft:stone":
        raise Fail("the click broke a block")
    d = click(150, 100)
    r = road(d, "S1")
    if r["length"] != 40 or "NORMAL:5" not in r["types"]:
        raise Fail("second point: %s" % r)
    t.cmd("/tp @s 185 -45 115 0 0")
    b("roads fly")
    time.sleep(3)
    click(198, 155, alt=True)
    b.wait(lambda: "Suggestion" in draft()["help"], 30, what="the finder (%s)" % draft())
    b("vshot roads-finder.png")
    d = click(198, 155)
    r = road(d, "S1")
    if not 125 < r["length"] < 150:
        raise Fail("the finder did not follow the road: %s" % r)
    press("undo")
    if road(draft(), "S1")["length"] != 40:
        raise Fail("undo: %s" % draft())
    press("redo")
    press("right")
    press("2")
    click(170, 101)
    d = click(185, 101)
    if "BRIDGE:5" not in road(d, "S1")["types"]:
        raise Fail("the bridge was not painted: %s" % d)
    press("3")
    d = click(198, 130)
    if road(d, "S1")["access"] != 1:
        raise Fail("no access point: %s" % d)
    b("vshot roads-sections.png")
    # a path through the door
    t.cmd("/tp @s 100 -50 106 0 0")
    b("roads fly")
    time.sleep(1.5)
    press("1")
    press("1")
    if "Path" not in draft()["title"]:
        raise Fail("the class did not change: %s" % draft()["title"])
    click(108, 101)
    click(108, 110)
    t.cmd("/tp @s 109 -58 116 0 0")   # inside the house
    b("roads fly")
    time.sleep(0.5)
    click(108, 114)
    d = click(111, 120)
    press("right")
    d = draft()
    if d["junctions"] != 1:
        raise Fail("the path did not join the road: %s" % d)
    press("9")
    d = click(112, 120, y=-60)
    if not d["destinations"] or not d["destinations"][0].endswith("ends 1"):
        raise Fail("the chest is no destination of the path: %s" % d)
    d = click(108, 112, y=-60, block=True)
    if road(d, "P1")["doors"] != 1:
        raise Fail("the door was not taken: %s" % d)
    b("vshot roads-path.png")
    # the draft is still there after leaving the world
    time.sleep(1.5)
    want = [(r["name"], r["length"], r["types"], r["doors"]) for r in draft()["roads"]]
    press("right")
    world = getattr(t, "world", mc.WORLD)
    b("leave")
    time.sleep(3)
    fresh_world(t, world)
    b.wait(lambda: b("state").get("world") is not False, 30)
    d = b.wait(lambda: (lambda x: x if x["roads"] else None)(draft()), 20, what="the draft after coming back")
    if [(r["name"], r["length"], r["types"], r["doors"]) for r in d["roads"]] != want:
        raise Fail("the draft changed while away: %s, was %s" % (d["roads"], want))
    answer = b("roads publish")["answer"]
    if '"ok":true' not in answer or not draft()["empty"]:
        raise Fail("publishing: %s" % answer)
    t.cmd("/gamemode survival", "/tp @s 150 -60 96 0 0")
    t.start_log()
    t.run("roads-door.txt")
    line = t.wait_chat("TEST door arrived", 90)
    back = t.wait_chat("TEST door back", 90)
    if "true" not in line or "true" not in back:
        raise Fail("the trip through the door: %s / %s" % (line, back))
    if "open=true" in t.b("blockstate 108 -60 112")["state"]:
        raise Fail("the door was left open")
    if t.block((108, -60, 112)) != "minecraft:oak_door" or b("roads state")["trips"] < 2:
        raise Fail("the path was not used: %s" % b("roads state"))
    return "drawn, kept, published; a bot went through the door and back (%s)" % b("roads state")["trips"]


def test_roads_record(t):
    """A road is recorded while flying over it (the line is the road's, not the player's), a teleport pauses, and the test
    ride along the draft marks the wall that stands on it and nothing else."""
    reset_area(t, "creative")
    b = t.b
    t.cmd("/forceload add 96 88 224 180", "/fill 104 -60 95 200 -55 107 air", "/fill 104 -61 99 200 -61 103 stone", "/tp @s 106 -45 102 0 0")
    b("roads clear")
    b("roads fly")
    b("roads record BUNDESSTRASSE")
    time.sleep(3)
    for x in range(106, 197, 10):
        t.b.cmd("/tp @s %d -45 %d" % (x, 100 + x // 10 % 4))   # off the middle now and then
        b("roads fly")
        time.sleep(0.4)
        if x == 146:
            t.b.cmd("/roads mark both")
    t.b.cmd("/tp @s 100 -45 180")
    time.sleep(0.5)
    t.start_log()
    t.cmd("/roads stop")
    d = b("roads draft")
    r = d["roads"][0] if d["roads"] else None
    if not r or r["name"] != "B1" or not 85 <= r["length"] <= 95 or "-60 101" not in r["points"] or r["access"] != 1:
        raise Fail("recorded: %s" % d)
    if any(p.split()[1:] != ["-60", "101"] for p in r["points"].strip("[]").split(", ")):
        raise Fail("the recorded line is not in the middle of the road: %s" % r["points"])
    t.cmd("/fill 150 -60 97 150 -57 105 obsidian", "/fill 150 -60 60 150 -40 96 obsidian", "/fill 150 -60 106 150 -40 140 obsidian",
          "/gamemode survival", "/tp @s 106 -60 101 0 0")
    b("roads ride B1")
    b.wait(lambda: not b("roads ride")["running"], 240, what="the test ride (%s)" % b("roads ride"))
    trouble = b("roads ride")["trouble"]
    t.cmd("/fill 150 -60 60 150 -40 140 air")
    if not trouble or any(int(x.split()[0]) < 146 for x in trouble):
        raise Fail("the wall at x 150 was not found, or something else was: %s" % trouble)
    return "recorded %d blocks from the air, test ride marked %s" % (r["length"], trouble[0])


def test_midtown_smoke(t):
    """The script language runs on Midtown engine."""
    t.run("midtown-smoke.txt")
    t.wait_chat("TEST midtown_smoke engine=midtown", 15)
    t.script_done(10)
    return "midtown smoke passed"


def test_midtown_eat(t):
    """on food < 14 ... eat() fires and eats bread under Midtown."""
    reset_area(t)
    t.cmd("/give @s bread 8")
    t.run("midtown-eat.txt")
    t.wait_chat("TEST midtown_eat armed", 10)
    t.cmd("/effect give @s minecraft:hunger 60 50 true")
    t.b.wait(lambda: t.state()["food"] < 14, 60, what="food < 14")
    t.cmd("/effect clear @s minecraft:hunger")
    line = t.wait_chat("TEST midtown_ate", 40)
    t.b("stopscript")
    bread = t.count("bread")
    if bread >= 8:
        raise Fail("the handler ran but no bread was eaten (%s)" % line)
    return "%s, %d bread left" % (line.split("TEST ", 1)[1], bread)


def test_midtown_defend(t):
    """on mobs > 0 ... defend() kills a zombie under Midtown."""
    reset_area(t)
    t.cmd("/give @s diamond_sword 1", "/effect give @s minecraft:resistance 120 4 true", "/time set midnight")
    t.run("midtown-defend.txt")
    t.wait_chat("TEST midtown_defend armed", 10)
    t.cmd("/summon minecraft:zombie 104 -60 100 {PersistenceRequired:1b}")
    t.b.wait(lambda: t.b("entities zombie 20")["count"] > 0, 5, what="the zombie to appear")
    line = t.wait_chat("TEST midtown_defended", 60)
    t.b.wait(lambda: t.b("entities zombie 20")["count"] == 0, 10, what="the zombie to die")
    t.b("stopscript")
    t.cmd("/time set noon")
    return "zombie killed (%s)" % line.split("TEST ", 1)[1]


def test_clear_resume(t):
    """clear_area() is interrupted by eat() and carries on at the same stop instead of starting over."""
    reset_area(t)
    t.cmd("/queue area delete pit_stairs")   # clear_shaft's stair shaft overlaps this strip
    t.cmd("/fill 102 -60 92 108 -59 112 dirt", "/give @s diamond_shovel 1", "/give @s bread 8")
    t.run("clear-resume.txt")
    t.wait_chat("TEST clear armed", 10)
    t.wait_chat("Clearing the area from the top", 10)
    time.sleep(4)   # let it break a few blocks first
    t.cmd("/effect give @s minecraft:hunger 60 50 true")
    t.b.wait(lambda: t.state()["food"] < 14, 60, what="food < 14")
    t.cmd("/effect clear @s minecraft:hunger")
    t.wait_chat("TEST ate", 40)
    line = t.wait_chat("TEST cleared", 240)
    lines = t.lines()
    # the strip may be dug in chunks, each starting "from the top": what counts is that the dig eating
    # interrupted carries on instead of starting over
    ate = next((i for i, l in enumerate(lines) if "TEST ate" in l), None)
    after = [l for l in lines[ate + 1:] if "Carrying on clearing" in l or "Clearing the area from the top" in l] if ate is not None else []
    if not after or "Carrying on clearing" not in after[0]:
        raise Fail("no 'Carrying on clearing' after eating: it did not resume (%s)" % (after[:1] or line))
    solid = [(x, y, z) for x in range(102, 109) for y in (-60, -59) for z in range(92, 113)
             if "air" not in t.block((x, y, z))]
    if solid:
        raise Fail("%d blocks left in the strip, e.g. %s (%s)" % (len(solid), solid[:5], line))
    if "left=0" not in line:
        raise Fail("clear_area did not return 0: " + line)
    return "strip cleared, resumed once eating was done (%s)" % after[0].split("] ", 1)[-1][:80]


def test_clear_shaft(t):
    """A dirt tower (8 x 8 x 9) is dug out from the top with a 3 x 3 stair shaft in one corner. Eating halfway must
    leave the hole by the stairs (standing at the top again), the shaft stays, and its steps are carved."""
    reset_area(t)
    t.cmd("/fill 104 -60 92 111 -52 99 dirt", "/give @s diamond_shovel 1", "/give @s bread 8",
          "/tp @s 109 -51 97 0 0")
    time.sleep(1)
    t.run("clear-shaft.txt")
    t.wait_chat("TEST shaft armed", 10)
    t.wait_chat("Clearing the area from the top", 10)
    try:
        return clear_shaft_run(t)
    finally:
        t.cmd("/queue area delete pit_stairs")   # a saved stairs area would turn later digs here into shaft digs


def clear_shaft_run(t):
    t.wait_chat("Stair shaft 'pit_stairs'", 10)
    # a few layers down first (a fixed wait was sometimes not enough: then there was no hole to climb out of)
    t.b.wait(lambda: t.state()["y"] < -54.5, 120, what="the bot to be 3 layers down")
    t.cmd("/effect give @s minecraft:hunger 60 50 true")
    t.b.wait(lambda: t.state()["food"] < 14, 60, what="food < 14")
    t.cmd("/effect clear @s minecraft:hunger")
    ate = t.wait_chat("TEST shaft ate", 120)
    lines = t.lines()
    if not any("Climbing out of the hole by the stair shaft" in l for l in lines):
        raise Fail("it did not climb out by the stairs before eating (%s)" % ate)
    import re
    nums = re.findall(r"-?\d+(?:\.\d+)?", ate.split("at=", 1)[-1])
    if len(nums) < 3 or float(nums[1]) < -52.5:
        raise Fail("not back at the top when the eat handler ran: %s" % ate)
    line = t.wait_chat("TEST shaft cleared", 480)
    if "left=0" not in line:
        raise Fail("clear_area did not return 0: " + line)
    # everything outside the shaft is gone
    solid = [(x, y, z) for x in range(104, 112) for y in range(-60, -51) for z in range(92, 100)
             if not (104 <= x <= 106 and 92 <= z <= 94) and "air" not in t.block((x, y, z))]
    if solid:
        raise Fail("%d blocks left outside the shaft, e.g. %s" % (len(solid), solid[:5]))
    # the centre pillar of the shaft stays
    for y in range(-60, -52):
        if "air" in t.block((105, y, 93)):
            raise Fail("the shaft's centre pillar was mined at y=%d" % y)
    # a staircase: step n stands on the ring cell n mod 8, one lower each, three high, with a floor under it
    ring = [(104, 92), (105, 92), (106, 92), (106, 93), (106, 94), (105, 94), (104, 94), (104, 93)]
    for n in range(0, 10):
        x, z = ring[n % 8]
        feet = -51 - n
        if feet < -60:
            break
        for y in (feet, feet + 1):
            if "air" not in t.block((x, y, z)):
                raise Fail("step %d is not carved at %d %d %d" % (n, x, y, z))
        if "air" in t.block((x, feet - 1, z)):
            raise Fail("step %d has no floor at %d %d %d" % (n, x, feet - 1, z))
    return "tower dug, climbed out by the stairs to y=%s, shaft left standing with 10 steps" % nums[1]


def test_clear_overnight_stress(t):
    """Multi-layer 10x4x10 clear_area with on full->dump, on restock_needed->restock, on bed_time->sleep, on mobs->defend, on food->eat."""
    new_world(t, "clear-overnight-stress", kit=False)
    t.cmd("/setblock 96 -60 95 minecraft:white_bed[part=foot,facing=south]",
          "/setblock 96 -60 96 minecraft:white_bed[part=head,facing=south]")
    # Put bed at 96 -60 95 (foot) and 95 -60 95? No, avoid colliding with return_chest at 96 -60 96:
    t.cmd("/setblock 96 -60 95 air", "/setblock 96 -60 96 air",
          "/setblock 96 -60 94 minecraft:white_bed[part=head,facing=north]",
          "/setblock 96 -60 95 minecraft:white_bed[part=foot,facing=north]")
    eff = '{"minecraft:efficiency":5}'
    chest_with(t, (96, -60, 97), [("diamond_pickaxe[enchantments=%s]" % eff, 1)] * 2
                                 + [("diamond_shovel[enchantments=%s]" % eff, 1)] * 2
                                 + [("diamond_sword", 1), ("bread", 32)])
    chest_with(t, (96, -60, 96), [])
    chest_with(t, (96, -60, 99), [])
    fill(t, (102, -60, 102, 109, -59, 109), "stone")
    fill(t, (102, -58, 102, 109, -58, 109), "dirt")
    fill(t, (102, -57, 102, 109, -57, 109), "gravel")
    t.cmd("/give @s diamond_pickaxe[damage=1530,enchantments=%s] 1" % eff,
          "/give @s diamond_shovel[enchantments=%s] 1" % eff,
          "/give @s diamond_sword 1",
          "/give @s bread 16",
          "/give @s cobblestone 1728",
          "/give @s rotten_flesh 128",
          "/tp @s 101 -57 101 0 0")
    time.sleep(1)

    t.run("clear-overnight-stress.txt")
    t.wait_chat("TEST stress armed", 15)
    t.wait_chat("TEST stress restocked", 60)

    # Trigger bed_time -> sleep
    t.cmd("/time set night")
    t.wait_chat("TEST stress slept", 90)
    t.cmd("/time set noon")

    # Trigger hunger -> eat
    t.cmd("/effect give @s minecraft:hunger 15 50 true")
    t.b.wait(lambda: t.state()["food"] < 18, 40, what="food < 18")
    t.cmd("/effect clear @s minecraft:hunger")
    t.wait_chat("TEST stress ate", 40)

    # Trigger zombie -> defend (daytime so bed_time doesn't race with defend)
    t.cmd("/summon minecraft:zombie 101 -60 101 {PersistenceRequired:1b}")
    t.wait_chat("TEST stress defended", 60)

    line = wait_marker_or_end(t, "TEST stress done", 480)
    t.script_done(60)
    if "left=0" not in line:
        raise Fail("clear_area did not finish cleanly: %s" % line)
    solid = [(x, y, z) for x in range(102, 110) for y in range(-60, -56) for z in range(102, 110)
             if "air" not in t.block((x, y, z))]
    if solid:
        raise Fail("%d blocks left in area, e.g. %s" % (len(solid), solid[:5]))
    dumped = sum("TEST stress dumped" in l for l in t.lines())
    if dumped < 1:
        raise Fail("expected at least 1 dump interruption, got %d" % dumped)
    return "256 blocks cleared with restock, sleep, eat, defend, %dx dump" % dumped


def test_dump(t):
    """dump() keeps only what the want-list asks for (the better copy) and good food; junk and the hotbar go."""
    reset_area(t)
    t.cmd("/setblock 102 -60 100 chest",
          "/give @s cobblestone 64",                       # lands in the hotbar
          "/give @s diamond_shovel[damage=1000] 1", "/give @s diamond_shovel 1",
          "/give @s iron_shovel 1", "/give @s bow 1", "/give @s leather_chestplate 1",
          "/give @s rotten_flesh 10", "/give @s bread 8", "/give @s golden_apple 1")
    t.run("dump.txt")
    t.wait_chat("TEST dumped", 60)
    expect = {"diamond_shovel": 1, "iron_shovel": 0, "bow": 0, "leather_chestplate": 0, "rotten_flesh": 0,
              "cobblestone": 0, "bread": 8, "golden_apple": 1}
    got = {k: t.count(k) for k in expect}
    wrong = {k: (got[k], v) for k, v in expect.items() if got[k] != v}
    if wrong:
        raise Fail("inventory after dump (have, expected): %s" % wrong)
    return "kept 1 diamond shovel, bread and the golden apple; junk and the hotbar's cobblestone went into the chest"


# ------------------------------------------------------------------ schematic builder (Litematica placement + Midtown)

SCHEM_ORIGIN = (108, -60, 108)
SCHEM_SIZE = (5, 3, 5)


def schem_model():
    """The test schematic: stone floor, cobblestone walls 2 high, stairs and slabs at the corners, a wall torch,
    one redstone dust inside. Everything else inside is air."""
    b = {}
    for x in range(5):
        for z in range(5):
            b[(x, 0, z)] = "minecraft:stone"
            ring = x in (0, 4) or z in (0, 4)
            corner = x in (0, 4) and z in (0, 4)
            if ring and not corner:
                b[(x, 1, z)] = "minecraft:cobblestone"
                b[(x, 2, z)] = "minecraft:cobblestone"
            if corner:
                face = {(0, 0): "north", (4, 0): "east", (0, 4): "south", (4, 4): "west"}[(x, z)]
                half = "top" if (x + z) % 8 == 0 else "bottom"   # (0,0) and (4,4) upside down
                b[(x, 1, z)] = "minecraft:oak_stairs[facing=%s,half=%s,shape=straight,waterlogged=false]" % (face, half)
                b[(x, 2, z)] = "minecraft:oak_slab[type=%s,waterlogged=false]" % ("top" if (x, z) == (0, 0) else "bottom")
    b[(3, 2, 0)] = "minecraft:oak_log[axis=x]"
    b[(2, 2, 1)] = "minecraft:wall_torch[facing=south]"
    b[(2, 1, 2)] = "minecraft:redstone_wire[east=none,north=none,power=0,south=none,west=none]"
    return b


def prepare_schem():
    """The schematic file and Litematica's placement file for the testing world (before the game starts)."""
    sch = os.path.join(mc.PROFILE, "schematics", "manhattan-test-house.litematic")
    litematic.write(sch, "manhattan-test-house", SCHEM_SIZE, schem_model())
    cfgdir = os.path.join(mc.PROFILE, "config", "litematica")
    os.makedirs(cfgdir, exist_ok=True)
    with open(os.path.join(cfgdir, "litematica_%s_dim_minecraft_overworld.json" % mc.WORLD), "w", encoding="utf-8") as f:
        f.write(litematic.placements_json([("test house", sch, SCHEM_ORIGIN, "NONE", "NONE", True)]))


def schem_supplies(t):
    t.cmd("/give @s stone 64", "/give @s cobblestone 64", "/give @s oak_stairs 8", "/give @s oak_slab 8",
          "/give @s torch 8", "/give @s redstone 8", "/give @s dirt 64", "/give @s oak_log 8", "/give @s diamond_pickaxe 1")


def schem_wrong(t, ignore=()):
    """Positions whose block differs from the model: [(pos, wanted, got)]. Air for every position the model leaves empty."""
    return model_diff(t, SCHEM_ORIGIN, SCHEM_SIZE, schem_model(), ignore=ignore)


def model_diff(t, origin, size, model, region=None, ignore=()):
    """Blocks of the region (default: the box of the model) that differ from it: [(pos, wanted, got)].
    Inside the box the model's block is wanted (facing, half, type and axis are compared too), outside it air."""
    sx, sy, sz = size
    if region is None:
        region = ((origin[0], origin[1], origin[2]), (origin[0] + sx - 1, origin[1] + sy - 1, origin[2] + sz - 1))
    (x1, y1, z1), (x2, y2, z2) = region
    bad = []
    for x in range(x1, x2 + 1):
        for y in range(y1, y2 + 1):
            for z in range(z1, z2 + 1):
                pos = (x, y, z)
                if pos in ignore:
                    continue
                lx, ly, lz = x - origin[0], y - origin[1], z - origin[2]
                inside = 0 <= lx < sx and 0 <= ly < sy and 0 <= lz < sz
                want_full = model.get((lx, ly, lz), "minecraft:air") if inside else "minecraft:air"
                want = want_full.split("[")[0]
                got = t.block(pos).split("|")[0]
                if got != want:
                    bad.append((pos, want.replace("minecraft:", ""), got.replace("minecraft:", "")))
                elif "[" in want_full:
                    props = dict(kv.split("=") for kv in want_full.split("[")[1][:-1].split(","))
                    st = t.b("blockstate %d %d %d" % pos)["state"]
                    have = dict(kv.split("=") for kv in st.split("[")[1][:-1].split(",")) if "[" in st else {}
                    for k, v in props.items():
                        if k in ("shape", "waterlogged", "power", "north", "east", "south", "west"):
                            continue
                        if have.get(k) != v:
                            bad.append((pos, "%s %s=%s" % (want.replace("minecraft:", ""), k, v), "%s=%s" % (k, have.get(k))))
    return bad


def schem_run(t, scenario, timeout=240):
    t.run(scenario)
    t.b.wait(lambda: not t.b("script")["running"], timeout, step=1, what="the schematic build to end")
    return next((l for l in t.lines() if "TEST schem" in l), "(no TEST line)")


def schem_report(t):
    t.start_log()
    t.cmd("/schem check 1 fix")
    time.sleep(1)
    return [l.split("] ", 1)[-1] for l in t.lines() if "Check " in l or "wants" in l]


def test_schem_list(t):
    """/schem list finds the placement from Litematica (live or its config file), /schem materials and check run."""
    reset_area(t)
    schem_supplies(t)
    t.start_log()
    t.cmd("/schem list")
    time.sleep(1)
    lines = t.lines()
    if not any("test house" in l for l in lines):
        raise Fail("/schem list did not show the placement: %s" % lines)
    t.cmd("/schem materials 1 add")
    time.sleep(1)
    mat = " | ".join(l.split("] ", 1)[-1] for l in t.lines() if "x" in l and "Materials" not in l)
    for need in ("stone x25", "cobblestone x23", "oak_stairs x4", "oak_slab x4", "torch x1", "redstone x1"):
        if need not in mat:
            raise Fail("material list lacks '%s': %s" % (need, mat))
    return "listed; materials %s" % mat[:150]


def test_schem_add(t):
    """add: empty spots are filled, a wrong block that is already there is left alone, schematic air is ignored."""
    reset_area(t)
    schem_supplies(t)
    wrong_at = (109, -60, 109)
    t.cmd("/setblock %d %d %d diamond_block" % wrong_at, "/setblock 109 -59 110 dirt")   # a wrong floor block, a block inside the air
    line = schem_run(t, "schem-add.txt")
    bad = schem_wrong(t, ignore=[wrong_at, (109, -59, 110)])
    keep = t.block(wrong_at), t.block((109, -59, 110))
    report = schem_report(t)
    if bad:
        raise Fail("add mode: %d positions differ, e.g. %s (%s) %s" % (len(bad), bad[:6], line, report))
    if "diamond_block" not in keep[0] or "dirt" not in keep[1]:
        raise Fail("add mode touched existing blocks: %s" % (keep,))
    return "built; foreign blocks left alone (%s); %s" % (line.split("TEST ", 1)[-1], "; ".join(report[:2]))


def test_schem_fix(t):
    """fix: a wrong block is broken and replaced; schematic air is still ignored."""
    reset_area(t)
    schem_supplies(t)
    t.cmd("/setblock 109 -60 109 diamond_block", "/setblock 109 -59 110 dirt")
    line = schem_run(t, "schem-fix.txt")
    bad = schem_wrong(t, ignore=[(109, -59, 110)])
    report = schem_report(t)
    if bad:
        raise Fail("fix mode: %d positions differ, e.g. %s (%s) %s" % (len(bad), bad[:6], line, report))
    if "dirt" not in t.block((109, -59, 110)):
        raise Fail("fix mode dug schematic air (that is exact mode's job)")
    return "wrong block replaced; air left (%s); %s" % (line.split("TEST ", 1)[-1], "; ".join(report[:2]))


def test_schem_exact(t):
    """exact: built into a hill, schematic air is dug out first (top-down), then everything is built."""
    reset_area(t)
    schem_supplies(t)
    t.cmd("/fill 106 -60 106 114 -57 114 dirt")
    line = schem_run(t, "schem-exact.txt")
    bad = schem_wrong(t)
    report = schem_report(t)
    if bad:
        raise Fail("exact mode: %d positions differ, e.g. %s (%s) %s" % (len(bad), bad[:6], line, report))
    outside = t.block((106, -59, 106))
    if "dirt" not in outside:
        raise Fail("exact mode dug outside the schematic: (106 -59 106) is %s" % outside)
    return "dug into the hill and built (%s); %s" % (line.split("TEST ", 1)[-1], "; ".join(report[:2]))

def test_schem_fix_wrong(t):
    """fix: wrong blocks sitting exactly where the schematic wants redstone, a stair, a wall torch, a log and a slab are
    broken and the right block is placed (also a stair that stands there with the wrong facing)."""
    reset_area(t)
    schem_supplies(t)
    t.cmd("/setblock 110 -59 110 dirt",                                   # redstone dust spot
          "/setblock 108 -59 108 cobblestone",                           # stair spot, other block
          "/setblock 112 -59 108 oak_stairs[facing=south,half=top]",     # stair spot, same block, wrong facing and half
          "/setblock 110 -58 109 cobblestone",                           # wall torch spot
          "/setblock 111 -58 108 stone",                                 # log spot
          "/setblock 112 -58 108 oak_slab[type=top]")                    # slab spot, wrong type
    line = schem_run(t, "schem-fix.txt")
    bad = schem_wrong(t)
    report = schem_report(t)
    if bad:
        raise Fail("fix mode left %d positions wrong, e.g. %s (%s) %s" % (len(bad), bad[:6], line, report))
    return "six wrong blocks on redstone/stair/torch/log/slab spots all replaced (%s); %s" % (line.split("TEST ", 1)[-1], "; ".join(report[:1]))



# ------------------------------------------------------------------ canal features: one small world of its own per test

def write_placements(name, placements):
    """placements: [(label, size, origin, model)]: the schematic files and Litematica's placement file for world `name`."""
    cfgdir = os.path.join(mc.PROFILE, "config", "litematica")
    schdir = os.path.join(mc.PROFILE, "schematics")
    os.makedirs(cfgdir, exist_ok=True)
    os.makedirs(schdir, exist_ok=True)
    items = []
    for label, size, origin, model in placements:
        sch = os.path.join(schdir, "%s-%s.litematic" % (name, label.replace(" ", "-")))
        litematic.write(sch, label, size, model)
        items.append((label, sch, origin, "NONE", "NONE", True))
    with open(os.path.join(cfgdir, "litematica_%s_dim_minecraft_overworld.json" % name), "w", encoding="utf-8") as f:
        f.write(litematic.placements_json(items))


def give_kit(t):
    """What the real run carries from the tools chest: a diamond pickaxe, shovel and axe with Efficiency V, and food."""
    eff = '[enchantments={"minecraft:efficiency":5}]'
    items = ("diamond_pickaxe", "diamond_shovel", "diamond_axe")
    t.cmd("/give @s diamond_pickaxe%s 1" % eff, "/give @s diamond_shovel%s 1" % eff,
          "/give @s diamond_axe%s 1" % eff, "/give @s bread 32")
    # the commands run on the server thread and the inventory comes back by packet: under load (many games at once)
    # that takes longer than any fixed wait, so wait for the condition, then let a late duplicate show up
    def counts():
        return {k: t.count(k) for k in items}
    t.b.wait(lambda: all(v >= 1 for v in counts().values()), 60, step=0.25, what="the tool kit in the inventory: %s" % counts())
    time.sleep(0.5)
    got = counts()
    if any(v != 1 for v in got.values()):
        raise Fail("the tool kit did not reach the inventory exactly once: %s" % got)


RUN_ID = int(time.time())


def new_world(t, name, placements=(), kit=True):
    """Leaves the current world, creates (flat, creative cheats, then survival) a world of its own and puts the player
    at (100, -60, 100). The Litematica placements are written before the world loads. kit: the tools of the real run."""
    name = "%s-%d" % (name, RUN_ID)     # a world of this run only: no terrain or inventory left over from earlier runs
    if placements:
        write_placements(name, placements)
    fresh_world(t, name)
    wait_server(t)
    t.cmd("/clear @s", "/tp @s 100 -60 100 0 0")
    t.cmd("/buildtools protect clear")     # safe areas live in the game's config: none may leak in from an earlier test
    if kit:
        give_kit(t)
    time.sleep(2)


def fill(t, box, block):
    t.cmd("/fill %d %d %d %d %d %d %s" % (box[0], box[1], box[2], box[3], box[4], box[5], block))


def chest_with(t, p, items, kind="chest"):
    """A container at p holding [(item, count)] in slots 0, 1, ... (/item replace block, needs cheats)."""
    t.cmd("/setblock %d %d %d minecraft:%s" % (p[0], p[1], p[2], kind))
    for slot, (item, n) in enumerate(items):
        t.cmd("/item replace block %d %d %d container.%d with minecraft:%s %d" % (p[0], p[1], p[2], slot, item, n))


def layers(t, boxes):
    """Per height (lowest first): how many blocks in the boxes are solid, and how many hold water; summed over the boxes."""
    return t.b("layers " + " ".join(str(v) for b in boxes for v in b))


def wait_marker_or_end(t, text, timeout):
    """Waits until a chat line holds `text` (returns it) or the script has ended without it (returns None at once,
    so a script that stopped with PROBLEM or 'stopped' fails right away instead of at the timeout)."""
    end, seen_running, started = time.time() + timeout, False, time.time()
    while time.time() < end:
        line = next((l for l in t.lines() if text in l), None)
        if line:
            return line
        running = t.b("script")["running"]
        seen_running = seen_running or running
        if not running and (seen_running or time.time() - started > 3):
            time.sleep(1)   # the marker and the end can come in the same moment: look at the chat once more
            return next((l for l in t.lines() if text in l), None)
        time.sleep(0.3)
    raise BridgeError("timed out after %ds waiting for chat '%s'" % (timeout, text))


def run_scenario(t, scen, marker, timeout=240):
    """Runs a scenario and waits for its marker line, or for the script to end without it (then the test fails at once,
    with the script's own PROBLEM / stopped lines)."""
    t.run(scen)
    line = wait_marker_or_end(t, marker, timeout)
    if line is None:
        why = [l for l in t.lines() if "PROBLEM" in l or "stopped" in l.lower() or "Fill stopped" in l or "Stopped" in l]
        raise Fail("the script ended without '%s': %s" % (marker, (why or t.lines()[-3:])[-1][:200]))
    t.script_done(60)
    return line


def wet_in(t, boxes):
    return sum(layers(t, boxes)["water"])


def scaffold_left(t, region):
    """Positions of the region that hold a block (not air)."""
    left = []
    (x1, y1, z1), (x2, y2, z2) = region
    for x in range(x1, x2 + 1):
        for y in range(y1, y2 + 1):
            for z in range(z1, z2 + 1):
                if "air" not in t.block((x, y, z)):
                    left.append((x, y, z))
    return left


def test_canal_layers(t, scen="canal-layers.txt", topdown=True):
    """clear_area(2) (top down, 2 layers per pass) on trench_a: 8 boxes (2 x 3 x 4 each) dug INTO a dirt plateau,
    like the real trench. All of it is dug, layers top-down, the plateau between the boxes stays."""
    new_world(t, scen[:-4])
    fill(t, (96, -61, 95, 134, -58, 105), "dirt")                                  # the plateau, 4 high
    t.cmd("/tp @s 98 -57 97 0 0")                                                  # on top of it, beside the trench
    # 8 adjacent boxes like the real trench_a: 4 deep and 3 deep in turn (2 x 3 each)
    boxes = [(100 + 2 * i, -61 if i % 2 == 0 else -60, 99, 101 + 2 * i, -58, 101) for i in range(8)]
    # not in the area, must stay: the plateau on both sides and ends, and the layer under the 3-deep boxes
    gaps = [(98, -61, 97, 117, -58, 98), (98, -61, 102, 117, -58, 103), (98, -61, 99, 99, -58, 101), (116, -61, 99, 117, -58, 101)]
    gaps += [(102 + 4 * i, -61, 99, 103 + 4 * i, -61, 101) for i in range(4)]
    gap_before = layers(t, gaps)["solid"]
    t.run(scen)
    t.wait_chat("TEST layers start", 30)
    init, samples, violations = None, 0, []
    end = time.time() + 240
    while True:
        solid = layers(t, boxes)["solid"]          # index 0 = y -61 ... 3 = y -58 (y -61 only in the 4-deep boxes)
        if init is None:
            init = list(solid)
        samples += 1
        lower_started = solid[0] < init[0] or solid[1] < init[1]      # y -61 / -60 touched
        if lower_started and (solid[2] or solid[3]):                  # while y -59 / -58 still solid
            violations.append(list(solid))
        if not t.b("script")["running"]:
            break
        if time.time() > end:
            t.b("stopscript")
            raise Fail("clear_area() did not finish in 240 s; solid per height now %s" % solid)
        time.sleep(0.25)
    if not any("TEST layers done" in l for l in t.lines()):
        raise Fail("the script did not reach 'TEST layers done' (%s)" % t.lines()[-4:])
    left = layers(t, boxes)["solid"]
    gap_after = layers(t, gaps)["solid"]
    if sum(left):
        raise Fail("blocks left in trench_a per height: %s" % left)
    # climbing out of the finished pit cuts a step or two into the rim (2.15.1: no pillar left in the cleared area)
    dug = sum(gap_before) - sum(gap_after)
    if gap_after[0] != gap_before[0] or dug < 0 or dug > 3:
        raise Fail("blocks outside trench_a were dug: %s -> %s" % (gap_before, gap_after))
    if violations and topdown:
        raise Fail("not top-down: a lower layer was dug while the top was still solid, e.g. %s (%d of %d samples)"
                   % (violations[0], len(violations), samples))
    return "trench_a (8 adjacent boxes, 168 dirt dug into a plateau) dug top-down by clear_area(2) in %d samples; plateau around and below untouched" % samples


def test_canal_pillar_scaffold(t):
    """PILLAR test, not a canal dig: clear_area() on a stone patch floating in the air; Midtown builds dirt up to it, and
    collect_scaffold() takes the dirt back down."""
    new_world(t, "canal-pillar-scaffold")
    fill(t, (103, -56, 103, 105, -56, 105), "stone")
    t.cmd("/give @s dirt 64")
    time.sleep(1)
    line = run_scenario(t, "canal-pillar-scaffold.txt", "TEST scaffold done", 240)
    if not line:
        raise Fail("the script did not finish")
    stone_left = layers(t, [(103, -56, 103, 105, -56, 105)])["solid"]
    if sum(stone_left):
        raise Fail("the floating stone is not all dug: %s" % stone_left)
    left = scaffold_left(t, ((100, -60, 100), (108, -57, 108)))
    if left:
        raise Fail("%d scaffold blocks left after collect_scaffold(), e.g. %s" % (len(left), left[:6]))
    dirt = t.count("dirt")
    if dirt != 64:
        raise Fail("dirt after collect_scaffold(): %d, expected 64 (not all of the scaffold was picked up)" % dirt)
    return "patch dug; no scaffold left, 64 dirt back in the inventory"


SCAFF_SCHEM = {(x, 0, z): "minecraft:dirt" for x in range(3) for z in range(3)}
SCAFF_SCHEM.update({(x, 1, z): "minecraft:stone" for x in range(3) for z in range(3) if x in (0, 2) or z in (0, 2)})


def test_canal_scaffold_schem(t):
    """collect_scaffold() after schem_build: the scaffolding goes, the schematic's own dirt stays."""
    origin = (104, -57, 104)
    new_world(t, "canal-scaffold-schem", [("scaffold house", (3, 2, 3), origin, SCAFF_SCHEM)])
    t.cmd("/give @s dirt 64", "/give @s stone 16")
    time.sleep(1)
    line = run_scenario(t, "canal-scaffold-schem.txt", "TEST scaffold done", 300)
    if not line:
        raise Fail("the script did not finish")
    column = [(y, t.block((104, y, 104)).split("|")[0].replace("minecraft:", "")) for y in (-61, -60, -59, -58, -57, -56)]
    bad = model_diff(t, origin, (3, 2, 3), SCAFF_SCHEM, region=((100, -60, 100), (110, -55, 110)))
    if bad:
        raise Fail("%d blocks differ from the schematic (and air elsewhere), e.g. %s; column x104 z104 y-61..-56: %s (%s)"
                   % (len(bad), bad[:6], column, line))
    dirt = t.count("dirt")
    if dirt != 64 - 9:
        raise Fail("dirt in the inventory: %d, expected %d (9 stay in the schematic)" % (dirt, 64 - 9))
    return "schematic built on scaffolding; scaffolding gone, schematic dirt stays"


def test_canal_water_pond(t):
    """fill_water("dirt", chest) on a 5x2x5 pond: 50 cells, 4 dirt in the inventory, the rest fetched from the chest."""
    new_world(t, "canal-water-pond")
    fill(t, (104, -62, 100, 108, -61, 104), "water")
    chest_with(t, (110, -60, 102), [("dirt", 64)])
    t.cmd("/give @s dirt 4")
    time.sleep(1)
    line = run_scenario(t, "canal-water-pond.txt", "TEST pond", 300)
    if not line:
        raise Fail("the script did not finish")
    wet = wet_in(t, [(104, -62, 100, 108, -61, 104)])
    if wet:
        raise Fail("%d wet cells left" % wet)
    if "left=0" not in line:
        raise Fail("fill_water did not return 0: %s" % line)
    dirt = t.count("dirt")
    if dirt != 4 + 64 - 50:
        raise Fail("dirt in the inventory %d, expected %d (50 cells; 46 fetched from the chest)" % (dirt, 4 + 64 - 50))
    return "50 cells dry, 46 dirt fetched from the chest"


def test_canal_water_river(t):
    """fill_water("dirt") on a flowing river (level 3) with dry edges: no wet cell left in the selection."""
    new_world(t, "canal-water-river")
    fill(t, (100, -61, 99, 120, -61, 103), "air")
    fill(t, (100, -61, 101, 120, -61, 101), "minecraft:water[level=3]")
    t.cmd("/setblock 100 -61 101 minecraft:water")      # the source: flowing water without one dries up
    t.cmd("/give @s dirt 64")
    time.sleep(3)
    before = wet_in(t, [(100, -61, 99, 120, -61, 103)])
    if before == 0:
        raise Fail("river setup failed: no water in the selection")
    line = run_scenario(t, "canal-water-river.txt", "TEST river", 300)
    if not line:
        raise Fail("the script did not finish")
    wet = wet_in(t, [(100, -61, 99, 120, -61, 103)])
    if wet:
        raise Fail("%d wet cells left (%d before)" % (wet, before))
    if "left=0" not in line:
        raise Fail("fill_water did not return 0: %s" % line)
    return "%d wet cells of the river dried with dirt" % before


def flood_world(t, name):
    """A trench 9 long, 3 wide, 2 deep (x 100..108, z 100..102, y -62..-61) open at both ends: air continues west and east."""
    new_world(t, name)
    fill(t, (100, -62, 100, 108, -61, 102), "air")
    fill(t, (90, -61, 100, 99, -61, 102), "air")
    fill(t, (109, -61, 100, 118, -61, 102), "air")


def flood_check(t, pond=None):
    """All 54 trench cells are water sources, no water anywhere else around (but a pond we made), the open ends are closed."""
    trench = (100, -62, 100, 108, -61, 102)
    n = layers(t, [trench])["water"]
    around = sum(layers(t, [(80, -66, 90, 130, -54, 110)])["water"])
    extra = sum(layers(t, [pond])["water"]) if pond else 0
    if around != sum(n) + extra:
        raise Fail("water outside the trench (and the pond): %d blocks" % (around - sum(n) - extra))
    if sum(n) != 54:
        raise Fail("%d water blocks in the trench, expected 54 (%s)" % (sum(n), n))
    not_source = []
    for x in range(100, 109):
        for y in (-62, -61):
            for z in range(100, 103):
                st = t.b("blockstate %d %d %d" % (x, y, z))["state"]
                if "level=0" not in st:
                    not_source.append(((x, y, z), st))
    if not_source:
        raise Fail("%d trench cells are not sources, e.g. %s" % (len(not_source), not_source[:3]))
    ends = [t.block(p).split("|")[0] for p in ((99, -61, 101), (99, -62, 101), (109, -61, 101), (109, -62, 101))]
    if "minecraft:air" in ends:
        raise Fail("an open end is not sealed: the cells beyond it are %s" % ends)
    return ends


def test_canal_flood_bucket(t):
    """flood() with ONE full water bucket and no water within reach. One bucket can make one source and nothing can
    refill it (a refill needs a second source), so the honest result is a clear stop after that single source. The
    50+ other cells cannot be filled this way: this test pins that limit down, it is not a fill that works."""
    flood_world(t, "canal-flood-bucket")
    t.cmd("/give @s water_bucket 1", "/give @s dirt 64")
    time.sleep(1)
    t.run("canal-flood.txt")
    t.wait_chat("TEST flood start", 30)
    t.b.wait(lambda: not t.b("script")["running"], 240, what="flood() to stop")
    msg = [l for l in t.lines() if "No water source" in l]
    if not msg:
        raise Fail("no clear message about the missing water source: %s" % t.lines()[-6:])
    sources = sum(1 for x in range(100, 109) for y in (-62, -61) for z in range(100, 103)
                  if "level=0" in t.b("blockstate %d %d %d" % (x, y, z))["state"])
    if sources != 1:
        raise Fail("%d water sources in the trench, expected exactly the one the bucket makes" % sources)
    return "stopped after the one source the bucket allows: %s" % msg[-1].split("] ", 1)[-1][:80]


def test_canal_flood_pond(t):
    """flood() with only empty buckets and a pond 8 blocks away: it fetches the water itself."""
    flood_world(t, "canal-flood-pond")
    fill(t, (112, -62, 96, 115, -61, 98), "water")
    t.cmd("/give @s bucket 16", "/give @s dirt 64")
    time.sleep(1)
    line = run_scenario(t, "canal-flood.txt", "TEST flood done", 600)
    if not line:
        raise Fail("the script did not finish")
    ends = flood_check(t, pond=(112, -62, 96, 115, -61, 98))
    return "54 sources from 16 buckets filled at the pond; ends sealed (%s)" % ", ".join(ends)


def test_canal_flood_none(t):
    """flood() with only empty buckets and no water within reach: it stops with a message, it does not hang."""
    flood_world(t, "canal-flood-none")
    t.cmd("/give @s bucket 16", "/give @s dirt 64")
    time.sleep(1)
    t.run("canal-flood.txt")
    t.wait_chat("TEST flood start", 30)
    t.b.wait(lambda: not t.b("script")["running"], 120, what="flood() to give up")
    if any("TEST flood done" in l for l in t.lines()):
        raise Fail("flood() reported done without any water")
    msg = [l for l in t.lines() if "water" in l.lower()]
    if not msg:
        raise Fail("no message about the missing water in the chat: %s" % t.lines()[-6:])
    wet = sum(layers(t, [(100, -62, 100, 108, -61, 102)])["water"])
    if wet:
        raise Fail("water was placed though there is none: %d" % wet)
    return "stopped with a message: %s" % msg[-1].split("] ", 1)[-1][:90]


TWO_A = ((104, -60, 104), (5, 3, 5))
TWO_B = ((110, -60, 104), (3, 2, 3))
TWO_B_MODEL = {(x, 0, z): "minecraft:spruce_planks" for x in range(3) for z in range(3)}
TWO_B_MODEL[(1, 1, 1)] = "minecraft:emerald_block"        # no item for it anywhere


def test_canal_schem_two(t):
    """Two enabled placements, skip mode: items that are only in the main inventory are used, the item with none is left out."""
    new_world(t, "canal-schem-two", [("house", TWO_A[1], TWO_A[0], schem_model()),
                                    ("shelf", TWO_B[1], TWO_B[0], TWO_B_MODEL)])
    t.cmd("/give @s cobblestone 576")          # nine stacks: the whole hotbar
    t.cmd("/give @s spruce_planks 9", "/give @s stone 25", "/give @s oak_stairs 4", "/give @s oak_slab 4",
          "/give @s torch 1", "/give @s redstone 1", "/give @s oak_log 1")
    time.sleep(1)
    if t.count("spruce_planks") != 9:
        raise Fail("setup: spruce_planks in the inventory %d" % t.count("spruce_planks"))
    line = run_scenario(t, "canal-schem-two.txt", "TEST schem2", 420)
    if not line:
        raise Fail("the script did not finish")
    bad_a = model_diff(t, TWO_A[0], TWO_A[1], schem_model())
    bad_b = model_diff(t, TWO_B[0], TWO_B[1], TWO_B_MODEL, ignore=[(111, -59, 105)])
    if bad_a:
        raise Fail("house: %d blocks differ, e.g. %s (%s)" % (len(bad_a), bad_a[:4], line))
    if bad_b:
        raise Fail("shelf: %d blocks differ, e.g. %s (%s)" % (len(bad_b), bad_b[:4], line))
    if t.block((111, -59, 105)).split("|")[0] != "minecraft:air":
        raise Fail("the emerald block (no item) was placed: %s" % t.block((111, -59, 105)))
    if "left=1" not in line:
        raise Fail("expected 1 block left out (the emerald block): %s" % line)
    report = [l.split("] ", 1)[-1] for l in t.lines() if "emerald" in l]
    if not report:
        raise Fail("the emerald block is not reported in the chat")
    return "both placements built; 1 block left out and reported: %s" % report[-1][:80]


def test_canal_schem_needed(t):
    """schem_needed gives the right map; take_upto takes from a barrel, a shulker box and a chest; after the build the map is empty."""
    new_world(t, "canal-schem-needed", [("house", (5, 3, 5), (104, -60, 104), schem_model())])
    chest_with(t, (98, -60, 98), [("oak_stairs", 8), ("oak_slab", 8), ("oak_log", 2), ("torch", 4), ("redstone", 2)])
    chest_with(t, (97, -60, 98), [("cobblestone", 30)], kind="black_shulker_box")
    chest_with(t, (96, -60, 98), [("stone", 30)], kind="barrel")
    time.sleep(1)
    line = run_scenario(t, "canal-schem-needed.txt", "TEST after build", 240)
    if not line:
        raise Fail("the script did not finish")
    checks = {"stone": 25, "cobblestone": 23, "oak_stairs": 4, "oak_slab": 4, "oak_log": 1, "torch": 1, "redstone": 1}
    taken = next((l for l in t.lines() if "TEST taken" in l), "")   # counted in the script, before the build used them
    keys = {"stone": "stone", "cobblestone": "cobble", "oak_stairs": "stairs", "oak_slab": "slab", "oak_log": "log",
            "torch": "torch", "redstone": "redstone"}
    got = {k: int(re.search(r"%s=(\d+)" % keys[k], taken).group(1)) if re.search(r"%s=(\d+)" % keys[k], taken) else -1
           for k in checks}
    wrong = {k: (got[k], v) for k, v in checks.items() if got[k] != v}
    if wrong:
        raise Fail("taken (have, expected): %s" % wrong)
    need = next((l for l in t.lines() if "TEST needed" in l), "")
    if "ok=true n=7" not in need:
        raise Fail("schem_needed map wrong: %s" % need)
    after = next((l for l in t.lines() if "TEST after build" in l), "")
    if "after build=0" not in after:
        raise Fail("schem_needed is not empty after the build: %s" % after)
    return "map has the 7 items; take_upto from barrel, shulker box and chest; empty after the build"


def test_canal_survival_dump(t):
    """A full inventory triggers dump(storage) and the task goes on; keep("dirt", 256) stays with us; food stays."""
    new_world(t, "canal-survival-dump")
    chest_with(t, (96, -60, 96), [])
    fill(t, (102, -61, 100, 104, -61, 102), "dirt")
    # kit: pickaxe, shovel, axe (3 slots) and 32 bread; here 288 more bread (320 = 5 slots), 300 dirt (5), 1472 cobblestone (23)
    t.cmd("/give @s cobblestone 1472", "/give @s dirt 300", "/give @s bread 288")
    time.sleep(1)
    if t.count("bread") != 320:
        raise Fail("setup: bread %d" % t.count("bread"))
    t.run("canal-survival-dump.txt")
    t.wait_chat("TEST cleared", 300)
    t.script_done(60)
    line = next((l for l in t.lines() if "TEST cleared" in l), "")
    if t.count("cobblestone") != 0:
        raise Fail("cobblestone still carried: %d (%s)" % (t.count("cobblestone"), line))
    if t.count("diamond_pickaxe") != 1 or t.count("diamond_shovel") != 1:
        raise Fail("the tools were dumped: pickaxe %d, shovel %d" % (t.count("diamond_pickaxe"), t.count("diamond_shovel")))
    if t.count("bread") != 320:
        raise Fail("food was dumped: bread %d" % t.count("bread"))
    if "left=0" not in line:
        raise Fail("clear_area did not finish: %s" % line)
    dirt = t.count("dirt")
    if dirt < 256:
        raise Fail("dirt %d: the 256 that dump() must keep were not all kept" % dirt)
    dumped = [l for l in t.lines() if "dump" in l.lower()]
    return "full -> dump(storage); %d dirt with us (256 kept, pickup of the dug blocks: %d), food kept, task went on" % (dirt, dirt - 256)


def test_canal_survival_restock(t):
    """want("bucket", 4) and want("diamond_pickaxe", 1): restock() fetches them from the supply chest."""
    new_world(t, "canal-survival-restock", kit=False)     # no pickaxe of our own: the chest's one must come
    chest_with(t, (96, -60, 97), [("bucket", 8), ("diamond_pickaxe", 1)])
    time.sleep(1)
    line = run_scenario(t, "canal-survival-restock.txt", "TEST restocked", 240)
    if not line:
        raise Fail("the script did not finish")
    b, p = t.count("bucket"), t.count("diamond_pickaxe")
    if b < 4 or p < 1:
        raise Fail("buckets %d (want 4), pickaxes %d (want 1)" % (b, p))
    return "restocked: %d buckets, %d diamond pickaxe" % (b, p)


TOOLS_BOX = ((110, -61, 100), (112, -60, 102))     # stone at y -61, dirt at y -60 (run_tests.py fills them)


def test_canal_tools_schem(t):
    """The schematic digger breaks stone with the pickaxe and dirt with the shovel (the held item at each break)."""
    origin = (110, -61, 100)
    new_world(t, "canal-tools-schem", [("empty box", (3, 2, 3), origin, {})])
    fill(t, (110, -61, 100, 112, -61, 102), "stone")
    fill(t, (110, -60, 100, 112, -60, 102), "dirt")
    time.sleep(1)
    cells = [(x, y, z) for x in range(110, 113) for y in (-61, -60) for z in range(100, 103)]
    kind = {p: ("stone" if p[1] == -61 else "dirt") for p in cells}
    held_at_break = {"stone": [], "dirt": []}
    t.run("canal-tools-schem.txt")
    end, gone = time.time() + 300, set()
    while True:
        for p in cells:
            if p in gone:
                continue
            if "air" in t.block(p):
                gone.add(p)
                held_at_break[kind[p]].append(t.b("held")["item"])
        if len(gone) == len(cells) or not t.b("script")["running"] or time.time() > end:
            break
        time.sleep(0.1)
    t.script_done(60)
    line = next((l for l in t.lines() if "TEST tools" in l), None)
    if len(gone) != len(cells):
        raise Fail("%d of %d blocks not dug (%s)" % (len(cells) - len(gone), len(cells), line))
    bad = [(k, h) for k in held_at_break for h in held_at_break[k]
           if ("pickaxe" if k == "stone" else "shovel") not in h]
    if bad:
        raise Fail("broke the wrong tool: %s" % bad[:5])
    return "stone broken with %s, dirt with %s" % (sorted(set(held_at_break["stone"])), sorted(set(held_at_break["dirt"])))


def flood_timed(t, name, items, timeout=600):
    """flood() on the open trench with these items; returns the seconds it took to finish."""
    flood_world(t, name)
    t.cmd(*["/give @s %s" % it for it in items])
    time.sleep(1)
    t0 = time.time()
    line = run_scenario(t, "canal-flood.txt", "TEST flood done", timeout)
    return time.time() - t0, line


def test_canal_flood_two_water(t):
    """(a) 1 empty bucket + 2 water buckets, no water near: two sources next to each other make a third one between
    them (it regenerates), so the refills come from the trench itself. Must complete: 54 sources, ends sealed."""
    secs, line = flood_timed(t, "canal-flood-two-water", ["bucket 1", "water_bucket 2", "dirt 64"])
    if not line:
        raise Fail("flood() did not finish in 600 s")
    ends = flood_check(t)
    return "54 sources in %.0f s; ends sealed (%s)" % (secs, ", ".join(ends))


def test_canal_flood_stack(t):
    """(b) 16 empty buckets in one stack + 2 water buckets, no water near: the same fill, the buckets refilled in batches.
    Must complete, and clearly faster than (a) (the time is reported)."""
    secs, line = flood_timed(t, "canal-flood-stack", ["bucket 16", "water_bucket 2", "dirt 64"])
    if not line:
        raise Fail("flood() did not finish in 600 s")
    ends = flood_check(t)
    return "54 sources in %.0f s with 16 buckets in one stack; ends sealed (%s)" % (secs, ", ".join(ends))


def test_canal_flood_wide(t):
    """flood() on a trench 11 wide like the real canal (x 100..108, z 100..110, y -62..-61), closed, 16 empty buckets + 2 water buckets.
    The middle of the top layer has no block to click against and is out of reach from the edges: flood() must place water on temporary blocks and take
    them away again. Must complete: all 198 cells sources, no water outside, no block left in the trench."""
    new_world(t, "canal-flood-wide")
    fill(t, (100, -62, 100, 108, -61, 110), "air")
    t.cmd("/give @s bucket 16", "/give @s water_bucket 2", "/give @s dirt 64")
    time.sleep(1)
    t0 = time.time()
    line = run_scenario(t, "canal-flood-wide.txt", "TEST flood done", 900)
    secs = time.time() - t0
    trench = (100, -62, 100, 108, -61, 110)
    n = layers(t, [trench])["water"]
    around = sum(layers(t, [(80, -66, 85, 130, -54, 120)])["water"])
    if around != sum(n):
        wet = [(x, y, z, t.block((x, y, z)).split("|")[0]) for x in range(97, 112) for y in range(-63, -57) for z in range(97, 114)
               if not (100 <= x <= 108 and -62 <= y <= -61 and 100 <= z <= 110) and "water" in t.block((x, y, z))]
        raise Fail("water outside the trench: %d blocks, at %s" % (around - sum(n), wet[:6]))
    not_source, solid = [], []
    for x in range(100, 109):
        for y in (-62, -61):
            for z in range(100, 111):
                st = t.b("blockstate %d %d %d" % (x, y, z))["state"]
                if "water" not in st:
                    solid.append(((x, y, z), st.split("|")[0]))
                elif "level=0" not in st:
                    not_source.append((x, y, z))
    if solid:
        raise Fail("%d trench cells hold a block (temporary blocks left?), e.g. %s" % (len(solid), solid[:3]))
    if not_source:
        raise Fail("%d trench cells are not sources, e.g. %s (%s)" % (len(not_source), not_source[:3], line))
    above = sum(layers(t, [(95, -60, 95, 113, -40, 115)])["solid"])
    if above:
        raise Fail("%d blocks above the trench: Midtown pillared or bridged while filling" % above)
    stilts = [l for l in t.lines() if "temporary blocks" in l]
    return "198 sources in %.0f s, nothing outside%s" % (secs, ", temporary blocks used" if stilts else "")


SMOKE_WALL = {(x, 0, 0): "minecraft:stone_bricks" for x in range(12)}   # a row of 12 along the trench side


def test_canal_smoke(t):
    """The whole canal script (scripts/canal.txt from "survival" on) on a small copy of the canal:
    a dirt plateau; trench_a (12 x 3 x 6) dug in 2-layer passes; a water pocket under it plugged with dirt from the
    storage chest; trench_canal (12 x 2 x 2) dug below it; two placements (a row of stone bricks along each side of
    trench_a) built with bricks from a shulker box; trench_canal filled with water from 16 buckets + 2 water buckets."""
    new_world(t, "canal-smoke", [("wall north", (12, 1, 1), (100, -60, 100), SMOKE_WALL),
                                 ("wall south", (12, 1, 1), (100, -60, 105), SMOKE_WALL)], kit=False)
    fill(t, (88, -61, 88, 132, -58, 120), "dirt")                               # the plateau, 4 high
    fill(t, (104, -61, 102, 106, -61, 103), "water")                           # a water pocket under trench_a
    t.cmd("/tp @s 95 -57 95 0 0")
    eff = '{"minecraft:efficiency":5}'
    chest_with(t, (92, -57, 92), [("dirt", 64)] * 4)                            # storage
    chest_with(t, (94, -57, 92), [("diamond_pickaxe[enchantments=%s]" % eff, 1), ("diamond_shovel[enchantments=%s]" % eff, 1),
                                  ("diamond_pickaxe[enchantments=%s]" % eff, 1), ("diamond_shovel[enchantments=%s]" % eff, 1),
                                  ("bucket", 16), ("water_bucket", 1), ("water_bucket", 1), ("bread", 32)])   # tools
    chest_with(t, (96, -57, 92), [])                                           # tool return
    t.cmd("/setblock 98 -57 92 minecraft:red_bed[facing=north,part=foot]", "/setblock 98 -57 91 minecraft:red_bed[facing=north,part=head]")
    chest_with(t, (100, -57, 92), [("stone_bricks", 64)], kind="shulker_box")   # build supplies
    time.sleep(1)
    t0 = time.time()
    try:
        line = run_scenario(t, "canal-smoke.txt", "TEST canal done", 1200)
    except Fail as e:
        rows = []
        for y in (-62, -61):
            for z in (101, 102, 103, 104):
                rows.append("y%d z%d: " % (y, z) + " ".join(
                    ("W%s" % t.b("blockstate %d %d %d" % (x, y, z))["state"].split("level=")[-1][:1] if "water" in t.b("blockstate %d %d %d" % (x, y, z))["state"]
                     else t.block((x, y, z)).split(":")[-1][:2]) for x in range(99, 113)))
        raise Fail("%s\n      trench x99..112 (W<level>=water, else block):\n        %s" % (e, "\n        ".join(rows)))
    secs = time.time() - t0
    problems = []
    # 1. trench_a dug (but the two brick rows), 3. trench_canal: water sources only
    for x in range(100, 112):
        for y in (-60, -59, -58):
            for z in range(100, 106):
                b = t.block((x, y, z)).split("|")[0]
                want = "minecraft:stone_bricks" if (y == -60 and z in (100, 105)) else "minecraft:air"
                if b != want:
                    problems.append(("trench_a", (x, y, z), b))
        for y in (-62, -61):
            for z in (102, 103):
                st = t.b("blockstate %d %d %d" % (x, y, z))["state"]
                if "water" not in st or "level=0" not in st:
                    problems.append(("canal", (x, y, z), st.split("|")[0]))
    # the rest of the pocket (outside trench_canal) is plugged; no water anywhere but in trench_canal
    canal = sum(layers(t, [(100, -62, 102, 111, -61, 103)])["water"])
    around = sum(layers(t, [(80, -66, 80, 140, -54, 130)])["water"])
    if around != canal:
        wet = [(x, y, z) for x in range(96, 117) for y in range(-63, -56) for z in range(96, 111)
               if not (100 <= x <= 111 and -62 <= y <= -61 and 102 <= z <= 103)
               and "water" in t.block((x, y, z))]
        problems.append(("water outside trench_canal", around - canal, wet[:6]))
    if problems:
        raise Fail("%d problems, e.g. %s (%s)" % (len(problems), problems[:6], line))
    steps = [l.split("] ", 1)[-1] for l in t.lines() if "/5:" in l]
    return "the whole canal script in %.0f s: %d steps run, trench dug, bricks built, 48 water sources" % (secs, len(steps))


WATER_SCHEM = ((100, -62, 100), (5, 2, 3))
WATER_MODEL = {(x, 0, z): "minecraft:stone_bricks" for x in range(5) for z in range(3)}
WATER_MODEL.update({(x, 1, 0): "minecraft:smooth_stone" for x in range(5)})


def test_canal_schem_water(t):
    """The live canal run: water had leaked into the trench, Midtown stopped at the bottom layer ("Unreplaceable liquids")
    and nothing above it was built. A 5x3 floor with water in it and a row on top: everything must be built,
    the water cells by our own placer."""
    new_world(t, "canal-schem-water", [("floor", WATER_SCHEM[1], WATER_SCHEM[0], WATER_MODEL)])
    fill(t, (100, -62, 100, 104, -61, 102), "air")
    t.cmd("/setblock 101 -62 101 minecraft:water", "/setblock 103 -62 101 minecraft:water", "/setblock 100 -62 100 minecraft:water")
    t.cmd("/give @s stone_bricks 15", "/give @s smooth_stone 5", "/give @s dirt 32")
    time.sleep(2)
    if "water" not in t.block((101, -62, 101)):
        raise Fail("setup: no water at 101 -62 101")
    line = run_scenario(t, "canal-schem-water.txt", "TEST schemwater", 300)
    bad = model_diff(t, WATER_SCHEM[0], WATER_SCHEM[1], WATER_MODEL)
    if bad:
        raise Fail("%d blocks differ, e.g. %s (%s)" % (len(bad), bad[:4], line))
    if "left=0" not in line:
        raise Fail("expected nothing left: %s" % line)
    return "floor built over the water and the row on top of it (%s)" % line.split("] ", 1)[-1]


UNSUP_WALL = ((100, -60, 100), (3, 3, 24))
UNSUP_WALL_MODEL = {(x, y, z): "minecraft:stone_bricks" for x in range(3) for y in range(3) for z in range(24)}
UNSUP_ISLAND = ((110, -60, 110), (2, 1, 1))
UNSUP_ISLAND_MODEL = {(0, 0, 0): "minecraft:stone_bricks", (1, 0, 0): "minecraft:stone_bricks"}


def test_canal_schem_unsupported(t):
    """The live canal run: Midtown builds one layer at a time, and cells it could not reach in the bottom row kept it
    pathing for ever, so every layer above them was never started (thousands of blocks "stalled", the script went on and
    ended with "done"). Here a wall 3 wide, 3 high, 24 long is built next to two bricks in the bottom layer that sit in a
    hole in a stone box (nothing can be reached or clicked). The wall must be built completely although those two never
    get done; the build says how many are left and why (schem_left: "2 not reached")."""
    new_world(t, "canal-schem-unsupported", [("wall", UNSUP_WALL[1], UNSUP_WALL[0], UNSUP_WALL_MODEL),
                                             ("island", UNSUP_ISLAND[1], UNSUP_ISLAND[0], UNSUP_ISLAND_MODEL)])
    fill(t, (109, -61, 109, 112, -59, 111), "stone")     # the island: a one-block hole in a stone box, nowhere to stand or click from
    fill(t, (110, -60, 110, 111, -60, 110), "air")
    t.cmd("/give @s stone_bricks 230", "/give @s dirt 64")
    time.sleep(2)
    t.start_log()
    line = run_scenario(t, "canal-schem-unsupported.txt", "TEST unsup left", 400)
    bad = model_diff(t, UNSUP_WALL[0], UNSUP_WALL[1], UNSUP_WALL_MODEL)
    if bad:
        raise Fail("the wall is not complete: %d blocks differ, e.g. %s (%s)" % (len(bad), bad[:4], line))
    if "left=2" not in line and "left=0" not in line:
        raise Fail("unexpected left count: %s" % line)
    if "left=2" in line:
        text = " ".join(l.split("] ", 1)[-1] for l in t.lines())
        if "2 not reached" not in text or "TEST unsup report=2" not in text:
            raise Fail("the report does not say why the 2 bricks are left: %s" % [l for l in t.lines() if "NOT built" in l or "not built" in l or "report=" in l][-3:])
    return "wall built over the water; %s (%s)" % ("all built cleanly" if "left=0" in line else "2 walled-in bricks reported not reached", line.split("] ", 1)[-1])


MOVE_MODEL = {(x, 0, z): "minecraft:spruce_planks" for x in range(3) for z in range(3)}


def test_canal_move(t):
    """/queue move dx dy dz: every saved area and every Litematica placement moves by the offset (for a second test run
    elsewhere without setting everything up again); the moved placement is built at its new place."""
    new_world(t, "canal-move", [("pad", (3, 1, 3), (100, -60, 100), MOVE_MODEL)])
    run_scenario(t, "canal-move-sel.txt", "TEST selected", 60)
    t.cmd("/queue area save mvtest")
    t.cmd("/give @s spruce_planks 9")
    time.sleep(1)
    t.start_log()
    t.cmd("/queue move 10 0 5")
    time.sleep(2)
    said = [l.split("] ", 1)[-1] for l in t.lines() if "Moved" in l or "did not move" in l or "Could not" in l]
    if not any("area 'mvtest'" in l and "from 110 -60 105 to 112 -59 107" in l for l in said):
        raise Fail("the area did not move: %s" % said)
    if not any("placement 1" in l and "110, -60, 105" in l for l in said):
        raise Fail("the placement did not move: %s" % said)
    line = run_scenario(t, "canal-move-build.txt", "TEST moved", 240)
    bad = model_diff(t, (110, -60, 105), (3, 1, 3), MOVE_MODEL, region=((99, -60, 99), (114, -60, 109)))
    if bad:
        raise Fail("%d blocks differ after the move, e.g. %s (%s)" % (len(bad), bad[:4], line))
    sel = [l for l in t.lines() if "Area 'mvtest' selected" in l]
    if not sel or "from 110 -60 105 to 112 -59 107" not in sel[-1]:
        raise Fail("the saved area was not moved: %s" % sel[-1:])
    return "area and placement moved by 10 0 5, built at the new place"


def test_canal_flood_resume(t):
    """The live run's loop: restock kept failing (supply chest it could not open), "on restock_needed" fired every 30 s
    and flood() started over each time, walking to the same unreachable cell: 9 hours, nothing filled. Here the supply
    chest has a block on top and 40 buckets are wanted: flood() must carry on after interruptions and fill all 198."""
    new_world(t, "canal-flood-resume")
    fill(t, (100, -62, 100, 108, -61, 110), "air")
    t.cmd("/setblock 96 -60 96 minecraft:chest", "/setblock 96 -59 96 minecraft:stone")
    t.cmd("/give @s bucket 16", "/give @s water_bucket 2", "/give @s dirt 64")
    time.sleep(1)
    t0 = time.time()
    line = run_scenario(t, "canal-flood-resume.txt", "TEST flood done", 900)
    secs = time.time() - t0
    n = layers(t, [(100, -62, 100, 108, -61, 110)])["water"]
    if sum(n) != 198:
        raise Fail("%d water blocks in the trench, expected 198 (%s)" % (sum(n), line))
    starts = [l for l in t.lines() if "Filling 198 cells" in l]
    carried = [l for l in t.lines() if "Carrying on with the water fill" in l]
    fired = [l for l in t.lines() if "restock_needed" in l and "fired" in l]
    if len(starts) > 1:
        raise Fail("flood() started over %d times instead of carrying on" % len(starts))
    if len(fired) > 4:
        raise Fail("restock_needed fired %d times in %.0f s" % (len(fired), secs))
    return "198 sources in %.0f s; restock_needed fired %d times, carried on %d times" % (secs, len(fired), len(carried))


# ------------------------------------------------------------------ colossal benchmarks: multi-chunk & multi-stage

COLOSSAL_SCHEM_ORIGIN = (100, -60, 100)
COLOSSAL_SCHEM_SIZE = (36, 5, 18)


def colossal_schem_model():
    """Multi-chunk schematic (36 x 5 x 18, spanning 3x2 chunks):
    y=0: stone floor with cobblestone perimeter border.
    y=1..3: stone_bricks pillars every 7 blocks in X and every 5-6 blocks in Z.
    y=1: oak_stairs along south and north entrance lines.
    y=4: oak_slab roof cornice along perimeter and over pillars."""
    b = {}
    sx, sy, sz = COLOSSAL_SCHEM_SIZE
    for x in range(sx):
        for z in range(sz):
            border = (x == 0 or x == sx - 1 or z == 0 or z == sz - 1)
            b[(x, 0, z)] = "minecraft:cobblestone" if border else "minecraft:stone"

    pillar_xs = (0, 7, 14, 21, 28, 35)
    pillar_zs = (0, 5, 12, 17)
    for px in pillar_xs:
        for pz in pillar_zs:
            b[(px, 1, pz)] = "minecraft:stone_bricks"
            b[(px, 2, pz)] = "minecraft:stone_bricks"
            b[(px, 3, pz)] = "minecraft:stone_bricks"
            b[(px, 4, pz)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"

    for x in range(1, sx - 1):
        if x not in pillar_xs:
            b[(x, 1, 0)] = "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
            b[(x, 1, sz - 1)] = "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]"

    for x in range(sx):
        b[(x, 4, 0)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"
        b[(x, 4, sz - 1)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"
    for z in range(sz):
        b[(0, 4, z)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"
        b[(sx - 1, 4, z)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"

    return b


def test_colossal_schem(t):
    """Multi-chunk schematic (36x5x18, spanning 3x2 chunks) built end-to-end from chests,
    verifying 0 missing/wrong blocks."""
    model = colossal_schem_model()
    new_world(t, "colossal-schem", [("colossal gallery", COLOSSAL_SCHEM_SIZE, COLOSSAL_SCHEM_ORIGIN, model)], kit=False)
    chest_with(t, (96, -60, 97), [("dirt", 64)] * 2)
    chest_with(t, (96, -60, 98), [("stone", 64)] * 9 + [("cobblestone", 64)] * 2)
    chest_with(t, (96, -60, 99), [("stone_bricks", 64)] * 2 + [("oak_stairs", 64)] + [("oak_slab", 64)] * 2)
    t.cmd("/give @s diamond_pickaxe 1", "/give @s bread 32", "/tp @s 96 -60 100 0 0")
    time.sleep(1)

    t0 = time.time()
    line = run_scenario(t, "colossal-schem.txt", "TEST colossal_schem done", 1500)
    secs = time.time() - t0

    bad = model_diff(t, COLOSSAL_SCHEM_ORIGIN, COLOSSAL_SCHEM_SIZE, model)
    if bad:
        raise Fail("colossal schem: %d positions differ, e.g. %s (%s)" % (len(bad), bad[:6], line))
    return "multi-chunk 36x5x18 schematic built in %.0f s (0 wrong/missing blocks)" % secs


COLOSSAL_BRIDGE_ORIGIN = (120, -60, 99)
COLOSSAL_BRIDGE_SIZE = (4, 5, 9)


def colossal_bridge_model():
    """Bridge spanning across the 44x3x7 canal trench:
    y=0..2 (-60..-58): stone_bricks piers in the canal at z=101, 105.
    y=3 (-57): bridge deck spanning from north bank (z=99) to south bank (z=107).
    y=3 (-57): cobblestone deck edges, stone_bricks deck center, oak_stairs at approaches.
    y=4 (-56): oak_slab railings along deck edges."""
    b = {}
    sx, sy, sz = COLOSSAL_BRIDGE_SIZE

    # piers rising from canal floor (y=0,1,2 in local coords = -60, -59, -58)
    for px in (1, 2):
        for pz in (2, 6):
            b[(px, 0, pz)] = "minecraft:stone_bricks"
            b[(px, 1, pz)] = "minecraft:stone_bricks"
            b[(px, 2, pz)] = "minecraft:stone_bricks"

    # bridge deck at y=3 (world Y=-57) across z=0..8 (world Z=99..107)
    for z in range(sz):
        b[(1, 3, z)] = "minecraft:stone_bricks"
        b[(2, 3, z)] = "minecraft:stone_bricks"
        b[(0, 3, z)] = "minecraft:cobblestone"
        b[(3, 3, z)] = "minecraft:cobblestone"

    # approach stairs at z=0 (facing south) and z=sz-1 (facing north)
    b[(1, 3, 0)] = "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
    b[(2, 3, 0)] = "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
    b[(1, 3, sz - 1)] = "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]"
    b[(2, 3, sz - 1)] = "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]"

    # railings at y=4 (world Y=-56) along deck edges
    for z in range(sz):
        b[(0, 4, z)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"
        b[(3, 4, z)] = "minecraft:oak_slab[type=bottom,waterlogged=false]"

    return b


def test_colossal_canal(t):
    """Back-to-back multi-stage job: 44x3x7 canal trench dug with clear_area(),
    bridge schematic built across it, and entire canal flooded with water,
    with on food < 14 -> eat() and on mobs > 0 -> defend() active."""
    bridge_model = colossal_bridge_model()
    new_world(t, "canal-colossal", [("bridge", COLOSSAL_BRIDGE_SIZE, COLOSSAL_BRIDGE_ORIGIN, bridge_model)], kit=False)
    fill(t, (96, -61, 96, 147, -58, 110), "dirt")
    # 2x2 infinite water pool on the bank near chests for flood() refilling
    fill(t, (97, -58, 96, 98, -58, 97), "water")
    t.cmd("/tp @s 98 -57 98 0 0")
    eff = '{"minecraft:efficiency":5}'
    chest_with(t, (94, -57, 94), [])
    chest_with(t, (96, -57, 94), [("stone_bricks", 64), ("cobblestone", 64), ("oak_stairs", 16), ("oak_slab", 32)])
    chest_with(t, (98, -57, 94), [("diamond_pickaxe[enchantments=%s]" % eff, 1),
                                  ("diamond_shovel[enchantments=%s]" % eff, 1),
                                  ("diamond_sword", 1),
                                  ("bucket", 16)] + [("water_bucket", 1)] * 16 + [("bread", 32)])
    t.cmd("/give @s diamond_pickaxe%s 1" % ('[enchantments=%s]' % eff),
          "/give @s diamond_shovel%s 1" % ('[enchantments=%s]' % eff),
          "/give @s diamond_sword 1",
          "/give @s bread 16")
    time.sleep(1)

    t0 = time.time()
    t.start_log()
    t.run("colossal-canal.txt")
    t.wait_chat("1/3: Digging colossal canal trench", 30)

    # Exercise hunger / eat trigger during digging
    time.sleep(4)
    t.cmd("/effect give @s minecraft:hunger 15 50 true")
    t.b.wait(lambda: t.state()["food"] < 14, 40, what="food < 14")
    t.cmd("/effect clear @s minecraft:hunger")
    t.wait_chat("TEST colossal ate", 40)

    # Exercise hostile mob / defend trigger during digging/building
    time.sleep(4)
    t.cmd("/time set midnight")
    t.cmd("/summon minecraft:zombie 98 -57 102 {PersistenceRequired:1b}")
    t.wait_chat("TEST colossal defended", 40)
    t.cmd("/time set noon")

    line = wait_marker_or_end(t, "TEST colossal canal done", 1500)
    t.script_done(60)
    secs = time.time() - t0

    # 1. Verify bridge schematic is intact (ignore trench/bank cells at dy=0..2 not in bridge_model)
    bx0, by0, bz0 = COLOSSAL_BRIDGE_ORIGIN
    ignore_bridge = [(bx0 + dx, by0 + dy, bz0 + dz)
                     for dx in range(COLOSSAL_BRIDGE_SIZE[0])
                     for dy in range(3)
                     for dz in range(COLOSSAL_BRIDGE_SIZE[2])
                     if (dx, dy, dz) not in bridge_model]
    bad_bridge = model_diff(t, COLOSSAL_BRIDGE_ORIGIN, COLOSSAL_BRIDGE_SIZE, bridge_model, ignore=ignore_bridge)
    if bad_bridge:
        raise Fail("bridge damaged or not built: %d blocks differ, e.g. %s" % (len(bad_bridge), bad_bridge[:4]))

    # 2. Verify canal trench is dug and filled with water sources
    bridge_cells = set(bridge_model.keys())
    not_source = []
    dirt_left = []
    water_sources = 0
    for x in range(100, 144):
        for y in range(-60, -57):
            for z in range(100, 107):
                pos = (x, y, z)
                rel = (x - bx0, y - by0, z - bz0)
                if rel in bridge_cells and "air" not in bridge_model[rel]:
                    continue
                st = t.b("blockstate %d %d %d" % pos)["state"]
                if "dirt" in st:
                    dirt_left.append(pos)
                elif "water" in st and "level=0" in st:
                    water_sources += 1
                else:
                    not_source.append(((x, y, z), st.split("|")[0]))

    if dirt_left:
        raise Fail("canal trench not fully dug: %d dirt blocks remain, e.g. %s" % (len(dirt_left), dirt_left[:4]))
    if not_source:
        raise Fail("canal not fully flooded: %d cells are not water sources, e.g. %s (%s)" % (len(not_source), not_source[:4], line))

    # 3. Verify no water escaped outside the canal
    water_pool = [(x, -58, z) for x in range(97, 99) for z in range(96, 98)]
    around = sum(layers(t, [(80, -66, 80, 160, -54, 130)])["water"])
    if around != water_sources + len(water_pool):
        wet = [(x, y, z, t.block((x, y, z)).split("|")[0]) for x in range(96, 148) for y in range(-63, -56) for z in range(96, 112)
               if not (100 <= x <= 143 and -60 <= y <= -58 and 100 <= z <= 106) and (x, y, z) not in water_pool and "water" in t.block((x, y, z))]
        raise Fail("water leaked outside canal: %d extra wet blocks, e.g. %s" % (around - water_sources - len(water_pool), wet[:6]))

    return "colossal canal 44x3x7: trench dug, bridge intact, %d water sources filled in %.0f s (%s)" % (water_sources, secs, line)


# ------------------------------------------------------------------ tunnels (clear_area digs a tunnel from its end)

TUNNEL_SPACE = (78, -60, 86, 135, -44, 106)   # everything the tunnel tests build, cleared before and after


def tunnel_space(t):
    x1, y1, z1, x2, y2, z2 = TUNNEL_SPACE
    t.cmd("/fill %d %d %d %d %d %d air" % (x1, y1, z1, x2, y2, z2),
          "/fill %d -61 %d %d -61 %d grass_block" % (x1, z1, x2, z2))


def tunnel_setup(t, hill, items):
    """A stone hill (x1, y1, z1, x2, y2, z2) on the flat world, a fast pickaxe and the given items."""
    reset_area(t)
    tunnel_space(t)
    t.cmd("/fill %d %d %d %d %d %d stone" % hill, "/give @s diamond_pickaxe[enchantments={\"minecraft:efficiency\":5}] 1",
          "/effect give @s minecraft:haste infinite 1 true", "/effect give @s minecraft:saturation infinite 0 true")
    for it in items:
        t.cmd("/give @s " + it)
    t.b("own_all")   # Westside only uses owned items: the coal and planks for torches came from /give


def tunnel_check(t, box, roof_y, what):
    """Every block of the tunnel box is gone (wall torches aside), the roof above it is untouched; the torch count."""
    x1, y1, z1, x2, y2, z2 = box
    line = t.wait_chat("TEST tunnel done", 900)
    if "left=0" not in line:
        raise Fail("clear_area did not return 0: " + line)
    left, torches = [], 0
    for x in range(x1, x2 + 1):
        for y in range(y1, y2 + 1):
            for z in range(z1, z2 + 1):
                b = t.block((x, y, z))
                if "wall_torch" in b:
                    torches += 1
                elif "air" not in b:
                    left.append((x, y, z, b))
    if left:
        raise Fail("%d blocks left in the tunnel, e.g. %s" % (len(left), left[:5]))
    holes = [(x, z) for x in range(x1 + 1, x2 + 1) for z in range(z1, z2 + 1) if "stone" not in t.block((x, roof_y, z))]
    if holes:
        raise Fail("%s: the roof was dug through at %d places, e.g. %s" % (what, len(holes), holes[:5]))
    if torches == 0:
        raise Fail("%s: no wall torch in the tunnel" % what)
    return torches


def test_tunnel_mouth(t):
    """A 30 long 3x3 tunnel into a stone hill, open at its west end: dug from that end inward (the roof stays whole),
    lit with wall torches from the inventory."""
    try:
        tunnel_setup(t, (100, -60, 90, 133, -50, 102), ["torch 16"])
        t.cmd("/tp @s 95 -60 96 -90 0")
        time.sleep(1)
        t.start_log()
        t.run("tunnel-mouth.txt")
        t.wait_chat("TEST tunnel armed", 10)
        line = t.wait_chat("Digging the area as a tunnel", 20)
        if "open end at 99 -60" not in line:
            raise Fail("not entered at the open west end: " + line)
        torches = tunnel_check(t, (100, -60, 95, 129, -58, 97), -57, "mouth")
        return "dug from the open end, roof whole, %d wall torches" % torches
    finally:
        tunnel_space(t)


def test_tunnel_buried(t):
    """A tunnel inside a hill with no open end: a ramp is dug down to the west end from the hill top, then the tunnel
    from there. No torches at hand: they are crafted from coal and planks."""
    try:
        tunnel_setup(t, (80, -60, 88, 133, -50, 104), ["coal 4", "oak_planks 4"])
        t.cmd("/tp @s 90 -49 96 90 0")
        time.sleep(1)
        t.start_log()
        t.run("tunnel-buried.txt")
        t.wait_chat("TEST tunnel armed", 10)
        line = t.wait_chat("Digging the area as a tunnel", 20)
        if "ramp down from 89 -49" not in line:
            raise Fail("no ramp from the hill top west of the tunnel: " + line)
        torches = tunnel_check(t, (100, -60, 95, 125, -58, 97), -57, "buried")
        # the ramp: one block higher per block westward, from the tunnel floor up to the hill top
        zr = next((z for z in (95, 96, 97) if "air" in t.block((99, -59, z))), None)
        if zr is None:
            raise Fail("no ramp step next to the tunnel's west end")
        for i in range(1, 11):
            for y in (-60 + i, -59 + i):
                b = t.block((100 - i, y, zr))
                if "air" not in b and "wall_torch" not in b:   # the ramp gets torches too
                    raise Fail("ramp step %d is not dug at %d %d %d" % (i, 100 - i, y, zr))
        if not any("crafting" in l and "torch" in l for l in t.b("chatlog 0")["lines"]) and t.count("torch") == 0 and torches == 0:
            raise Fail("no torches were crafted")
        return "ramp dug down from the hill top, tunnel dug, %d wall torches (crafted)" % torches
    finally:
        tunnel_space(t)


def test_tunnel_tall(t):
    """A 7 high tunnel dug from its open end: the top rows are out of the bot's reach from the floor, so it pillars
    for them and takes the pillars away again."""
    try:
        tunnel_setup(t, (100, -60, 90, 133, -48, 102), ["torch 16", "dirt 64"])
        t.cmd("/tp @s 95 -60 96 -90 0")
        time.sleep(1)
        t.start_log()
        t.run("tunnel-tall.txt")
        t.wait_chat("TEST tunnel armed", 10)
        t.wait_chat("Digging the area as a tunnel", 20)
        torches = tunnel_check(t, (100, -60, 95, 119, -54, 97), -53, "tall")
        dirt = [(x, y, z) for x in range(99, 121) for y in range(-60, -53) for z in range(94, 99) if "dirt" in t.block((x, y, z))]
        if dirt:
            raise Fail("scaffolding left: %s" % dirt[:5])
        return "7 high tunnel dug, no scaffolding left, %d wall torches" % torches
    finally:
        tunnel_space(t)


TUNNEL_TESTS = [("tunnel_mouth", test_tunnel_mouth), ("tunnel_buried", test_tunnel_buried), ("tunnel_tall", test_tunnel_tall)]


CANAL_TESTS = [("canal_layers", test_canal_layers), ("canal_pillar_scaffold", test_canal_pillar_scaffold),
               ("canal_scaffold_schem", test_canal_scaffold_schem), ("canal_water_pond", test_canal_water_pond),
               ("canal_water_river", test_canal_water_river), ("canal_flood_bucket", test_canal_flood_bucket),
               ("canal_flood_two_water", test_canal_flood_two_water), ("canal_flood_stack", test_canal_flood_stack),
               ("canal_flood_pond", test_canal_flood_pond), ("canal_flood_none", test_canal_flood_none), ("canal_flood_wide", test_canal_flood_wide), ("canal_smoke", test_canal_smoke),
               ("canal_schem_two", test_canal_schem_two), ("canal_schem_needed", test_canal_schem_needed),
               ("canal_survival_dump", test_canal_survival_dump), ("canal_survival_restock", test_canal_survival_restock),
               ("canal_tools_schem", test_canal_tools_schem), ("canal_schem_water", test_canal_schem_water), ("canal_move", test_canal_move), ("canal_schem_unsupported", test_canal_schem_unsupported), ("canal_flood_resume", test_canal_flood_resume),
               ("colossal_canal", test_colossal_canal)]


def chest_opens(t, n):
    """How many chests the script opened between its 'TEST start n' and 'TEST end n' lines, and the end line."""
    lines = t.lines()
    i = next((k for k, l in enumerate(lines) if "TEST start %d" % n in l), None)
    j = next((k for k, l in enumerate(lines) if "TEST end %d" % n in l), None)
    if i is None or j is None:
        raise Fail("step %d did not run (chat: %s)" % (n, lines[-3:]))
    return sum(1 for l in lines[i:j] if "] Chest: " in l or l.strip().startswith("Chest: ")), lines[j], lines[i:j]


def test_chest_index(t):
    """The chest index: a fetch from a list of chests opens only the chests known to hold the item (nearest first),
    one that is nowhere opens nothing while the index is fresh, stale entries are opened again, and the index
    survives leaving and rejoining the world."""
    name = "chest-index-%d" % RUN_ID
    new_world(t, "chest-index", kit=False)
    chest_with(t, (96, -60, 96), [("stone", 64)])
    chest_with(t, (96, -60, 98), [("gravel", 64)])
    chest_with(t, (96, -60, 100), [("sand", 64)])
    time.sleep(1)
    line = run_scenario(t, "chest-index.txt", "TEST done", 240)
    expect = {1: (2, "got=10 have=10"), 2: (1, "got=5 have=5"), 3: (1, "got=10 have=20"), 4: (0, "got=0 have=0"),
              5: (3, "got=0"), 6: (1, "put=20 gravel_in_b=64 young=true")}
    problems = []
    for n, (opens, text) in expect.items():
        k, end, steps = chest_opens(t, n)
        if k != opens or text not in end:
            problems.append("step %d: %d chests opened (expected %d), %s" % (n, k, opens, end.split("] ")[-1]))
    if problems:
        raise Fail("; ".join(problems))
    # leave and come back: the index is read from its file, the chests were not opened again
    t.b("leave")
    t.b.wait(lambda: t.b("state")["screen"].endswith("TitleScreen"), 120, step=1, what="the title screen")
    t.b("world " + name)
    t.b.wait(lambda: t.b("state")["inWorld"], 300, step=1, what="the world to load")
    t.b.wait(lambda: t.b("state")["screen"] == "", 60, step=1, what="the loading screen to close")
    wait_server(t)
    time.sleep(3)
    t.start_log()
    t.cmd("/tp @s 100 -60 100 0 0")
    line = run_scenario(t, "chest-index-2.txt", "TEST done", 120)
    k7, end7, _ = chest_opens(t, 7)
    k8, end8, _ = chest_opens(t, 8)
    stone = next((l for l in t.lines() if "TEST known" in l), "")
    if "stone_in_a=59" not in stone:
        raise Fail("after the rejoin the index lost the chest contents: %s" % (stone or t.lines()[-3:]))
    if k7 != 0 or "got=0" not in end7:
        raise Fail("after the rejoin an item that is nowhere opened %d chests: %s" % (k7, end7))
    if k8 != 1 or "got=10" not in end8:
        raise Fail("after the rejoin sand opened %d chests (expected 1, the one that holds it): %s" % (k8, end8))
    return "cold: 2 opens, then 1, 1, nowhere 0, stale 3, put 1; after the rejoin: nowhere 0, sand 1"


def test_hotbar_tools(t):
    """Wanted tools that only sit in the main inventory are moved into the hotbar (not over food or pinned slots)."""
    reset_area(t)
    t.cmd(*["/item replace entity @s hotbar.%d with cobblestone 64" % i for i in range(8)],
          "/item replace entity @s hotbar.8 with bread 8",
          "/give @s diamond_pickaxe 1", "/give @s diamond_shovel 1")
    t.run("hotbar-tools.txt")
    t.wait_chat("TEST hotbar done", 30)
    hb = t.state()["hotbar"]
    missing = [x for x in ("diamond_pickaxe", "diamond_shovel") if x not in hb]
    if missing:
        raise Fail("not in the hotbar: %s (hotbar %s)" % (missing, hb))
    if hb[8] != "bread":
        raise Fail("the food slot was taken: hotbar %s" % hb)
    return "pickaxe and shovel moved into the hotbar, bread stayed in slot 9 (%s)" % hb


def test_air(t):
    """Shut in under water (a stone lid one block over the water): the air guard breaks out before drowning."""
    reset_area(t)
    t.cmd("/fill 102 -62 98 106 -54 102 stone", "/fill 103 -62 99 105 -55 101 water",
          "/fill 103 -54 99 105 -54 101 stone",   # the lid: water right up to it, no air pocket
          "/give @s diamond_pickaxe 1", "/tp @s 104 -60 100")
    t.run("air.txt")
    t.wait_chat("TEST air armed", 10)
    t.wait_chat("Running out of air", 40)
    t.b.wait(lambda: (lambda s: s if not s["underWater"] else None)(t.state()), 40, what="the head above water")
    st = t.state()
    t.b("stopscript")
    if any("drowned" in l or " died" in l for l in t.lines()) or st["health"] <= 0:
        raise Fail("drowned (%s)" % [l for l in t.lines() if "air" in l.lower() or "drown" in l][-4:])
    return "came up for air (health %.0f, air %d)" % (st["health"], st["air"])


def test_clear_wet(t):
    """Blocks next to water are mined too: the water is sealed with a junk block first (since 2.16.12), so the area
    ends clear, nothing is left over and no water runs into the cleared area."""
    reset_area(t)
    t.cmd("/fill 102 -60 92 108 -60 96 dirt", "/fill 109 -60 91 110 -59 97 stone", "/fill 109 -60 93 109 -59 95 water",
          "/give @s diamond_shovel 1")
    t.run("clear-wet.txt")
    line = t.wait_chat("TEST cleared", 120)
    done = next((l for l in t.lines() if "clear_area done" in l), "")
    if "left=0" not in line:
        raise Fail("clear_area left blocks: " + line + " / " + done)
    if not any("Sealed off water" in l for l in t.lines()):
        raise Fail("the water beside the area was not sealed: " + done)
    left = [(x, z) for x in range(102, 109) for z in range(92, 97) if "dirt" in t.block((x, -60, z))]
    if left:
        raise Fail("%d dirt blocks left, e.g. %s: %s" % (len(left), left[:4], done))
    wet = [(x, z) for x in range(102, 109) for z in range(92, 97) if "water" in t.block((x, -60, z))]
    if wet:
        raise Fail("water ran into the cleared area at %s" % wet[:4])
    return done.split("] ", 1)[-1][:100]



def plant(t, feature, p):
    """/place feature at p; returns False (and says why in the log) when the game could not place it."""
    mark = t.b("chatlog 0")["next"]
    t.cmd("/place feature minecraft:%s %d %d %d" % (feature, p[0], p[1], p[2]))
    time.sleep(0.5)
    bad = [l for l in t.b("chatlog %d" % mark)["lines"] if "ailed" in l or "nknown" in l or "rror" in l]
    if bad:
        log("plant %s at %s: %s" % (feature, p, bad[0][:120]))
    return not bad


def kv(line, key):
    m = re.search(r"\b%s=(-?[0-9.]+|null)" % key, line)
    if not m:
        raise Fail("no %s= in '%s'" % (key, line))
    return None if m.group(1) == "null" else float(m.group(1))


def dirt_at(t, a, b):
    """Where dirt stands in the box (slow: one bridge call per cell; only used to explain a failure)."""
    return [(x, y, z) for y in range(a[1], b[1] + 1) for x in range(a[0], b[0] + 1) for z in range(a[2], b[2] + 1)
            if "minecraft:dirt" == t.block((x, y, z)).split("|")[0]][:10]


def test_trees_small(t):
    """clear_trees() on an oak and a birch, no chest: no log left, no scaffolding left, the logs are carried and
    reported, the 64 dirt for scaffolding are all back."""
    new_world(t, "trees-small")
    t.cmd("/tp @s 100 -60 100 0 0")
    time.sleep(2)
    planted = [f for f, p in (("oak", (96, -60, 96)), ("birch", (104, -60, 104))) if plant(t, f, p)]
    if not planted:
        raise Fail("no tree could be planted")
    t.cmd("/give @s dirt 64")
    time.sleep(1)
    line = run_scenario(t, "trees-small.txt", "TEST trees done", 400)
    start = next((l for l in t.lines() if "TEST trees start" in l), "")
    if kv(line, "left") != 0:
        raise Fail("logs left standing: %s (%s)" % (line, start))
    if kv(line, "scaffold") != 0:
        raise Fail("scaffolding left in the area: %s at %s" % (line, dirt_at(t, (92, -60, 92), (110, -52, 110))))
    oak = kv(line, "oak") or 0
    if "oak" in planted and (oak <= 0 or kv(line, "carried") < oak):
        raise Fail("the oak logs were not reported / carried: %s" % line)
    dirt = t.count("dirt")
    if dirt < 64:
        raise Fail("only %d of the 64 scaffolding dirt came back" % dirt)
    return "%s cleared (%s); %s; %d dirt back" % ("+".join(planted), start.split("TEST trees ")[-1], line.split("done ")[-1], dirt)


def test_trees_chunks(t):
    """The same oak and birch with 8-block chunks and bands: cut chunk by chunk (the log says so); no log left, no scaffolding left, the logs are carried and
    reported, the 64 dirt for scaffolding are all back."""
    new_world(t, "trees-chunks")
    t.cmd("/tp @s 100 -60 100 0 0")
    time.sleep(2)
    planted = [f for f, p in (("oak", (96, -60, 96)), ("birch", (104, -60, 104))) if plant(t, f, p)]
    if not planted:
        raise Fail("no tree could be planted")
    t.cmd("/give @s dirt 64")
    time.sleep(1)
    line = run_scenario(t, "trees-chunks.txt", "TEST trees done", 400)
    start = next((l for l in t.lines() if "TEST trees start" in l), "")
    if kv(line, "left") != 0:
        raise Fail("logs left standing: %s (%s)" % (line, start))
    if kv(line, "scaffold") != 0:
        raise Fail("scaffolding left in the area: %s at %s" % (line, dirt_at(t, (92, -60, 92), (110, -52, 110))))
    oak = kv(line, "oak") or 0
    if "oak" in planted and (oak <= 0 or kv(line, "carried") < oak):
        raise Fail("the oak logs were not reported / carried: %s" % line)
    dirt = t.count("dirt")
    if dirt < 64:
        raise Fail("only %d of the 64 scaffolding dirt came back" % dirt)
    chunk_lines = [l for l in t.lines() if "clear_trees: chunk " in l]
    if len(chunk_lines) < 4:
        raise Fail("it was not cut into chunks: %d chunk lines" % len(chunk_lines))
    return "%d chunks; %s cleared (%s); %s; %d dirt back" % (len(chunk_lines), "+".join(planted), start.split("TEST trees ")[-1], line.split("done ")[-1], dirt)


FOREST = [("oak", (92, -60, 92)), ("birch", (102, -60, 92)), ("fancy_oak", (114, -60, 94)), ("mega_spruce", (92, -60, 106)),
          ("dark_oak", (106, -60, 108)), ("jungle_tree", (118, -60, 108)), ("mangrove", (96, -60, 120)),
          ("huge_red_mushroom", (110, -60, 122)), ("huge_brown_mushroom", (120, -60, 122))]


# the forest is planted in four groups, each its own test on its own game: the same checks as one big forest, in a quarter of the time
FOREST_GROUPS = {
    "spruce": (["mega_spruce"], 40),                                         # 2x2 spruce: Midtown stalls on it for minutes
    "jungle": (["jungle_tree", "fancy_oak"], 6),                            # vines
    "dark": (["dark_oak", "mangrove"], 25),                                  # roots
    "mixed": (["oak", "birch", "huge_red_mushroom", "huge_brown_mushroom"], 6),    # bee nest, mushrooms
}


def run_forest(t, group):
    """clear_trees(chest) on part of a mixed forest (2x2 mega spruce, dark oak, jungle with vines, mangrove with roots,
    huge mushrooms, a bee nest): nothing of the trees left, no scaffolding left, the logs end up in the chest, the report
    counts them."""
    features, min_logs = FOREST_GROUPS[group]
    new_world(t, "trees-forest-" + group)
    t.cmd("/tp @s 105 -60 105 0 0")
    time.sleep(3)
    planted = [f for f, p in FOREST if f in features and plant(t, f, p)]
    if len(planted) < len(features) - (1 if len(features) > 2 else 0):
        raise Fail("only %s of %s could be planted" % (planted, features))
    if "oak" in planted:
        t.cmd("/setblock 93 -58 92 minecraft:bee_nest")
    chest_with(t, (100, -60, 84), [])
    t.cmd("/give @s dirt 128", "/tp @s 100 -60 100 0 0")
    line = run_scenario(t, "trees-forest.txt", "TEST forest done", 1500)
    start = next((l for l in t.lines() if "TEST forest start" in l), "")
    chest = next((l for l in t.lines() if "TEST forest chest" in l), "")
    got = next((l for l in t.lines() if "TEST forest got" in l), "")
    if kv(line, "left") != 0:
        raise Fail("tree blocks left standing: %s (%s)" % (line, start))
    if kv(line, "scaffold") != 0:
        raise Fail("scaffolding left in the area: %s at %s" % (line, dirt_at(t, (86, -60, 88), (124, -55, 128))))
    if "oak" in planted or "birch" in planted or "mega_spruce" in planted or "dark_oak" in planted or "jungle_tree" in planted:
        if kv(line, "logs") < min_logs:
            raise Fail("too few logs reported (%d wanted): %s / %s" % (min_logs, line, got))
    if kv(line, "carried_logs") > 0:
        raise Fail("logs still carried, not in the chest: %s" % line)
    if "log" not in chest and "stem" not in chest and "mushroom" not in chest:
        raise Fail("no logs in the chest: %s" % chest)
    if kv(line, "dirt_carried") < 100:
        raise Fail("scaffolding dirt went missing (or into the chest): %s / %s" % (line, chest))
    return "planted %s; %s; %s" % (",".join(planted), start.split("TEST forest ")[-1], line.split("done ")[-1])


def _forest(group):
    return lambda t: run_forest(t, group)


TREE_TESTS = [("trees_small", test_trees_small), ("trees_chunks", test_trees_chunks)] + [("trees_forest_" + g, _forest(g)) for g in FOREST_GROUPS]


BENCH_SPOTS = [("oak", (84, -60, 92)), ("birch", (94, -60, 90)), ("oak", (108, -60, 92)), ("birch", (120, -60, 94)),
               ("oak", (88, -60, 104)), ("oak", (100, -60, 106)), ("birch", (112, -60, 106)), ("oak", (122, -60, 108)),
               ("birch", (86, -60, 120)), ("oak", (98, -60, 122)), ("oak", (110, -60, 120)), ("birch", (122, -60, 124))]


def run_bench(t, n):
    """Speed benchmark: the same 12 oaks and birches cleared into a chest; reports the seconds clear_trees() took.
    Not part of the default run (name it: trees_bench_1 ... trees_bench_16)."""
    new_world(t, "trees-bench-%d" % n)
    t.cmd("/tp @s 105 -60 105 0 0")
    time.sleep(3)
    planted = [f for f, p in BENCH_SPOTS if plant(t, f, p)]
    if len(planted) < 10:
        raise Fail("only %d of %d trees could be planted" % (len(planted), len(BENCH_SPOTS)))
    chest_with(t, (100, -60, 84), [])
    t.cmd("/give @s dirt 128", "/tp @s 100 -60 100 0 0")
    line = run_scenario(t, "trees-bench.txt", "TEST bench done", 1500)
    if kv(line, "left") != 0:
        raise Fail("tree blocks left standing: %s" % line)
    return line.split("bench ", 1)[-1]


BENCH_TESTS = [("trees_bench_%d" % k, (lambda k: lambda t: run_bench(t, k))(k)) for k in range(1, 17)]


FAR_SEED = 20261109
FAR_DIST = 400   # blocks between the chest and the forest


def _surface(t, x, z, tries=40):
    """Height of the ground at x, z (first block from the top that is not air, leaves or a log), or None while the chunk is not there."""
    for _ in range(tries):
        for y in range(170, -64, -1):
            b = t.block((x, y, z)).split("|")[0]
            if "air" in b or "leaves" in b or "_log" in b:
                continue
            if y == 170:
                break
            return y, b
        time.sleep(1)
    return None


def run_far(t, n):
    """Speed test in a normal (not flat) world: a natural forest about FAR_DIST blocks from the chest. clear_trees(chest)
    walks there, cuts the box around the located forest and comes back. Reports seconds and what was left.
    Not part of the default run (name it: trees_far_1 ... trees_far_16)."""
    name = "trees-far-%d-%d" % (n, RUN_ID)
    fresh_world(t, name, normal=True)
    wait_server(t)
    t.cmd("/gamemode creative", "/clear @s", "/tp @s 0 250 0", "/buildtools protect clear")
    time.sleep(5)
    mark = t.b("chatlog 0")["next"]
    t.cmd("/locate biome minecraft:forest")
    m = None
    for _ in range(60):
        m = next((re.search(r"\[(-?\d+), (~|-?\d+), (-?\d+)\]", l) for l in t.b("chatlog %d" % mark)["lines"] if "nearest" in l and "[" in l), None)
        if m:
            break
        time.sleep(1)
    if not m:
        raise Fail("no forest located: %s" % t.b("chatlog %d" % mark)["lines"][-2:])
    fx, fz = int(m.group(1)), int(m.group(3))
    t.cmd("/tp @s %d 250 %d" % (fx, fz))
    time.sleep(5)
    fs = _surface(t, fx, fz)
    if not fs:
        raise Fail("forest chunk did not load at %d %d" % (fx, fz))
    base = None
    for dx, dz in ((-FAR_DIST, 0), (FAR_DIST, 0), (0, FAR_DIST), (0, -FAR_DIST), (283, 283), (-283, 283), (283, -283), (-283, -283)):
        bx, bz = fx + dx, fz + dz
        t.cmd("/tp @s %d 250 %d" % (bx, bz))
        time.sleep(4)
        s = _surface(t, bx, bz)
        if s and "water" not in s[1] and "ice" not in s[1] and "lava" not in s[1] and abs(s[0] - fs[0]) <= 15:
            base = (bx, s[0], bz)
            break
    if not base:
        raise Fail("no dry land %d blocks from the forest at %d %d" % (FAR_DIST, fx, fz))
    bx, by, bz = base
    t.cmd("/tp @s %d %d %d" % (bx + 2, by + 1, bz), "/gamemode survival")
    chest_with(t, (bx, by + 1, bz), [])
    give_kit(t)
    t.cmd("/give @s dirt 128")
    half = 46
    t.cmd("/gamemode creative", "/tp @s %d %d %d" % (fx, fs[0] + 3, fz))
    time.sleep(4)
    planted = 0
    for i, (gx, gz) in enumerate((x, z) for x in range(-40, 41, 8) for z in range(-40, 41, 8)):
        sp = _surface(t, fx + gx, fz + gz)
        log("trees_far: spot %d %d -> %s" % (fx + gx, fz + gz, sp))
        if sp and "water" not in sp[1] and "ice" not in sp[1] and "sand" not in sp[1] and plant(t, "oak" if i % 3 else "birch", (fx + gx, sp[0] + 1, fz + gz)):
            planted += 1
    if planted < 14:   # (about 25 on dry land are planted: one per 8x8)
        raise Fail("only %d trees could be planted at the forest" % planted)
    t.cmd("/tp @s %d %d %d" % (bx + 2, by + 1, bz), "/gamemode survival")
    box = (fx - half, fs[0] - 12, fz - half, fx + half, fs[0] + 45, fz + half)
    path = os.path.join(HERE, "..", "..", "tmp", "trees-far-%d.txt" % n)
    with open(path, "w") as f:
        f.write("""// trees_far: a natural forest %d blocks from the chest, cleared into it; prints how many seconds it took
stall(1)
let wood_chest = pos(%d, %d, %d)
let body = ["oak_log", "birch_log", "bee_nest", "vine"]
select(pos(%d, %d, %d), pos(%d, %d, %d))
let before = count_blocks(body)
let t0 = now()
print("TEST far start blocks={before}")
let got = clear_trees(wood_chest)
let secs = round((now() - t0) / 1000, 1)
let left = count_blocks(body)
let dirt_carried = count("dirt")
print("TEST far done secs={secs} left={left} dirt_carried={dirt_carried} blocks={before}")
""" % ((FAR_DIST, bx, by + 1, bz) + box))
    log("trees_far: forest at %d %d (ground %d), chest at %d %d %d, box %s" % (fx, fz, fs[0], bx, by + 1, bz, box))
    line = run_scenario(t, path, "TEST far done", 2700)
    dist = ((fx - bx) ** 2 + (fz - bz) ** 2) ** 0.5
    return "%.0f blocks away; %s" % (dist, line.split("far ", 1)[-1])


FAR_TESTS = [("trees_far_%d" % k, (lambda k: lambda t: run_far(t, k))(k)) for k in range(1, 17)]


TESTS = [("phase_protection", test_phase_protection), ("smoke", test_smoke), ("workspace", test_workspace), ("viewport", test_viewport), ("monitor", test_monitor), ("panels", test_panels), ("ui_screens", test_ui_screens), ("fill_water", test_fill_water), ("fill_water_deep", test_fill_water_deep), ("fill_water_shaft", test_fill_water_shaft), ("fill_water_submerged_shaft", test_fill_water_submerged_shaft), ("fill_water_submerged_pocket", test_fill_water_submerged_pocket), ("fill_water_floor_shaft", test_fill_water_floor_shaft), ("fill_water_floor_shaft_l", test_fill_water_floor_shaft_l), ("fill_water_floor_shaft_cross", test_fill_water_floor_shaft_cross), ("fill_water_corridor_shaft", test_fill_water_corridor_shaft), ("fill_water_corridor_shaft_nodive", test_fill_water_corridor_shaft_nodive), ("fill_water_sealed_pocket", test_fill_water_sealed_pocket), ("fill_water_pocket_buried", test_fill_water_pocket_buried), ("fill_water_pocket_ledge", test_fill_water_pocket_ledge), ("fill_water_under_rim", test_fill_water_under_rim), ("fill_water_tunnel_rise", test_fill_water_tunnel_rise), ("eat", test_eat), ("trade_iron", test_trade_iron), ("trade_iron_inventory", test_trade_iron_inventory), ("trade_iron_menu", test_trade_iron_menu), ("compact_many", test_compact_many), ("unpack_many", test_unpack_many), ("compact_rounds", test_compact_rounds), ("craft_pistons", test_craft_pistons), ("craft_note_blocks", test_craft_note_blocks), ("craft_observers", test_craft_observers), ("westside_dispensers", test_westside_dispensers), ("westside_chain", test_westside_chain), ("task_progress", test_task_progress), ("take_food", test_take_food), ("bot_chat", test_bot_chat), ("defend", test_defend), ("spawn_at_bed", test_spawn_at_bed), ("death_recover", test_death_recover), ("death_unlimited", test_death_unlimited),("clear_resume", test_clear_resume), ("clear_shaft", test_clear_shaft), ("clear_overnight_stress", test_clear_overnight_stress), ("dump", test_dump), ("chest_index", test_chest_index), ("hotbar_tools", test_hotbar_tools), ("air", test_air), ("clear_wet", test_clear_wet),
         ("schem_list", test_schem_list), ("schem_add", test_schem_add), ("schem_fix", test_schem_fix), ("schem_fix_wrong", test_schem_fix_wrong), ("schem_exact", test_schem_exact),
         ("colossal_schem", test_colossal_schem)]

MIDTOWN_TESTS = [("roads_ride", test_roads_ride), ("roads_blocked", test_roads_blocked), ("roads_bridge", test_roads_bridge), ("roads_draw", test_roads_draw), ("roads_record", test_roads_record), ("midtown_smoke", test_midtown_smoke), ("midtown_eat", test_midtown_eat), ("midtown_defend", test_midtown_defend)]

TESTS += CANAL_TESTS
TESTS += TUNNEL_TESTS
TESTS += TREE_TESTS
TESTS += BENCH_TESTS
TESTS += FAR_TESTS
TESTS += MIDTOWN_TESTS


# ------------------------------------------------------------------ main

def enter_world(b):
    st = b.wait(lambda: (lambda s: s if s["inWorld"] or s["screen"].endswith("TitleScreen") else None)(b("state")),
                240, step=1, what="the title screen")
    if not st["inWorld"]:
        time.sleep(3)   # let the resource reload finish
        r = b("world " + mc.WORLD)
        log("world '%s' %s" % (mc.WORLD, "created (flat, creative, cheats)" if r.get("created") else "opened"))
        b.wait(lambda: b("state")["inWorld"], 300, step=1, what="the world to load")
    b.wait(lambda: b("state")["screen"] == "", 60, step=1, what="the loading screen to close")
    time.sleep(3)
    t = Ctx(b)
    t.world = mc.WORLD
    # world rules for repeatable tests; the answers go to the log for checking
    t.start_log()
    t.cmd("/gamerule advance_time false", "/gamerule advance_weather false", "/gamerule spawn_mobs false",
          "/difficulty easy", "/tick rate %d" % TICK_RATE)
    for l in t.lines():
        log("  setup:", l)
    return t


TEST_TIMEOUT = 600          # seconds; a test that takes longer fails and its game is restarted
RAM_PER_CLIENT_GB = 3.5     # a game with its 3 GB heap (MANHATTAN_XMX) and its own memory
TEST_TIMEOUTS = {**{"trees_bench_%d" % k: 1500 for k in range(1, 17)}, **{"trees_far_%d" % k: 3000 for k in range(1, 17)}, "trees_forest_spruce": 1200, "trees_forest_jungle": 1200, "colossal_canal": 1500, "colossal_schem": 1200, "canal_smoke": 1200}   # Midtown stalls on the 2x2 spruce (2 min a try); --test-timeout can only raise it
MAX_WORKERS = 16            # bridge ports 25700+N for worker N: 25701..25716 (the other harness uses 25599 and 25601..25603)
LONG_FIRST = ["trees_forest_spruce", "trees_small", "clear_resume", "schem_exact", "schem_fix_wrong", "schem_fix", "fill_water", "schem_add"]   # start the slow ones first


UNKNOWN_SECONDS = 600       # a test with no recorded duration is scheduled as if it were long


def load_durations(root):
    try:
        with open(os.path.join(root, "durations.json"), encoding="utf-8") as f:
            return {k: float(v) for k, v in json.load(f).items()}
    except (OSError, ValueError):
        return {}


def save_durations(root, durations, results):
    """The last duration of every test that ran to its end (not a hard timeout), for the next run's schedule."""
    for r in results:
        if len(r) > 3 and r[3] > 0 and not str(r[2]).startswith("hard timeout"):
            durations[r[0]] = round(float(r[3]), 1)
    try:
        with open(os.path.join(root, "durations.json"), "w", encoding="utf-8") as f:
            json.dump(durations, f, indent=1, sort_keys=True)
    except OSError:
        pass


def free_ram_gb():
    try:
        import ctypes

        class MS(ctypes.Structure):
            _fields_ = [("l", ctypes.c_ulong), ("load", ctypes.c_ulong), ("total", ctypes.c_ulonglong),
                        ("avail", ctypes.c_ulonglong), ("a", ctypes.c_ulonglong), ("b", ctypes.c_ulonglong),
                        ("c", ctypes.c_ulonglong), ("d", ctypes.c_ulonglong), ("e", ctypes.c_ulonglong)]
        m = MS()
        m.l = ctypes.sizeof(MS)
        ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(m))
        return m.avail / 2 ** 30
    except Exception:
        return 6.0


def run_one(t, name, fn, timeout):
    """Runs one test in a thread with a hard time limit. Returns (ok, info, seconds, hung)."""
    t0 = time.time()
    t.start_log()
    box = {}

    def body():
        try:
            box["info"] = fn(t)
        except Exception as e:   # noqa: BLE001
            box["err"] = e
            box["tb"] = traceback.format_exc()

    th = threading.Thread(target=body, daemon=True)
    th.start()
    th.join(timeout)
    if th.is_alive():
        return False, "hard timeout after %d s: the test did not finish (the game is restarted)" % timeout, time.time() - t0, True
    if "err" in box:
        e = box["err"]
        detail = str(e) if isinstance(e, (Fail, BridgeError)) else box["tb"]
        try:
            t.b("stopscript")
            chat = t.lines()[-15:]
        except Exception:
            chat = []
        if chat:
            detail += "\n      chat:\n        " + "\n        ".join(chat)
        return False, detail, time.time() - t0, False
    return True, box.get("info", ""), time.time() - t0, False


def wait_server(t, timeout=60):
    """The integrated server answers block queries (it is not there for a moment after a world switch)."""
    def ok():
        try:
            t.b("layers 0 0 0 0 0 0")
            return True
        except BridgeError:
            return False
    t.b.wait(ok, timeout, step=0.5, what="the world's server")


def leave_world(t):
    """Back to the title screen. With many games at once the save on leaving can take longer than the bridge waits
    for the answer: the answer is then an error, but the game still leaves, so wait for the title screen either way."""
    try:
        t.b("leave")
    except BridgeError as e:
        log("  leave answered late (%s); waiting for the title screen" % e)
    t.b.wait(lambda: t.b("state")["screen"].endswith("TitleScreen"), 240, step=1, what="the title screen")


def fresh_world(t, name, normal=False):
    """Leaves the current world and opens (creating it flat, creative, cheats on) a world of its own: name."""
    if t.b("state")["inWorld"]:
        leave_world(t)
    if name == mc.WORLD:
        prepare_schem()   # Litematica saves its placements into the world's file when the world is left: write ours again
    r = t.b("world " + name + (" 20261109 normal" if normal else ""))
    t.world = name
    t.b.wait(lambda: t.b("state")["inWorld"], 300, step=1, what="world %s to load" % name)
    t.b.wait(lambda: t.b("state")["screen"] == "", 60, step=1, what="the loading screen to close")
    time.sleep(3)
    t.cmd("/gamerule advance_time false", "/gamerule advance_weather false", "/gamerule spawn_mobs false",
          "/difficulty easy", "/gamemode survival", "/time set noon", "/weather clear", "/tick rate %d" % TICK_RATE)
    return r


def port_busy(port):
    """True when something already listens on that bridge port (a game of another run, e.g. a second harness in
    another checkout: two runs driving one game give every item twice and corrupt each other's worlds)."""
    import socket
    with socket.socket() as s:
        s.settimeout(1)
        return s.connect_ex(("127.0.0.1", port)) == 0


def needs_main_world(fn):
    """Tests that build a world of their own (new_world) are self-contained; the others run in the shared world."""
    import inspect
    try:
        src = inspect.getsource(fn)
        return "new_world(" not in src and "flood_world(" not in src and fn.__name__ != "<lambda>"
    except (OSError, TypeError):
        return False


def start_game(b, attach):
    if attach:
        b.connect()
        return None
    mc.stop_testing_instance()
    if port_busy(b.port):
        raise BridgeError("bridge port %d is already in use: a game of another test run is open (another harness "
                          "in another checkout?). Not starting a second one on its port." % b.port)
    mc.install()
    prepare_schem()
    proc = mc.launch()
    b.wait_ready(proc=proc)
    return proc


def worker(claim, keep, attach, timeout, tag=""):
    """Starts one game, takes tests from claim() until it returns None, returns [(name, ok, info, seconds)]."""
    b = mc.Bridge()
    start_game(b, attach)
    log(tag + "bridge connected")
    results = []
    try:
        t = enter_world(b)
        while True:
            item = claim()
            if item is None:
                break
            name, fn = item
            log(tag + "running", name, "...")
            try:
                if needs_main_world(fn) and getattr(t, "world", mc.WORLD) != mc.WORLD:
                    # the previous test left the game in a world of its own (with its own Litematica placements): these tests
                    # use the shared flat world, so the order the tests run in on a game must not matter
                    fresh_world(t, mc.WORLD)
                ok, info, dt, hung = run_one(t, name, fn, max(timeout, TEST_TIMEOUTS.get(name, 0)))
            except (BridgeError, OSError) as e:
                ok, info, dt, hung = False, "could not set the test up: %s" % e, 0.0, True   # treated like a stuck game: restarted
            tries = 0
            while not ok and not hung and tries < RETRIES:
                # Midtown-driven tests (trees, schematics, floods) occasionally leave one block or lose a race even alone: one
                # more try on a fresh world; a pass is reported as "PASSED ON RETRY" with the first failure, never hidden
                tries += 1
                first = str(info).splitlines()[0][:200] if str(info) else ""
                log(tag + "%s failed (%s); retry %d/%d. Full first failure: %s" % (name, first, tries, RETRIES, info))
                globals()["RUN_ID"] += 1    # worlds are named after it: the retry gets a fresh one, not the half-used world of the failed try
                try:
                    if needs_main_world(fn) and getattr(t, "world", mc.WORLD) != mc.WORLD:
                        fresh_world(t, mc.WORLD)
                    ok, info2, dt2, hung = run_one(t, name, fn, max(timeout, TEST_TIMEOUTS.get(name, 0)))
                except (BridgeError, OSError) as e:
                    ok, info2, dt2, hung = False, "could not set the retry up: %s" % e, 0.0, True
                dt += dt2
                info = ("PASSED ON RETRY %d (first failure: %s) %s" % (tries, first, info2)) if ok else info2
            results.append((name, ok, info, dt))
            if hung:   # a stuck game is closed through its own bridge, then a fresh one carries on
                try:
                    mc.stop_testing_instance(b)
                except Exception as e:   # noqa: BLE001
                    log(tag + "closing the stuck game:", e)
                b.close()
                b = mc.Bridge()
                start_game(b, False)
                t = enter_world(b)
    finally:
        if not keep and not attach:
            log(tag + "closing the game")
            mc.stop_testing_instance(b)
        b.close()
    return results


def summary(results, wall, workers):
    print()
    print("=" * 60)
    order = [n for n, _ in TESTS]
    for r in sorted(results, key=lambda r: order.index(r[0])):
        print("%s  %-11s %5.1fs  %s%s" % ("PASS" if r[1] else "FAIL", r[0], r[3], r[2], ("   [worker %s]" % r[4]) if len(r) > 4 else ""))
    failed = sum(1 for r in results if not r[1])
    print("=" * 60)
    print("%d passed, %d failed   in %.0f s on %d game%s   (game log: %s)" % (
        len(results) - failed, failed, wall, workers, "" if workers == 1 else "s", os.path.join(mc.PROFILE, "logs", "latest.log")))
    return 0 if failed == 0 and results else 1


def opt(argv, flag, default):
    if flag in argv:
        i = argv.index(flag)
        return argv[i + 1]
    return default


def main(argv):
    if "--help" in argv or "-h" in argv:
        print(__doc__)
        return 0
    global TICK_RATE, RETRIES
    TICK_RATE = int(opt(argv, "--tick", TICK_RATE))
    RETRIES = int(opt(argv, "--retries", RETRIES))
    engine = opt(argv, "--engine", os.environ.get("MANHATTAN_ENGINE"))
    if engine:
        os.environ["MANHATTAN_ENGINE"] = engine
    keep = "--keep-open" in argv
    attach = "--attach" in argv
    timeout = int(opt(argv, "--test-timeout", TEST_TIMEOUT))
    values = {opt(argv, f, None) for f in ("--workers", "-j", "--worker", "--queue", "--test-timeout", "--tick", "--retries", "--engine")}
    names = [a for a in argv if not a.startswith("-") and a not in values]
    tests = [(n, f) for n, f in TESTS if n in names or (not names and not n.startswith("trees_bench_") and not n.startswith("trees_far_"))]
    if names and len(tests) != len(names):
        print("unknown test; known: " + ", ".join(n for n, _ in TESTS))
        return 2

    # internal: one parallel worker, tests come from the queue directory
    if "--worker" in argv:
        k, qdir = opt(argv, "--worker", "1"), opt(argv, "--queue", None)
        table = dict(TESTS)

        def claim():
            for n in open(os.path.join(qdir, "tests.txt")).read().split():
                try:
                    os.mkdir(os.path.join(qdir, "claimed-" + n))   # atomic: only one worker gets it
                except FileExistsError:
                    continue
                return n, table[n]
            return None
        res = worker(claim, False, False, timeout, tag="[w%s] " % k)
        with open(os.path.join(qdir, "results-%s.json" % k), "w", encoding="utf-8") as f:
            json.dump([list(r) + [k] for r in res], f)
        return 0

    # up to 16 games at once (MAX_WORKERS), as many as the free RAM allows at RAM_PER_CLIENT_GB each; -j N sets it
    default_workers = max(1, min(MAX_WORKERS, int(free_ram_gb() // RAM_PER_CLIENT_GB), len(tests)))
    workers = 1 if attach or keep else int(opt(argv, "--workers", opt(argv, "-j", default_workers)))
    workers = max(1, min(workers, len(tests)))
    t0 = time.time()
    if attach or keep:   # one game (the copy w1), kept open or attached to
        todo = list(tests)
        res = worker(lambda: todo.pop(0) if todo else None, keep, attach, timeout)
        return summary(res, time.time() - t0, 1)

    # parallel: every worker is its own game with its own game dir, world, bridge port and log under tmp/ingame/
    log("%d games in parallel (free RAM %.1f GB, about %.0f GB each)" % (workers, free_ram_gb(), RAM_PER_CLIENT_GB))
    root = os.path.join(mc.REPO, "tmp", "ingame")
    qdir = os.path.join(root, "queue")
    shutil.rmtree(qdir, ignore_errors=True)
    os.makedirs(qdir)
    durations = load_durations(root)
    # longest first (last measured time; a test never measured counts as long), so the slow ones start at once and the
    # wall time is about max(longest test, total / workers) + start-up
    order = sorted((n for n, _ in tests), key=lambda n: -durations.get(n, UNKNOWN_SECONDS))
    with open(os.path.join(qdir, "tests.txt"), "w") as f:
        f.write("\n".join(order))
    busy = [mc.PORT_BASE + k for k in range(1, workers + 1) if port_busy(mc.PORT_BASE + k)
            and not mc.testing_pids_in(os.path.join(root, "w%d" % (k)))]
    if busy:
        print("bridge ports %s are in use by games that are not ours (another test run is open); wait for it" % busy)
        return 2
    procs = []
    for k in range(1, workers + 1):
        home = os.path.join(root, "w%d" % k)
        os.makedirs(home, exist_ok=True)
        env = dict(os.environ, MANHATTAN_PROFILE=home, MANHATTAN_BRIDGE_PORT=str(mc.PORT_BASE + k), MANHATTAN_XMX="3G", MANHATTAN_TICK=str(TICK_RATE), MANHATTAN_RETRIES=str(RETRIES))
        out = open(os.path.join(root, "w%d.log" % k), "w", encoding="utf-8")
        procs.append((k, subprocess.Popen([sys.executable, "-u", os.path.abspath(__file__), "--worker", str(k), "--queue", qdir,
                                           "--test-timeout", str(timeout)], env=env, stdout=out, stderr=subprocess.STDOUT)))
        log("worker %d: game dir %s, port %d, log %s" % (k, home, mc.PORT_BASE + k, os.path.join(root, "w%d.log" % k)))
        time.sleep(5)    # stagger the starts: loading many clients at once is slower than one after the other
    for k, pr in procs:
        pr.wait()
    res = []
    for k, _ in procs:
        fn = os.path.join(qdir, "results-%d.json" % k)
        if os.path.exists(fn):
            res += [tuple(r) for r in json.load(open(fn, encoding="utf-8"))]
    save_durations(root, durations, res)
    done = {r[0] for r in res}
    for n in order:
        if n not in done:
            res.append((n, False, "never ran (a worker died; see tmp/ingame/w*.log)", 0.0, "?"))
    return summary(res, time.time() - t0, workers)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

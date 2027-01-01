"""Runs one small Fleet job of every kind with Manhattan Engine workers and checks the world after each.

    python tests/suite/job_check.py --run jobs1 [--only flood] [--servers 4] [--engine path/to/manhattan-engine.exe]

The suite (server_run.py) drives the bots step by step; here they claim real jobs from the Fleet server, as on a real
server: locks, preserved blocks, chest trips, FILL_WATER, DRAIN, FLOOD, DUMP, RESTOCK, MINE, SCHEM_BUILD and work an
Engine worker must refuse. The cases are shared out over --servers flat worlds with two bots each. Logs and
results.json are in tmp/suite/job-checks/<run>.
"""
import argparse, base64, json, os, re, shutil, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(os.path.dirname(HERE), "ingame"))
import litematic  # noqa: E402
import server_run  # noqa: E402

G = -60  # the first free layer over the flat world's grass
CASES = []
LOCKED = []
TOOLS = ["give @a diamond_pickaxe[unbreakable={}] 1", "give @a diamond_shovel[unbreakable={}] 1",
         "give @a diamond_axe[unbreakable={}] 1", "give @a cooked_beef 32"]


class At:
    """A case's own ground: coordinates relative to its corner."""

    def __init__(self, name):
        self.name, self.x = name, 160 * (len(CASES) + 1)

    def p(self, x, y, z):
        return "%d %d %d" % (self.x + x, G + y, z)

    def xyz(self, x, y, z):
        return [self.x + x, G + y, z]

    def box(self, a, b):
        return self.xyz(*a) + self.xyz(*b)

    def fill(self, a, b, block):
        return "fill %s %s %s" % (self.p(*a), self.p(*b), block)

    def chest(self, x, y, z, *items):
        out = ["setblock %s chest" % self.p(x, y, z)]
        return out + ["item replace block %s container.%d with %s" % (self.p(x, y, z), i, it) for i, it in enumerate(items)]

    def gone(self, a, b, block="air"):
        """a check for every cell of a small box"""
        return ["execute if block %s %s" % (self.p(x, y, z), block) for x in range(a[0], b[0] + 1)
                for y in range(a[1], b[1] + 1) for z in range(a[2], b[2] + 1)]

    def add(self, task, setup, checks, state="DONE", reason=None, places=None, area=None, survival=None, sections=((0, 0),),
            seconds=120, tools=True, once=None, **project):
        pl = {"areas": {"a": [area]} if area else {}}
        pl.update(places or {})
        task = dict({"id": "t", "areaName": "a" if area else None}, **task)
        sv = {"want": {"diamond_pickaxe": 1}, "sleepEnabled": False}
        sv.update(survival or {})
        before = ["kill @e[type=!player]", "forceload remove all", "forceload add %d -32 %d 63" % (self.x - 32, self.x + 95), "clear @a",
                  "effect give @a instant_health 1 5", "tp @a %d.5 %d -7.5" % (self.x + 3, G)]
        CASES.append({"name": self.name, "setup": before + setup + (TOOLS if tools else []), "checks": checks, "state": state, "reason": reason,
                      "seconds": seconds, "sections": ["%s/%d,%d" % ((s[2] if len(s) > 2 else "t"), self.x + 16 * s[0], 16 * s[1]) for s in sections],
                      "project": dict({"id": self.name, "chunkSize": 16, "places": pl, "survival": sv, "tasks": [task]}, **project)})
        if reason is None:
            del CASES[-1]["reason"]
        if once:
            CASES[-1]["once"] = "%s/%d,0" % (once, self.x)


def turn(block, quarters):
    """a block string turned clockwise"""
    ring = ["north", "east", "south", "west"]
    def f(m):
        k, v = m.group(1), m.group(2)
        if k == "facing" and v in ring:
            v = ring[(ring.index(v) + quarters) % 4]
        if k == "axis" and quarters % 2 and v in "xz":
            v = "z" if v == "x" else "x"
        if k == "rotation":
            v = str((int(v) + 4 * quarters) % 16)
        return "%s=%s" % (k, v)
    return re.sub(r"(\w+)=(\w+)", f, block)


def schem(tmp, blocks, size):
    path = os.path.join(tmp, "s.litematic")
    litematic.write(path, "s", size, {k: "minecraft:" + v for k, v in blocks.items()})
    return base64.b64encode(open(path, "rb").read()).decode()


HUT = {}
for _x in range(5):
    for _z in range(5):
        HUT[_x, 0, _z] = "stone_bricks"
        if _x in (0, 4) or _z in (0, 4):
            HUT[_x, 1, _z] = "oak_planks"
            HUT[_x, 2, _z] = "oak_planks"
for _p in ((0, 0), (0, 4), (4, 0), (4, 4)):
    for _y in (1, 2):
        HUT[_p[0], _y, _p[1]] = "oak_log[axis=y]"
for _x in range(5):
    HUT[_x, 3, 0] = "oak_stairs[facing=south,half=bottom]"
    HUT[_x, 3, 4] = "oak_stairs[facing=north,half=bottom]"
    HUT[_x, 3, 1] = HUT[_x, 3, 3] = "oak_slab[type=top]"
    HUT[_x, 3, 2] = "oak_log[axis=x]"
HUT[2, 1, 0] = "oak_door[facing=south,half=lower,hinge=left]"
HUT[2, 2, 0] = "oak_door[facing=south,half=upper,hinge=left]"
HUT[1, 1, 1] = "furnace[facing=south]"
HUT[3, 1, 1] = "oak_stairs[facing=east,half=top]"
HUT[1, 2, 3] = "wall_torch[facing=east]"
HUT[3, 1, 3] = "lantern[hanging=false]"
HUT[3, 1, 2] = "stone_slab[type=double]"
# items that carry data of their own: in front of what a bot is after in a chest. (An ominous bottle hid four pickaxes.)
# The Engine has no table for can_break and consumable: it has to find its way on behind those.
ODD = ['ominous_bottle[ominous_bottle_amplifier=1]',
       'white_banner[item_name={translate:"block.minecraft.ominous_banner"},rarity="uncommon",tooltip_display={hidden_components:["banner_patterns"]},'
       'banner_patterns=[{pattern:"rhombus",color:"cyan"},{pattern:"border",color:"black"}]]',
       'potion[potion_contents={potion:"strength",custom_color:255,custom_name:"x",custom_effects:[{id:"speed",amplifier:1,duration:200}]}]',
       'shulker_box[container=[{slot:0,item:{id:"diamond_pickaxe",components:{enchantments:{efficiency:5},custom_name:"a"}}},{slot:5,item:{id:"dirt",count:64}}]]',
       'enchanted_book[stored_enchantments={mending:1,unbreaking:3}]',
       'diamond_sword[custom_name={text:"Blade",color:"red"},lore=["a",{text:"b",bold:true}],damage=5,'
       'attribute_modifiers=[{type:"attack_damage",amount:5,operation:"add_value",id:"a:b",slot:"mainhand"}]]',
       'filled_map[map_id=3]', 'written_book[written_book_content={title:"t",author:"a",pages:["one",{text:"two"}]}]',
       'writable_book[writable_book_content={pages:["one","two"]}]',
       'diamond_shovel[can_break={blocks:"stone"}]',
       'firework_rocket[fireworks={flight_duration:2,explosions:[{shape:"star",colors:[I;255,65280],fade_colors:[I;1],has_trail:true}]}]',
       'firework_star[firework_explosion={shape:"creeper",colors:[I;255]}]', 'leather_boots[dyed_color=255]',
       'iron_chestplate[trim={material:"gold",pattern:"coast"}]', 'compass[lodestone_tracker={target:{dimension:"overworld",pos:[I;1,2,3]},tracked:false}]',
       'player_head[profile={id:[I;1,2,3,4],name:"abc",properties:[{name:"textures",value:"eA=="}]}]', 'goat_horn[instrument="ponder_goat_horn"]',
       'suspicious_stew[suspicious_stew_effects=[{id:"speed",duration:100}]]', 'crossbow[charged_projectiles=[{id:"arrow"}]]',
       'bundle[bundle_contents=[{id:"dirt",count:3},{id:"stick"}]]', 'apple[consumable={consume_seconds:2}]',
       'axolotl_bucket[axolotl/variant="cyan",bucket_entity_data={Age:0}]', 'decorated_pot[pot_decorations={back:{id:"brick"},front:{id:"angler_pottery_sherd"}}]',
       'bee_nest[block_state={honey_level:"3"}]', 'stick[custom_data={a:1,b:[1,2],c:{d:"e"}},enchantment_glint_override=true,custom_model_data={floats:[1f],strings:["s"]}]',
       'spawner[block_entity_data={id:"mob_spawner",Delay:5s}]']
STOCK = ["stone_bricks 64", "oak_planks 64", "oak_log 64", "oak_stairs 64", "oak_slab 64", "oak_door 8", "furnace 8", "torch 64",
         "lantern 8", "stone_slab 64", "dirt 64", "dirt 64"]


def cases(tmp):
    a = At("preserve")
    a.add({"kind": "CLEAR_AREA", "preserve": ["minecraft:gold_block"]},
          [a.fill((1, 0, 1), (6, 2, 6), "stone"), a.fill((3, 0, 3), (4, 0, 4), "gold_block"), a.fill((2, 2, 2), (2, 2, 2), "gold_block")],
          a.gone((3, 0, 3), (4, 0, 4), "gold_block") + a.gone((2, 2, 2), (2, 2, 2), "gold_block") + a.gone((1, 0, 1), (6, 0, 2)) + a.gone((1, 1, 3), (6, 2, 6)),
          area=a.box((1, 0, 1), (6, 2, 6)))
    a = At("locked_land")
    # a locked ring of stone round the section: over it, never through it
    ring = [((-3, 0, -3), (18, 1, -2)), ((-3, 0, 17), (18, 1, 18)), ((-3, 0, -3), (-2, 1, 18)), ((17, 0, -3), (18, 1, 18))]
    for u, v in ring:
        LOCKED.append({"x": a.x + u[0], "y": -64, "z": u[2], "east": a.x + v[0], "top": 0, "south": v[2]})
    a.add({"kind": "CLEAR_AREA"}, [a.fill(u, v, "stone") for u, v in ring] + [a.fill((4, 0, 4), (8, 1, 8), "stone"), "give @a dirt 64"],
          a.gone((4, 0, 4), (8, 1, 8)) + [c for u, v in ring for c in a.gone(u, v, "stone")], area=a.box((4, 0, 4), (8, 1, 8)))
    a = At("protected_area")
    a.add({"kind": "CLEAR_AREA"}, [a.fill((1, 0, 1), (10, 1, 5), "stone")], a.gone((1, 0, 1), (5, 1, 5)) + a.gone((6, 0, 1), (10, 1, 5), "stone"),
          area=a.box((1, 0, 1), (10, 1, 5)), places={"protectedAreas": {"keep": [a.box((6, 0, 0), (12, 9, 9))]}})
    a = At("floating_column")
    # what others leave of their pillars: the last bot on it comes down with it, unhurt
    a.add({"kind": "CLEAR_AREA"}, [a.fill((3, 25, 3), (3, 30, 3), "stone"), a.fill((5, 22, 5), (5, 28, 6), "dirt"), "give @a dirt 64", "give @a dirt 64",
                                   "tp @a %d.5 %d 3.5" % (a.x + 3, G + 31)],
          a.gone((1, 0, 1), (7, 32, 7)), area=a.box((1, 0, 1), (7, 32, 7)), seconds=200)
    a = At("blocks_up_high")
    # single blocks up to 30 up: the towers to them go too, from the top down
    a.add({"kind": "CLEAR_AREA"}, [*[a.fill(c, c, "stone") for c in ((1, 24, 1), (7, 27, 1), (1, 22, 7), (7, 25, 7), (4, 30, 4), (4, 12, 1), (6, 0, 6))], "give @a dirt 64", "give @a dirt 64"],
          a.gone((0, 0, 0), (8, 31, 8)), area=a.box((1, 0, 1), (7, 31, 7)), seconds=300)
    a = At("tool_chest")
    a.add({"kind": "CLEAR_AREA"}, [a.fill((1, 0, 1), (5, 1, 5), "stone")] + a.chest(3, 0, -9, "diamond_pickaxe", "diamond_pickaxe"),
          a.gone((1, 0, 1), (5, 1, 5)), area=a.box((1, 0, 1), (5, 1, 5)), places={"toolChest": a.xyz(3, 0, -9)}, tools=False)
    a = At("mine")
    a.add({"kind": "MINE", "mineBlocks": ["iron_ore"]}, [a.fill((1, 0, 1), (5, 2, 5), "stone"), a.fill((3, 1, 3), (3, 1, 4), "iron_ore")],
          a.gone((3, 1, 3), (3, 1, 4)), area=a.box((1, 0, 1), (5, 2, 5)))
    a = At("strip_mine")
    # One level with a branch at every fourth x (2, 6, 10, ...). One ore at every x beside the shaft, none next to another: in a branch or in its wall it is
    # taken, in the middle of the rock between two branches (nobody has seen it) it stays.
    ore = {x: 4 + x * 7 % 10 for x in (*range(4, 16), *range(28, 36))}
    a.add({"kind": "STRIP_MINE", "mineBlocks": ["minecraft:iron_ore"], "params": {"gap": 3, "step": 4, "reach": 20}},
          [a.fill((0, 0, 0), (39, 9, 39), "stone")] + [a.fill((40 + i, 0, 10), (40 + i, 8 - i, 30), "stone") for i in range(9)] + ["setblock %s iron_ore" % a.p(x, 1, z) for x, z in ore.items()] + ["give @a torch 64", "give @a cobblestone 64"],
          [("execute unless block %s iron_ore" if x % 4 else "execute if block %s iron_ore") % a.p(x, 1, z) for x, z in ore.items()],
          area=a.box((2, 1, 2), (37, 3, 37)), seconds=600)
    pool = [((1, -2, 1), (6, -1, 6))]
    a = At("fill_block")
    a.add({"kind": "FILL_WATER", "block": "minecraft:stone_bricks"}, [a.fill(*pool[0], "water")] + a.chest(3, 0, -9, "stone_bricks 64", "stone_bricks 64"),
          a.gone(*pool[0], "stone_bricks"), area=a.box(*pool[0]), places={"scaffoldChest": a.xyz(3, 0, -9)})
    a = At("fill_short")
    a.add({"kind": "FILL_WATER", "block": "stone_bricks"}, [a.fill(*pool[0], "water"), "give @a dirt 64"] + a.chest(3, 0, -9, "dirt 64"),
          a.gone(*pool[0], "water"), area=a.box(*pool[0]), places={"scaffoldChest": a.xyz(3, 0, -9)}, state="DEFERRED", reason="supplies short")
    a = At("fill_any")
    a.add({"kind": "FILL_WATER"}, [a.fill(*pool[0], "water"), "give @a dirt 128"], a.gone(*pool[0], "dirt"), area=a.box(*pool[0]))
    a = At("drain")
    a.add({"kind": "DRAIN"}, [a.fill(*pool[0], "water"), "give @a dirt 128"], [c.replace(" if ", " unless ") for c in a.gone(*pool[0], "water")],
          area=a.box(*pool[0]))
    a = At("flood_pit")
    a.add({"kind": "FLOOD"}, [a.fill((1, -2, 1), (6, -1, 6), "air"), "give @a water_bucket", "give @a water_bucket", "give @a dirt 64"],
          a.gone((1, -2, 1), (6, -1, 6), "water[level=0]"), area=a.box((1, -2, 1), (6, -1, 6)))
    a = At("flood_open_side")
    a.add({"kind": "FLOOD"}, [a.fill((0, 0, 0), (6, 1, 6), "stone"), a.fill((1, 0, 1), (5, 1, 5), "air"), a.fill((6, 0, 3), (6, 1, 3), "air"),
                              "give @a dirt 64"] + a.chest(3, 0, -9, "water_bucket", "water_bucket", "water_bucket", "water_bucket"),
          a.gone((1, 0, 1), (5, 1, 5), "water[level=0]") + a.gone((6, 0, 3), (6, 1, 3), "dirt") + a.gone((7, 0, 0), (7, 0, 6)),
          area=a.box((1, 0, 1), (5, 1, 5)), places={"toolChest": a.xyz(3, 0, -9)})
    a = At("flood_no_water")
    a.add({"kind": "FLOOD"}, [a.fill((1, -2, 1), (4, -1, 4), "air"), "give @a dirt 64"], a.gone((1, -2, 1), (4, -1, 4)),
          area=a.box((1, -2, 1), (4, -1, 4)), state="DEFERRED", reason="supplies short")
    pit, wet = ((1, -2, 1), (6, -1, 6)), ["give @a water_bucket", "give @a water_bucket", "give @a dirt 64"]
    a = At("flood_protected")
    a.add({"kind": "FLOOD"}, [a.fill(*pit, "air")] + wet, a.gone(*pit), area=a.box(*pit), state="DEFERRED", reason="locked or protected land",
          places={"protectedAreas": {"keep": [a.box((-1, -4, -1), (8, 3, 8))]}})
    a = At("flood_locked")
    # locked land beside the area, open to it (the Fleet server hands out no task whose area is on locked land)
    LOCKED.append({"x": a.x + 5, "y": -64, "z": 0, "east": a.x + 8, "top": 0, "south": 7})
    a.add({"kind": "FLOOD"}, [a.fill(*pit, "air")] + wet, a.gone(*pit), area=a.box((1, -2, 1), (4, -1, 6)), state="DEFERRED", reason="would run into")
    a = At("flood_half_protected")
    # open to the protected half: water poured into the other one would run in
    a.add({"kind": "FLOOD"}, [a.fill(*pit, "air")] + wet, a.gone(*pit), area=a.box(*pit), state="DEFERRED", reason="would run into",
          places={"protectedAreas": {"keep": [a.box((4, -4, -1), (8, 3, 8))]}})
    a = At("flood_beside_protected")
    # a wall between: the free half is flooded, the protected one stays dry
    a.add({"kind": "FLOOD"}, [a.fill(*pit, "air"), a.fill((4, -2, 1), (4, -1, 6), "stone")] + wet,
          a.gone((1, -2, 1), (3, -1, 6), "water[level=0]") + a.gone((5, -2, 1), (6, -1, 6)), area=a.box(*pit), state="DEFERRED",
          reason="24 cell(s) not flooded: locked or protected land", places={"protectedAreas": {"keep": [a.box((5, -4, -1), (8, 3, 8))]}})
    a = At("flood_protected_well")
    # empty buckets and a protected pond: not scooped
    a.add({"kind": "FLOOD"}, [a.fill((1, -2, 1), (4, -1, 4), "air"), a.fill((8, -1, 1), (11, -1, 4), "water"), "give @a bucket", "give @a dirt 64"],
          a.gone((1, -2, 1), (4, -1, 4)) + a.gone((8, -1, 1), (11, -1, 4), "water[level=0]"), area=a.box((1, -2, 1), (4, -1, 4)),
          state="DEFERRED", reason="supplies short", places={"protectedAreas": {"pond": [a.box((7, -3, 0), (12, 3, 5))]}})
    a = At("dump")
    a.add({"kind": "DUMP"}, ["give @a cobblestone 64"] + a.chest(3, 0, -9),
          ["execute if items block %s container.* cobblestone" % a.p(3, 0, -9)], places={"dumpChest": a.xyz(3, 0, -9)}, survival={"dumpEnabled": False})
    a = At("dump_nowhere")
    a.add({"kind": "DUMP"}, ["give @a cobblestone 64"], [], state="FAILED", reason="no dump chest")
    a = At("restock")
    a.add({"kind": "RESTOCK"}, a.chest(3, 0, -9, "torch 64", "torch 64"), ["execute if entity @a[nbt={Inventory:[{id:\"minecraft:torch\"}]}]"],
          places={"toolChest": a.xyz(3, 0, -9)}, survival={"want": {"diamond_pickaxe": 1, "torch": 32}, "restockEnabled": False})
    a = At("restock_odd_items")
    a.add({"kind": "RESTOCK"}, a.chest(3, 0, -9, *ODD, "torch 64"),
          ["execute if entity @a[nbt={Inventory:[{id:\"minecraft:torch\"}]}]"] + ["execute if items block %s container.%d *" % (a.p(3, 0, -9), i) for i in range(len(ODD))],
          places={"toolChest": a.xyz(3, 0, -9)}, survival={"want": {"diamond_pickaxe": 1, "torch": 32}, "restockEnabled": False})
    a = At("restock_empty")
    a.add({"kind": "RESTOCK"}, a.chest(3, 0, -9), [], places={"toolChest": a.xyz(3, 0, -9)}, state="DEFERRED", reason="no torch",
          survival={"want": {"diamond_pickaxe": 1, "torch": 32}})
    a = At("chests_stay_open")
    # out of a walled room with a floor of chests, dirt in hand: no block on a chest, it would not open any more
    a.add({"kind": "CLEAR_AREA"}, [a.fill((1, 0, -10), (5, 3, -6), "stone"), a.fill((2, 1, -9), (4, 3, -7), "air"), a.fill((2, 0, -9), (4, 0, -7), "chest"),
                                   "tp @a %d.5 %d -7.5" % (a.x + 3, G + 1), "give @a dirt 64", a.fill((1, 0, 1), (5, 1, 5), "stone")],
          a.gone((1, 0, 1), (5, 1, 5)) + a.gone((2, 1, -9), (4, 1, -7)) + a.gone((2, 0, -9), (4, 0, -7), "chest"), area=a.box((1, 0, 1), (5, 1, 5)))
    a = At("script_refused")
    a.add({"kind": "SCRIPT", "inlineScript": "say(1)"}, [], [], state="FAILED", reason="do not run scripts")
    a = At("mine_nothing_named")
    a.add({"kind": "MINE"}, [a.fill((1, 0, 1), (3, 0, 3), "stone")], a.gone((1, 0, 1), (3, 0, 3), "stone"), area=a.box((1, 0, 1), (3, 0, 3)),
          state="FAILED", reason="MINE needs")
    a = At("area_unknown")
    a.add({"kind": "CLEAR_AREA", "areaName": "nowhere"}, [], [], state="FAILED")

    data = schem(tmp, HUT, (5, 4, 5))
    for q, rot in enumerate(["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"]):
        a = At("schem_" + rot.lower())
        org, checks = (12, 0, 5), []
        for (x, y, z), b in HUT.items():
            rx, rz = [(x, z), (-z, x), (-x, -z), (z, -x)][q]
            checks.append("execute if block %s %s" % (a.p(org[0] + rx, org[1] + y, org[2] + rz), turn(b, q)))
        a.add({"kind": "SCHEM_BUILD", "placement": "hut"}, a.chest(3, 0, -9, *STOCK, *STOCK[:10]), checks, places={"materialChests": [a.xyz(3, 0, -9)]},
              sections=((0, 0), (1, 0), (0, -1), (1, -1)), seconds=150,
              embeddedSchematics=[{"name": "hut", "origin": a.xyz(*org), "rotation": rot, "mirror": "NONE", "enabled": True, "dataBase64": data}])
    cube = {(x, y, z): "stone_bricks" for x in range(4) for y in range(2) for z in range(4)}
    cube_data = schem(tmp, cube, (4, 3, 4))
    for mode in ("add", "fix", "exact"):
        a = At("schem_mode_" + mode)
        wrong, extra = a.p(2, 0, 2), a.p(2, 2, 2)
        checks = [c for c in a.gone((1, 0, 1), (4, 1, 4), "stone_bricks") if wrong not in c]
        checks += ["execute if block %s %s" % (wrong, "gold_block" if mode == "add" else "stone_bricks"),
                   "execute if block %s %s" % (extra, "air" if mode == "exact" else "gold_block")]
        a.add({"kind": "SCHEM_BUILD", "schemMode": mode}, ["setblock %s gold_block" % wrong, "setblock %s gold_block" % extra, "give @a stone_bricks 64"],
              checks, seconds=300,
              embeddedSchematics=[{"name": "cube", "origin": a.xyz(1, 0, 1), "rotation": "NONE", "mirror": "NONE", "enabled": True, "dataBase64": cube_data}])
    a = At("clear_then_flood")
    # the audit at the job's end must not take the flood for blocks the clear left
    a.add({}, [a.fill((1, -2, 1), (6, -1, 6), "stone"), "give @a water_bucket", "give @a water_bucket", "give @a dirt 64"],
          a.gone((1, -2, 1), (6, -1, 6), "water[level=0]"), area=a.box((1, -2, 1), (6, -1, 6)), seconds=200, sections=((0, 0, "dig"), (0, 0, "wet")), once="dig",
          tasks=[{"id": "dig", "kind": "CLEAR_AREA", "areaName": "a"}, {"id": "wet", "kind": "FLOOD", "areaName": "a", "waitForPrevious": True}])
    a = At("clear_then_build")
    a.add({}, [a.fill((1, 0, 1), (6, 2, 6), "stone"), "give @a stone_bricks 64"], a.gone((2, 0, 2), (5, 1, 5), "stone_bricks") + a.gone((1, 0, 1), (6, 2, 1)),
          area=a.box((1, 0, 1), (6, 2, 6)), seconds=200, sections=((0, 0, "dig"), (0, 0, "put")), once="dig",
          tasks=[{"id": "dig", "kind": "CLEAR_AREA", "areaName": "a"}, {"id": "put", "kind": "SCHEM_BUILD", "waitForPrevious": True}],
          embeddedSchematics=[{"name": "cube", "origin": a.xyz(2, 0, 2), "rotation": "NONE", "mirror": "NONE", "enabled": True, "dataBase64": cube_data}])
    a = At("schem_in_the_air")
    a.add({"kind": "SCHEM_BUILD"}, ["give @a stone_bricks 64", "give @a dirt 64"], a.gone((2, 5, 2), (5, 6, 5), "stone_bricks") + a.gone((1, 0, 1), (6, 4, 6)),
          seconds=400, embeddedSchematics=[{"name": "cube", "origin": a.xyz(2, 5, 2), "rotation": "NONE", "mirror": "NONE", "enabled": True,
                                            "dataBase64": cube_data}])
    a = At("schem_short")
    a.add({"kind": "SCHEM_BUILD"}, ["give @a[limit=1] stone_bricks 5"], [], state="DEFERRED", reason="supplies short",
          embeddedSchematics=[{"name": "cube", "origin": a.xyz(1, 0, 1), "rotation": "NONE", "mirror": "NONE", "enabled": True, "dataBase64": cube_data}])
    a = At("schem_missing_file")
    a.add({"kind": "SCHEM_BUILD", "placement": "tower"}, [], [], state="FAILED", reason="no schematic 'tower'",
          embeddedSchematics=[{"name": "cube", "origin": a.xyz(1, 0, 1), "dataBase64": cube_data}])
    return CASES


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", required=True)
    ap.add_argument("--only", help="regular expression on the case name")
    ap.add_argument("--servers", type=int, default=4)
    ap.add_argument("--bots", type=int, default=2)
    ap.add_argument("--engine")
    ap.add_argument("--java")
    ap.add_argument("--setting", action="append", default=[], metavar="NAME=VALUE", help="a Fleet server setting, e.g. botDropsToInventory=true")
    a = ap.parse_args()
    root = os.path.join(REPO, "tmp", "suite", "job-checks", a.run)
    if os.path.exists(root):
        shutil.rmtree(root)
    os.makedirs(root)
    todo = [c for c in cases(root) if not a.only or re.search(a.only, c["name"])]
    n = min(a.servers, len(todo))
    java, template, engine = server_run.find_java(a.java), server_run.find_template(), server_run.engine_binary(a.engine)
    shutil.copy2(engine, os.path.join(root, "manhattan-engine.exe"))
    tmp = os.path.join(REPO, "tmp", "jt")
    os.makedirs(tmp, exist_ok=True)
    env = dict(os.environ, TMP=tmp, TEMP=tmp, MANHATTAN_WORKER_TIMEOUT_SECS="7200", MANHATTAN_TRACE_CLICKS="1")
    runs = []
    for i in range(n):
        d = os.path.join(root, "s%d" % i)
        port = server_run.free_port()
        server_run.prepare_server(d, template, port, os.path.join(d, "none.json"))
        if a.setting:
            os.makedirs(os.path.join(d, "config"), exist_ok=True)
            json.dump({k: json.loads(v) for k, v in (s.split("=", 1) for s in a.setting)}, open(os.path.join(d, "config", "manhattan-fleet.json"), "w"))
        spec = os.path.join(d, "jobcheck.json")
        json.dump({"bots": a.bots, "cases": todo[i::n]}, open(spec, "w"))
        with open(os.path.join(d, "server.properties"), "a") as f:
            f.write("manhattan-jobcheck=%s\n" % spec.replace("\\", "/").replace(":", "\\:"))
        data = os.path.join(d, "world", "data")
        os.makedirs(data, exist_ok=True)
        lock = {"revision": 1, "zones": [{"id": "lock", "dimension": "minecraft:overworld", "footprint": LOCKED}]}
        json.dump(lock, open(os.path.join(data, "manhattan-phase-locks.json"), "w"))
        sp = subprocess.Popen([java, "-Xmx2G", "-Djdk.net.unixdomain.tmpdir=" + tmp, "-Djava.io.tmpdir=" + tmp, "-jar", "server.jar", "nogui"],
                              cwd=d, env=env, stdin=subprocess.PIPE, stdout=open(os.path.join(d, "server-stdout.log"), "w"), stderr=subprocess.STDOUT, text=True)
        runs.append({"dir": d, "port": port, "server": sp, "engine": None, "restarts": 0, "seen": 0, "over": False,
                     "limit": time.time() + 300 + sum(c["seconds"] + 20 for c in todo[i::n])})
    results = []
    while not all(r["over"] for r in runs):
        time.sleep(3)
        for i, r in enumerate(runs):
            if r["over"]:
                continue
            log = os.path.join(r["dir"], "logs", "latest.log")
            text = open(log, encoding="utf-8", errors="replace").read() if os.path.isfile(log) else ""
            if "Done (" in text and (r["engine"] is None or (r["engine"].poll() is not None and r["restarts"] < 5)):
                r["restarts"] += r["engine"] is not None
                names = ["J%d%d" % (i, b) for b in range(a.bots)]
                r["engine"] = subprocess.Popen([os.path.join(root, "manhattan-engine.exe"), "worker", str(r["port"])] + names, cwd=r["dir"], env=env,
                                               stdout=open(os.path.join(r["dir"], "engine.log"), "a"), stderr=subprocess.STDOUT)
            found = re.findall(r"JOBCHECK (\{.*\})", text)
            for f in found[r["seen"]:]:
                f = dict(json.loads(f), server="s%d" % i)
                results.append(f)
                print("%s %-22s %4ds  %s" % ("PASS" if f["pass"] else "FAIL", f["case"], f["seconds"], f["sections"][:160]), flush=True)
                for b in [] if f["pass"] else f["failed"][:6]:
                    print("       ", b, flush=True)
            r["seen"] = len(found)
            if "JOBCHECK_END" in text or r["server"].poll() is not None or time.time() > r["limit"]:
                r["over"] = True
                if r["engine"] and r["engine"].poll() is None:
                    r["engine"].kill()
                if r["server"].poll() is None:
                    try:
                        r["server"].stdin.write("stop\n")
                        r["server"].stdin.flush()
                        r["server"].wait(60)
                    except Exception:
                        r["server"].kill()
    json.dump(results, open(os.path.join(root, "results.json"), "w"), indent=1)
    ok = sum(r["pass"] for r in results)
    print("%d of %d job checks passed, Engine restarts: %d" % (ok, len(todo), sum(r["restarts"] for r in runs)))
    sys.exit(ok != len(todo))


if __name__ == "__main__":
    main()

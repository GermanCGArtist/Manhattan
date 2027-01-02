package dev.manhattan;

import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import dev.manhattan.project.TaskQueue;
import dev.midtown.api.BenchmarkLogger;
import dev.midtown.api.EngineSelector;
import dev.midtown.body.BodyController;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.tags.FluidTags;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * Test-only bridge (its own jar, manhattan-testbridge, never installed in the AFK profile). It listens on
 * 127.0.0.1 (port 25599, or -Dmanhattan.testbridge.port) for one command per line and answers with one JSON line.
 * tests/ingame/bridge.py is the client. It lives in dev.manhattan so it can start scripts and read the runner.
 *
 * Commands: ping | state | chat &lt;text or /command&gt; | chatlog [from] | block x y z | layers x1 y1 z1 x2 y2 z2 [...] | count item | entities type radius
 * | world name [seed] | leave | runfile path | script | stopscript | editor | screen [close] | quit
 */
public class TestBridge implements ClientModInitializer {
    // Bridge clients use zero-based GLFW buttons. Minecraft 26.3 consumes SDL.
    private static int bridgeButton(String[] args) {
        return switch (args.length > 3 ? Integer.parseInt(args[3]) : 0) {
            case 0 -> 1;
            case 1 -> 3;
            case 2 -> 2;
            default -> throw new IllegalArgumentException("Invalid mouse button");
        };
    }

    private static final List<String> chat = Collections.synchronizedList(new ArrayList<>());

    private static final String BENCHMARK = System.getProperty("manhattan.benchmark");
    private enum BenchState { IDLE, OPENING_WORLD, WAIT_IN_WORLD, SETUP, RUNNING, DONE }
    private static BenchState benchState = BenchState.IDLE;
    private static int benchTicks = 0;
    private static int suiteSyncedAt = -1;
    private static boolean benchProjectMode = false;
    private static long benchStartMs = 0L;
    private static Project benchProject = null;
    private static boolean benchWallBuilt = false;
    private static boolean benchSelectionClobbered = false;
    private static List<int[]> benchKeepBoxes = List.of();
    private static boolean benchResultEmitted = false;
    private static FleetBench fleetBench;

    @Override
    public void onInitializeClient() {
        int port = Integer.getInteger("manhattan.testbridge.port", 25599);
        ClientTickEvents.END_CLIENT_TICK.register(TestBridge::tick);
        // every system line (command feedback, the mod's "[Queue] ..." messages, TEST lines) goes into the chat log;
        // reading ChatComponent by reflection stopped working in 26.3 (the chat moved out of Gui)
        net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay && message != null && !message.getString().startsWith("[Queue] ")) chat.add(message.getString());
        });
        // the mod's own messages go to its bot chat box, not the chat: read them where they are made
        Util.listener = chat::add;
        Thread t = new Thread(() -> serve(port), "manhattan-testbridge");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- game thread

    private static void tick(Minecraft mc) {
        // an unfocused window must not pause the test world
        if (mc.gui.screen() instanceof PauseScreen && mc.level != null) mc.gui.setScreen(null);
        // a test game never keeps the user's mouse: let go whenever the game grabbed it (this jar exists only in test profiles)
        if (mc.mouseHandler.isMouseGrabbed()) mc.mouseHandler.releaseMouse();
        if (BENCHMARK != null && BENCHMARK.trim().startsWith("fleet_")) {
            if (fleetBench == null) fleetBench = new FleetBench(BENCHMARK.trim());
            fleetBench.tick(mc, chat);
        } else if (BENCHMARK != null && !BENCHMARK.isBlank()) {
            tickBenchmark(mc);
        }
    }

    // ---------------------------------------------------------------- socket

    private static void serve(int port) {
        try (ServerSocket ss = new ServerSocket(port, 4, InetAddress.getLoopbackAddress())) {
            System.out.println("[testbridge] listening on 127.0.0.1:" + port);
            while (true) {
                Socket s = ss.accept();
                Thread c = new Thread(() -> client(s), "manhattan-testbridge-client");
                c.setDaemon(true);
                c.start();
            }
        } catch (Exception e) {
            System.out.println("[testbridge] stopped: " + e);
        }
    }

    private static void client(Socket s) {
        try (s; BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true)) {
            String line;
            while ((line = in.readLine()) != null) {
                String reply;
                try {
                    reply = handle(line.strip());
                } catch (Throwable t) {
                    reply = "{\"ok\":false,\"error\":" + q(String.valueOf(t)) + "}";
                }
                out.println(reply);
            }
        } catch (Exception ignored) {
        }
    }

    private static <T> T onGame(Callable<T> c) throws Exception {
        return Minecraft.getInstance().submit(() -> {
            try {
                return c.call();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }).get(20, TimeUnit.SECONDS);
    }

    private static String ok(String fields) {
        return fields.isEmpty() ? "{\"ok\":true}" : "{\"ok\":true," + fields + "}";
    }

    /** The road pen, driven through the game's own key mappings. */
    private static String roadsPen(Minecraft mc, String[] a) {
        if (mc.player == null) return err("not in a world");
        switch (a[0]) {
            case "clear" -> {
                dev.harlem.Harlem.resetForTest(new dev.harlem.model.RoadDb());
                RoadPen.get().stop();
                RoadDrafts.draft().discard();
                return ok("");
            }
            case "look" -> {   // at the middle of a block's top, or of the block with a 4th argument
                double x = Integer.parseInt(a[1]) + 0.5, y = Integer.parseInt(a[2]) + (a.length > 4 ? 0.5 : 0.99), z = Integer.parseInt(a[3]) + 0.5;
                mc.player.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, new net.minecraft.world.phys.Vec3(x, y, z));
                return ok("");
            }
            case "fly" -> {
                mc.player.getAbilities().flying = true;
                mc.player.onUpdateAbilities();
                return ok("");
            }
            case "press" -> {
                boolean alt = a.length > 2 && a[2].equals("alt");
                net.minecraft.client.KeyMapping finder = key(mc, "key.baritonequeue.roads_finder");
                finder.setDown(alt);
                net.minecraft.client.KeyMapping k = switch (a[1]) {
                    case "left" -> mc.options.keyAttack;
                    case "right" -> mc.options.keyUse;
                    case "undo", "redo", "seed_next", "seed_last" -> key(mc, "key.baritonequeue.roads_" + a[1]);
                    default -> mc.options.keyHotbarSlots[Integer.parseInt(a[1]) - 1];
                };
                net.minecraft.client.KeyMapping.click(com.mojang.blaze3d.platform.InputConstants.getKey(k.saveString()));
                k.setDown(a[1].equals("left") || a[1].equals("right"));
                return ok("");
            }
            case "draft" -> {
                RoadPen pen = RoadPen.get();
                var v = RoadDrafts.draft().view();
                StringBuilder roads = new StringBuilder();
                for (var r : v.roads) {
                    StringBuilder types = new StringBuilder();
                    for (var c : r.carriageways) for (var sg : c.segments) types.append(types.isEmpty() ? "" : " ").append(sg.type).append(':').append(sg.width);
                    roads.append(roads.isEmpty() ? "" : ",").append("{\"name\":").append(q(r.name)).append(",\"length\":").append(Math.round(r.length()))
                            .append(",\"points\":").append(q(r.carriageways.get(0).vertices.stream().map(dev.harlem.model.RoadDb.P::text).toList().toString()))
                            .append(",\"types\":").append(q(types.toString())).append(",\"access\":").append(r.access.size()).append(",\"doors\":").append(r.doors.size()).append('}');
                }
                StringBuilder dests = new StringBuilder();
                for (var d : v.destinations) dests.append(dests.isEmpty() ? "" : ",").append(q(d.name + " ends " + d.ends.size()));
                return ok("\"on\":" + pen.on() + ",\"title\":" + q(pen.title()) + ",\"help\":" + q(pen.help()) + ",\"message\":" + q(pen.message())
                        + ",\"empty\":" + RoadDrafts.draft().isEmpty() + ",\"roads\":[" + roads + "],\"junctions\":" + v.junctions.size()
                        + ",\"links\":" + v.links.size() + ",\"destinations\":[" + dests + "]");
            }
            case "record" -> {
                return ok("\"message\":" + q(RoadsEditor.get().startRecording(null, dev.harlem.model.RoadDb.RoadClass.valueOf(a[1]))));
            }
            case "ride" -> {
                if (a.length > 1) {
                    var r = RoadDrafts.draft().view().roadByName(a[1]);
                    return ok("\"message\":" + q(RoadTestRide.get().start(r, dev.harlem.draw.RoadDraft.mainLine(r), false)));
                }
                StringBuilder t = new StringBuilder();
                for (var x : RoadTestRide.get().trouble()) t.append(t.isEmpty() ? "" : ",").append(q(x.at().text() + " " + x.text()));
                return ok("\"running\":" + RoadTestRide.get().active() + ",\"trouble\":[" + t + "]");
            }
            case "publish" -> {
                var body = RoadDrafts.draft().publishBody(null, false);
                String[] answer = {""};
                dev.harlem.Harlem.publish(body, o -> {
                    answer[0] = o.toString();
                    if (o.get("ok").getAsBoolean()) RoadDrafts.draft().published(body);
                });
                return ok("\"answer\":" + q(answer[0]));
            }
            default -> {
                return err("unknown: roads " + a[0]);
            }
        }
    }

    private static net.minecraft.client.KeyMapping key(Minecraft mc, String name) {
        for (var k : mc.options.keyMappings) if (k.getName().equals(name)) return k;
        throw new IllegalArgumentException("no key " + name);
    }

    private static String err(String why) {
        return "{\"ok\":false,\"error\":" + q(why) + "}";
    }

    private static String handle(String line) throws Exception {
        String cmd = line.contains(" ") ? line.substring(0, line.indexOf(' ')) : line;
        String rest = line.contains(" ") ? line.substring(line.indexOf(' ') + 1).strip() : "";
        String[] a = rest.isEmpty() ? new String[0] : rest.split("\\s+");
        Minecraft mc = Minecraft.getInstance();
        switch (cmd) {
            case "ping": return ok("\"pong\":true");
            case "vshot": return onGame(() -> {   // vshot <name>.png: the vanilla screenshot (F2) into <gameDir>/screenshots
                net.minecraft.client.Screenshot.grab(mc.gameDirectory, rest.trim(), mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
                return ok("");
            });
            case "state": return onGame(() -> state(mc));
            case "chat": return onGame(() -> {
                if (mc.player == null) return err("not in a world");
                if (rest.startsWith("/")) mc.player.connection.sendCommand(rest.substring(1));
                else mc.player.connection.sendChat(rest);
                return ok("");
            });
            case "chatlog": {
                int from = a.length > 0 ? Integer.parseInt(a[0]) : 0;
                List<String> copy;
                synchronized (chat) { copy = new ArrayList<>(chat.subList(Math.min(from, chat.size()), chat.size())); }
                StringBuilder b = new StringBuilder();
                for (String c : copy) b.append(b.isEmpty() ? "" : ",").append(q(c));
                return ok("\"next\":" + (Math.min(from, chat.size()) + copy.size()) + ",\"lines\":[" + b + "]");
            }
            case "blockstate": {
                BlockPos p = new BlockPos(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
                var server = mc.getSingleplayerServer();
                if (server == null) return err("no single-player world");
                String st = server.submit(() -> {
                    ServerLevel lvl = server.overworld();
                    if (mc.player != null) {
                        ServerLevel own = server.getLevel(mc.player.level().dimension());
                        if (own != null) lvl = own;
                    }
                    return lvl.getBlockState(p).toString();
                }).get(20, TimeUnit.SECONDS);
                return ok("\"state\":" + q(st));
            }
            case "block": {
                BlockPos p = new BlockPos(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
                var server = mc.getSingleplayerServer();
                if (server == null) return err("no single-player world");
                String id = server.submit(() -> {
                    ServerLevel lvl = server.overworld();
                    if (mc.player != null) {
                        ServerLevel own = server.getLevel(mc.player.level().dimension());
                        if (own != null) lvl = own;
                    }
                    return BuiltInRegistries.BLOCK.getKey(lvl.getBlockState(p).getBlock()).toString()
                            + (lvl.getFluidState(p).isEmpty() ? "" : "|" + BuiltInRegistries.FLUID.getKey(lvl.getFluidState(p).getType()));
                }).get(20, TimeUnit.SECONDS);
                return ok("\"block\":" + q(id));
            }
            case "layers": {
                // layers x1 y1 z1 x2 y2 z2 [more boxes...]: per y from the lowest to the highest, how many blocks in the
                // boxes are not air ("solid") and how many hold water (any water state). Summed over all the boxes.
                if (a.length < 6 || a.length % 6 != 0) return err("layers needs boxes of six numbers");
                var server = mc.getSingleplayerServer();
                if (server == null) return err("no single-player world");
                int[] v = new int[a.length];
                for (int i = 0; i < a.length; i++) v[i] = Integer.parseInt(a[i]);
                int ylo = Integer.MAX_VALUE, yhi = Integer.MIN_VALUE;
                for (int i = 0; i < v.length; i += 6) {
                    ylo = Math.min(ylo, Math.min(v[i + 1], v[i + 4]));
                    yhi = Math.max(yhi, Math.max(v[i + 1], v[i + 4]));
                }
                final int lo = ylo, hi = yhi;
                String[] res = server.submit(() -> {
                    ServerLevel lvl = server.overworld();
                    if (mc.player != null) {
                        ServerLevel own = server.getLevel(mc.player.level().dimension());
                        if (own != null) lvl = own;
                    }
                    StringBuilder solid = new StringBuilder(), water = new StringBuilder();
                    for (int y = lo; y <= hi; y++) {
                        int ns = 0, nw = 0;
                        for (int i = 0; i < v.length; i += 6) {
                            if (y < Math.min(v[i + 1], v[i + 4]) || y > Math.max(v[i + 1], v[i + 4])) continue;
                            for (int x = Math.min(v[i], v[i + 3]); x <= Math.max(v[i], v[i + 3]); x++)
                                for (int z = Math.min(v[i + 2], v[i + 5]); z <= Math.max(v[i + 2], v[i + 5]); z++) {
                                    BlockPos p = new BlockPos(x, y, z);
                                    if (!lvl.getBlockState(p).isAir()) ns++;
                                    if (lvl.getFluidState(p).is(net.minecraft.tags.FluidTags.WATER)) nw++;
                                }
                        }
                        solid.append(solid.isEmpty() ? "" : ",").append(ns);
                        water.append(water.isEmpty() ? "" : ",").append(nw);
                    }
                    return new String[]{solid.toString(), water.toString()};
                }).get(20, TimeUnit.SECONDS);
                return ok("\"ylo\":" + lo + ",\"solid\":[" + res[0] + "],\"water\":[" + res[1] + "]");
            }
            case "own_all": return onGame(() -> {   // Westside may use everything in the inventory (items given by /item)
                if (mc.player == null) return err("not in a world");
                dev.westside.Westside.sync();
                var led = dev.westside.Westside.ledger();
                dev.westside.Westside.plainCounts(mc.player).forEach((k, v) -> led.credit(k, v - led.owned(k)));
                return ok("");
            });
            case "held": return onGame(() -> {
                if (mc.player == null) return err("not in a world");
                return ok("\"item\":" + q(BuiltInRegistries.ITEM.getKey(mc.player.getMainHandItem().getItem()).toString()));
            });
            case "count": return onGame(() -> {
                if (mc.player == null) return err("not in a world");
                String want = a[0].contains(":") ? a[0] : "minecraft:" + a[0];
                int n = 0;
                var inv = mc.player.getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack st = inv.getItem(i);
                    if (!st.isEmpty() && BuiltInRegistries.ITEM.getKey(st.getItem()).toString().equals(want)) n += st.getCount();
                }
                return ok("\"count\":" + n);
            });
            case "entities": return onGame(() -> {
                if (mc.player == null || mc.level == null) return err("not in a world");
                String want = a[0].contains(":") ? a[0] : "minecraft:" + a[0];
                double r = a.length > 1 ? Double.parseDouble(a[1]) : 32;
                int n = 0;
                for (Entity e : mc.level.entitiesForRendering())
                    if (e.isAlive() && e.distanceTo(mc.player) <= r && BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equals(want)) n++;
                return ok("\"count\":" + n);
            });
            case "world": return onGame(() -> openWorld(mc, a[0], a.length > 1 ? Long.parseLong(a[1]) : 20261109L, a.length > 2 && a[2].equals("normal")));
            case "leave": return onGame(() -> {
                if (mc.level == null) return ok("\"was\":false");
                mc.disconnectWithSavingScreen();
                mc.gui.setScreen(new TitleScreen());
                return ok("\"was\":true");
            });
            case "runfile": {
                List<String> lines = Files.readAllLines(Path.of(rest), StandardCharsets.UTF_8);
                return onGame(() -> {
                    if (mc.player == null) return err("not in a world");
                    String e = QueueMod.runner.start(lines);
                    return e == null ? ok("") : err(e);
                });
            }
            case "roads": {   // roads load <file.json> | roads state | the pen: roads look x y z | press <key> [alt] | draft | publish
                if (a.length >= 1 && !a[0].equals("load") && !a[0].equals("state")) return onGame(() -> roadsPen(mc, a));
                if (a.length >= 2 && a[0].equals("load")) {
                    String json = Files.readString(Path.of(rest.substring(5).strip()), StandardCharsets.UTF_8);
                    return onGame(() -> {
                        dev.harlem.Harlem.resetForTest(dev.harlem.model.RoadDb.fromJson(json));
                        return ok("\"roads\":" + dev.harlem.Harlem.db().roads.size());
                    });
                }
                return onGame(() -> {
                    var t = dev.harlem.exec.HarlemTravel.instance();
                    var db = dev.harlem.Harlem.db();
                    int degraded = 0;
                    for (var r : db.roads) for (var c : r.carriageways) for (var sg : c.segments)
                        if (sg.status != dev.harlem.model.RoadDb.Status.OPEN) degraded++;
                    var plan = t.plan();
                    return ok("\"active\":" + t.active() + ",\"trips\":" + t.tripsStarted() + ",\"entries\":" + t.roadEntries()
                            + ",\"blocked\":" + t.blockedPieces() + ",\"reports\":" + db.reports.size() + ",\"degraded\":" + degraded
                            + ",\"stuck\":" + t.stuck() + ",\"leg\":" + t.legIndex() + ",\"plan\":" + q(plan == null ? "" : plan.summary()));
                });
            }
            case "script": return onGame(() -> ok("\"running\":" + QueueMod.runner.running() + ",\"status\":" + q(QueueMod.runner.status())));
            case "stopscript": return onGame(() -> { QueueMod.runner.halt("Stopped by the test bridge."); return ok(""); });
            case "editor": return onGame(() -> {
                ImGuiManager.openShell(Shell.Page.SCRIPTS);
                return ok("");
            });
            case "screen": return onGame(() -> {
                if (a.length > 0 && a[0].equals("close")) mc.gui.setScreen(null);
                if (a.length > 0 && a[0].equals("chat")) mc.gui.setScreen(new net.minecraft.client.gui.screens.ChatScreen("", false));
                if (a.length > 0 && a[0].equals("inventory")) mc.gui.setScreen(new net.minecraft.client.gui.screens.inventory.InventoryScreen(mc.player));
                if (a.length > 0 && a[0].equals("options")) mc.gui.setScreen(new net.minecraft.client.gui.screens.options.OptionsScreen(null, mc.options));
                return ok("\"screen\":" + q(mc.gui.screen() == null ? "" : mc.gui.screen().getClass().getName()));
            });
            case "imgui": return onGame(() -> handleImGui(mc, a));
            case "panels": return onGame(() -> handlePanels(mc, a, rest));
            case "quit": return onGame(() -> {
                if (mc.level != null) mc.disconnectWithSavingScreen();
                mc.stop();
                return ok("");
            });
            default: return err("unknown command: " + cmd);
        }
    }

    private static String state(Minecraft mc) {
        StringBuilder b = new StringBuilder();
        b.append("\"screen\":").append(q(mc.gui.screen() == null ? "" : mc.gui.screen().getClass().getName()));
        b.append(",\"inWorld\":").append(mc.player != null && mc.level != null);
        b.append(",\"chat\":").append(chat.size());
        if (mc.player != null && mc.level != null) {
            var p = mc.player;
            b.append(",\"x\":").append(p.getX()).append(",\"y\":").append(p.getY()).append(",\"z\":").append(p.getZ());
            b.append(",\"health\":").append(p.getHealth());
            b.append(",\"food\":").append(p.getFoodData().getFoodLevel());
            b.append(",\"air\":").append(p.getAirSupply());
            b.append(",\"underWater\":").append(p.isUnderWater());
            StringBuilder hb = new StringBuilder();
            for (int i = 0; i < 9; i++) {
                ItemStack st = p.getInventory().getItem(i);
                hb.append(i == 0 ? "" : ",").append(q(st.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(st.getItem()).getPath()));
            }
            b.append(",\"hotbar\":[").append(hb).append("]");
            b.append(",\"gamemode\":").append(q(mc.gameMode == null ? "" : mc.gameMode.getPlayerMode().getName()));
            b.append(",\"dimension\":").append(q(mc.level.dimension().toString()));
            b.append(",\"time\":").append(mc.level.getOverworldClockTime());
        }
        b.append(",\"script\":").append(QueueMod.runner.running());
        return ok(b.toString());
    }

    private static String handleImGui(Minecraft mc, String[] a) throws Exception {
        long win = mc.getWindow().handle();
        if (a.length > 0) {
            switch (a[0]) {
                case "phasepreview" -> {
                    var project=GameProjectRuntime.instance().activeProject();
                    PhaseEditor.duplicate(project,project.tasks);
                }
                case "phasecheck" -> {
                    var rt = GameProjectRuntime.instance();
                    if (rt.running() || mc.level==null) throw new IllegalStateException("Need idle test world");
                    var project=rt.createProject("test_"+java.util.UUID.randomUUID(),"Station excavation");
                    var box=new dev.manhattan.jobs.Work.Box(96,-60,96,111,-59,111);
                    var phases=dev.manhattan.jobs.Work.plan(List.of(box),List.of(),1,1);
                    PhaseTasks.append(project,ProjectTask.Kind.CLEAR_AREA,"Excavation",phases,List.of());
                    rt.saveActive();
                    var pos=new BlockPos(100,-60,100);
                    var action=dev.manhattan.jobs.Work.Action.BREAK;
                    if (WorkBoundary.permits(pos,action)) throw new IllegalStateException("Travel obtained write access");
                    var boundary=new WorkBoundary(List.of(box.bounds()),p->true,action);
                    boundary.run(()->{
                        if (!WorkBoundary.permits(pos,action) || WorkBoundary.permits(pos.below(),action)
                                || WorkBoundary.permits(pos,dev.manhattan.jobs.Work.Action.PLACE))
                            throw new IllegalStateException("Wrong scoped block permission");
                        var zone=new dev.manhattan.jobs.Protection.Zone("test",mc.level.dimension().identifier().toString(),
                                List.of(new dev.manhattan.jobs.Work.Box(100,-62,100,100,-62,100)));
                        try {
                            PhaseLocks.receive(dev.manhattan.jobs.Protection.empty().update(0,zone,true),true);
                            if (WorkBoundary.permits(pos,action) || rt.phaseAvailable(project,project.tasks.getFirst()))
                                throw new IllegalStateException("Active write survived lock");
                        } finally { PhaseLocks.reset(); }
                    });
                    if (WorkBoundary.permits(pos,action)) throw new IllegalStateException("Leaked grant");
                }
                case "toggle" -> ImGuiManager.toggleShell();
                case "open" -> ImGuiManager.openShell(a.length > 1 ? Shell.Page.valueOf(a[1].toUpperCase()) : Shell.lastPage());
                case "close" -> ImGuiManager.closeShell();
                case "places" -> PlacesPage.openTab(PlacesPage.Tab.valueOf(a[1].toUpperCase()));
                case "jobview" -> JobsPage.show(JobsPage.View.valueOf(a[1].toUpperCase()));
                case "quicknew" -> QuickTasks.get().createAndSelectPreset(JobPreset.Template.valueOf(a[1].toUpperCase()));
                case "palette" -> {
                    if (a.length > 1) CommandPalette.runFirst(String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length)));
                    else CommandPalette.toggle();
                }
                case "scale" -> ImGuiManager.setUiScale(Float.parseFloat(a[1]));
                case "maplayer" -> {   // imgui maplayer on|off: a sample 5x3 grid of 8-block chunks next to (100, 100)
                    if (a.length > 1 && a[1].equals("off")) MapLayers.unregister("test");
                    else MapLayers.register("test", () -> {
                        java.util.List<MapLayers.Region> out = new java.util.ArrayList<>();
                        MapLayers.State[] st = MapLayers.State.values();
                        for (int i = 0; i < 15; i++) {
                            int gx = i % 5, gz = i / 5;
                            MapLayers.State s = i < 6 ? MapLayers.State.DONE : i == 6 ? MapLayers.State.ACTIVE
                                    : i == 9 ? MapLayers.State.FAILED : MapLayers.State.PENDING;
                            out.add(new MapLayers.Region(96 + gx * 8, 104 + gz * 8, 103 + gx * 8, 111 + gz * 8, s,
                                    String.valueOf(i + 1), "sample chunk"));
                        }
                        return out;
                    });
                }
                case "shot" -> ImGuiManager.requestScreenshot(java.nio.file.Path.of(String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length))));
                case "stop" -> ImGuiManager.triggerStop();
                case "key" -> {
                    int key = Integer.parseInt(a[1]);
                    int action = a.length > 2 ? Integer.parseInt(a[2]) : 1;
                    int mods = a.length > 3 ? Integer.parseInt(a[3]) : 0;
                    var m = net.minecraft.client.KeyboardHandler.class.getDeclaredMethod("keyPress", long.class, int.class, net.minecraft.client.input.KeyEvent.class);
                    m.setAccessible(true);
                    m.invoke(mc.keyboardHandler, win, action, new net.minecraft.client.input.KeyEvent(key, 0, mods));
                }
                case "char" -> {
                    int cp = Integer.parseInt(a[1]);
                    var m = net.minecraft.client.KeyboardHandler.class.getDeclaredMethod("charTyped", long.class, net.minecraft.client.input.CharacterEvent.class);
                    m.setAccessible(true);
                    m.invoke(mc.keyboardHandler, win, new net.minecraft.client.input.CharacterEvent(cp));
                }
                case "move" -> {
                    double x = Double.parseDouble(a[1]);
                    double y = Double.parseDouble(a[2]);
                    mc.mouseHandler.onMove(win, x, y, 0, 0);
                }
                case "press" -> {
                    double x = Double.parseDouble(a[1]);
                    double y = Double.parseDouble(a[2]);
                    int btn = bridgeButton(a);
                    mc.mouseHandler.onMove(win, x, y, 0, 0);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 1);
                }
                case "release" -> {
                    double x = Double.parseDouble(a[1]);
                    double y = Double.parseDouble(a[2]);
                    int btn = bridgeButton(a);
                    mc.mouseHandler.onMove(win, x, y, 0, 0);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 0);
                }
                case "click" -> {
                    double x = Double.parseDouble(a[1]);
                    double y = Double.parseDouble(a[2]);
                    int btn = bridgeButton(a);
                    mc.mouseHandler.onMove(win, x, y, 0, 0);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 1);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 0);
                }
                case "resize" -> {
                    int w = Integer.parseInt(a[1]);
                    int h = Integer.parseInt(a[2]);
                    mc.getWindow().setWindowed(w, h);
                }
                case "guiscale" -> {
                    int scale = Integer.parseInt(a[1]);
                    mc.options.guiScale().set(scale);
                    mc.resizeGui();
                }
                case "clickgui" -> {
                    double gx = Double.parseDouble(a[1]);
                    double gy = Double.parseDouble(a[2]);
                    int btn = bridgeButton(a);
                    double wx = ImGuiManager.guiToWindowX(gx);
                    double wy = ImGuiManager.guiToWindowY(gy);
                    mc.mouseHandler.onMove(win, wx, wy, 0, 0);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 1);
                    mc.mouseHandler.onButton(win, new net.minecraft.client.input.MouseButtonInfo(btn, 0), 0);
                }
                default -> {
                    return err("unknown imgui subcommand: " + a[0]);
                }
            }
        }
        float[] sr = ImGuiManager.stopButtonRect();
        float[] vr = ImGuiManager.viewportRect();
        float[] fr = ImGuiManager.fittedViewportRect();
        ProgressModel.Snapshot snap = ProgressModel.snapshot();
        long segDone = snap.segments().stream().filter(s -> s.state() == ProgressModel.State.DONE).count();
        long segRun = snap.segments().stream().filter(s -> s.state() == ProgressModel.State.RUNNING).count();
        long segPend = snap.segments().stream().filter(s -> s.state() == ProgressModel.State.PENDING).count();
        return ok("\"initialized\":" + ImGuiManager.isInitialized()
                + ",\"shellOpen\":" + Shell.isOpen()
                + ",\"page\":" + q(Shell.page().name().toLowerCase())
                + ",\"placesTab\":" + q(PlacesPage.tab().name())
                + ",\"paletteOpen\":" + CommandPalette.isOpen()
                + ",\"paletteLastRun\":" + q(CommandPalette.lastRun())
                + ",\"overlayVisible\":" + Overlay.visible()
                + ",\"active\":" + ImGuiManager.isActive()
                + ",\"mouseGrabbed\":" + mc.mouseHandler.isMouseGrabbed()
                + ",\"focused\":" + ImGuiManager.isFocused()
                + ",\"gameFocused\":" + ImGuiManager.isGameFocused()
                + ",\"dockedActive\":" + ImGuiManager.isDockedViewportActive()
                + ",\"uiScale\":" + ImGuiManager.getUiScale()
                + ",\"framesRendered\":" + ImGuiManager.framesRendered()
                + ",\"displayW\":" + ImGuiManager.displayWidth()
                + ",\"displayH\":" + ImGuiManager.displayHeight()
                + ",\"guiScale\":" + mc.getWindow().getGuiScale()
                + ",\"guiScaledW\":" + mc.getWindow().getGuiScaledWidth()
                + ",\"guiScaledH\":" + mc.getWindow().getGuiScaledHeight()
                + ",\"vpX\":" + vr[0] + ",\"vpY\":" + vr[1] + ",\"vpW\":" + vr[2] + ",\"vpH\":" + vr[3]
                + ",\"fitX\":" + fr[0] + ",\"fitY\":" + fr[1] + ",\"fitW\":" + fr[2] + ",\"fitH\":" + fr[3]
                + ",\"handlerCount\":" + QueueMod.runner.handlerInfos().size()
                + ",\"alertCount\":" + Alerts.list(snap).size()
                + ",\"stopX\":" + sr[0] + ",\"stopY\":" + sr[1] + ",\"stopW\":" + sr[2] + ",\"stopH\":" + sr[3]
                + ",\"runnerRunning\":" + snap.running()
                + ",\"runnerLine\":" + snap.line()
                + ",\"runnerActions\":" + snap.actionsDone()
                + ",\"currentStep\":" + snap.currentStep()
                + ",\"totalSteps\":" + snap.totalSteps()
                + ",\"overallPercent\":" + snap.overallPercent()
                + ",\"taskText\":" + q(snap.taskText())
                + ",\"segDone\":" + segDone
                + ",\"segRunning\":" + segRun
                + ",\"segPending\":" + segPend
                + ",\"controller\":" + q(snap.controller())
                + ",\"posText\":" + q(snap.posText())
                + ",\"interruptCount\":" + snap.interrupts().size()
                + ",\"picking\":" + QueueMod.picking
                + ",\"uiLastPage\":" + q(Config.cfg.uiLastPage)
                + ",\"phaseX\":" + PhaseEditor.map.centerX() + ",\"phaseZ\":" + PhaseEditor.map.centerZ()
                + ",\"phaseStep\":" + PhaseEditor.currentStep()
                + ",\"phaseSelection\":" + PhaseEditor.selectionCount()
                + ",\"lastShot\":" + q(ImGuiManager.lastShot()));
    }

    private static String handlePanels(Minecraft mc, String[] a, String rest) {
        if (a.length > 0) {
            switch (a[0]) {
                case "addtab" -> {
                    String name = a.length > 1 ? a[1] : "extra.txt";
                    String content = a.length > 2 ? rest.substring(rest.indexOf(a[1]) + a[1].length()).stripLeading().replace("\\n", "\n") : "";
                    DockedPanels.addScriptTab(name, content);
                }
                case "selecttab" -> DockedPanels.selectTab(Integer.parseInt(a[1]));
                case "setscript" -> {
                    int idx = rest.indexOf("setscript");
                    String content = idx >= 0 ? rest.substring(idx + "setscript".length()).stripLeading().replace("\\n", "\n") : "";
                    DockedPanels.setScriptText(content);
                }
                case "cursor" -> DockedPanels.setCursor(Integer.parseInt(a[1]));
                case "comment" -> DockedPanels.toggleComment();
                case "complete" -> DockedPanels.acceptTopSuggestion();
                case "check" -> DockedPanels.runTest();
                case "pick" -> DockedPanels.handleImGuiPick(Places.target());
                case "clearchests" -> dev.survivalkit.Api.clearChestIndex();
                case "indexchest" -> {
                    int x = Integer.parseInt(a[1]);
                    int y = Integer.parseInt(a[2]);
                    int z = Integer.parseInt(a[3]);
                    java.util.Map<String, Integer> items = new java.util.LinkedHashMap<>();
                    int food = 0;
                    if (a.length > 4) {
                        for (String part : a[4].split(",")) {
                            String[] kv = part.split(":");
                            if (kv.length == 2) {
                                String item = kv[0].contains(":") ? kv[0] : "minecraft:" + kv[0];
                                int cnt = Integer.parseInt(kv[1]);
                                items.put(item, cnt);
                                if (kv[0].contains("bread") || kv[0].contains("apple")) food += cnt;
                            }
                        }
                    }
                    String dim = mc.level == null ? "minecraft:overworld" : mc.level.dimension().identifier().toString();
                    dev.survivalkit.Api.recordChest(dim, x, y, z, items, food);
                }
                case "chestfilter" -> {
                    String q = a.length > 1 && !a[1].equals("-") ? a[1] : "";
                    ChestIndexView.Category cat = a.length > 2 ? ChestIndexView.Category.valueOf(a[2].toUpperCase()) : ChestIndexView.Category.ALL;
                    boolean low = a.length > 3 && Boolean.parseBoolean(a[3]);
                    DockedPanels.setChestFilter(q, cat, low);
                }
                case "chestsort" -> {
                    ChestIndexView.SortColumn col = ChestIndexView.SortColumn.valueOf(a[1].toUpperCase());
                    boolean asc = a.length <= 2 || Boolean.parseBoolean(a[2]);
                    DockedPanels.setChestSort(col, asc);
                }
                case "chestshow" -> ChestIndexView.showInWorld(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                case "chestcopy" -> ChestIndexView.copyPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                case "chestgoto" -> ChestIndexView.goThere(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                case "capturerole" -> {
                    Config.cfg.captureType = a[1].toLowerCase();
                    Config.save();
                }
                case "capturefetch" -> PlacesView.fetchLookedAt();
                case "captureaim" -> PlacesView.startAimingInWorld();
                case "capturesel" -> Util.msg(Capture.useSelection());
                case "logfilter" -> DockedPanels.setLogFilter(LogBuffer.Filter.valueOf(a[1].toUpperCase()));
                case "logcopy" -> DockedPanels.copySelectedLogs();
                case "logclear" -> {
                    LogBuffer.clear();
                    DockedPanels.clearLogSelection();
                }
                case "logselect" -> {
                    if (a.length > 1) {
                        List<LogBuffer.Entry> entries = LogBuffer.entries(DockedPanels.getLogFilter());
                        if (a[1].contains(",")) {
                            DockedPanels.clearLogSelection();
                            for (String part : a[1].split(",")) {
                                if (part.isBlank()) continue;
                                int idx = Integer.parseInt(part.trim());
                                if (idx >= 0 && idx < entries.size()) {
                                    DockedPanels.selectLogEntry(entries.get(idx).id(), true, false);
                                }
                            }
                        } else {
                            int idx = Integer.parseInt(a[1]);
                            long targetId = (idx >= 0 && idx < entries.size()) ? entries.get(idx).id() : idx;
                            DockedPanels.selectLogEntry(targetId, a.length > 2 && Boolean.parseBoolean(a[2]), a.length > 3 && Boolean.parseBoolean(a[3]));
                        }
                    }
                }
                case "logcopyselected" -> DockedPanels.copySelectedLogs();
                case "logunselect" -> DockedPanels.clearLogSelection();
                default -> {
                    return err("unknown panels subcommand: " + a[0]);
                }
            }
        }
        List<Suggest.Item> sugs = DockedPanels.currentSuggestions();
        List<ChestIndexView.Row> chestRows = DockedPanels.currentChestRows();
        BlockPos hl = ChestIndexView.highlightedChest();
        LogBuffer.Filter lf = DockedPanels.getLogFilter();
        return ok("\"tabCount\":" + DockedPanels.tabCount()
                + ",\"activeTab\":" + q(DockedPanels.activeTabName())
                + ",\"scriptText\":" + q(DockedPanels.currentScriptText())
                + ",\"errorCount\":" + DockedPanels.lastErrorCount()
                + ",\"suggestionCount\":" + sugs.size()
                + ",\"topSuggestion\":" + q(sugs.isEmpty() ? "" : sugs.get(0).text())
                + ",\"runX\":" + DockedPanels.runBtnX + ",\"runY\":" + DockedPanels.runBtnY + ",\"runW\":" + DockedPanels.runBtnW + ",\"runH\":" + DockedPanels.runBtnH
                + ",\"testX\":" + DockedPanels.testBtnX + ",\"testY\":" + DockedPanels.testBtnY + ",\"testW\":" + DockedPanels.testBtnW + ",\"testH\":" + DockedPanels.testBtnH
                + ",\"pickX\":" + DockedPanels.pickBtnX + ",\"pickY\":" + DockedPanels.pickBtnY + ",\"pickW\":" + DockedPanels.pickBtnW + ",\"pickH\":" + DockedPanels.pickBtnH
                + ",\"chestRowCount\":" + chestRows.size()
                + ",\"firstChestItem\":" + q(chestRows.isEmpty() ? "" : chestRows.get(0).itemName())
                + ",\"firstChestCount\":" + (chestRows.isEmpty() ? 0 : chestRows.get(0).count())
                + ",\"firstChestStatus\":" + q(chestRows.isEmpty() ? "" : chestRows.get(0).status())
                + ",\"highlightedChest\":" + q(hl == null ? "" : hl.getX() + "," + hl.getY() + "," + hl.getZ())
                + ",\"lastCopiedPos\":" + q(ChestIndexView.lastCopiedPos())
                + ",\"areaCount\":" + AreasView.list().size()
                + ",\"spotCount\":" + PlacesView.spots().size()
                + ",\"schemCount\":" + PlacesView.schematics().size()
                + ",\"captureRole\":" + q(Capture.type().id)
                + ",\"captureSet\":" + q(Config.cfg.captureSet)
                + ",\"captureEntryCount\":" + Capture.entries().size()
                + ",\"captureAiming\":" + Capture.aiming
                + ",\"logFilter\":" + q(lf.name())
                + ",\"logTotal\":" + LogBuffer.count(LogBuffer.Filter.ALL)
                + ",\"logErrors\":" + LogBuffer.count(LogBuffer.Filter.ERRORS)
                + ",\"logMidtown\":" + LogBuffer.count(LogBuffer.Filter.MIDTOWN)
                + ",\"logFiltered\":" + LogBuffer.entries(lf).size()
                + ",\"selectedLogCount\":" + DockedPanels.selectedLogCount()
                + ",\"lastCopiedLog\":" + q(DockedPanels.lastCopiedLog()));
    }

    private static void tickBenchmark(Minecraft mc) {
        benchTicks++;
        switch (benchState) {
            case IDLE -> {
                if (mc.level == null && mc.gui.screen() instanceof TitleScreen && benchTicks >= 10) {
                    System.out.println("[testbridge] benchmark bootstrap: opening world for scenario=" + BENCHMARK);
                    // -Dmanhattan.suite.seed=N: a normal (generated terrain) world with that seed instead of the flat one
                    String suiteSeed = System.getProperty("manhattan.suite.seed");
                    if (suiteSeed != null && suiteSeed.matches("-?\\d+")) {
                        openWorld(mc, "manhattan-benchmark", Long.parseLong(suiteSeed), true);
                    } else {
                        openWorld(mc, "manhattan-benchmark", 20261109L, false);
                    }
                    benchState = BenchState.OPENING_WORLD;
                    benchTicks = 0;
                }
            }
            case OPENING_WORLD -> {
                if (mc.level != null && mc.player != null && mc.getSingleplayerServer() != null) {
                    if (!SuiteCase.active()) {
                        mc.player.connection.sendCommand("tp @s 100 -60 100 0 0");
                        mc.player.connection.sendCommand("forceload add 80 80 200 200");
                    }
                    benchState = BenchState.WAIT_IN_WORLD;
                    benchTicks = 0;
                }
            }
            case WAIT_IN_WORLD -> {
                if (benchTicks >= 40) {
                    if (mc.gui.screen() != null) mc.gui.setScreen(null);
                    setupBenchmarkScenario(mc, BENCHMARK.trim());
                    benchState = BenchState.SETUP;
                    benchTicks = 0;
                }
            }
            case SETUP -> {
                String scenario = BENCHMARK.trim();
                if (SuiteCase.active()) {
                    // the setup runs on the server; give the client 2 s to receive the new blocks and items before
                    // the script looks at them (else it plans against the old world and an empty inventory)
                    // A loaded chunk can replace VOID_AIR during the settling window.
                    // Restart that window if it exposes a pending block update.
                    boolean synced = SuiteCase.synced();
                    if (!synced) suiteSyncedAt = -1;
                    else if (suiteSyncedAt < 0) suiteSyncedAt = benchTicks;
                    // generating terrain for suite:surface can take a while with many games at once
                    if ((suiteSyncedAt >= 0 && benchTicks >= suiteSyncedAt + 40) || benchTicks >= 20 * 180) {
                        if (!synced) SuiteCase.failSetup("the setup did not finish within 3 min");
                        suiteSyncedAt = -1;
                        benchProjectMode = false;
                        benchProject = null;
                        dev.midtown.api.BenchmarkLogger.lastLine = null;
                        List<String> script = SuiteCase.script();
                        SuiteCase.markStart(mc);
                        String err = SuiteCase.setupFailed() ? "setup failed"
                                : script == null ? "case has no script" : QueueMod.runner.start(script);
                        if (err != null) {
                            SuiteCase.finish(mc, "did not start: " + err);
                            benchState = BenchState.DONE;
                        } else {
                            benchState = BenchState.RUNNING;
                        }
                        benchTicks = 0;
                    }
                    return;
                }
                if (benchTicks >= 20 && (setupSynced(mc, scenario) || benchTicks >= 20 * 30)) {
                    benchResultEmitted = false;
                    benchStartMs = System.currentTimeMillis();
                    if (isProjectBenchmark(scenario)) {
                        benchProjectMode = true;
                        benchProject = buildProjectBenchmark(mc, scenario);
                        String err = benchProject == null
                                ? "Failed to construct project for scenario: " + scenario
                                : GameProjectRuntime.instance().startQueue(benchProject);
                        if (err != null) {
                            System.out.println("[testbridge] benchmark project failed to start: " + err);
                            emitProjectBenchmark(scenario, false, 0);
                            benchState = BenchState.DONE;
                            benchTicks = 0;
                            return;
                        }
                        benchState = BenchState.RUNNING;
                        benchTicks = 0;
                        return;
                    }
                    benchProjectMode = false;
                    benchProject = null;
                    List<String> script = benchmarkScript(scenario);
                    if (script == null) {
                        System.out.println("[testbridge] unknown benchmark scenario: " + BENCHMARK);
                        BenchmarkLogger.emit(
                                EngineSelector.selectedName(), BENCHMARK, false, 0, 0, 0, 0, 0);
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                        return;
                    }
                    String err = QueueMod.runner.start(script);
                    if (err != null) {
                        System.out.println("[testbridge] benchmark script failed to start: " + err);
                        BenchmarkLogger.emit(
                                EngineSelector.selectedName(), BENCHMARK, false, 0, 0, 0, 0, 0);
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                        return;
                    }
                    benchState = BenchState.RUNNING;
                    benchTicks = 0;
                }
            }
            case RUNNING -> {
                String scenario = BENCHMARK.trim();
                if (SuiteCase.active()) {
                    if (!QueueMod.runner.running()) {
                        SuiteCase.finish(mc, null);
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    } else if (benchTicks >= SuiteCase.limitTicks()) {
                        QueueMod.runner.halt("Suite case limit");
                        SuiteCase.finish(mc, "limit of " + SuiteCase.limitTicks() / 20 + " s reached");
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    }
                    return;
                }
                if (benchProjectMode) {
                    if (("chunk_no_selection_clobber".equals(scenario) || "project_clear_trees_zones".equals(scenario))
                            && !sameBoxes(Areas.read(), benchKeepBoxes)) {
                        benchSelectionClobbered = true;
                    }
                    if (!GameProjectRuntime.instance().running()) {
                        boolean pass = verifyProjectBenchmark(mc, scenario, benchProject);
                        long elapsedMs = Math.max(0L, System.currentTimeMillis() - benchStartMs);
                        emitProjectBenchmark(scenario, pass, elapsedMs);
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    } else if (benchTicks >= ("project_schem_standartsetup_c".equals(scenario) ? 20 * 2100
                            : "project_schem_metro_tunnel".equals(scenario) ? 20 * 1500 : 20 * 360)) {
                        GameProjectRuntime.instance().stopQueue("Benchmark timeout");
                        verifyProjectBenchmark(mc, scenario, benchProject);
                        long elapsedMs = Math.max(0L, System.currentTimeMillis() - benchStartMs);
                        emitProjectBenchmark(scenario, false, elapsedMs);
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    }
                } else {
                    if ("midtown_async_replan".equals(scenario) && !benchWallBuilt
                            && mc.player != null && mc.player.getX() >= 112.0) {
                        benchWallBuilt = true;
                        mc.player.connection.sendCommand("fill 118 -60 97 118 -57 103 stone");
                    }
                    if (!QueueMod.runner.running()) {
                        // Runner.emitBenchmark(...) already emitted BENCHMARK_RESULT on script completion/failure
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    } else if (benchTicks >= 20 * 360) {
                        QueueMod.runner.halt("Benchmark timeout");
                        benchState = BenchState.DONE;
                        benchTicks = 0;
                    }
                }
            }
            case DONE -> {
                if (benchTicks >= 5) {
                    if (mc.level != null) mc.disconnectWithSavingScreen();
                    mc.stop();
                }
            }
        }
    }

    private static void setupBenchmarkScenario(Minecraft mc, String scenario) {
        if (mc.player == null) return;
        benchWallBuilt = false;
        benchSelectionClobbered = false;
        benchKeepBoxes = List.of();
        benchResultEmitted = false;
        var s = mc.getSingleplayerServer();
        if (s != null) {
            boolean advanceTime = "project_pre_dusk_gate".equals(scenario);
            s.execute(() -> {
                var gr = s.getGameRules();
                gr.set(GameRules.SPAWN_MOBS, false, s);
                gr.set(GameRules.SPAWN_MONSTERS, false, s);
                gr.set(GameRules.KEEP_INVENTORY, true, s);
                gr.set(GameRules.ADVANCE_TIME, advanceTime, s);
                gr.set(GameRules.ADVANCE_WEATHER, false, s);
            });
        }
        if (SuiteCase.active()) {
            // a generated case brings its own reset and setup (tests/suite/generate.py)
            SuiteCase.setup(mc);
            return;
        }
        List<String> cmds = new ArrayList<>();
        cmds.add("gamemode survival");
        cmds.add("difficulty peaceful");
        // -Dmanhattan.benchmark.tickRate=N overrides the world tick rate (throughput measurements, tests/suite/measure.py)
        String tickRate = System.getProperty("manhattan.benchmark.tickRate", "50");
        cmds.add("tick rate " + (tickRate.matches("\\d+(\\.\\d+)?") ? tickRate : "50"));
        cmds.add("effect clear @s");
        cmds.add("clear @s");
        cmds.add("time set noon");
        cmds.add("weather clear");
        cmds.add("kill @e[type=!player]");
        cmds.add("fill 90 -63 80 160 -62 130 dirt");
        cmds.add("fill 90 -61 80 160 -61 130 grass_block");
        cmds.add("fill 90 -60 80 160 -56 130 air");
        switch (scenario) {
            case "nav_flat_obstacle" -> {
                cmds.add("fill 115 -60 95 115 -59 105 stone");
                cmds.add("fill 130 -62 96 132 -61 104 air");
                cmds.add("fill 145 -61 96 145 -61 104 water");
                cmds.add("fill 160 -61 98 162 -61 102 lava");
            }
            case "mine_pillars_floating", "clear_pillars_floating" -> {
                cmds.add("fill 90 -55 80 160 -50 130 air");
                cmds.add("fill 106 -60 98 106 -54 98 stone");
                cmds.add("fill 110 -60 103 110 -57 103 stone");
                cmds.add("setblock 108 -55 101 stone");
                cmds.add("setblock 112 -53 97 stone");
                cmds.add("setblock 104 -57 104 stone");
                cmds.add("fill 113 -56 101 113 -55 101 stone");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s cobblestone 64");
            }
            case "eat_offhand", "eat_offhand_full_hotbar" -> {
                cmds.add("difficulty easy");   // peaceful never lets the food bar drop
                cmds.add("item replace entity @s weapon.offhand with golden_carrot 20");
                if (scenario.equals("eat_offhand_full_hotbar")) {
                    for (int i = 0; i < 9; i++) cmds.add("item replace entity @s hotbar." + i + " with dirt 64");
                } else {
                    cmds.add("item replace entity @s hotbar.0 with dirt 64");
                    cmds.add("item replace entity @s hotbar.1 with diamond_pickaxe");
                }
                cmds.add("effect give @s minecraft:hunger 8 250 true");
            }
            case "nav_bridge_off_pillar" -> {
                cmds.add("fill 90 -55 80 160 -50 130 air");
                cmds.add("fill 106 -60 98 106 -58 98 stone");
                cmds.add("give @s cobblestone 64");
            }
            case "nav_pillar_up" -> {
                cmds.add("fill 90 -55 80 160 -50 130 air");
                cmds.add("give @s cobblestone 64");
            }
            case "nav_parkour_wall", "mine_parkour_wall" -> {
                // A 1-wide stone walkway along a wall over a 3-deep pit, with 1, 2 and 3 wide gaps
                // and a 1-gap step up. The bot must jump them, not place blocks (it has cobblestone).
                cmds.add("fill 101 -63 96 130 -61 104 air");
                cmds.add("fill 101 -61 100 129 -61 100 stone");
                cmds.add("fill 101 -60 101 129 -58 101 stone");
                cmds.add("setblock 106 -61 100 air");
                cmds.add("fill 110 -61 100 111 -61 100 air");
                cmds.add("fill 115 -61 100 117 -61 100 air");
                cmds.add("setblock 120 -61 100 air");
                cmds.add("fill 121 -60 100 129 -60 100 stone");
                cmds.add("give @s cobblestone 64");
                if (scenario.equals("mine_parkour_wall")) {
                    // A stream in the pit: walking down there is slow, so the jumps are the way across.
                    cmds.add("fill 101 -63 96 130 -63 104 water");
                    cmds.add("give @s diamond_pickaxe 1");
                    cmds.add("setblock 128 -59 100 iron_ore");
                    cmds.add("setblock 129 -59 100 iron_ore");
                }
            }
            case "nav_pillar_bridge" -> {
                cmds.add("fill 105 -63 96 124 -61 104 air");
                cmds.add("fill 128 -60 100 128 -55 100 stone");
                cmds.add("give @s cobblestone 128");
            }
            case "interrupt_mid_action" -> {
                cmds.add("difficulty normal");
                cmds.add("fill 104 -60 99 108 -59 101 stone");
                cmds.add("give @s diamond_helmet 1");
                cmds.add("give @s diamond_chestplate 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s diamond_sword 1");
                cmds.add("give @s bread 16");
                cmds.add("effect give @s hunger 5 40");
                cmds.add("summon minecraft:zombie 103 -60 104");
            }
            case "water_fill_tight" -> {
                cmds.add("fill 103 -62 99 107 -61 101 water");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("data merge block 98 -60 100 {Items:[{Slot:0b,id:\"minecraft:dirt\",count:64}]}");
                cmds.add("give @s dirt 16");
            }
            case "schem_unsupported_reach" -> {
                cmds.add("fill 104 -59 99 106 -57 101 stone");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s cobblestone 64");
            }
            case "survival_marathon" -> {
                cmds.add("difficulty normal");
                cmds.add("fill 104 -60 98 107 -59 102 stone");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("data merge block 98 -60 100 {Items:[{Slot:0b,id:\"minecraft:bread\",count:32},{Slot:1b,id:\"minecraft:diamond_pickaxe\",count:1}]}");
                cmds.add("setblock 98 -60 102 red_bed");
                cmds.add("give @s diamond_helmet 1");
                cmds.add("give @s diamond_chestplate 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s diamond_sword 1");
                cmds.add("give @s bread 16");
                cmds.add("summon minecraft:zombie 110 -60 100");
            }
            case "chunk_clear_2x2_easy" -> {
                cmds.add("fill 104 -60 92 127 -59 115 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_clear_straggler_strip" -> {
                cmds.add("fill 104 -60 96 151 -59 107 stone");
                cmds.add("setblock 150 -58 100 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_clear_serpentine_3x3" -> {
                cmds.add("fill 104 -60 90 133 -59 119 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_clear_nearest_3x2" -> {
                cmds.add("fill 104 -60 92 133 -59 111 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_clear_l_shape" -> {
                cmds.add("fill 104 -60 92 135 -59 103 stone");
                cmds.add("fill 104 -60 104 115 -59 123 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_clear_deep_trench" -> {
                cmds.add("fill 104 -62 96 139 -60 105 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_water_fill_2x1" -> {
                cmds.add("fill 104 -61 96 127 -61 105 water");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("data merge block 98 -60 100 {Items:[{Slot:0b,id:\"minecraft:dirt\",count:64},{Slot:1b,id:\"minecraft:dirt\",count:64},{Slot:2b,id:\"minecraft:dirt\",count:64},{Slot:3b,id:\"minecraft:dirt\",count:64}]}");
                cmds.add("give @s dirt 64");
            }
            case "chunk_water_fill_canal_3x1" -> {
                cmds.add("fill 104 -62 97 139 -61 104 water");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("data merge block 98 -60 100 {Items:["
                        + "{Slot:0b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:1b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:2b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:3b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:4b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:5b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:6b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:7b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:8b,id:\"minecraft:dirt\",count:64}]}");
                cmds.add("give @s dirt 64");
            }
            case "chunk_flood_2x1" -> {
                cmds.add("fill 104 -61 97 123 -61 104 air");
                cmds.add("fill 100 -61 99 101 -61 100 water");
                cmds.add("give @s water_bucket 2");
                cmds.add("give @s bucket 2");
            }
            case "chunk_drain_2x1" -> {
                cmds.add("fill 104 -61 97 123 -61 104 water");
                cmds.add("give @s dirt 256");
                cmds.add("give @s bucket 2");
            }
            case "chunk_needs_hook" -> {
                cmds.add("fill 104 -61 97 127 -61 104 water");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("data merge block 98 -60 100 {Items:[{Slot:0b,id:\"minecraft:dirt\",count:64},{Slot:1b,id:\"minecraft:dirt\",count:64},{Slot:2b,id:\"minecraft:dirt\",count:64},{Slot:3b,id:\"minecraft:dirt\",count:64}]}");
            }
            case "chunk_interrupt_survival" -> {
                cmds.add("difficulty normal");
                cmds.add("fill 104 -60 96 127 -59 107 stone");
                cmds.add("give @s diamond_helmet 1");
                cmds.add("give @s diamond_chestplate 1");
                cmds.add("give @s diamond_leggings 1");
                cmds.add("give @s diamond_boots 1");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s diamond_sword 1");
                cmds.add("give @s bread 16");
                cmds.add("effect give @s hunger 10 40");
                cmds.add("effect give @s resistance 10000 1 true");
                cmds.add("summon minecraft:zombie 108 -60 102");
            }
            case "chunk_protected_transit" -> {
                cmds.add("fill 104 -60 96 127 -59 107 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_job_ledger_resume" -> {
                cmds.add("fill 104 -60 96 127 -59 107 stone");
                cmds.add("fill 98 -60 100 98 -60 100 air");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_disabled_baseline" -> {
                cmds.add("fill 104 -60 96 127 -59 107 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "chunk_colossal_4x4" -> {
                cmds.add("fill 104 -60 80 151 -60 127 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "project_queue_pipeline" -> {
                cmds.add("fill 104 -62 99 108 -61 101 water");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("setblock 98 -60 102 chest");
                cmds.add("data merge block 98 -60 102 {Items:["
                        + "{Slot:0b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:1b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:2b,id:\"minecraft:dirt\",count:64},"
                        + "{Slot:3b,id:\"minecraft:dirt\",count:64}]}");
                cmds.add("setblock 98 -60 104 red_bed");
                cmds.add("give @s diamond_shovel 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s dirt 16");
            }
            case "project_script_params" -> {
                cmds.add("fill 104 -60 96 106 -59 98 dirt");
                cmds.add("fill 110 -60 96 112 -59 98 dirt");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s diamond_shovel 1");
            }
            case "project_batched_logistics" -> {
                cmds.add("difficulty easy");
                cmds.add("fill 104 -60 97 109 -59 103 stone");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("setblock 98 -60 102 chest");
                cmds.add("data merge block 98 -60 102 {Items:["
                        + "{Slot:0b,id:\"minecraft:diamond_pickaxe\",count:1},"
                        + "{Slot:1b,id:\"minecraft:diamond_pickaxe\",count:1},"
                        + "{Slot:2b,id:\"minecraft:bread\",count:32}]}");
                cmds.add("setblock 98 -60 104 chest");
                cmds.add("item replace entity @s hotbar.0 with diamond_pickaxe[damage=1550] 1");
                for (int i = 1; i < 9; i++) {
                    cmds.add("item replace entity @s hotbar." + i + " with cobblestone 64");
                }
                for (int i = 0; i < 25; i++) {
                    cmds.add("item replace entity @s inventory." + i + " with cobblestone 64");
                }
                cmds.add("effect give @s minecraft:hunger 5 60 true");
            }
            case "project_pre_dusk_gate" -> {
                cmds.add("time set 11800");
                cmds.add("setblock 98 -60 102 red_bed");
                cmds.add("fill 115 -60 99 117 -60 101 stone");
                cmds.add("give @s diamond_pickaxe 1");
            }
            case "project_partial_stop_gate" -> {
                cmds.add("fill 105 -62 98 108 -59 101 bedrock");
                cmds.add("fill 106 -61 99 107 -61 100 water");
                cmds.add("fill 112 -60 99 112 -60 101 dirt");
                cmds.add("give @s dirt 64");
                cmds.add("give @s diamond_shovel 1");
            }
            case "midtown_async_replan" -> {
                // Wall is placed dynamically during RUNNING once player X >= 112.0
            }
            case "midtown_body_interrupt" -> {
                cmds.add("difficulty normal");
                cmds.add("fill 104 -60 98 107 -59 102 stone");
                cmds.add("give @s diamond_helmet 1");
                cmds.add("give @s diamond_chestplate 1");
                cmds.add("give @s diamond_leggings 1");
                cmds.add("give @s diamond_boots 1");
                cmds.add("give @s diamond_sword 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("give @s bread 16");
                cmds.add("effect give @s minecraft:hunger 8 40 true");
                cmds.add("summon minecraft:zombie 108 -60 100");
            }
            case "chunk_no_selection_clobber" -> {
                cmds.add("fill 104 -60 92 127 -59 115 stone");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_pickaxe 1");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "project_clear_trees_zones" -> {
                cmds.add("fill 100 -60 92 122 -45 112 air");
                // Tree 1 at (107, 100): place canopy before trunk so log column is preserved
                cmds.add("fill 105 -56 98 109 -54 102 oak_leaves");
                cmds.add("fill 107 -60 100 107 -55 100 oak_log");
                // Tree 2 at (114, 103): place canopy before trunk so log column is preserved
                cmds.add("fill 112 -55 101 116 -53 105 oak_leaves");
                cmds.add("fill 114 -60 103 114 -54 103 oak_log");
                cmds.add("setblock 98 -60 100 chest");
                cmds.add("give @s diamond_axe 1");
                cmds.add("give @s diamond_shovel 1");
                cmds.add("give @s dirt 64");
                cmds.add("effect give @s haste 10000 255 true");
            }
            case "project_schem_standartsetup_c" -> {
                cmds.add("fill 104 -60 82 142 -50 120 air");
                addStockedChest(cmds, 96, -60, 92, "minecraft:stone_bricks", 20, 64);
                addStockedChest(cmds, 96, -60, 94, "minecraft:smooth_stone", 16, 64);
                addStockedChest(cmds, 96, -60, 96, "minecraft:chest", 10, 64);
                addStockedChest(cmds, 96, -60, 98, "minecraft:hopper", 5, 64);
                addStockedChest(cmds, 96, -60, 100, "minecraft:torch", 3, 64);
                addStockedChest(cmds, 96, -60, 102, "minecraft:white_bed", 12, 1);
                cmds.add("setblock 92 -60 100 chest");
                addStockedChest(cmds, 92, -60, 102, "minecraft:dirt", 4, 64);
                cmds.add("setblock 92 -60 104 red_bed");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_axe[unbreakable={}] 1");
                cmds.add("give @s diamond_shovel[unbreakable={}] 1");
                cmds.add("give @s dirt 64");
            }
            case "project_schem_metro_tunnel" -> {
                // A rock mass with the metro tunnel already dug out (the lining's outside corners stay rock),
                // entered from x 102. The lining (3 placements of metro_tunnel_2x_2_a) goes at x 106..117.
                cmds.add("fill 102 -60 89 121 -46 108 stone");
                cmds.add("fill 102 -59 92 117 -49 105 air");
                cmds.add("fill 102 -59 92 117 -58 93 stone");
                cmds.add("fill 102 -59 104 117 -58 105 stone");
                cmds.add("fill 102 -51 92 117 -49 92 stone");
                cmds.add("fill 102 -51 105 117 -49 105 stone");
                cmds.add("fill 102 -49 92 117 -49 95 stone");
                cmds.add("fill 102 -49 102 117 -49 105 stone");
                addStockedChest(cmds, 96, -60, 92, "minecraft:smooth_stone", 12, 64);
                addStockedChest(cmds, 96, -60, 94, "minecraft:cobblestone_stairs", 2, 64);
                addStockedChest(cmds, 96, -60, 96, "minecraft:smooth_stone_slab", 1, 64);
                addStockedChest(cmds, 96, -60, 98, "minecraft:torch", 1, 16);
                cmds.add("setblock 92 -60 100 chest");
                addStockedChest(cmds, 92, -60, 102, "minecraft:dirt", 4, 64);
                cmds.add("setblock 92 -60 104 red_bed");
                cmds.add("give @s diamond_pickaxe[unbreakable={}] 1");
                cmds.add("give @s diamond_shovel[unbreakable={}] 1");
                cmds.add("give @s dirt 64");
            }
            default -> { }
        }
        cmds.add("tp @s 100 -60 100 0 0");
        if (scenario.equals("nav_bridge_off_pillar")) cmds.add("tp @s 106.5 -57 98.5 0 0");
        for (String c : cmds) {
            mc.player.connection.sendCommand(c);
        }
    }

    private static void addStockedChest(List<String> cmds, int x, int y, int z, String itemId, int slots, int count) {
        cmds.add("setblock " + x + " " + y + " " + z + " chest");
        for (int i = 0; i < slots; i++) {
            cmds.add("item replace block " + x + " " + y + " " + z + " container." + i + " with " + itemId + " " + count);
        }
    }

    private static boolean setupSynced(Minecraft mc, String scenario) {
        if (mc.level == null) return false;
        return switch (scenario) {
            case "survival_marathon", "water_fill_tight" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(net.minecraft.world.level.block.Blocks.CHEST);
            case "nav_flat_obstacle" ->
                    mc.level.getBlockState(new BlockPos(115, -60, 100)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "eat_offhand", "eat_offhand_full_hotbar" ->
                    mc.player != null && mc.player.getOffhandItem().is(net.minecraft.world.item.Items.GOLDEN_CARROT);
            case "nav_bridge_off_pillar" ->
                    mc.player != null && mc.player.blockPosition().equals(new BlockPos(106, -57, 98)) && mc.player.onGround();
            case "nav_pillar_up" ->
                    mc.player != null && mc.player.blockPosition().equals(new BlockPos(100, -60, 100))
                            && mc.level.getBlockState(new BlockPos(100, -61, 100)).is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK);
            case "mine_pillars_floating", "clear_pillars_floating" ->
                    mc.level.getBlockState(new BlockPos(112, -53, 97)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "nav_parkour_wall", "mine_parkour_wall" ->
                    mc.level.getBlockState(new BlockPos(125, -60, 100)).is(net.minecraft.world.level.block.Blocks.STONE)
                            && mc.player != null && mc.player.blockPosition().equals(new BlockPos(100, -60, 100));
            case "nav_pillar_bridge" ->
                    mc.level.getBlockState(new BlockPos(128, -55, 100)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "interrupt_mid_action" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 99)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "schem_unsupported_reach" ->
                    mc.level.getBlockState(new BlockPos(104, -59, 99)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_clear_2x2_easy", "chunk_clear_nearest_3x2", "chunk_clear_l_shape" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 92)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_clear_straggler_strip" ->
                    mc.level.getBlockState(new BlockPos(150, -58, 100)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_clear_serpentine_3x3" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 90)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_clear_deep_trench" ->
                    mc.level.getBlockState(new BlockPos(104, -62, 96)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_water_fill_2x1" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(net.minecraft.world.level.block.Blocks.CHEST)
                            && mc.level.getFluidState(new BlockPos(104, -61, 96)).is(net.minecraft.tags.FluidTags.WATER);
            case "chunk_water_fill_canal_3x1" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(net.minecraft.world.level.block.Blocks.CHEST)
                            && mc.level.getFluidState(new BlockPos(104, -62, 97)).is(net.minecraft.tags.FluidTags.WATER);
            case "chunk_flood_2x1" ->
                    mc.level.getBlockState(new BlockPos(104, -61, 97)).isAir()
                            && mc.level.getFluidState(new BlockPos(100, -61, 99)).is(net.minecraft.tags.FluidTags.WATER);
            case "chunk_drain_2x1" ->
                    mc.level.getFluidState(new BlockPos(104, -61, 97)).is(net.minecraft.tags.FluidTags.WATER);
            case "chunk_needs_hook" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(net.minecraft.world.level.block.Blocks.CHEST)
                            && mc.level.getFluidState(new BlockPos(104, -61, 97)).is(net.minecraft.tags.FluidTags.WATER);
            case "chunk_interrupt_survival", "chunk_protected_transit", "chunk_job_ledger_resume", "chunk_disabled_baseline" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 96)).is(net.minecraft.world.level.block.Blocks.STONE);
            case "chunk_colossal_4x4" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 80)).is(Blocks.STONE);
            case "project_queue_pipeline" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(98, -60, 102)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(98, -60, 104)).getBlock() instanceof net.minecraft.world.level.block.BedBlock
                            && mc.level.getFluidState(new BlockPos(104, -62, 99)).is(FluidTags.WATER);
            case "project_script_params" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(104, -60, 96)).is(Blocks.DIRT)
                            && mc.level.getBlockState(new BlockPos(110, -60, 96)).is(Blocks.DIRT);
            case "project_batched_logistics" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(98, -60, 102)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(98, -60, 104)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(104, -60, 97)).is(Blocks.STONE)
                            && mc.player != null && !mc.player.getInventory().getItem(0).isEmpty();
            case "project_pre_dusk_gate" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 102)).getBlock() instanceof net.minecraft.world.level.block.BedBlock
                            && mc.level.getBlockState(new BlockPos(115, -60, 99)).is(Blocks.STONE)
                            && (mc.level.getOverworldClockTime() % 24000L) >= 11700L;
            case "project_partial_stop_gate" ->
                    mc.level.getBlockState(new BlockPos(105, -59, 98)).is(Blocks.BEDROCK)
                            && mc.level.getFluidState(new BlockPos(106, -61, 99)).is(FluidTags.WATER)
                            && mc.level.getBlockState(new BlockPos(112, -60, 99)).is(Blocks.DIRT);
            case "midtown_async_replan" ->
                    mc.player != null && mc.player.blockPosition().equals(new BlockPos(100, -60, 100));
            case "midtown_body_interrupt" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 98)).is(Blocks.STONE);
            case "chunk_no_selection_clobber" ->
                    mc.level.getBlockState(new BlockPos(104, -60, 92)).is(Blocks.STONE);
            case "project_clear_trees_zones" ->
                    mc.level.getBlockState(new BlockPos(98, -60, 100)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(107, -60, 100)).is(Blocks.OAK_LOG)
                            && mc.level.getBlockState(new BlockPos(107, -55, 100)).is(Blocks.OAK_LOG)
                            && mc.level.getBlockState(new BlockPos(105, -56, 98)).is(Blocks.OAK_LEAVES)
                            && mc.level.getBlockState(new BlockPos(114, -60, 103)).is(Blocks.OAK_LOG)
                            && mc.level.getBlockState(new BlockPos(114, -54, 103)).is(Blocks.OAK_LOG)
                            && mc.level.getBlockState(new BlockPos(116, -53, 105)).is(Blocks.OAK_LEAVES);
            case "project_schem_metro_tunnel" ->
                    mc.level.getBlockState(new BlockPos(96, -60, 98)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(92, -60, 104)).getBlock() instanceof net.minecraft.world.level.block.BedBlock
                            && mc.level.getBlockState(new BlockPos(121, -46, 108)).is(Blocks.STONE)
                            && mc.level.getBlockState(new BlockPos(110, -54, 98)).isAir()
                            && mc.level.getBlockState(new BlockPos(110, -49, 102)).is(Blocks.STONE);
            case "project_schem_standartsetup_c" ->
                    mc.level.getBlockState(new BlockPos(96, -60, 92)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(96, -60, 102)).is(Blocks.CHEST)
                            && mc.level.getBlockState(new BlockPos(92, -60, 104)).getBlock() instanceof net.minecraft.world.level.block.BedBlock;
            default -> true;
        };
    }

    private static List<String> benchmarkScript(String scenario) {
        return switch (scenario) {
            case "nav_flat_obstacle" -> List.of(
                    "timeout(180)",
                    "disable()",
                    "goto(pos(180, -60, 100))"
            );
            case "eat_offhand", "eat_offhand_full_hotbar" -> List.of(
                    "timeout(90)",
                    "disable()",
                    "wait(9)",
                    "let before = food",
                    "let dirt = count(\"dirt\")",
                    "log(\"EAT_TEST before=\", before, \" dirt=\", dirt)",
                    "if before >= 20",
                    "  error(\"not hungry: food \" + str(before))",
                    "end",
                    "eat()",
                    "log(\"EAT_TEST after=\", food, \" dirt=\", count(\"dirt\"))",
                    "if food <= before",
                    "  error(\"did not eat: food \" + str(food))",
                    "end",
                    "if count(\"dirt\") != dirt",
                    "  error(\"dirt count changed (placed a block?)\")",
                    "end"
            );
            case "nav_bridge_off_pillar" -> List.of(
                    "timeout(120)",
                    "disable()",
                    "goto(pos(106, -54, 100))"
            );
            case "nav_pillar_up" -> List.of(
                    "timeout(120)",
                    "disable()",
                    "goto(pos(108, -54, 100))"
            );
            case "mine_pillars_floating" -> List.of(
                    "timeout(240)",
                    "disable()",
                    "select(pos(103, -60, 96), pos(114, -52, 105))",
                    "mine(\"stone\")",
                    "left = count_blocks(\"stone\")",
                    "log(\"PILLAR_TEST stone_left=\", left)",
                    "if left > 0",
                    "  error(\"stone left: \" + str(left))",
                    "end"
            );
            case "clear_pillars_floating" -> List.of(
                    "timeout(240)",
                    "disable()",
                    "select(pos(103, -60, 96), pos(114, -52, 105))",
                    "clear_area()",
                    "left = count_blocks(\"stone\")",
                    "log(\"PILLAR_TEST stone_left=\", left)",
                    "if left > 0",
                    "  error(\"stone left: \" + str(left))",
                    "end"
            );
            case "nav_parkour_wall" -> List.of(
                    "timeout(120)",
                    "disable()",
                    "goto(pos(127, -59, 100))",
                    "log(\"PARKOUR_TEST cobble=\", count(\"cobblestone\"))",
                    "if count(\"cobblestone\") < 64",
                    "  error(\"placed blocks instead of jumping: cobblestone \" + str(count(\"cobblestone\")))",
                    "end"
            );
            case "mine_parkour_wall" -> List.of(
                    "timeout(150)",
                    "disable()",
                    "select(pos(127, -59, 99), pos(129, -58, 101))",
                    "mine(\"iron_ore\")",
                    "left = count_blocks(\"iron_ore\")",
                    "log(\"PARKOUR_TEST ore_left=\", left, \" cobble=\", count(\"cobblestone\"))",
                    "if left > 0",
                    "  error(\"iron ore left: \" + str(left))",
                    "end",
                    "if count(\"cobblestone\") < 64",
                    "  error(\"placed blocks instead of jumping: cobblestone \" + str(count(\"cobblestone\")))",
                    "end"
            );
            case "nav_pillar_bridge" -> List.of(
                    "timeout(180)",
                    "disable()",
                    "goto(pos(128, -54, 100))"
            );
            case "interrupt_mid_action" -> List.of(
                    "timeout(180)",
                    "disable()",
                    "on mobs_near(12) > 0",
                    "  defend()",
                    "end",
                    "on food < 14",
                    "  eat()",
                    "end",
                    "select(pos(104, -60, 99), pos(108, -59, 101))",
                    "clear_area()",
                    "goto(pos(100, -60, 100))"
            );
            case "water_fill_tight" -> List.of(
                    "timeout(180)",
                    "disable()",
                    "select(pos(103, -62, 99), pos(107, -61, 101))",
                    "fill_water(\"dirt\", pos(98, -60, 100))"
            );
            case "schem_unsupported_reach" -> List.of(
                    "timeout(180)",
                    "disable()",
                    "goto(pos(105, -56, 100))",
                    "select(pos(104, -59, 99), pos(106, -57, 101))",
                    "clear_area()"
            );
            case "survival_marathon" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"survival.bed\", pos(98, -60, 102))",
                    "option(\"survival.supply\", pos(98, -60, 100))",
                    "on mobs_near(12) > 0",
                    "  defend()",
                    "end",
                    "on food < 14",
                    "  eat()",
                    "end",
                    "select(pos(104, -60, 98), pos(107, -59, 102))",
                    "clear_area()",
                    "dump(pos(98, -60, 100))",
                    "goto(pos(100, -60, 100))"
            );
            case "chunk_clear_2x2_easy" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -60, 92), pos(127, -59, 115))",
                    "clear_area()"
            );
            case "chunk_clear_straggler_strip" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 16)",
                    "select(pos(104, -60, 96), pos(151, -58, 107))",
                    "clear_area()"
            );
            case "chunk_clear_serpentine_3x3" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 10)",
                    "option(\"chunk.order\", \"serpentine\")",
                    "select(pos(104, -60, 90), pos(133, -59, 119))",
                    "clear_area()"
            );
            case "chunk_clear_nearest_3x2" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 10)",
                    "option(\"chunk.order\", \"nearest\")",
                    "select(pos(104, -60, 92), pos(133, -59, 111))",
                    "clear_area()"
            );
            case "chunk_clear_l_shape" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -60, 92), pos(135, -59, 103))",
                    "add_box(pos(104, -60, 104), pos(115, -59, 123))",
                    "clear_area()"
            );
            case "chunk_clear_deep_trench" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -62, 96), pos(139, -60, 105))",
                    "clear_area()"
            );
            case "chunk_water_fill_2x1" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -61, 96), pos(127, -61, 105))",
                    "fill_water(\"dirt\", pos(98, -60, 100))"
            );
            case "chunk_water_fill_canal_3x1" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -62, 97), pos(139, -61, 104))",
                    "fill_water(\"dirt\", pos(98, -60, 100))"
            );
            case "chunk_flood_2x1" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 10)",
                    "select(pos(104, -61, 97), pos(123, -61, 104))",
                    "flood()"
            );
            case "chunk_drain_2x1" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 10)",
                    "select(pos(104, -61, 97), pos(123, -61, 104))",
                    "drain()"
            );
            case "chunk_needs_hook" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "on chunk_needs",
                    "  take(pos(98, -60, 100), \"dirt\", 64)",
                    "end",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -61, 97), pos(127, -61, 104))",
                    "fill_water(\"dirt\", pos(98, -60, 100))"
            );
            case "chunk_interrupt_survival" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "on mobs_near(12) > 0",
                    "  defend()",
                    "end",
                    "on food < 14",
                    "  eat()",
                    "end",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -60, 96), pos(127, -59, 107))",
                    "clear_area()"
            );
            case "chunk_protected_transit" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -60, 96), pos(127, -59, 107))",
                    "clear_area()",
                    "goto(pos(100, -60, 100))"
            );
            case "chunk_job_ledger_resume" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "job \"chunked_trench\"",
                    "  option(\"chunk.size\", 12)",
                    "  select(pos(104, -60, 96), pos(127, -59, 107))",
                    "  clear_area()",
                    "end"
            );
            case "chunk_disabled_baseline" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.enabled\", false)",
                    "select(pos(104, -60, 96), pos(127, -59, 107))",
                    "clear_area()"
            );
            case "chunk_colossal_4x4" -> List.of(
                    "timeout(200)",
                    "disable()",
                    "option(\"chunk.size\", 12)",
                    "select(pos(104, -60, 80), pos(151, -60, 127))",
                    "clear_area()"
            );
            case "midtown_async_replan" -> List.of(
                    "timeout(120)",
                    "disable()",
                    "goto(pos(140, -60, 100))"
            );
            default -> null;
        };
    }

    private static boolean isProjectBenchmark(String scenario) {
        return switch (scenario) {
            case "project_queue_pipeline",
                 "project_script_params",
                 "project_batched_logistics",
                 "project_pre_dusk_gate",
                 "project_partial_stop_gate",
                 "midtown_body_interrupt",
                 "chunk_no_selection_clobber",
                 "project_clear_trees_zones",
                 "project_schem_standartsetup_c",
                 "project_schem_metro_tunnel" -> true;
            default -> false;
        };
    }

    private static void saveBenchmarkArea(String name, int x1, int y1, int z1, int x2, int y2, int z2) {
        Areas.setSingleBox(new BlockPos(x1, y1, z1), new BlockPos(x2, y2, z2));
        Areas.save(name);
    }

    private static Project buildProjectBenchmark(Minecraft mc, String scenario) {
        String id = "bench_" + scenario + "_" + (System.currentTimeMillis() % 100000L);
        Project p = new Project(id, scenario, "manhattan-benchmark");
        p.ensureInitialized();

        switch (scenario) {
            case "project_queue_pipeline" -> {
                saveBenchmarkArea("pond_test", 104, -62, 99, 108, -61, 101);
                Areas.clearSelection();
                p.places.dumpChest = new int[]{98, -60, 100};
                p.places.scaffoldChest = new int[]{98, -60, 102};
                p.places.materialChests.add(new int[]{98, -60, 102});
                p.places.bed = new int[]{98, -60, 104};

                ProjectTask t1 = new ProjectTask("t_fill", "Fill pond", ProjectTask.Kind.FILL_WATER);
                t1.areaName = "pond_test";
                t1.expand = 1;
                t1.block = "dirt";
                t1.overrides.allowBreak = false;
                t1.overrides.allowPlace = false;

                ProjectTask t2 = new ProjectTask("t_clear", "Clear pond", ProjectTask.Kind.CLEAR_AREA);
                t2.areaName = "pond_test";
                t2.dumpAfter = true;

                ProjectTask t3 = new ProjectTask("t_dump", "Dump items", ProjectTask.Kind.DUMP);

                p.tasks.add(t1);
                p.tasks.add(t2);
                p.tasks.add(t3);
            }
            case "project_script_params" -> {
                saveBenchmarkArea("mound_a", 104, -60, 96, 106, -59, 98);
                saveBenchmarkArea("mound_b", 111, -60, 97, 111, -59, 97);
                Areas.clearSelection();
                p.places.dumpChest = new int[]{98, -60, 100};

                String inline = "area(target_area); if expand_by != 0 then expand_selection(expand_by, 0, expand_by) end; clear_area(); dump(dump_chest)";

                ProjectTask t1 = new ProjectTask("t_mound_a", "Clear mound A", ProjectTask.Kind.SCRIPT);
                t1.inlineScript = inline;
                t1.params.put("target_area", "mound_a");
                t1.params.put("expand_by", 0);

                ProjectTask t2 = new ProjectTask("t_mound_b", "Clear mound B", ProjectTask.Kind.SCRIPT);
                t2.inlineScript = inline;
                t2.params.put("target_area", "mound_b");
                t2.params.put("expand_by", 1);

                p.tasks.add(t1);
                p.tasks.add(t2);
            }
            case "project_batched_logistics" -> {
                saveBenchmarkArea("logistics_stone", 104, -60, 97, 109, -59, 103);
                Areas.clearSelection();
                p.places.dumpChest = new int[]{98, -60, 100};
                p.places.toolChest = new int[]{98, -60, 102};
                p.places.returnChest = new int[]{98, -60, 104};

                p.survival.batchBaseTrips = true;
                p.survival.itemSaver = true;
                p.survival.itemSaverThreshold = 50;
                p.survival.dumpFreeSlotsBelow = 3;
                p.survival.want.put("diamond_pickaxe", 1);
                p.survival.want.put("bread", 8);

                ProjectTask t1 = new ProjectTask("t_clear", "Clear stone", ProjectTask.Kind.CLEAR_AREA);
                t1.areaName = "logistics_stone";
                p.tasks.add(t1);
            }
            case "project_pre_dusk_gate" -> {
                saveBenchmarkArea("pre_dusk_stone", 115, -60, 99, 117, -60, 101);
                Areas.clearSelection();
                p.places.bed = new int[]{98, -60, 102};
                p.survival.sleepEnabled = true;
                p.survival.preDuskGate = true;
                p.survival.preDuskMarginTicks = 1200;

                ProjectTask t1 = new ProjectTask("t_clear", "Clear stone after sleep", ProjectTask.Kind.CLEAR_AREA);
                t1.areaName = "pre_dusk_stone";
                p.tasks.add(t1);
            }
            case "project_partial_stop_gate" -> {
                saveBenchmarkArea("sealed_water", 106, -61, 99, 107, -61, 100);
                saveBenchmarkArea("untouched_dirt", 112, -60, 99, 112, -60, 101);
                Areas.clearSelection();

                ProjectTask t1 = new ProjectTask("t_fill", "Sealed water fill", ProjectTask.Kind.FILL_WATER);
                t1.areaName = "sealed_water";
                t1.block = "dirt";
                t1.partialPolicy = ProjectTask.PartialPolicy.STOP;
                t1.partialThreshold = 0;

                ProjectTask t2 = new ProjectTask("t_clear", "Untouched dirt clear", ProjectTask.Kind.CLEAR_AREA);
                t2.areaName = "untouched_dirt";

                p.tasks.add(t1);
                p.tasks.add(t2);
            }
            case "midtown_body_interrupt" -> {
                saveBenchmarkArea("body_interrupt_stone", 104, -60, 98, 107, -59, 102);
                Areas.clearSelection();
                p.survival.defendEnabled = true;
                p.survival.defendRange = 10.0;
                p.survival.eatEnabled = true;

                ProjectTask t1 = new ProjectTask("t_clear", "Clear stone under attack", ProjectTask.Kind.CLEAR_AREA);
                t1.areaName = "body_interrupt_stone";
                p.tasks.add(t1);
            }
            case "chunk_no_selection_clobber" -> {
                Config.cfg.chunkEnabled = true;
                Config.cfg.chunkSize = 12;
                saveBenchmarkArea("work_area", 104, -60, 92, 127, -59, 115);
                saveBenchmarkArea("keep_me", 90, -60, 90, 92, -60, 92);
                Areas.load("keep_me");
                benchKeepBoxes = Areas.read();

                ProjectTask t1 = new ProjectTask("t_clear", "Chunked work area", ProjectTask.Kind.CLEAR_AREA);
                t1.areaName = "work_area";
                t1.collectScaffoldAfter = false;
                p.tasks.add(t1);
            }
            case "project_clear_trees_zones" -> {
                saveBenchmarkArea("woods_test", 104, -60, 96, 118, -48, 108);
                saveBenchmarkArea("keep_me", 90, -60, 90, 92, -60, 92);
                Areas.load("keep_me");
                benchKeepBoxes = Areas.read();

                p.places.dumpChest = new int[]{98, -60, 100};
                p.survival.treeZoneDiameter = 9;
                p.survival.showTreeZones = true;

                ProjectTask t1 = new ProjectTask("t_trees", "Clear trees with zones", ProjectTask.Kind.CLEAR_TREES);
                t1.areaName = "woods_test";
                p.tasks.add(t1);
            }
            case "project_schem_metro_tunnel" -> {
                String schemPath = System.getProperty("manhattan.schemFile",
                        "F:\\workflow\\Manhattan\\tests\\deming\\schematics\\metro_tunnel_2x_2_a.litematic");
                for (int i = 0; i < 3; i++) {
                    Project.EmbeddedSchematic es = new Project.EmbeddedSchematic();
                    es.name = "metro_tunnel_2x_2_a";
                    es.filePath = schemPath;
                    es.origin = new int[]{106 + 4 * i, -59, 92};
                    es.enabled = true;
                    p.embeddedSchematics.add(es);
                }
                p.places.dumpChest = new int[]{92, -60, 100};
                p.places.scaffoldChest = new int[]{92, -60, 102};
                p.places.bed = new int[]{92, -60, 104};
                p.places.materialAreas.add(new int[]{95, -60, 91, 97, -60, 99});

                ProjectTask t1 = new ProjectTask("t_schem", "Build the metro tunnel lining", ProjectTask.Kind.SCHEM_BUILD);
                t1.placement = "metro_tunnel_2x_2_a";
                t1.schemMode = "add";
                t1.schemMissing = "skip";
                p.tasks.add(t1);
            }
            case "project_schem_standartsetup_c" -> {
                String schemPath = System.getProperty(
                        "manhattan.schemFile",
                        System.getenv("APPDATA") + "\\ModrinthApp\\profiles\\Bestes_projekt_1.26.3\\schematics\\building parts\\BaritoneBasics\\manhattan_standartsetup_c.litematic"
                );
                Project.EmbeddedSchematic es = new Project.EmbeddedSchematic();
                es.name = "manhattan_standartsetup_c";
                es.filePath = schemPath;
                es.origin = new int[]{106, -60, 84};
                es.enabled = true;
                p.embeddedSchematics.add(es);

                p.places.dumpChest = new int[]{92, -60, 100};
                p.places.scaffoldChest = new int[]{92, -60, 102};
                p.places.bed = new int[]{92, -60, 104};
                p.places.materialAreas.add(new int[]{95, -60, 91, 97, -60, 103});

                ProjectTask t1 = new ProjectTask("t_schem", "Build standartsetup_c", ProjectTask.Kind.SCHEM_BUILD);
                t1.placement = "manhattan_standartsetup_c";
                t1.schemMode = "add";
                t1.schemMissing = "skip";
                p.tasks.add(t1);
            }
            default -> {
                return null;
            }
        }
        p.ensureInitialized();
        return p;
    }

    private static boolean verifyProjectBenchmark(Minecraft mc, String scenario, Project project) {
        if (mc.level == null || project == null) return false;
        GameProjectRuntime rt = GameProjectRuntime.instance();
        return switch (scenario) {
            case "project_queue_pipeline" ->
                    isBoxAirNoFluid(mc, 104, -62, 99, 108, -61, 101)
                            && rt.taskState("t_fill") == TaskQueue.TaskLedger.State.DONE
                            && rt.taskState("t_clear") == TaskQueue.TaskLedger.State.DONE
                            && rt.taskState("t_dump") == TaskQueue.TaskLedger.State.DONE
                            && EngineSelector.current().allowBreak()
                            && EngineSelector.current().allowPlace();
            case "project_script_params" ->
                    isBoxAirNoFluid(mc, 104, -60, 96, 106, -59, 98)
                            && isBoxAirNoFluid(mc, 110, -60, 96, 112, -59, 98)
                            && rt.taskState("t_mound_a") == TaskQueue.TaskLedger.State.DONE
                            && rt.taskState("t_mound_b") == TaskQueue.TaskLedger.State.DONE;
            case "project_batched_logistics" ->
                    isBoxAirNoFluid(mc, 104, -60, 97, 109, -59, 103)
                            && rt.taskState("t_clear") == TaskQueue.TaskLedger.State.DONE;
            case "project_pre_dusk_gate" ->
                    isBoxAirNoFluid(mc, 115, -60, 99, 117, -60, 101)
                            && rt.taskState("t_clear") == TaskQueue.TaskLedger.State.DONE;
            case "project_partial_stop_gate" -> {
                TaskQueue.TaskLedger.State s1 = rt.taskState("t_fill");
                TaskQueue.TaskLedger.State s2 = rt.taskState("t_clear");
                yield s1 == TaskQueue.TaskLedger.State.FAILED
                        && (s2 == null || s2 == TaskQueue.TaskLedger.State.PENDING)
                        && isBoxBlock(mc, 112, -60, 99, 112, -60, 101, Blocks.DIRT);
            }
            case "midtown_body_interrupt" -> {
                int zombies = 0;
                if (mc.player != null) {
                    for (Entity e : mc.level.entitiesForRendering()) {
                        if (e.isAlive() && net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equals("zombie") && e.distanceTo(mc.player) <= 48.0) {
                            zombies++;
                        }
                    }
                }
                yield mc.player != null && mc.player.isAlive() && mc.player.getHealth() > 0f
                        && zombies == 0
                        && isBoxAirNoFluid(mc, 104, -60, 98, 107, -59, 102)
                        && BodyController.INSTANCE.currentOwner() == null
                        && rt.taskState("t_clear") == TaskQueue.TaskLedger.State.DONE;
            }
            case "chunk_no_selection_clobber" ->
                    !benchSelectionClobbered
                            && sameBoxes(Areas.read(), benchKeepBoxes)
                            && isBoxAirNoFluid(mc, 104, -60, 92, 127, -59, 115)
                            && rt.taskState("t_clear") == TaskQueue.TaskLedger.State.DONE;
            case "project_clear_trees_zones" -> {
                boolean noOakLogs = hasNoBlockOnServer(mc, 104, -60, 96, 118, -48, 108, Blocks.OAK_LOG);
                boolean keepMeOk = !benchSelectionClobbered && sameBoxes(Areas.read(), benchKeepBoxes);
                List<ScaffoldZones.Zone> zones = ScaffoldZones.all();
                boolean zonesClean = !zones.isEmpty();
                for (ScaffoldZones.Zone z : zones) {
                    if (z.current || z.pending) {
                        zonesClean = false;
                        break;
                    }
                }
                boolean allowedZoneCleared = dev.buildtools.Api.scaffoldAllowedZone == null;
                boolean autoSweepRestored = !dev.buildtools.TreeZoneOptions.isAutoSweepSuppressed();
                boolean bodyIdle = BodyController.INSTANCE.currentOwner() == null;
                boolean taskDone = rt.taskState("t_trees") == TaskQueue.TaskLedger.State.DONE;
                System.out.println("[testbridge] project_clear_trees_zones verify: noOakLogs=" + noOakLogs
                        + " keepMeOk=" + keepMeOk
                        + " zonesCount=" + zones.size()
                        + " zonesClean=" + zonesClean
                        + " allowedZoneCleared=" + allowedZoneCleared
                        + " autoSweepRestored=" + autoSweepRestored
                        + " bodyIdle=" + bodyIdle
                        + " taskDone=" + taskDone);
                yield noOakLogs && keepMeOk && zonesClean && allowedZoneCleared
                        && autoSweepRestored && bodyIdle && taskDone;
            }
            case "project_schem_metro_tunnel" -> {
                boolean built = verifySchemBuilt(mc, rt, "metro_tunnel_2x_2_a", scenario);
                // scaffolding must not stay inside the finished tunnel
                int dirt = 0;
                for (int x = 106; x <= 117; x++) for (int y = -59; y <= -49; y++) for (int z = 92; z <= 105; z++) {
                    if (mc.level.getBlockState(new BlockPos(x, y, z)).is(Blocks.DIRT)) {
                        if (dirt < 10) System.out.println("[testbridge]   scaffold left at " + x + " " + y + " " + z);
                        dirt++;
                    }
                }
                System.out.println("[testbridge] " + scenario + " verify: built=" + built + " dirtLeft=" + dirt);
                yield built && dirt == 0;
            }
            case "project_schem_standartsetup_c" -> {
                TaskQueue.TaskLedger.State st = rt.taskState("t_schem");
                String[] err = new String[1];
                List<SchemSource.Placement> pls = SchemCmd.select("manhattan_standartsetup_c", err);
                if (pls == null || pls.isEmpty()) {
                    System.out.println("[testbridge] project_schem_standartsetup_c verify: placement missing (" + err[0] + ")");
                    yield false;
                }
                try {
                    Schem.Plan plan = Schem.plan(pls, err);
                    if (plan == null) {
                        System.out.println("[testbridge] project_schem_standartsetup_c verify: plan null (" + err[0] + ")");
                        yield false;
                    }
                    java.util.Map<Long, Schem.Why> left = Schem.leftCells(plan, Schem.Mode.ADD, mc.level);
                    java.util.Map<String, Integer> byBlock = new java.util.LinkedHashMap<>();
                    int shown = 0;
                    for (var entry : left.entrySet()) {
                        BlockPos bp = BlockPos.of(entry.getKey());
                        int idx = plan.idx(bp.getX() - plan.min.getX(), bp.getY() - plan.min.getY(), bp.getZ() - plan.min.getZ());
                        var want = plan.st[idx];
                        var cur = Schem.norm(mc.level.getBlockState(bp));
                        String key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(want.getBlock()).getPath();
                        byBlock.merge(key, 1, Integer::sum);
                        if (shown < 20) {
                            System.out.println("[testbridge]   left #" + (++shown) + " at " + bp.toShortString()
                                    + " want=" + want + " actual=" + cur + " why=" + entry.getValue().reason());
                        }
                    }
                    System.out.println("[testbridge] project_schem_standartsetup_c verify: taskState=" + st
                            + " leftTotal=" + left.size() + " byBlock=" + byBlock);
                    yield st == TaskQueue.TaskLedger.State.DONE && left.isEmpty();
                } catch (Exception e) {
                    System.out.println("[testbridge] project_schem_standartsetup_c verify failed: " + e);
                    yield false;
                }
            }
            default -> false;
        };
    }

    /** Whether every cell of the named placements matches (ADD mode) and task t_schem is DONE; logs what is left. */
    private static boolean verifySchemBuilt(Minecraft mc, GameProjectRuntime rt, String name, String scenario) {
        TaskQueue.TaskLedger.State st = rt.taskState("t_schem");
        String[] err = new String[1];
        List<SchemSource.Placement> pls = SchemCmd.select(name, err);
        if (pls == null || pls.isEmpty()) {
            System.out.println("[testbridge] " + scenario + " verify: placement missing (" + err[0] + ")");
            return false;
        }
        try {
            Schem.Plan plan = Schem.plan(pls, err);
            if (plan == null) {
                System.out.println("[testbridge] " + scenario + " verify: plan null (" + err[0] + ")");
                return false;
            }
            java.util.Map<Long, Schem.Why> left = Schem.leftCells(plan, Schem.Mode.ADD, mc.level);
            java.util.Map<String, Integer> byBlock = new java.util.LinkedHashMap<>();
            int shown = 0;
            for (var entry : left.entrySet()) {
                BlockPos bp = BlockPos.of(entry.getKey());
                int idx = plan.idx(bp.getX() - plan.min.getX(), bp.getY() - plan.min.getY(), bp.getZ() - plan.min.getZ());
                var want = plan.st[idx];
                var cur = Schem.norm(mc.level.getBlockState(bp));
                String key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(want.getBlock()).getPath();
                byBlock.merge(key, 1, Integer::sum);
                if (shown < 40) {
                    System.out.println("[testbridge]   left #" + (++shown) + " at " + bp.toShortString()
                            + " want=" + want + " actual=" + cur + " why=" + entry.getValue().reason());
                }
            }
            System.out.println("[testbridge] " + scenario + " verify: taskState=" + st
                    + " leftTotal=" + left.size() + " byBlock=" + byBlock);
            return st == TaskQueue.TaskLedger.State.DONE && left.isEmpty();
        } catch (Exception e) {
            System.out.println("[testbridge] " + scenario + " verify failed: " + e);
            return false;
        }
    }

    private static void emitProjectBenchmark(String scenario, boolean pass, long elapsedMs) {
        if (benchResultEmitted) return;
        benchResultEmitted = true;
        BenchmarkLogger.emit(
                EngineSelector.selectedName(),
                scenario,
                pass,
                Math.max(0L, elapsedMs),
                0,
                0,
                0,
                0
        );
    }

    private static boolean isBoxAirNoFluid(Minecraft mc, int x1, int y1, int z1, int x2, int y2, int z2) {
        if (mc.level == null) return false;
        for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (!mc.level.getBlockState(p).isAir() || !mc.level.getFluidState(p).isEmpty()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isBoxBlock(Minecraft mc, int x1, int y1, int z1, int x2, int y2, int z2, Block expected) {
        if (mc.level == null) return false;
        for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
            for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                    if (!mc.level.getBlockState(new BlockPos(x, y, z)).is(expected)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean hasNoBlockOnServer(Minecraft mc, int x1, int y1, int z1, int x2, int y2, int z2, Block forbidden) {
        var server = mc.getSingleplayerServer();
        if (server == null) return false;
        try {
            return server.submit(() -> {
                ServerLevel lvl = server.overworld();
                if (mc.player != null) {
                    ServerLevel own = server.getLevel(mc.player.level().dimension());
                    if (own != null) lvl = own;
                }
                for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
                    for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                        for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                            if (lvl.getBlockState(new BlockPos(x, y, z)).is(forbidden)) {
                                return false;
                            }
                        }
                    }
                }
                return true;
            }).get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.out.println("[testbridge] server block check failed: " + e);
            return false;
        }
    }

    private static boolean sameBoxes(List<int[]> a, List<int[]> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!java.util.Arrays.equals(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    /** Opens the world, or creates it first: a flat creative world with cheats, no structures. */
    private static String openWorld(Minecraft mc, String name, long seed, boolean normal) {
        if (mc.level != null) return err("already in a world");
        if (mc.getLevelSource().levelExists(name)) {
            mc.createWorldOpenFlows().openWorld(name, () -> mc.gui.setScreen(new TitleScreen()));
            return ok("\"created\":false");
        }
        LevelSettings settings = new LevelSettings(name, GameType.CREATIVE,
                new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT);
        mc.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(seed, false, false),
                // the classic flat world (bedrock, 2 dirt, grass at -61): since 26.3 the test preset is bedrock and sandstone
                normal ? WorldPresets::createNormalWorldDimensions : reg -> reg.lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET)
                        .getOrThrow(WorldPresets.FLAT).value().createWorldDimensions(), new TitleScreen());
        return ok("\"created\":true");
    }

    // ---------------------------------------------------------------- json

    private static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}

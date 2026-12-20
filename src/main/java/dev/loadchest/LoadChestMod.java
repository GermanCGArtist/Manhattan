package dev.loadchest;

import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Manhattan's chest helper (formerly the LoadChest addon): unload() and pickup() in the script, /loadchest by hand.
 *
 * Walks to a chest (saved, given by coordinates, or nearest), opens it and deposits items.
 * What stays in the inventory is controlled by:
 *   - keep rules   (/loadchest keep dirt 128  -> always keep 128 dirt, deposit the rest)
 *   - hotbar toggle (/loadchest hotbar off    -> never touch hotbar slots)
 *   - mined mode   (/loadchest baseline ... /loadchest mined -> only deposit what was gained since baseline)
 *
 * While Midtown is mining:
 *   - auto mode    (/loadchest auto on   -> inventory full: go deposit, then mining resumes)
 *   - pickup mode  (/loadchest pickup on -> collect the items that drop from blocks Midtown breaks)
 * Both run as temporary Midtown processes with a higher priority than #mine, so mining is paused, not cancelled.
 */
public class LoadChestMod implements ClientModInitializer {

    private enum State { IDLE, PATHING, OPENING, DEPOSITING }

    private record Action(int slot, int button, ContainerInput type) {}

    /** Persisted settings (config/loadchest.json). keep value -1 = keep ALL matching items. */
    private static class Config {
        boolean includeHotbar = false;
        boolean auto = false;
        boolean pickup = false;
        boolean pickupAll = false;   // false: only items from blocks Midtown broke; true: every item nearby
        boolean nearBase = true;     // also empty the inventory when passing the base (chests / bed), not only when full
        int baseRadius = 24;
        int pickupBatch = 40;        // start collecting once this many drops are lying around
        int pickupWait = 90;         // ...or once a drop has been lying around this many seconds (items despawn after 300)
        int pickupRadius = 32;       // how far from the player drops are looked for
        int[] chest = null;
        Map<String, Integer> keep = new LinkedHashMap<>();
    }

    /** The script's enable("eat", ...): this helper runs while the script runs, whatever its saved option says. */
    static boolean scriptOn(String feature, boolean saved) {
        return dev.midtown.api.RuntimeBus.isHelperOn(feature, saved);
    }

    static boolean addonOff(String feature) {
        return dev.midtown.api.RuntimeBus.isAddonOff(feature);
    }

    private static final int SEARCH_RADIUS = 48;
    private static final int PATH_TIMEOUT = 20 * 180;  // 3 min (auto trips can be long)
    private static final int OPEN_TIMEOUT = 20 * 5;    // 5 s
    private static final int PICKUP_TIMEOUT = 20 * 6;  // give up on one item after 6 s without getting closer
    private static final int PICKUP_ITEM_LIMIT = 20 * 30;   // and after 30 s on one item in all
    private static final int PICKUP_MIN_AGE = 20 * 3;  // ...that are at least 3 s old (the miner may pass them anyway)

    static LoadChestMod INSTANCE;

    // ------------------------------------------------------------------ for the script (dev.manhattan)

    /** Walks to the LoadChest chest (or the given one, or the nearest) and empties the inventory. False if it could not start. */
    public static boolean unloadNow(String filter, BlockPos at) {
        return INSTANCE != null && INSTANCE.state == State.IDLE && INSTANCE.start(filter == null ? "" : filter, at, false) == 1;
    }

    public static boolean unloading() {
        return INSTANCE != null && INSTANCE.state != State.IDLE;
    }

    public static void stopUnloading() {
        if (INSTANCE != null && INSTANCE.state != State.IDLE) INSTANCE.stop("Stopped.");
    }

    /** One sweep for every dropped item nearby (not only the ones Midtown broke). */
    public static void pickupNow() {
        if (INSTANCE != null) INSTANCE.pickupProcess.force();
    }

    public static boolean pickingUp() {
        return INSTANCE != null && INSTANCE.pickupProcess.forced;
    }

    public static Object config() {
        return cfg;
    }

    public static void saveSettings() {
        saveConfig();
    }

    public static java.util.Map<String, Integer> keepRules() {
        return cfg.keep;
    }

    /** Returns the currently configured deposit chest {@code [x, y, z]} or {@code null}. */
    public static int[] chestPos() {
        if (cfg == null || cfg.chest == null || cfg.chest.length < 3) return null;
        return new int[]{cfg.chest[0], cfg.chest[1], cfg.chest[2]};
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Config cfg = new Config();
    private static final Map<String, Integer> baseline = new HashMap<>();
    private static boolean baselineSet = false;

    private State state = State.IDLE;
    private BlockPos target;
    private String filter = "";
    private boolean minedOnly = false;
    private int timer = 0;
    private ArrayDeque<Action> queue = null;
    private boolean autoRun = false;   // current trip was started by auto mode
    private int autoCheck = 0;
    private final PickupProcess pickupProcess = new PickupProcess();

    // ------------------------------------------------------------------ init

    @Override
    public void onInitializeClient() {
        INSTANCE = this;
        loadConfig();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("loadchest")
                        .executes(ctx -> start("", null, false))

                        // ---- chest selection
                        .then(ClientCommands.literal("set")
                                .executes(ctx -> setLookedAt())
                                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(ctx -> {
                                            BlockPos p = posOf(ctx);
                                            cfg.chest = new int[]{p.getX(), p.getY(), p.getZ()};
                                            saveConfig();
                                            msg("Chest saved: " + p.toShortString());
                                            return 1;
                                        })))))
                        .then(ClientCommands.literal("clear").executes(ctx -> {
                            cfg.chest = null;
                            saveConfig();
                            msg("Saved chest cleared (using nearest chest).");
                            return 1;
                        }))
                        .then(ClientCommands.literal("nearest")
                                .executes(ctx -> start("", findNearestChest(Minecraft.getInstance()), false))
                                .then(ClientCommands.argument("filter", StringArgumentType.word())
                                        .executes(ctx -> start(StringArgumentType.getString(ctx, "filter"),
                                                findNearestChest(Minecraft.getInstance()), false))))
                        .then(ClientCommands.literal("at")
                                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(ctx -> start("", posOf(ctx), false))
                                        .then(ClientCommands.argument("filter", StringArgumentType.word())
                                                .executes(ctx -> start(StringArgumentType.getString(ctx, "filter"),
                                                        posOf(ctx), false)))))))

                        // ---- mined-only mode
                        .then(ClientCommands.literal("baseline").executes(ctx -> {
                            takeBaseline();
                            return 1;
                        }))
                        .then(ClientCommands.literal("mined")
                                .executes(ctx -> start("", null, true))
                                .then(ClientCommands.argument("filter", StringArgumentType.word())
                                        .executes(ctx -> start(StringArgumentType.getString(ctx, "filter"), null, true))))

                        // ---- hotbar toggle
                        .then(ClientCommands.literal("hotbar")
                                .then(ClientCommands.literal("on").executes(ctx -> {
                                    cfg.includeHotbar = true;
                                    saveConfig();
                                    msg("Hotbar will be deposited too.");
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(ctx -> {
                                    cfg.includeHotbar = false;
                                    saveConfig();
                                    msg("Hotbar is left alone.");
                                    return 1;
                                })))

                        // ---- auto empty / pickup while mining
                        .then(ClientCommands.literal("auto")
                                .then(ClientCommands.literal("on").executes(ctx -> {
                                    cfg.auto = true;
                                    saveConfig();
                                    msg("Auto-empty on: when the inventory is full during any Midtown task (#mine, #farm, #build, #sel ...), it deposits into the chest and the task continues.");
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(ctx -> {
                                    cfg.auto = false;
                                    waiting = false;
                                    saveConfig();
                                    msg("Auto-empty off.");
                                    return 1;
                                })))
                        .then(ClientCommands.literal("nearbase")
                                .then(ClientCommands.literal("on").executes(ctx -> {
                                    cfg.nearBase = true;
                                    saveConfig();
                                    msg("Near-base on: when Midtown passes within " + cfg.baseRadius + " blocks of the chests/bed and the inventory holds "
                                            + BASE_MIN_STACKS + "+ stacks of loot, it empties into the chest on the way.");
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(ctx -> {
                                    cfg.nearBase = false;
                                    saveConfig();
                                    msg("Near-base off: only a full inventory triggers a trip.");
                                    return 1;
                                }))
                                .then(ClientCommands.argument("radius", IntegerArgumentType.integer(4, 96)).executes(ctx -> {
                                    cfg.baseRadius = IntegerArgumentType.getInteger(ctx, "radius");
                                    saveConfig();
                                    msg("Base radius: " + cfg.baseRadius + " blocks.");
                                    return 1;
                                })))
                        .then(ClientCommands.literal("debug")
                                .then(ClientCommands.literal("on").executes(ctx -> {
                                    debugOn = true;
                                    msg("Debug on: pickup decisions are shown in chat.");
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(ctx -> {
                                    debugOn = false;
                                    msg("Debug off.");
                                    return 1;
                                })))
                        .then(ClientCommands.literal("pickup")
                                .then(ClientCommands.literal("on").executes(ctx -> setPickup(true, false)))
                                .then(ClientCommands.literal("mined").executes(ctx -> setPickup(true, false)))
                                .then(ClientCommands.literal("all").executes(ctx -> setPickup(true, true)))
                                .then(ClientCommands.literal("off").executes(ctx -> {
                                    cfg.pickup = false;
                                    saveConfig();
                                    msg("Pickup off.");
                                    return 1;
                                }))
                                .then(ClientCommands.literal("batch")
                                        .then(ClientCommands.argument("count", IntegerArgumentType.integer(1, 2000)).executes(ctx -> {
                                            cfg.pickupBatch = IntegerArgumentType.getInteger(ctx, "count");
                                            saveConfig();
                                            msg("Pickup starts once " + cfg.pickupBatch + " drops are lying around (or the time limit below runs out).");
                                            return 1;
                                        })))
                                .then(ClientCommands.literal("wait")
                                        .then(ClientCommands.argument("seconds", IntegerArgumentType.integer(5, 240)).executes(ctx -> {
                                            cfg.pickupWait = IntegerArgumentType.getInteger(ctx, "seconds");
                                            saveConfig();
                                            msg("Pickup starts at the latest when a drop has been lying " + cfg.pickupWait
                                                    + " s (items despawn after 300 s, so stay well below that).");
                                            return 1;
                                        })))
                                .then(ClientCommands.literal("radius")
                                        .then(ClientCommands.argument("blocks", IntegerArgumentType.integer(4, 64)).executes(ctx -> {
                                            cfg.pickupRadius = IntegerArgumentType.getInteger(ctx, "blocks");
                                            saveConfig();
                                            msg("Drops are looked for within " + cfg.pickupRadius + " blocks of you.");
                                            return 1;
                                        })))
                                .then(ClientCommands.literal("status").executes(ctx -> {
                                    msg("Pickup " + (!cfg.pickup ? "off" : cfg.pickupAll ? "all items" : "own mined items") + ": batch " + cfg.pickupBatch
                                            + " drops, time limit " + cfg.pickupWait + " s, radius " + cfg.pickupRadius + " blocks.");
                                    return 1;
                                })))

                        // ---- keep rules
                        .then(ClientCommands.literal("keep")
                                .then(ClientCommands.literal("list").executes(ctx -> {
                                    if (cfg.keep.isEmpty()) msg("No keep rules.");
                                    cfg.keep.forEach((k, v) -> msg("keep " + k + ": " + (v < 0 ? "all" : v)));
                                    msg("Hotbar: " + (cfg.includeHotbar ? "deposited" : "left alone")
                                            + ", auto-empty: " + (cfg.auto ? "on" : "off")
                                            + ", pickup: " + (!cfg.pickup ? "off" : cfg.pickupAll ? "all items" : "own mined items only"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("remove")
                                        .then(ClientCommands.argument("item", StringArgumentType.string())
                                                .executes(ctx -> {
                                                    String k = ruleKey(StringArgumentType.getString(ctx, "item"));
                                                    if (cfg.keep.remove(k) != null) {
                                                        saveConfig();
                                                        msg("Removed keep rule: " + k);
                                                    } else msg("No such rule: " + k);
                                                    return 1;
                                                })))
                                .then(ClientCommands.argument("item", StringArgumentType.string())
                                        .then(ClientCommands.argument("count", IntegerArgumentType.integer(-1))
                                                .executes(ctx -> {
                                                    String k = ruleKey(StringArgumentType.getString(ctx, "item"));
                                                    int n = IntegerArgumentType.getInteger(ctx, "count");
                                                    cfg.keep.put(k, n);
                                                    saveConfig();
                                                    msg("Keep " + (n < 0 ? "all" : n) + " x " + k);
                                                    return 1;
                                                }))))

                        .then(ClientCommands.literal("stop").executes(ctx -> {
                            stop("Stopped.");
                            return 1;
                        }))

                        // ---- /loadchest <filter>
                        .then(ClientCommands.argument("filter", StringArgumentType.word())
                                .executes(ctx -> start(StringArgumentType.getString(ctx, "filter"), null, false)))));

        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    // ------------------------------------------------------------------ config

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("loadchest.json");
    }

    private static void loadConfig() {
        try {
            Path p = configPath();
            if (Files.exists(p)) {
                try (Reader r = Files.newBufferedReader(p)) {
                    Config c = GSON.fromJson(r, Config.class);
                    if (c != null) cfg = c;
                }
            } else {
                // defaults: dirt as scaffolding, never deposit pickaxes or food
                cfg.keep.put("dirt", 128);
                cfg.keep.put("_pickaxe", -1);
                cfg.keep.put("@food", -1);
                saveConfig();
            }
            if (cfg.keep == null) cfg.keep = new LinkedHashMap<>();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void saveConfig() {
        try (Writer w = Files.newBufferedWriter(configPath())) {
            GSON.toJson(cfg, w);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // ------------------------------------------------------------------ commands

    /** /loadchest pickup on|mined|all: collect only items from blocks Midtown broke, or every item nearby. */
    private int setPickup(boolean on, boolean all) {
        cfg.pickup = on;
        cfg.pickupAll = all;
        saveConfig();
        if (all) {
            msg("Pickup: ALL items within " + cfg.pickupRadius + " blocks, including mob drops and items in item-transport lines.");
        } else {
            msg("Pickup: only items dropped by blocks Midtown breaks (within " + cfg.pickupRadius + " blocks); mob drops and other items are left alone.");
        }
        return 1;
    }

    /** Rule name as typed: `food` is a shortcut for `@food` (the @ can only be typed inside quotes: "@food"). */
    private static String ruleKey(String typed) {
        String k = typed.toLowerCase();
        return k.equals("food") ? "@food" : k;
    }

    private BlockPos posOf(CommandContext<?> ctx) {
        return new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
    }

    private int setLookedAt() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        if (mc.hitResult instanceof BlockHitResult hit
                && mc.level.getBlockState(hit.getBlockPos()).getBlock() instanceof ChestBlock) {
            BlockPos p = hit.getBlockPos();
            cfg.chest = new int[]{p.getX(), p.getY(), p.getZ()};
            saveConfig();
            msg("Chest saved: " + p.toShortString());
            return 1;
        }
        msg("Look at a chest first (or use /loadchest set <x> <y> <z>).");
        return 0;
    }

    private void takeBaseline() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        baseline.clear();
        for (int i = 0; i < 36; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (!st.isEmpty()) baseline.merge(idOf(st), st.getCount(), Integer::sum);
        }
        baselineSet = true;
        msg("Baseline saved. /loadchest mined will deposit only items gained after this point.");
    }

    private int start(String arg, BlockPos explicit, boolean mined) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;

        if (mined && !baselineSet) {
            msg("No baseline yet. Run /loadchest baseline before you start mining.");
            return 0;
        }
        filter = arg.toLowerCase();
        minedOnly = mined;

        BlockPos saved = cfg.chest == null ? null : new BlockPos(cfg.chest[0], cfg.chest[1], cfg.chest[2]);
        target = explicit != null ? explicit : (saved != null ? saved : findNearestChest(mc));
        if (target == null) {
            msg("No chest found within " + SEARCH_RADIUS + " blocks.");
            return 0;
        }
        // Far from the chest its chunk is not loaded and the block reads as air: that says nothing, so walk there first.
        if (mc.level.hasChunkAt(target) && !(mc.level.getBlockState(target).getBlock() instanceof ChestBlock)) {
            msg("No chest at " + target.toShortString() + " (not a chest).");
            target = null;
            return 0;
        }
        timer = 0;
        queue = null;
        state = State.PATHING;
        EngineSelector.current().goTo(GoalSpec.near(target, 2));
        msg("Going to chest at " + target.toShortString());
        return 1;
    }

    // ------------------------------------------------------------------ own drops
    //
    // Pickup must only collect items that dropped from blocks Midtown itself broke - not mob drops, not items another
    // player dropped, not items riding a water/ice transport line. So: remember where blocks vanished while Midtown
    // was breaking something, and claim item entities that appear right there.

    private record Mined(BlockPos pos, long tick) {}

    private final List<Mined> minedBlocks = new ArrayList<>();
    private final Set<Integer> ownedDrops = new HashSet<>();
    private long gameTick;
    private long lastMiningTick = -1000;



    private void trackOwnDrops(Minecraft mc, LocalPlayer p) {
        gameTick++;
        if (mc.options.keyAttack.isDown() || (mc.gameMode != null && mc.gameMode.isDestroying())) {
            lastMiningTick = gameTick;
        }
        if (gameTick % 200 == 0) ownedDrops.removeIf(id -> mc.level.getEntity(id) == null);
        minedBlocks.removeIf(m -> gameTick - m.tick() > 60);
        if (minedBlocks.isEmpty()) return;

        for (ItemEntity e : mc.level.getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(12))) {
            if (e.tickCount > 30 || ownedDrops.contains(e.getId())) continue;   // only brand-new items can be fresh drops
            for (Mined m : minedBlocks) {
                double dx = e.getX() - (m.pos().getX() + 0.5), dz = e.getZ() - (m.pos().getZ() + 0.5);
                double dy = e.getY() - (m.pos().getY() + 0.5);
                // spawns at the block, may already have fallen a few blocks if the block below was open
                if (dx * dx + dz * dz <= 1.7 && dy >= -4 && dy <= 1.5) {
                    ownedDrops.add(e.getId());
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------ state machine

    private void tick(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) { state = State.IDLE; return; }

        boolean handsOff = dev.manhattan.fleet.FleetClient.editorHandsOff();
        if (PauseWatch.isPaused() || handsOff) {   // #pause or Editor mode without a script: no chest trips, no pickups
            pickupProcess.releaseDirectWalk(mc);
            if (state != State.IDLE) {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                stop(handsOff ? "Editor mode - chest trip cancelled." : "Paused - chest trip cancelled.");
            }
            return;
        }
        trackOwnDrops(mc, p);

        if (state == State.IDLE) {
            dev.midtown.api.RuntimeBus.setLoadChestBusy(false);
            pickupProcess.tick(mc, p);
            // auto mode: check once a second whether the inventory filled up during #mine
            if (scriptOn("autoempty", cfg.auto) && ++autoCheck % 20 == 0 && midtownBusy() && inventoryFull(p) && !addonOff("autoempty")) {
                msg("Inventory full - emptying into the chest, mining continues afterwards.");
                if (start("", null, false) == 1) {
                    autoRun = true;
                } else {
                    cfg.auto = false;
                    saveConfig();
                    msg("Auto-empty turned off (no chest). Set one with /loadchest set, then /loadchest auto on.");
                }
            } else if (waiting) {
                // The chest was full: the task stays paused (other jobs like sleeping or restocking still run) and
                // the chest is looked at again every couple of minutes.
                if (!midtownBusy() || !scriptOn("autoempty", cfg.auto)) {
                    waiting = false;   // the task was cancelled or auto-empty switched off
                } else if (!inventoryFull(p)) {
                    waiting = false;
                    msg("The inventory has room again - carrying on.");
                } else if (++waitTicks >= RETRY_TICKS) {
                    waitTicks = 0;
                    if (start("", null, false) == 1) autoRun = true;
                }
            } else if (baseCooldown > 0) {
                baseCooldown--;
            } else if (scriptOn("autoempty", cfg.auto) && cfg.nearBase && cfg.chest != null && ++baseCheck % 20 == 0 && midtownBusy() && !addonOff("autoempty")
                    && atBase(p) && lootStacks(p) >= BASE_MIN_STACKS) {
                // already at the base: emptying now costs a few steps instead of a full trip later
                msg("Passing the base - emptying the inventory while I am here.");
                baseCooldown = BASE_COOLDOWN;
                if (start("", null, false) == 1) autoRun = true;
            }
            return;
        }

        pickupProcess.releaseDirectWalk(mc);
        dev.midtown.api.RuntimeBus.setLoadChestBusy(true);
        switch (state) {
            case PATHING -> {
                if (++timer > PATH_TIMEOUT) { stop("Pathing timed out."); return; }
                double dist = Math.sqrt(target.distSqr(p.blockPosition()));
                if (dist <= 3.5) {
                    EngineSelector.current().cancel();
                    timer = 0;
                    state = State.OPENING;
                } else if (!EngineSelector.current().isBusy()) {
                    GoalSpec goal = EngineSelector.current().status() == EngineStatus.DONE
                            ? GoalSpec.near(target, 1)
                            : GoalSpec.near(target, 2);
                    EngineSelector.current().goTo(goal);
                }
            }
            case OPENING -> {
                if (dev.manhattan.headless.HeadlessContainers.userBusy() && p.containerMenu == p.inventoryMenu) return;   // the user has a container open: wait
                if (timer == 4) {   // give the player a few ticks to stop moving
                    dev.manhattan.headless.HeadlessContainers.arm("Unloading into a chest");

                    BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(target), Direction.UP, target, false);
                    mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
                }
                if (p.containerMenu != p.inventoryMenu) {
                    timer = 0;
                    queue = null;
                    state = State.DEPOSITING;
                } else if (++timer > OPEN_TIMEOUT) {
                    stop("Could not open the chest.");
                }
            }
            case DEPOSITING -> {
                AbstractContainerMenu h = p.containerMenu;
                if (h == p.inventoryMenu) { stop("Chest closed."); return; }
                if (queue == null) {
                    queue = buildPlan(p, h);
                    if (queue.isEmpty()) {
                        finishDeposit(p, "Nothing to deposit (keep rules / filter / baseline).");
                        return;
                    }
                }
                if (++timer % 2 != 0) return;   // one click every 2 ticks (anti-kick friendly)
                Action a = queue.poll();
                if (a == null) {
                    finishDeposit(p, "Done loading chest.");
                    return;
                }
                mc.gameMode.handleContainerInput(h.containerId, a.slot(), a.button(), a.type(), p);
            }
            default -> {}
        }
    }

    // ------------------------------------------------------------------ deposit planning

    private static String idOf(ItemStack st) {
        return BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }

    private static String pathOf(ItemStack st) {
        return BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
    }

    /** Amount of this item to keep: -1 = all, Integer.MAX_VALUE = no rule (keep none). */
    private static int keepFor(ItemStack st) {
        String path = pathOf(st);
        for (Map.Entry<String, Integer> e : cfg.keep.entrySet()) {
            String k = e.getKey();
            boolean match = k.equals("@food") ? st.has(DataComponents.FOOD) : path.contains(k);
            if (match) return e.getValue();
        }
        // Anything SurvivalKit restocks (/survival want ...) stays too, or the two addons would fight each other.
        for (String k : skWanted) if (path.contains(k)) return -1;
        // Tools are working equipment, never mined loot: keep them... unless they are worn out. Those would only pile
        // up and fill the inventory (SurvivalKit hands in the ones it restocks itself).
        for (String t : TOOLS) {
            if (path.endsWith(t)) return st.isDamageableItem() && wornOut(st) ? 0 : -1;
        }
        return 0;   // no rule -> keep nothing
    }

    private static boolean wornOut(ItemStack st) {
        if (!st.isDamageableItem()) return false;
        return st.getMaxDamage() > 1 && (st.getMaxDamage() - st.getDamageValue() <= 5 || st.getDamageValue() > st.getMaxDamage() * 0.8);
    }

    private static final String[] TOOLS = {"_pickaxe", "_axe", "_shovel", "_hoe", "_sword", "shears", "bucket",
            "fishing_rod", "flint_and_steel", "trident", "bow", "crossbow", "shield", "elytra"};

    /** Item names from SurvivalKit's restock list; re-read for every deposit so edits apply at once. */
    private static List<String> skWanted = new ArrayList<>();

    private static void loadSkWanted() {
        List<String> out = new ArrayList<>();
        try {
            Path p = FabricLoader.getInstance().getConfigDir().resolve("survivalkit.json");
            if (Files.exists(p)) {
                try (Reader r = Files.newBufferedReader(p)) {
                    com.google.gson.JsonObject o = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                    if (o.has("want") && o.get("want").isJsonObject()) {
                        for (String k : o.getAsJsonObject("want").keySet()) {
                            if (k.startsWith("@")) continue;
                            String item = k.split(" ")[0];   // a rule may carry enchantments after the item
                            out.add(item.substring(item.indexOf(':') + 1));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        skWanted = out;
    }

    private ArrayDeque<Action> buildPlan(LocalPlayer p, AbstractContainerMenu h) {
        ArrayDeque<Action> plan = new ArrayDeque<>();
        loadSkWanted();

        // player slots by inventory index (0-8 hotbar, 9-35 main), and chest slots
        Slot[] mine = new Slot[36];
        java.util.List<Slot> chest = new java.util.ArrayList<>();
        for (Slot s : h.slots) {
            if (s.container == p.getInventory()) {
                if (s.getContainerSlot() >= 0 && s.getContainerSlot() < 36) mine[s.getContainerSlot()] = s;
            } else {
                chest.add(s);
            }
        }

        chestFull = chest.stream().noneMatch(s -> s.getItem().isEmpty());

        // total per item over the WHOLE inventory (hotbar counts towards keep limits)
        Map<String, Integer> total = new HashMap<>();
        for (Slot s : mine) {
            if (s != null && !s.getItem().isEmpty()) total.merge(idOf(s.getItem()), s.getItem().getCount(), Integer::sum);
        }

        // quota = how many of each item should leave the inventory
        Map<String, Integer> quota = new HashMap<>();
        for (Slot s : mine) {
            if (s == null || s.getItem().isEmpty()) continue;
            ItemStack st = s.getItem();
            String id = idOf(st);
            if (quota.containsKey(id)) continue;
            int keep = keepFor(st);
            int q = keep < 0 ? 0 : Math.max(0, total.get(id) - keep);
            if (minedOnly) q = Math.min(q, Math.max(0, total.get(id) - baseline.getOrDefault(id, 0)));
            if (!filter.isEmpty() && !pathOf(st).contains(filter)) q = 0;
            quota.put(id, q);
        }

        // order: main inventory first, hotbar last (and only if enabled)
        int[] order = new int[cfg.includeHotbar ? 36 : 27];
        for (int i = 0; i < 27; i++) order[i] = 9 + i;
        if (cfg.includeHotbar) for (int i = 0; i < 9; i++) order[27 + i] = i;

        Set<Integer> usedEmpty = new HashSet<>();
        for (int idx : order) {
            Slot s = mine[idx];
            if (s == null || s.getItem().isEmpty()) continue;
            ItemStack st = s.getItem();
            String id = idOf(st);
            int q = quota.getOrDefault(id, 0);
            if (q <= 0) continue;
            int c = st.getCount();

            if (q >= c) {                        // whole stack leaves
                plan.add(new Action(s.index, 0, ContainerInput.QUICK_MOVE));
                quota.put(id, q - c);
            } else {                             // split: keep (c - q) here, deposit q
                Slot dest = findChestTarget(chest, st, q, usedEmpty);
                if (dest == null) continue;      // chest has no room for this item
                plan.add(new Action(s.index, 0, ContainerInput.PICKUP));          // pick up all
                for (int i = 0; i < c - q; i++) plan.add(new Action(s.index, 1, ContainerInput.PICKUP)); // put 1 back each
                plan.add(new Action(dest.index, 0, ContainerInput.PICKUP));       // drop remainder in chest
                quota.put(id, 0);
            }
        }
        return plan;
    }

    private Slot findChestTarget(java.util.List<Slot> chest, ItemStack st, int amount, Set<Integer> usedEmpty) {
        for (Slot s : chest) {   // prefer a matching stack with room
            ItemStack o = s.getItem();
            if (!o.isEmpty() && ItemStack.isSameItemSameComponents(o, st)
                    && o.getMaxStackSize() - o.getCount() >= amount) return s;
        }
        for (Slot s : chest) {   // otherwise an empty slot
            if (s.getItem().isEmpty() && !usedEmpty.contains(s.index)) {
                usedEmpty.add(s.index);
                return s;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ helpers

    private BlockPos findNearestChest(Minecraft mc) {
        BlockPos origin = mc.player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.withinManhattan(origin, SEARCH_RADIUS)) {
            Block b = mc.level.getBlockState(pos).getBlock();
            if (!(b instanceof ChestBlock)) continue;
            if (!(mc.level.getBlockEntity(pos) instanceof ChestBlockEntity)) continue;
            double d = pos.distSqr(origin);
            if (d < bestDist) { bestDist = d; best = pos.immutable(); }
        }
        return best;
    }



    /** Ends the chest trip; DepositProcess goes inactive and Midtown hands control back (e.g. to #mine). */
    private void stop(String text) {
        state = State.IDLE;
        triedChests.clear();
        queue = null;
        autoRun = false;
        EngineSelector.current().cancel();
        msg(text);
    }

    private static boolean isContainer(Block b) {
        return b instanceof ChestBlock || b instanceof net.minecraft.world.level.block.BarrelBlock;
    }

    /** The nearest chest/barrel (within 10 blocks of the saved one) that this trip has not used yet. */
    private BlockPos findOverflowChest(Minecraft mc) {
        if (cfg.chest == null) return null;
        BlockPos home = new BlockPos(cfg.chest[0], cfg.chest[1], cfg.chest[2]);
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(home.offset(-10, -4, -10), home.offset(10, 4, 10))) {
            if (!isContainer(mc.level.getBlockState(pos).getBlock())) continue;
            boolean used = false;   // the other half of a double chest counts as used too
            for (BlockPos t : triedChests) {
                if (t.distSqr(pos) <= 1) { used = true; break; }
            }
            if (used) continue;
            double d = pos.distSqr(home);
            if (d < bestD) { bestD = d; best = pos.immutable(); }
        }
        return best;
    }

    private void finishDeposit(LocalPlayer p, String text) {
        p.closeContainer();
        // The chest had no room left for loot that is still in the inventory: carry on with the next chest nearby.
        if (chestFull && lootStacks(p) > 0 && target != null) {
            triedChests.add(target);
            BlockPos next = findOverflowChest(Minecraft.getInstance());
            if (next != null) {
                msg("That chest is full - continuing with the one at " + next.toShortString() + ".");
                target = next;
                triedChests.add(next);
                queue = null;
                timer = 0;
                state = State.PATHING;
                return;
            }
            msg("PROBLEM: the deposit chest is full and there is no other chest or barrel within 10 blocks of it. "
                    + "Empty it or put another chest next to it.");
        }
        triedChests.clear();
        boolean wasAuto = autoRun;
        stop(text);
        if (wasAuto && inventoryFull(p)) {   // would loop chest <-> mine forever
            if (!waiting) {
                msg("PROBLEM: The inventory is still full (the chest is full, or everything left is protected by keep rules). "
                        + "The task waits and I look at the chest again every 2 minutes; sleeping, restocking and fighting still happen. "
                        + "Empty the chest to get going sooner.");
            }
            waiting = true;
            waitTicks = 0;
        }
    }

    private static final int BASE_MIN_STACKS = 8;              // loot stacks that make a visit worthwhile
    private static final int BASE_COOLDOWN = 20 * 60 * 3;      // at most one opportunistic visit per 3 minutes
    private int baseCheck, baseCooldown;
    private boolean chestFull, waiting;
    private int waitTicks;
    private final Set<BlockPos> triedChests = new HashSet<>();
    private static final int RETRY_TICKS = 20 * 120;   // look at a full chest again every 2 minutes
    private List<BlockPos> skSites = new ArrayList<>();
    private int skSitesAge = 1000;

    /** True within baseRadius of the deposit chest or of SurvivalKit's supply chest, return chest or bed. */
    private boolean atBase(LocalPlayer p) {
        if (++skSitesAge > 100) {   // re-read every ~5 s of checking
            skSitesAge = 0;
            List<BlockPos> out = new ArrayList<>();
            try {
                Path path = FabricLoader.getInstance().getConfigDir().resolve("survivalkit.json");
                if (Files.exists(path)) {
                    try (Reader r = Files.newBufferedReader(path)) {
                        com.google.gson.JsonObject o = com.google.gson.JsonParser.parseReader(r).getAsJsonObject();
                        for (String key : new String[]{"supply", "returnChest", "bed"}) {
                            if (o.has(key) && o.get(key).isJsonArray() && o.getAsJsonArray(key).size() >= 3) {
                                var a = o.getAsJsonArray(key);
                                out.add(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()));
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            skSites = out;
        }
        long r2 = (long) cfg.baseRadius * cfg.baseRadius;
        BlockPos me = p.blockPosition();
        if (new BlockPos(cfg.chest[0], cfg.chest[1], cfg.chest[2]).distSqr(me) <= r2) return true;
        for (BlockPos s : skSites) if (s.distSqr(me) <= r2) return true;
        return false;
    }

    /** Stacks in the main inventory that no keep rule protects, i.e. what a deposit would actually move. */
    private static int lootStacks(LocalPlayer p) {
        loadSkWanted();
        int n = 0;
        for (int i = 9; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (!st.isEmpty() && keepFor(st) == 0) n++;
        }
        return n;
    }

    private static boolean inventoryFull(LocalPlayer p) {
        for (int i = 0; i < 36; i++) {
            if (p.getInventory().getItem(i).isEmpty()) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ helper processes

    /** True while any engine task other than LoadChest runs. */
    private boolean midtownBusy() {
        return dev.midtown.api.EngineSelector.current().isBusy();
    }

    /** True when combat, eating, clearing, scaffolding, recovery, UI, or another engine task owns control. */
    static boolean anyHigherPriorityTaskBusy() {
        Minecraft mc = Minecraft.getInstance();
        boolean engineBusy = EngineSelector.current().isBusy();
        boolean pickupOwnsEngine = INSTANCE != null && INSTANCE.pickupProcess.owningPath;
        return (engineBusy && !pickupOwnsEngine)
                || dev.survivalkit.Api.fighting()
                || dev.survivalkit.Api.eating()
                || dev.survivalkit.Api.busy()
                || dev.buildtools.Api.busy()
                || dev.manhattan.ClearProcess.isClearWorking()
                || dev.midtown.api.RuntimeBus.currentStep() != null
                || dev.midtown.api.RuntimeBus.isRecovering()
                || (mc != null && mc.gui.screen() != null);
    }

    /** Whether the main inventory (hotbar included) has room for this stack, counting partial stacks. */
    private static boolean canHold(LocalPlayer p, ItemStack st) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty() || (ItemStack.isSameItemSameComponents(s, st) && s.getCount() < s.getMaxStackSize())) return true;
        }
        return false;
    }

    private class PickupProcess {
        private ItemEntity targetItem;
        private BlockPos lastGoalPos;
        private int pathTicks;    // ticks on this item since it last got closer
        private int itemTicks;    // ticks on this item in all
        private double itemBest = Double.MAX_VALUE;   // closest distance to it so far
        private int directTicks;      // ticks walking straight at it without getting closer
        private double directBest = Double.MAX_VALUE;
        private boolean noDirect;     // walking straight at it got stuck (a block between): path to it instead
        private int touchTimer;   // ticks spent within reach without the item being picked up
        private final Set<Integer> ignored = new HashSet<>();   // items we gave up on
        private boolean collecting;   // a batch run is in progress
        private boolean wasBusy;      // higher-priority task was busy last time we looked
        private int idleTicksAfterBusy;
        private boolean owningPath;   // PickupProcess started the active EngineSelector path
        private boolean walkingDirect;
        private boolean triedExact;
        private boolean triedNear;
        private int scanTick;
        private int oldCount;         // drops on the ground for at least PICKUP_MIN_AGE (set by findDrop)
        private boolean staleFound;   // a drop has been lying around for at least cfg.pickupWait seconds
        volatile boolean forced;      // the script asked for a sweep: every item nearby, pickup on or not
        private int forcedTicks;
        private final Set<BlockPos> pathCells = new HashSet<>();
        private int emptySince;

        void force() {
            forced = true;
            forcedTicks = 0;
            ignored.clear();
            emptySince = -1;
            collecting = true;
            targetItem = null;
            pathTicks = 0;
            itemTicks = 0;
            itemBest = Double.MAX_VALUE;
            directTicks = 0;
            directBest = Double.MAX_VALUE;
            noDirect = false;
            touchTimer = 0;
            triedExact = false;
            triedNear = false;
            lastGoalPos = null;
        }

        void releaseDirectWalk(Minecraft mc) {
            if (!walkingDirect) return;
            if (mc != null && mc.options != null) mc.options.keyUp.setDown(false);
            walkingDirect = false;
        }

        private void resetTarget() {
            targetItem = null;
            pathTicks = 0;
            itemTicks = 0;
            itemBest = Double.MAX_VALUE;
            directTicks = 0;
            directBest = Double.MAX_VALUE;
            noDirect = false;
            touchTimer = 0;
            triedExact = false;
            triedNear = false;
            lastGoalPos = null;
            owningPath = false;
        }

        boolean isActive() {
            Minecraft mc = Minecraft.getInstance();
            if (forced && (++forcedTicks > 20 * 120 || mc.player == null)) forced = false;   // never longer than 2 min
            if ((!scriptOn("pickup", cfg.pickup) && !forced) || (addonOff("pickup") && !forced) || state != State.IDLE || mc.player == null || mc.level == null) {
                resetTarget();
                collecting = false;
                wasBusy = false;
                idleTicksAfterBusy = 0;
                releaseDirectWalk(mc);
                return false;
            }
            if (!forced && anyHigherPriorityTaskBusy()) {
                wasBusy = true;
                idleTicksAfterBusy = 0;
                collecting = false;
                resetTarget();
                releaseDirectWalk(mc);
                return false;
            }
            if (!forced) {
                if (wasBusy) {
                    if (++idleTicksAfterBusy < 5) {
                        if (!collecting) {
                            resetTarget();
                            releaseDirectWalk(mc);
                            return false;
                        }
                    } else {   // the task settled after ending: one final sweep for whatever is left on the ground
                        wasBusy = false;
                        idleTicksAfterBusy = 0;
                        collecting = true;
                        debug("task finished - final sweep");
                    }
                } else if (!collecting) {
                    resetTarget();
                    releaseDirectWalk(mc);
                    return false;
                }
            }
            if (targetItem == null || !targetItem.isAlive()) {
                // Chasing each drop right after every broken block would interrupt the builder/miner constantly.
                // So wait until a batch has piled up, then collect everything in one go.
                if (!collecting && ++scanTick % 10 != 0) return false;
                targetItem = findDrop(mc, collecting);
                if (!collecting) {
                    if (targetItem != null && (oldCount >= cfg.pickupBatch || staleFound)) {
                        collecting = true;
                        debug("collecting " + oldCount + " drops");
                    } else {
                        targetItem = null;
                    }
                } else if (targetItem == null) {
                    if (forced) {
                        // The server can acknowledge a break before its item
                        // entity reaches the client. Require a quiet interval.
                        if (emptySince < 0) emptySince = mc.player.tickCount;
                        if (mc.player.tickCount - emptySince < 10) return false;
                    }
                    collecting = false;
                    forced = false;
                    owningPath = false;
                    releaseDirectWalk(mc);
                    debug("all drops collected");
                }
                pathTicks = 0;
            itemTicks = 0;
            itemBest = Double.MAX_VALUE;
            directTicks = 0;
            directBest = Double.MAX_VALUE;
            noDirect = false;
                touchTimer = 0;
                triedExact = false;
                triedNear = false;
                lastGoalPos = null;
                if (targetItem != null) {
                    pathCells.clear();
                    emptySince = -1;
                    debug("target " + targetItem.getItem().getHoverName().getString() + " x" + targetItem.getItem().getCount()
                            + " at " + String.format("%.1f %.1f %.1f", targetItem.getX(), targetItem.getY(), targetItem.getZ())
                            + ", " + String.format("%.1f", Math.sqrt(targetItem.distanceToSqr(mc.player))) + " blocks away");
                }
            }
            return targetItem != null;
        }

        void tick(Minecraft mc, LocalPlayer p) {
            if (!forced && anyHigherPriorityTaskBusy()) {
                wasBusy = true;
                idleTicksAfterBusy = 0;
                collecting = false;
                resetTarget();
                releaseDirectWalk(mc);
                return;
            }
            if (!isActive() || targetItem == null) {
                releaseDirectWalk(mc);
                return;
            }

            if (p.getBoundingBox().inflate(1.0, 0.5, 1.0).intersects(targetItem.getBoundingBox())) {
                if (++touchTimer > 50) giveUp(mc, "in reach but not picked up (pickup delay / no room)");
                // The client can finish both path goals before the pickup
                // acknowledgement arrives. Stay in contact until it does.
                releaseDirectWalk(mc);
                if (owningPath) EngineSelector.current().cancel();
                owningPath = false;
                return;
            } else {
                touchTimer = 0;
            }
            // A drop down in a mined tunnel can need a climb and some digging: only give up after 6 s without getting
            // closer, or after 30 s on one item in all.
            if (targetItem != null) {
                double dist = Math.sqrt(targetItem.distanceToSqr(p));
                if (dist < itemBest - 0.5) { itemBest = dist; pathTicks = 0; }
                // A path down from a ledge can initially lead away from the
                // drop. Only a new cell counts, so oscillation still stalls.
                if (owningPath && EngineSelector.current().isBusy() && pathCells.add(p.blockPosition())) pathTicks = 0;
                if (++pathTicks > PICKUP_TIMEOUT || ++itemTicks > PICKUP_ITEM_LIMIT) giveUp(mc, "took too long to reach");
            }
            if (targetItem == null) {
                releaseDirectWalk(mc);
                owningPath = false;
                EngineSelector.current().cancel();
                return;
            }
            double dx = targetItem.getX() - p.getX();
            double dz = targetItem.getZ() - p.getZ();
            double horizDist = Math.hypot(dx, dz);
            double dy = Math.abs(targetItem.getY() - p.getY());
            // Walk straight at it only once our own path has ended: a drop down in a mined cell needs the path to
            // dig the step down first, and walking at it from the ledge above gets nowhere.
            if (horizDist <= 2.2 && dy <= 1.2 && !noDirect && !(owningPath && EngineSelector.current().isBusy())) {
                if (owningPath || EngineSelector.current().isBusy()) {
                    EngineSelector.current().cancel();
                    owningPath = false;
                }
                if (horizDist < directBest - 0.2) { directBest = horizDist; directTicks = 0; }
                else if (++directTicks > 20) {   // 1 s without getting closer: something is in the way
                    noDirect = true;
                    triedExact = false;
                    triedNear = false;
                    releaseDirectWalk(mc);
                    debug("walking straight at it got stuck, finding a path");
                    return;
                }
                float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
                float err = Mth.wrapDegrees(yaw - p.getYRot());
                p.setYRot(p.getYRot() + Mth.clamp(err, -45f, 45f));
                boolean aligned = Math.abs(err) < 35.0 || horizDist >= 1.5;
                mc.options.keyUp.setDown(aligned);
                walkingDirect = true;
                return;
            }
            releaseDirectWalk(mc);
            if (!EngineSelector.current().isBusy()) {
                owningPath = false;
                EngineStatus st = EngineSelector.current().status();
                if (!triedExact) {
                    triedExact = true;
                    lastGoalPos = itemCell(mc, targetItem);
                    EngineSelector.current().goTo(GoalSpec.exact(lastGoalPos));
                    owningPath = true;
                } else if (!triedNear && (st == EngineStatus.FAILED || st == EngineStatus.DONE)) {
                    triedNear = true;
                    lastGoalPos = itemCell(mc, targetItem);
                    EngineSelector.current().goTo(GoalSpec.near(lastGoalPos, 1));
                    owningPath = true;
                } else if (triedNear && st == EngineStatus.FAILED) {
                    giveUp(mc, "path failed to item");
                } else if (triedNear && st == EngineStatus.DONE) {
                    if (lastGoalPos == null || itemCell(mc, targetItem).distSqr(lastGoalPos) > 4) {
                        triedExact = true;
                        triedNear = false;
                        lastGoalPos = itemCell(mc, targetItem);
                        EngineSelector.current().goTo(GoalSpec.exact(lastGoalPos));
                        owningPath = true;
                    } else {
                        giveUp(mc, "unreachable item");
                    }
                }
            }
        }

        /** The cell the item lies in: an item on the edge of a hole can poke over into the open cell beside it, and
         *  blockPosition() then names a cell nothing can stand in. Prefers an open cell with a floor under it. */
        private BlockPos itemCell(Minecraft mc, ItemEntity e) {
            BlockPos own = e.blockPosition();
            if (mc.level == null) return own;
            int y = Mth.floor(e.getY() + 0.01);
            net.minecraft.world.phys.AABB bb = e.getBoundingBox();
            for (double x : new double[] {e.getX(), bb.minX + 0.01, bb.maxX - 0.01}) {
                for (double z : new double[] {e.getZ(), bb.minZ + 0.01, bb.maxZ - 0.01}) {
                    BlockPos c = new BlockPos(Mth.floor(x), y, Mth.floor(z));
                    if (!mc.level.getBlockState(c).getCollisionShape(mc.level, c).isEmpty()) continue;
                    if (!mc.level.getBlockState(c.below()).getCollisionShape(mc.level, c.below()).isEmpty()) return c;
                }
            }
            return own;
        }

        private void giveUp(Minecraft mc, String why) {
            if (forced && targetItem != null)
                System.out.println("[pickup] " + why + " at " + targetItem.blockPosition().toShortString()
                        + " from " + mc.player.blockPosition().toShortString());
            debug("skipping item: " + why);
            if (targetItem != null) ignored.add(targetItem.getId());
            resetTarget();
            releaseDirectWalk(mc);
            EngineSelector.current().cancel();
        }

        /** Nearest reachable drop; while not collecting only drops older than PICKUP_MIN_AGE count. */
        private ItemEntity findDrop(Minecraft mc, boolean includeFresh) {
            if (ignored.size() > 1000) ignored.clear();
            ItemEntity best = null;
            double bestDist = Double.MAX_VALUE;
            oldCount = 0;
            staleFound = false;
            for (ItemEntity e : mc.level.getEntitiesOfClass(ItemEntity.class,
                    mc.player.getBoundingBox().inflate(cfg.pickupRadius, cfg.pickupRadius / 2.0, cfg.pickupRadius))) {
                if (!cfg.pickupAll && !forced && !ownedDrops.contains(e.getId())) continue;   // not from a block broke: leave it alone
                if (!e.isAlive() || ignored.contains(e.getId()) || !canHold(mc.player, e.getItem())) continue;
                boolean old = e.tickCount >= PICKUP_MIN_AGE;
                if (old) {
                    oldCount++;
                    if (e.tickCount >= cfg.pickupWait * 20) staleFound = true;
                }
                if (!old && !includeFresh) continue;
                double d = e.distanceToSqr(mc.player);
                if (d < bestDist) { bestDist = d; best = e; }
            }
            return best;
        }
    }

    private static boolean debugOn = false;

    private static void debug(String s) {
        if (debugOn) msg("[debug] " + s);
    }

    private static void msg(String s) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.sendSystemMessage(Component.literal("[LoadChest] " + s));
    }
}

package dev.manhattan;

import dev.manhattan.headless.HeadlessContainers;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Crafts storage blocks and takes them apart, with clicks and no screen: one block into nine items in the player's own
 * 2x2 grid (iron block -> 9 iron ingots), nine items into one block on a crafting table (9 emeralds -> 1 emerald
 * block). The table is walked to and opened hidden ({@link HeadlessContainers}). Recipes come from a small built-in
 * table, not the recipe book: the client does not know the server's recipes, and the book only has unlocked ones.
 * <p>
 * The grid is filled with exact right-clicks (one item per click, at most {@link #CLICKS_PER_TICK} clicks a tick), the
 * result is shift-clicked once (the server crafts as many as the grid allows) and whatever is left in the grid goes
 * back to the inventory. Clicks can get lost on busy servers: when no result shows up, the grid is checked against
 * what the server says lies in it and short slots are topped up before the round is given up.
 */
final class CraftProcess {
    /** A storage block and the item it is made of (9 of them). */
    record Pair(Item block, Item item) {}

    private static Map<Item, Pair> pairs;

    static void trace(String msg) {
        System.out.println("[Craft] " + msg);
    }   // built on first use: the item registry is not there at class load in tests

    /** Storage block and item, looked up by either of them. */
    static Map<Item, Pair> pairs() {
        if (pairs == null) {
            Map<Item, Pair> m = new LinkedHashMap<>();
            add(m, Items.IRON_BLOCK, Items.IRON_INGOT);
            add(m, Items.GOLD_BLOCK, Items.GOLD_INGOT);
            add(m, Items.EMERALD_BLOCK, Items.EMERALD);
            add(m, Items.DIAMOND_BLOCK, Items.DIAMOND);
            add(m, Items.REDSTONE_BLOCK, Items.REDSTONE);
            add(m, Items.LAPIS_BLOCK, Items.LAPIS_LAZULI);
            add(m, Items.COAL_BLOCK, Items.COAL);
            add(m, Items.NETHERITE_BLOCK, Items.NETHERITE_INGOT);
            pairs = m;
        }
        return pairs;
    }

    private static void add(Map<Item, Pair> m, Item block, Item item) {
        Pair p = new Pair(block, item);
        m.put(block, p);
        m.put(item, p);
    }

    /** What making {@code output} takes: true = packing (9 items -> 1 block, needs a table). Null if not craftable. */
    static Boolean packs(Item output) {
        Pair p = pairs().get(output);
        if (p == null) return null;
        return p.block() == output;
    }

    private enum State { IDLE, PATHING, OPENING, FILL, WAIT_RESULT, TAKE, CLEANUP }

    private static final int PATH_TIMEOUT = 20 * 120;
    private static final int OPEN_TIMEOUT = 20 * 5;
    private static final int RESULT_TIMEOUT = 20 * 5;
    private static final int RETRIES = 2;   // a round without a result is taken back and tried again this often
    private static final int CLICKS_PER_TICK = 12;   // a burst of ~200 clicks in a few ticks lost whole grid slots
    private static final int VERIFY_TICKS = 10;      // no result after this long: compare the grid with the plan
    private static final int TOP_UPS = 3;            // short grid slots are refilled this often per round
    private static final int TAKE_MIN = 4;           // ticks after the shift-click before the result is counted ...
    private static final int TAKE_STABLE = 10;       // ... then until the server answered or the count held this long
    private static final int TAKE_MAX = 100;         // ... but never longer than this (laggy servers)
    private static final int USER_CARRY_MAX = 200;   // the user may hold an item in their open inventory this long

    private State state = State.IDLE;
    private Item output, input;
    private boolean pack;          // 9 inputs -> 1 output (3x3 on a table) / 1 input -> 9 outputs (any grid)
    private int wanted;            // outputs still wanted, -1 = as many as possible
    private BlockPos table;        // null = the 2x2 grid of the inventory
    private int timer, fillSlot, perSlot, rounds, retries, topUps;
    private int takeState, lastOut, stableTicks, carriedTicks;
    private boolean retryAfterCleanup;
    private int produced;
    private int outputBefore;
    private String failure;
    private boolean pathing;
    private Boolean breakBefore;   // allowBreak before the walk to the table (restored when done)

    boolean working() {
        return state != State.IDLE;
    }

    String failure() {
        return failure;
    }

    int produced() {
        return produced;
    }

    /**
     * Starts crafting {@code count} of {@code out} (-1 = as many as the inventory allows). {@code tablePos} is needed
     * for packing. Returns an error text or null.
     */
    String begin(Item out, int count, BlockPos tablePos) {
        if (state != State.IDLE) return "The crafting helper is busy.";
        Boolean p = packs(out);
        if (p == null) return "craft() only knows storage blocks and their items (iron_block <-> iron_ingot, emerald_block <-> emerald ...), not '" + ChestOp.name(out) + "'.";
        if (p && tablePos == null) return "Making " + ChestOp.name(out) + " needs a crafting table: craft(\"" + ChestOp.name(out) + "\", n, pos(...)).";
        Pair pair = pairs().get(out);
        output = out;
        input = p ? pair.item() : pair.block();
        pack = p;
        wanted = count;
        table = tablePos;
        failure = null;
        produced = 0;
        rounds = 0;
        retries = 0;
        fillSlot = 0;
        topUps = 0;
        carriedTicks = 0;
        retryAfterCleanup = false;
        timer = 0;
        LocalPlayer pl = Minecraft.getInstance().player;
        if (pl == null) return "Not in a world.";
        if (countOf(pl, input) < (pack ? 9 : 1)) {
            return null;   // nothing to craft: done at once (produced 0)
        }
        state = table != null ? State.PATHING : State.FILL;
        if (table == null) HeadlessContainers.setInventoryBusy(true);   // the user's inventory clicks wait while the 2x2 grid is ours
        if (table != null) breakBefore = dev.buildtools.Api.setOwnBreak(false);   // never break anything on the way
        return null;
    }

    void cancel() {
        if (state == State.IDLE) return;
        finish(null);
    }

    void tick() {
        if (state == State.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gameMode == null || mc.level == null) { finish("Left the world."); return; }
        try {
            step(mc, mc.player);
        } catch (Throwable t) {
            t.printStackTrace();
            finish("Crafting hit an error (" + t + "). Details are in the game log.");
        }
    }

    private void step(Minecraft mc, LocalPlayer p) {
        switch (state) {
            case PATHING -> {
                if (!pathing) {
                    EngineSelector.current().goTo(GoalSpec.near(table, 3));
                    pathing = true;
                }
                EngineStatus st = EngineSelector.current().status();
                if (p.blockPosition().distSqr(table) <= 9 || st == EngineStatus.DONE) {
                    EngineSelector.current().cancel();
                    pathing = false;
                    state = State.OPENING;
                    timer = 0;
                    return;
                }
                if (st == EngineStatus.FAILED) { finish("Could not find a path to the crafting table at " + table.toShortString() + "."); return; }
                if (st == EngineStatus.IDLE) EngineSelector.current().goTo(GoalSpec.near(table, 3));
                if (++timer > PATH_TIMEOUT) finish("Could not reach the crafting table at " + table.toShortString() + " in time.");
            }
            case OPENING -> {
                if (!(mc.level.getBlockState(table).getBlock() instanceof CraftingTableBlock)) {
                    finish("There is no crafting table at " + table.toShortString() + ".");
                    return;
                }
                if (p.containerMenu instanceof CraftingMenu) {
                    state = State.FILL;
                    timer = 0;
                    return;
                }
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();   // something else is open: not ours
                if (HeadlessContainers.userBusy()) return;
                if (timer == 4 || timer == 30 || timer == 60) {
                    Util.readyToOpen(p);
                    HeadlessContainers.arm("Crafting " + ChestOp.name(output));
                    mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(table), Direction.UP, table, false));
                }
                if (++timer > OPEN_TIMEOUT) finish("Could not open the crafting table at " + table.toShortString() + ".");
            }
            case FILL -> {
                AbstractContainerMenu m = menu(p);
                if (m == null) { reopenOrFail(p); return; }
                if (!m.getCarried().isEmpty()) {
                    boolean userMoving = table == null && Minecraft.getInstance().gui != null
                            && Minecraft.getInstance().gui.screen() instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen;
                    if (userMoving && ++carriedTicks < USER_CARRY_MAX) return;   // the user is moving an item: after that
                    if (!userMoving || carriedTicks >= USER_CARRY_MAX) {
                        // left on the cursor by a click the server answered differently: put it back, do not wait on it
                        trace("stray carried " + m.getCarried() + ", putting it back");
                        putCarriedBack(mc, p, m);
                        carriedTicks = 0;
                        return;
                    }
                }
                carriedTicks = 0;
                if (timer == 0 && fillSlot == 0 && topUps == 0) {
                    planRound(p);
                    trace("round " + rounds + ": " + ChestOp.name(input) + " have=" + countOf(p, input) + " perSlot=" + perSlot
                            + " grid=" + gridText(m) + " carried=" + m.getCarried());
                    if (perSlot <= 0) { state = State.CLEANUP; timer = 0; return; }
                    outputBefore = countOf(p, output);
                }
                timer++;
                int[] grid = gridSlots();
                int budget = CLICKS_PER_TICK;
                while (fillSlot < grid.length && budget > 2) {
                    int need = perSlot - countIn(m, grid[fillSlot]);
                    if (need <= 0) { fillSlot++; continue; }
                    int placed = placeExact(mc, p, m, grid[fillSlot], Math.min(need, budget - 2));
                    if (placed < 0) {   // no more input in the inventory
                        trace("no input for slot " + grid[fillSlot] + ": have=" + countOf(p, input) + " grid=" + gridText(m)
                                + " carried=" + m.getCarried());
                        if (gridComplete(m)) { fillSlot = grid.length; break; }   // every slot has some: craft what is there
                        // the inventory looked fuller than it was (an update from the server came late): take the grid
                        // back and plan the round again from fresh counts
                        state = State.CLEANUP;
                        timer = 0;
                        if (++retries <= RETRIES) {
                            retryAfterCleanup = true;
                        } else if (produced == 0) {
                            failure = "Ran out of " + ChestOp.name(input) + " while filling the crafting grid.";
                        }
                        return;
                    }
                    budget -= placed + 2;   // the pick-up and the put-back
                    if (placed >= need) fillSlot++;
                }
                if (fillSlot < grid.length) return;   // click budget used up: go on next tick
                state = State.WAIT_RESULT;
                timer = 0;
            }
            case WAIT_RESULT -> {
                AbstractContainerMenu m = menu(p);
                if (m == null) { reopenOrFail(p); return; }
                if (!m.slots.get(0).getItem().isEmpty()) {   // the server worked out the result
                    trace("result after " + timer + " ticks: " + m.slots.get(0).getItem() + " grid=" + gridText(m));
                    takeState = m.getStateId();
                    mc.gameMode.handleContainerInput(m.containerId, 0, 0, ContainerInput.QUICK_MOVE, p);
                    state = State.TAKE;
                    timer = 0;
                    lastOut = countOf(p, output);
                    stableTicks = 0;
                    return;
                }
                timer++;
                if (timer == VERIFY_TICKS && topUps < TOP_UPS && gridShort(m)) {
                    topUps++;   // clicks got lost on the way: refill the short slots and wait again
                    trace("top-up " + topUps + ": grid=" + gridText(m));
                    fillSlot = 0;
                    state = State.FILL;
                    timer = 1;
                    return;
                }
                if (timer > RESULT_TIMEOUT) {
                    trace("no result: grid=" + gridText(m) + " retries=" + retries);
                    state = State.CLEANUP;   // no answer (lag, the grid changed under us): take the grid back ...
                    timer = 0;
                    if (++retries <= RETRIES) {
                        retryAfterCleanup = true;   // ... and fill it again from scratch
                    } else if (produced == 0) {
                        failure = "The server did not craft " + ChestOp.name(output) + " from " + ChestOp.name(input)
                                + " (grid: " + gridText(m) + ").";
                    }
                }
            }
            case TAKE -> {
                timer++;
                int out = countOf(p, output);
                if (out == lastOut) stableTicks++; else { stableTicks = 0; lastOut = out; }
                AbstractContainerMenu tm = menu(p);
                boolean answered = tm != null && tm.getStateId() != takeState;
                // the client cannot craft by itself (it has no recipes): only the server's slot updates say what was
                // made, and on a laggy server they arrive after a few ticks
                if (timer < TAKE_MAX && (timer < TAKE_MIN || stableTicks < (answered ? 2 : TAKE_STABLE))) return;
                int made = out - outputBefore;
                trace("took after " + timer + " ticks (answered=" + answered + "): made=" + made + " grid="
                        + gridText(tm != null ? tm : p.inventoryMenu));
                if (made > 0) produced += made;
                rounds++;
                boolean more = (wanted < 0 || produced < wanted) && countOf(p, input) >= (pack ? 9 : 1)
                        && made > 0 && rounds < 64;
                state = more ? State.FILL : State.CLEANUP;
                timer = 0;
                fillSlot = 0;
                topUps = 0;
            }
            case CLEANUP -> {
                AbstractContainerMenu m = menu(p);
                if (m != null) {
                    if (!m.getCarried().isEmpty()) putCarriedBack(mc, p, m);
                    for (int g : gridSlots()) {
                        if (!m.slots.get(g).getItem().isEmpty()) mc.gameMode.handleContainerInput(m.containerId, g, 0, ContainerInput.QUICK_MOVE, p);
                    }
                }
                if (++timer < 3) return;
                if (retryAfterCleanup) {
                    retryAfterCleanup = false;
                    fillSlot = 0;
                    topUps = 0;
                    if (table != null && p.containerMenu instanceof CraftingMenu) p.closeContainer();   // open it fresh
                    state = table != null ? State.OPENING : State.FILL;
                    timer = 0;
                    return;
                }
                finish(failure);
            }
            default -> {}
        }
    }

    /** What lies in the grid, for an error message: "emerald x16, emerald x16, -, ...". */
    private String gridText(AbstractContainerMenu m) {
        StringBuilder b = new StringBuilder();
        for (int g : gridSlots()) {
            if (!b.isEmpty()) b.append(", ");
            ItemStack st = m.slots.get(g).getItem();
            b.append(st.isEmpty() ? "-" : ChestOp.name(st.getItem()) + " x" + st.getCount());
        }
        return b.toString();
    }

    /** How many per grid slot this round: limited by what is carried, what is wanted and room for the result. */
    private void planRound(LocalPlayer p) {
        int have = countOf(p, input);
        int left = wanted < 0 ? Integer.MAX_VALUE : wanted - produced;
        if (pack) {
            perSlot = Math.min(64, Math.min(have / 9, left));
        } else {
            int room = roomFor(p, output) + 64;   // the input's own slot frees up as it goes into the grid
            int byRoom = room / 9;
            int byWant = left == Integer.MAX_VALUE ? Integer.MAX_VALUE : (left + 8) / 9;
            perSlot = Math.min(64, Math.min(have, Math.min(byRoom, byWant)));
            if (perSlot <= 0 && failure == null && produced == 0) failure = "No room in the inventory for " + ChestOp.name(output) + ".";
        }
    }

    private int[] gridSlots() {
        return pack ? new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9} : new int[]{1};
    }

    /** The menu crafting happens in: the open crafting table, or the inventory's own grid. */
    private AbstractContainerMenu menu(LocalPlayer p) {
        if (table != null) return p.containerMenu instanceof CraftingMenu ? p.containerMenu : null;
        return p.containerMenu == p.inventoryMenu ? p.inventoryMenu : null;
    }

    private void reopenOrFail(LocalPlayer p) {
        if (table != null && ++rounds < 64) {
            state = State.OPENING;
            timer = 0;
            return;
        }
        if (table == null && p.containerMenu != p.inventoryMenu) {
            p.closeContainer();   // a container of the bot's was still open: the 2x2 grid needs it closed
            return;
        }
        finish("The crafting grid closed unexpectedly.");
    }

    /** Items of the input in grid slot {@code g} as the client sees it (the server corrects it when a click got lost). */
    private int countIn(AbstractContainerMenu m, int g) {
        ItemStack st = m.slots.get(g).getItem();
        return st.is(input) ? st.getCount() : 0;
    }

    /** True when every grid slot holds some of the input (enough for at least one craft). */
    private boolean gridComplete(AbstractContainerMenu m) {
        for (int g : gridSlots()) if (countIn(m, g) == 0) return false;
        return true;
    }

    /** True when a grid slot holds less than planned and the inventory still has input to top it up. */
    private boolean gridShort(AbstractContainerMenu m) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null || countOf(p, input) == 0) return false;
        for (int g : gridSlots()) if (countIn(m, g) < perSlot) return true;
        return false;
    }

    /**
     * Puts up to {@code k} of the input into grid slot {@code target}, one right-click per item, from a single
     * inventory stack. Returns how many were placed, or -1 when the inventory has none of the input.
     */
    private int placeExact(Minecraft mc, LocalPlayer p, AbstractContainerMenu m, int target, int k) {
        if (!m.getCarried().isEmpty()) putCarriedBack(mc, p, m);
        int origin = findInput(p, m);
        if (origin < 0) return -1;
        mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.PICKUP, p);
        ItemStack carried = m.getCarried();
        if (carried.isEmpty() || !carried.is(input)) {
            if (!carried.isEmpty()) putCarriedBack(mc, p, m);
            return -1;
        }
        int n = Math.min(k, carried.getCount());
        for (int i = 0; i < n; i++) mc.gameMode.handleContainerInput(m.containerId, target, 1, ContainerInput.PICKUP, p);
        if (!m.getCarried().isEmpty()) {
            if (m.slots.get(origin).getItem().isEmpty() || m.slots.get(origin).getItem().is(input)) {
                mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.PICKUP, p);
            } else {
                putCarriedBack(mc, p, m);
            }
        }
        return n;
    }

    /** The menu slot of an inventory stack of the input (the fullest first, so fewer pick-ups). */
    private int findInput(LocalPlayer p, AbstractContainerMenu m) {
        int best = -1, bestCount = 0;
        for (Slot s : m.slots) {
            if (s.container != p.getInventory() || s.getContainerSlot() >= 36) continue;
            ItemStack st = s.getItem();
            if (st.is(input) && st.getCount() > bestCount) { best = s.index; bestCount = st.getCount(); }
        }
        return best;
    }

    /** Drops what the cursor holds into a matching or empty inventory slot. */
    private void putCarriedBack(Minecraft mc, LocalPlayer p, AbstractContainerMenu m) {
        ItemStack c = m.getCarried();
        for (int pass = 0; pass < 2 && !m.getCarried().isEmpty(); pass++) {
            for (Slot s : m.slots) {
                if (s.container != p.getInventory() || s.getContainerSlot() >= 36) continue;
                ItemStack st = s.getItem();
                boolean fits = pass == 0 ? ItemStack.isSameItemSameComponents(st, c) && st.getCount() < st.getMaxStackSize() : st.isEmpty();
                if (fits) {
                    mc.gameMode.handleContainerInput(m.containerId, s.index, 0, ContainerInput.PICKUP, p);
                    if (m.getCarried().isEmpty()) return;
                }
            }
        }
    }

    private void finish(String why) {
        HeadlessContainers.setInventoryBusy(false);
        if (pathing) {
            EngineSelector.current().cancel();
            pathing = false;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p != null && table != null && p.containerMenu instanceof CraftingMenu) p.closeContainer();
        if (breakBefore != null) {
            dev.buildtools.Api.setOwnBreak(breakBefore);
            breakBefore = null;
        }
        failure = why;
        state = State.IDLE;
        if (why == null && produced > 0) Util.msg("Crafted " + produced + " " + ChestOp.name(output) + ".");
    }

    // ------------------------------------------------------------------ inventory counting

    static int countOf(LocalPlayer p, Item item) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.is(item)) n += st.getCount();
        }
        return n;
    }

    /** How many more of {@code item} fit into the main inventory and hotbar. */
    static int roomFor(LocalPlayer p, Item item) {
        int max = new ItemStack(item).getMaxStackSize();
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) n += max;
            else if (st.is(item)) n += Math.max(0, max - st.getCount());
        }
        return n;
    }
}

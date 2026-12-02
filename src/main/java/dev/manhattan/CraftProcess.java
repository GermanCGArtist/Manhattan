package dev.manhattan;

import dev.manhattan.headless.HeadlessContainers;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One crafting step of Westside ({@link dev.westside}) with clicks and no screen: {@code crafts} of one recipe,
 * in the player's own 2x2 grid or on a crafting table that is walked to and opened hidden
 * ({@link HeadlessContainers}). Only items Westside may use go in ({@link dev.westside.Westside#usable}: owned and
 * plain); the planning of what to craft, fetch and store is Westside's.
 * <p>
 * The grid is filled stack by stack: a held stack is drag-split over all grid slots of its ingredient at once (one
 * packet per slot), exact right-clicks only top up the last few items, and a stack that fits one slot whole goes in
 * with one click (at most {@link #CLICKS_PER_TICK} clicks a tick). The result is shift-clicked once (the server
 * crafts as many as the grid allows) and whatever is left in the grid goes back to the inventory. Clicks can get
 * lost on busy servers: when no result shows up, the grid is checked against what the server says lies in it and
 * short slots are topped up before the round is given up.
 */
final class CraftProcess {
    static void trace(String msg) {
        System.out.println("[Craft] " + msg);
    }

    /** One cell of a recipe: any of these items (any planks, any oak log ...). A grid slot holds one kind of them. */
    record Ingredient(String name, Set<Item> items) {
        boolean test(ItemStack st) {
            return !st.isEmpty() && items.contains(st.getItem());
        }
    }

    /** A recipe laid out on the 3x3 grid: {@code pattern} row by row (null = empty), {@code yield} what one craft makes. */
    record Recipe(Item output, int yield, Ingredient[] pattern) {
        /** A cell in the third row or column does not fit the inventory's 2x2 grid. */
        boolean needsTable() {
            for (int i = 0; i < 9; i++) if (pattern[i] != null && (i / 3 == 2 || i % 3 == 2)) return true;
            return false;
        }
    }

    /** A Westside recipe on the 3x3 grid (shapeless ones of up to 4 items in its top left 2x2 corner); null if an item is unknown. */
    static Recipe convert(dev.westside.recipe.Recipe wr) {
        Item out = dev.westside.recipe.Recipes.item(wr.output());
        if (out == null) return null;
        List<Set<String>> cells = wr.filled();
        int[] pos;
        if (wr.shaped()) pos = wr.gridSlots(3);
        else {
            pos = new int[cells.size()];
            int[] small = {0, 1, 3, 4};
            for (int k = 0; k < pos.length; k++) pos[k] = cells.size() <= 4 ? small[k] : k;
        }
        Ingredient[] pat = new Ingredient[9];
        Map<Set<String>, Ingredient> made = new LinkedHashMap<>();
        for (int k = 0; k < cells.size(); k++) {
            Set<String> ids = cells.get(k);
            Ingredient ing = made.get(ids);
            if (ing == null) {
                Set<Item> items = new LinkedHashSet<>();
                for (String id : ids) {
                    Item it = dev.westside.recipe.Recipes.item(id);
                    if (it != null) items.add(it);
                }
                if (items.isEmpty()) return null;
                String first = ChestOp.name(items.iterator().next());
                ing = new Ingredient(items.size() == 1 ? first : first + " (or similar)", items);
                made.put(ids, ing);
            }
            pat[pos[k]] = ing;
        }
        return new Recipe(out, wr.count(), pat);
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
    private Item output;
    private Recipe recipe;
    private int[] grid = new int[0];               // the menu slots the recipe uses ...
    private Ingredient[] gridIng = new Ingredient[0];   // ... and what goes into each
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
     * Starts crafting {@code count} of the recipe's output (-1 = as many as the usable items allow). A recipe that
     * does not fit the 2x2 grid needs {@code tablePos}. Returns an error text or null.
     */
    String begin(dev.westside.recipe.Recipe wr, int count, BlockPos tablePos) {
        if (state != State.IDLE) return "The crafting helper is busy.";
        dev.westside.Westside.sync();   // what was just fetched counts as usable right away
        Recipe r = convert(wr);
        if (r == null) return "This game does not know every item of the recipe for " + wr.output() + ".";
        Item out = r.output();
        if (r.needsTable() && tablePos == null) return "Making " + ChestOp.name(out) + " needs a crafting table: craft(\"" + ChestOp.name(out) + "\", n, pos(...)).";
        output = out;
        recipe = r;
        wanted = count;
        table = tablePos;
        List<Integer> slots = new ArrayList<>();
        List<Ingredient> ings = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            if (r.pattern()[i] == null) continue;
            slots.add(table != null ? 1 + i : 1 + (i / 3) * 2 + i % 3);   // the table's 3x3 grid / the inventory's 2x2
            ings.add(r.pattern()[i]);
        }
        grid = slots.stream().mapToInt(Integer::intValue).toArray();
        gridIng = ings.toArray(new Ingredient[0]);
        failure = null;
        produced = 0;
        rounds = 0;
        retries = 0;
        fillSlot = 0;
        topUps = 0;
        shiftWait = 0;
        carriedTicks = 0;
        retryAfterCleanup = false;
        timer = 0;
        LocalPlayer pl = Minecraft.getInstance().player;
        if (pl == null) return "Not in a world.";
        if (!canCraftOnce(pl)) {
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
                if (shiftWait > 0) { shiftWait--; return; }   // a shift-to-grid click: the server's answer first
                if (timer == 0 && fillSlot == 0 && topUps == 0) {
                    planRound(p);
                    trace("round " + rounds + ": " + ChestOp.name(output) + " from " + haveText(p) + " perSlot=" + perSlot
                            + " grid=" + gridText(m) + " carried=" + m.getCarried());
                    if (perSlot <= 0) { state = State.CLEANUP; timer = 0; return; }
                    outputBefore = countOf(p, output);
                }
                timer++;
                int budget = CLICKS_PER_TICK;
                while (fillSlot < grid.length && budget > 2) {
                    int need = perSlot - countIn(m, fillSlot);
                    if (need <= 0) { fillSlot++; continue; }
                    budgetLeft = budget;
                    int placed = placeExact(mc, p, m, fillSlot, need, Math.min(need, budget - 2));
                    if (placed < 0) {   // no more input in the inventory
                        trace("no input for slot " + grid[fillSlot] + ": have " + haveText(p) + " grid=" + gridText(m)
                                + " carried=" + m.getCarried());
                        if (gridComplete(m)) { fillSlot = grid.length; break; }   // every slot has some: craft what is there
                        // the inventory looked fuller than it was (an update from the server came late): take the grid
                        // back and plan the round again from fresh counts
                        state = State.CLEANUP;
                        timer = 0;
                        if (++retries <= RETRIES) {
                            retryAfterCleanup = true;
                        } else if (produced == 0) {
                            failure = "Ran out of " + gridIng[fillSlot].name() + " while filling the crafting grid.";
                        }
                        return;
                    }
                    budget -= clicks;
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
                        failure = "The server did not craft " + ChestOp.name(output) + " (grid: " + gridText(m) + ").";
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
                if (made <= 0) {   // the server dropped the shift-click (lost clicks, a stale menu): try the round again
                    trace("nothing made: retries=" + retries);
                    state = State.CLEANUP;
                    timer = 0;
                    if (++retries <= RETRIES + 2) retryAfterCleanup = true;
                    else if (produced == 0) failure = "The server made no " + ChestOp.name(output) + " (grid: " + gridText(tm != null ? tm : p.inventoryMenu) + ").";
                    return;
                }
                boolean more = (wanted < 0 || produced < wanted) && canCraftOnce(p) && made > 0 && rounds < 64;
                state = more ? State.FILL : State.CLEANUP;
                timer = 0;
                fillSlot = 0;
                topUps = 0;
            }
            case CLEANUP -> {
                AbstractContainerMenu m = menu(p);
                if (m != null) {
                    if (!m.getCarried().isEmpty()) putCarriedBack(mc, p, m);
                    for (int g : grid) {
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
        for (int g : grid) {
            if (!b.isEmpty()) b.append(", ");
            ItemStack st = m.slots.get(g).getItem();
            b.append(st.isEmpty() ? "-" : ChestOp.name(st.getItem()) + " x" + st.getCount());
        }
        return b.toString();
    }

    /** How many per grid slot this round: limited by what is carried, what is wanted and room for the result. */
    private void planRound(LocalPlayer p) {
        int left = wanted < 0 ? Integer.MAX_VALUE : wanted - produced;
        int per = Math.min(64, left == Integer.MAX_VALUE ? Integer.MAX_VALUE : (left + recipe.yield() - 1) / recipe.yield());
        AbstractContainerMenu gm = menu(p);
        for (Ingredient ing : distinct()) {
            // what already lies in the grid counts too (a round that ended short leaves some): plan an even grid
            List<Integer> counts = new ArrayList<>();
            int max = 64;
            for (Item it : ing.items()) {
                int c = usable(p, it);
                if (gm != null) for (int k = 0; k < grid.length; k++) {
                    ItemStack st = gm.slots.get(grid[k]).getItem();
                    if (gridIng[k] == ing && st.is(it)) c += st.getCount();
                }
                if (c > 0) { counts.add(c); max = Math.min(max, new ItemStack(it).getMaxStackSize()); }
            }
            per = Math.min(per, maxPer(counts, max, cellsOf(ing)));
        }
        if (grid.length == 1) {
            int room = roomFor(p, output) + 64;   // the input's own slot frees up as it goes into the grid
            int byRoom = room / recipe.yield();
            if (byRoom <= 0 && per > 0 && failure == null && produced == 0) failure = "No room in the inventory for " + ChestOp.name(output) + ".";
            per = Math.min(per, byRoom);
        }
        perSlot = Math.max(0, per);
    }

    /** The ingredients of the recipe, each once. */
    private List<Ingredient> distinct() {
        List<Ingredient> out = new ArrayList<>();
        for (Ingredient i : gridIng) if (!out.contains(i)) out.add(i);
        return out;
    }

    private int cellsOf(Ingredient ing) {
        int k = 0;
        for (Ingredient i : gridIng) if (i.equals(ing)) k++;
        return k;
    }

    /**
     * The most per slot that {@code k} grid slots of the ingredient can get from the inventory, each slot holding one
     * kind of item (3 slots of planks from 100 oak and 100 spruce: 50, not 66).
     */
    static int maxPer(LocalPlayer p, Ingredient ing, int k) {
        List<Integer> counts = new ArrayList<>();
        int max = 64;
        for (Item it : ing.items()) {
            int c = usable(p, it);
            if (c > 0) { counts.add(c); max = Math.min(max, new ItemStack(it).getMaxStackSize()); }
        }
        return maxPer(counts, max, k);
    }

    /** {@link #maxPer(LocalPlayer, Ingredient, int)} on plain counts (tested without a game). */
    static int maxPer(List<Integer> counts, int max, int k) {
        for (int per = max; per > 0; per--) {
            int slots = 0;
            for (int c : counts) slots += c / per;
            if (slots >= k) return per;
        }
        return 0;
    }

    /** True when the inventory has enough of every ingredient for one craft. */
    private boolean canCraftOnce(LocalPlayer p) {
        for (Ingredient ing : distinct()) if (maxPer(p, ing, cellsOf(ing)) < 1) return false;
        return true;
    }

    /** What the inventory holds of the ingredients, for the trace: "planks 192, cobblestone 256 ...". */
    private String haveText(LocalPlayer p) {
        StringBuilder b = new StringBuilder();
        for (Ingredient ing : distinct()) {
            int n = 0;
            for (Item it : ing.items()) n += usable(p, it);
            if (!b.isEmpty()) b.append(", ");
            b.append(ing.name()).append(' ').append(n);
        }
        return b.toString();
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

    /** Items of the ingredient in the k-th grid slot as the client sees it (the server corrects it when a click got lost). */
    private int countIn(AbstractContainerMenu m, int k) {
        ItemStack st = m.slots.get(grid[k]).getItem();
        return gridIng[k].test(st) ? st.getCount() : 0;
    }

    /** True when every grid slot holds some of its ingredient (enough for at least one craft). */
    private boolean gridComplete(AbstractContainerMenu m) {
        for (int k = 0; k < grid.length; k++) if (countIn(m, k) == 0) return false;
        return true;
    }

    /** True when a grid slot holds less than planned and the inventory still has its item to top it up. */
    private boolean gridShort(AbstractContainerMenu m) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return false;
        for (int k = 0; k < grid.length; k++) {
            if (countIn(m, k) >= perSlot) continue;
            ItemStack st = m.slots.get(grid[k]).getItem();
            if (gridIng[k].test(st) ? usable(p, st.getItem()) > 0 : maxPer(p, gridIng[k], 1) > 0) return true;
        }
        return false;
    }

    /**
     * Puts its ingredient into the given grid slot from a single inventory stack: the whole stack with one left-click
     * when all of it is needed ({@code need}), otherwise up to {@code k} items, one right-click each. A slot that already holds some is topped up with the same item; an empty one gets the item the
     * inventory has most of. Returns how many were placed, or -1 when the inventory has none.
     */
    private int clicks;       // clicks the last placeExact used (the fill loop's budget)
    private int budgetLeft;   // clicks left this tick when placeExact was called

    private int placeExact(Minecraft mc, LocalPlayer p, AbstractContainerMenu m, int slot, int need, int k) {
        clicks = 2;
        if (!m.getCarried().isEmpty()) putCarriedBack(mc, p, m);
        int target = grid[slot];
        Ingredient ing = gridIng[slot];
        ItemStack there = m.slots.get(target).getItem();
        Item want = null;
        if (there.isEmpty()) {
            int best = 0;
            for (Item it : ing.items()) {
                int c = usable(p, it);
                if (c > best) { best = c; want = it; }
            }
            if (want == null) return -1;
        } else if (ing.test(there)) {
            want = there.getItem();
        } else {   // something else lies there (left by a click the server answered differently): out with it first
            mc.gameMode.handleContainerInput(m.containerId, target, 0, ContainerInput.QUICK_MOVE, p);
            return 0;
        }
        int origin = findInput(p, m, want);
        if (origin < 0) return -1;
        if (shiftToGrid(mc, p, m, ing, want, origin)) return 0;
        mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.PICKUP, p);
        ItemStack carried = m.getCarried();
        if (carried.isEmpty() || !carried.is(want)) {
            if (!carried.isEmpty()) putCarriedBack(mc, p, m);
            return -1;
        }
        // the grid slots this item fills: one drag spreads the stack over all of them
        List<Integer> targets = targets(p, m, ing, want);
        int minNeed = Integer.MAX_VALUE;
        for (int s : targets) minNeed = Math.min(minNeed, perSlot - m.slots.get(s).getItem().getCount());
        int c = carried.getCount(), t = targets.size();
        // a drag gives each slot c / t (the rest stays on the cursor); only when that overfills none of them
        if (t >= 2 && targets.contains(target) && c > t && c / t <= minNeed && budgetLeft >= t + 4) {
            int before = m.slots.get(target).getItem().getCount();
            mc.gameMode.handleContainerInput(m.containerId, -999, AbstractContainerMenu.getQuickcraftMask(0, 0), ContainerInput.QUICK_CRAFT, p);
            for (int s : targets) mc.gameMode.handleContainerInput(m.containerId, s, AbstractContainerMenu.getQuickcraftMask(1, 0), ContainerInput.QUICK_CRAFT, p);
            mc.gameMode.handleContainerInput(m.containerId, -999, AbstractContainerMenu.getQuickcraftMask(2, 0), ContainerInput.QUICK_CRAFT, p);
            clicks = t + 4;
            if (!m.getCarried().isEmpty()) {
                if (m.slots.get(origin).getItem().isEmpty() || m.slots.get(origin).getItem().is(want)) {
                    mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.PICKUP, p);
                } else {
                    putCarriedBack(mc, p, m);
                }
            }
            int placed = m.slots.get(target).getItem().getCount() - before;
            return Math.max(0, placed);
        }
        if (carried.getCount() <= need) {   // the whole stack fits what the slot still needs: one left-click puts it all
            int n = carried.getCount();
            mc.gameMode.handleContainerInput(m.containerId, target, 0, ContainerInput.PICKUP, p);
            if (!m.getCarried().isEmpty()) putCarriedBack(mc, p, m);
            return n;
        }
        int n = Math.min(k, carried.getCount());
        clicks = n + 2;
        for (int i = 0; i < n; i++) mc.gameMode.handleContainerInput(m.containerId, target, 1, ContainerInput.PICKUP, p);
        if (!m.getCarried().isEmpty()) {
            if (m.slots.get(origin).getItem().isEmpty() || m.slots.get(origin).getItem().is(want)) {
                mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.PICKUP, p);
            } else {
                putCarriedBack(mc, p, m);
            }
        }
        return n;
    }

    /**
     * The grid slots of the ingredient that this item should fill this round: those already holding it that need more,
     * then empty ones, but only as many as the item can fill to {@code perSlot} (a slot holds one kind: 100 spruce
     * and 60 oak planks over 8 slots of 20 are 5 spruce slots and 3 oak ones, never 8 spruce ones). An item too
     * scarce for one full slot still gets one.
     */
    private List<Integer> targets(LocalPlayer p, AbstractContainerMenu m, Ingredient ing, Item want) {
        List<Integer> holding = new ArrayList<>(), empty = new ArrayList<>();
        int inGrid = 0, slotsWithIt = 0;
        for (int j = 0; j < grid.length; j++) {
            if (!gridIng[j].equals(ing)) continue;
            ItemStack st = m.slots.get(grid[j]).getItem();
            if (st.isEmpty()) { empty.add(grid[j]); continue; }
            if (!st.is(want)) continue;
            inGrid += st.getCount();
            slotsWithIt++;
            if (st.getCount() < perSlot) holding.add(grid[j]);
        }
        int fill = perSlot <= 0 ? 0 : (usable(p, want) + inGrid) / perSlot;   // slots this item can fill in all
        int more = Math.max(fill, slotsWithIt == 0 ? 1 : 0) - slotsWithIt;
        List<Integer> out = new ArrayList<>(holding);
        for (int s : empty) {
            if (more-- <= 0) break;
            out.add(s);
        }
        return out;
    }

    private int shiftWait;   // ticks to wait for the server after a shift-to-grid click (the client predicts it wrong)

    /**
     * With the fleet server's Westside companion: one shift-click spreads the stack evenly over the ingredient's grid
     * slots (the server does it; the client's own prediction is vanilla, so the fill waits for the server's answer).
     * Only when the even split cannot overfill a slot: every slot of the ingredient that takes this item needs more,
     * they hold the same count, and no other grid slot holds the item. Returns true when it clicked.
     */
    private boolean shiftToGrid(Minecraft mc, LocalPlayer p, AbstractContainerMenu m, Ingredient ing, Item want, int origin) {
        var fc = dev.manhattan.fleet.FleetClient.instance();
        if (!fc.westsideShiftActive()) return false;
        List<Integer> targets = targets(p, m, ing, want);
        int count = -1, minNeed = Integer.MAX_VALUE;
        for (int j = 0; j < grid.length; j++) {
            ItemStack st = m.slots.get(grid[j]).getItem();
            if (!st.isEmpty() && st.is(want) && !targets.contains(grid[j])) return false;   // the server would fill it too
        }
        for (int s : targets) {
            int have = m.slots.get(s).getItem().getCount();
            if (count >= 0 && have != count) return false;
            count = have;
            minNeed = Math.min(minNeed, perSlot - have);
        }
        int c = m.slots.get(origin).getItem().getCount(), t = targets.size();
        if (t == 0 || !targets.contains(grid[fillSlot]) || c < t || c / t > minNeed) return false;
        if (count == 0) fc.sendWestsidePattern(m.containerId, dev.westside.recipe.Recipes.idOf(want), targets.stream().mapToInt(Integer::intValue).toArray());
        mc.gameMode.handleContainerInput(m.containerId, origin, 0, ContainerInput.QUICK_MOVE, p);
        trace("shift-to-grid " + c + " " + ChestOp.name(want) + " over " + t + " slots");
        shiftWait = 4;
        clicks = budgetLeft;   // the rest of this tick waits for the server
        return true;
    }

    /** The menu slot of a plain inventory stack of the item (the fullest first, so fewer pick-ups). */
    private int findInput(LocalPlayer p, AbstractContainerMenu m, Item item) {
        int best = -1, bestCount = 0;
        for (Slot s : m.slots) {
            if (s.container != p.getInventory() || s.getContainerSlot() >= 36) continue;
            ItemStack st = s.getItem();
            if (st.is(item) && dev.westside.Westside.plain(st) && st.getCount() > bestCount) { best = s.index; bestCount = st.getCount(); }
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
        if (produced > 0 && recipe != null && recipe.yield() == 1 && recipe.pattern()[1] != null) {
            dev.survivalkit.Api.count("crafted " + ChestOp.name(output), produced);   // products, not ingots and planks
        }
    }

    // ------------------------------------------------------------------ inventory counting

    /** Of the item, what Westside may put into the grid: owned and plain. */
    private static int usable(LocalPlayer p, Item item) {
        return dev.westside.Westside.usable(p, item);
    }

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

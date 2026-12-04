package dev.manhattan;

import dev.manhattan.headless.HeadlessContainers;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import dev.midtown.body.BodyController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Sells one item to one villager: walks into reach (Midtown, nothing broken on the way), turns to the villager,
 * opens its trade window hidden ({@link HeadlessContainers}: no screen, the corner preview shows it), picks the offer
 * that buys the item and is not sold out, and shift-clicks the result until the offer is sold out or the item runs
 * out. Afterwards {@link VillagerScan} knows whether the villager is sold out.
 */
final class TradeProcess {
    private enum State { IDLE, PATHING, TURN, OPENING, OFFERS, SELECT, TAKE, CLOSE, COLLECT }

    private static final int PATH_TIMEOUT = 20 * 90;
    private static final int OPEN_TIMEOUT = 20 * 4;
    private static final int OFFERS_TIMEOUT = 20 * 3;
    private static final int MAX_ROUNDS = 64;
    private static final int XP_TICKS = 20 * 4;   // at most this long picking up the trade's experience orbs

    private static boolean collectXp = true;

    /** Option "collectXp": walk over the experience orbs a trade drops (default on). */
    static void setCollectXp(boolean b) {
        collectXp = b;
    }

    private State state = State.IDLE;
    private UUID villager;
    private TradeSpec spec;
    private int timer, rounds, opens, closer;
    private boolean pathing;
    private BlockPos goalAt;
    private Boolean breakBefore, placeBefore;
    private String failure;
    private int offerIndex = -1;
    private Item gotItem;
    private int gotBefore, gotTotal, usesBefore, traded, offerTraded;
    private final Set<Integer> triedOffers = new HashSet<>();
    private boolean soldOut, noOffer;
    private String who = "villager";
    private int xpBefore;
    private BlockPos xpGoal;

    boolean working() {
        return state != State.IDLE;
    }

    String failure() {
        return failure;
    }

    int traded() {
        return traded + offerTraded;
    }

    /** Experience points gained (the orbs picked up). */
    int xp() {
        LocalPlayer p = Minecraft.getInstance().player;
        return p == null ? 0 : Math.max(0, p.totalExperience - xpBefore);
    }

    int got() {
        return gotTotal;
    }

    String gotName() {
        return gotItem == null ? "" : ChestOp.name(gotItem);
    }

    boolean soldOut() {
        return soldOut;
    }

    boolean noOffer() {
        return noOffer;
    }

    String begin(UUID id, Item item) {
        return begin(id, item == null ? null : TradeSpec.sellOnly(item));
    }

    String begin(UUID id, TradeSpec spec) {
        if (state != State.IDLE) return "The trading helper is busy.";
        if (spec == null || spec.costA() == null) return "No item specified.";
        Villager v = VillagerScan.byId(id);
        if (v == null) return "That villager is not here any more (dead, or out of sight).";
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return "Not in a world.";
        villager = id;
        this.spec = spec;
        timer = rounds = opens = closer = traded = offerTraded = gotTotal = 0;
        offerIndex = -1;
        triedOffers.clear();
        gotItem = null;
        soldOut = noOffer = false;
        failure = null;
        who = VillagerScan.profession(v).replace('_', ' ');
        xpBefore = p.totalExperience;
        if (CraftProcess.countOf(p, spec.costA()) == 0
                || (spec.costB() != null && CraftProcess.countOf(p, spec.costB()) == 0)) return null;   // missing payment: done at once
        breakBefore = dev.buildtools.Api.setOwnBreak(false);
        placeBefore = EngineSelector.current().allowPlace();
        EngineSelector.current().setAllowPlace(false);
        state = State.PATHING;
        return null;
    }

    void cancel() {
        if (state != State.IDLE) end(null);
    }

    void tick() {
        if (state == State.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gameMode == null || mc.level == null) { end("Left the world."); return; }
        try {
            step(mc, mc.player);
        } catch (Throwable t) {
            t.printStackTrace();
            end("Trading hit an error (" + t + "). Details are in the game log.");
        }
    }

    private void step(Minecraft mc, LocalPlayer p) {
        Villager v = VillagerScan.byId(villager);
        if (v == null && state != State.CLOSE && state != State.COLLECT) { end("The villager is gone (dead, or out of sight)."); return; }
        switch (state) {
            case PATHING -> {
                if (inReach(p, v)) {
                    if (pathing) { EngineSelector.current().cancel(); pathing = false; }
                    state = State.TURN;
                    timer = 0;
                    return;
                }
                BlockPos at = v.blockPosition();
                if (!pathing || goalAt == null || goalAt.distManhattan(at) > 1) {   // the villager moved: aim again
                    EngineSelector.current().goTo(GoalSpec.near(at, closer > 0 ? 1 : 2));   // still out of reach: one block closer
                    goalAt = at;
                    pathing = true;
                }
                EngineStatus st = EngineSelector.current().status();
                if (st == EngineStatus.FAILED) {
                    if (++rounds > 3) { end("Could not find a path to the " + who + " at " + at.toShortString() + "."); return; }
                    EngineSelector.current().goTo(GoalSpec.near(at, 3));
                } else if (st == EngineStatus.DONE || st == EngineStatus.IDLE) {
                    if (!inReach(p, v) && ++closer > 4) { end("Reached the " + who + " but it is out of reach (" + at.toShortString() + ")."); return; }
                    pathing = false;   // plan again from here
                }
                if (++timer > PATH_TIMEOUT) end("Could not reach the " + who + " at " + at.toShortString() + " in time.");
            }
            case TURN -> {
                aimAt(p, v);
                if (++timer >= 6) { state = State.OPENING; timer = 0; }
            }
            case OPENING -> {
                if (p.containerMenu instanceof MerchantMenu) {
                    state = State.OFFERS;
                    timer = 0;
                    return;
                }
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();   // something else of the bot's is open
                if (HeadlessContainers.userBusy()) return;   // the user has a container open: wait
                if (!inReach(p, v)) { state = State.PATHING; timer = 0; pathing = false; return; }
                aimAt(p, v);
                if (timer == 0 || timer == 30 || timer == 60) {
                    HeadlessContainers.arm("Trading with " + who);
                    Vec3 hit = v.getBoundingBox().getCenter();
                    mc.gameMode.interact(p, v, new EntityHitResult(v, hit), InteractionHand.MAIN_HAND);
                }
                if (++timer > OPEN_TIMEOUT) {
                    if (++opens < 3) { timer = 0; return; }
                    end("The " + who + " did not open its trades (busy with another player, or asleep?).");
                }
            }
            case OFFERS -> {
                if (!(p.containerMenu instanceof MerchantMenu m)) { reopen(); return; }
                if (m.getOffers().isEmpty()) {
                    if (++timer > OFFERS_TIMEOUT) end("The " + who + " shows no trades.");
                    return;
                }
                VillagerScan.note(villager, spec, m.getOffers());
                offerIndex = pick(m, p);
                if (offerIndex < 0) {
                    boolean any = false, anyOpen = false;
                    for (MerchantOffer o : m.getOffers()) {
                        if (spec.matches(o)) {
                            any = true;
                            if (!o.isOutOfStock()) anyOpen = true;
                        }
                    }
                    noOffer = !any;
                    soldOut = any && !anyOpen;
                    if (noOffer) {
                        StringBuilder list = new StringBuilder();
                        for (MerchantOffer o : m.getOffers()) {
                            if (!list.isEmpty()) list.append(", ");
                            list.append(o.getCostA().getCount()).append(' ').append(ChestOp.name(o.getCostA().getItem()));
                            if (!o.getCostB().isEmpty()) {
                                list.append(" + ").append(o.getCostB().getCount()).append(' ').append(ChestOp.name(o.getCostB().getItem()));
                            }
                            list.append(" -> ").append(o.getResult().getCount()).append(' ').append(ChestOp.name(o.getResult().getItem()));
                        }
                        Util.msg("The " + who + " has no trade for " + spec.describe() + " (its trades: " + list + ").");
                    }
                    state = State.CLOSE;
                    timer = 0;
                    return;
                }
                MerchantOffer o = m.getOffers().get(offerIndex);
                gotItem = o.getResult().getItem();
                usesBefore = o.getUses();
                state = State.SELECT;
                timer = 0;
            }
            case SELECT -> {
                if (!(p.containerMenu instanceof MerchantMenu m)) { reopen(); return; }
                MerchantOffer o = m.getOffers().get(offerIndex);
                // checked once per round: selecting the offer moves the payment out of the inventory into the trade slots
                boolean enoughA = available(p, m, spec.costA()) >= o.getCostA().getCount();
                boolean enoughB = spec.costB() == null || available(p, m, spec.costB()) >= o.getCostB().getCount();
                if (timer == 0 && (o.isOutOfStock() || !enoughA || !enoughB || rounds >= MAX_ROUNDS)) {
                    if (advanceOffer(m, p)) return;
                    state = State.CLOSE;
                    timer = 0;
                    return;
                }
                if (timer == 0) {
                    gotBefore = CraftProcess.countOf(p, gotItem);
                    m.setSelectionHint(offerIndex);   // what the vanilla screen does when an offer is clicked
                    m.tryMoveItems(offerIndex);
                    p.connection.send(new ServerboundSelectTradePacket(offerIndex));
                }
                showDetail(m, o);
                if (++timer < 3) return;
                if (m.slots.get(2).getItem().isEmpty()) {   // the payment did not satisfy the offer (price went up?)
                    if (timer > 20) {
                        if (!advanceOffer(m, p)) { state = State.CLOSE; timer = 0; }
                    }
                    return;
                }
                ItemStack res = m.slots.get(2).getItem();
                int perTrade = Math.max(1, res.getCount());
                int safeRoom = safeRoomFor(p, m, gotItem);
                int maxQuick = maxQuickItems(m, o, perTrade);
                if (safeRoom < perTrade || (gotTotal > 0 && safeRoom < maxQuick)) {
                    if (gotTotal == 0) failure = "No room in the inventory for " + ChestOp.name(gotItem) + ".";
                    state = State.CLOSE;
                    timer = 0;
                    return;
                }
                if (safeRoom >= maxQuick) {
                    mc.gameMode.handleContainerInput(m.containerId, 2, 0, ContainerInput.QUICK_MOVE, p);
                } else {
                    int dst = findInventorySlotFor(m, res);
                    if (dst < 0) {
                        failure = "No room in the inventory for " + ChestOp.name(gotItem) + ".";
                        state = State.CLOSE;
                        timer = 0;
                        return;
                    }
                    mc.gameMode.handleContainerInput(m.containerId, 2, 0, ContainerInput.PICKUP, p);
                    mc.gameMode.handleContainerInput(m.containerId, dst, 0, ContainerInput.PICKUP, p);
                }
                state = State.TAKE;
                timer = 0;
            }
            case TAKE -> {
                if (++timer < 4) return;   // the server's slot updates
                if (!(p.containerMenu instanceof MerchantMenu m)) { reopen(); return; }
                int now = CraftProcess.countOf(p, gotItem);
                int gained = Math.max(0, now - gotBefore);
                gotTotal += gained;
                MerchantOffer o = m.getOffers().get(offerIndex);
                offerTraded = Math.max(offerTraded, o.getUses() - usesBefore);
                showDetail(m, o);
                rounds++;
                if (gained == 0 && rounds > 2) {   // nothing happens any more (full inventory?)
                    if (CraftProcess.roomFor(p, gotItem) == 0) failure = "No room in the inventory for " + ChestOp.name(gotItem) + ".";
                    state = State.CLOSE;
                    timer = 0;
                    return;
                }
                state = State.SELECT;
                timer = 0;
            }
            case CLOSE -> {
                traded += offerTraded;
                offerTraded = 0;
                if (p.containerMenu instanceof MerchantMenu m) {
                    VillagerScan.note(villager, spec, m.getOffers());
                    boolean any = false, anyOpen = false;
                    for (MerchantOffer o : m.getOffers()) {
                        if (spec.matches(o)) {
                            any = true;
                            if (!o.isOutOfStock()) anyOpen = true;
                        }
                    }
                    soldOut = any && !anyOpen;
                    p.closeContainer();   // payment left in the trade slots goes back to the inventory (server side)
                }
                if (collectXp && gotTotal > 0 && failure == null) {   // the trades dropped experience orbs at the villager
                    state = State.COLLECT;
                    timer = 0;
                    return;
                }
                end(failure);
            }
            case COLLECT -> {
                if (++timer < 6) return;   // the orbs appear a moment after the trade
                ExperienceOrb nearest = null;
                for (ExperienceOrb o : mc.level.getEntitiesOfClass(ExperienceOrb.class, p.getBoundingBox().inflate(8), ExperienceOrb::isAlive)) {
                    if (nearest == null || o.distanceToSqr(p) < nearest.distanceToSqr(p)) nearest = o;
                }
                if (nearest == null || timer > XP_TICKS) { end(failure); return; }
                if (nearest.distanceToSqr(p) > 1.0) {
                    BlockPos at = nearest.blockPosition();
                    if (!pathing || xpGoal == null || xpGoal.distManhattan(at) > 1) {   // orbs drift toward the player: re-aim only when it moved
                        EngineSelector.current().goTo(GoalSpec.near(at, 1));
                        xpGoal = at;
                        pathing = true;
                    }
                    if (EngineSelector.current().status() == EngineStatus.FAILED) { end(failure); return; }   // out of reach (behind glass)
                }
            }
            default -> {}
        }
    }

    private void reopen() {
        if (++opens > 4) { end("The trade window closed unexpectedly."); return; }
        HeadlessContainers.consumeClosedForUser();
        state = State.OPENING;
        timer = 0;
    }

    /**
     * How many {@code gotItem} fit into the inventory without displacing slots needed to return leftover payment items
     * from the trade slots when the window closes.
     */
    private static int safeRoomFor(LocalPlayer p, MerchantMenu m, Item gotItem) {
        int empty = 0;
        int partial = 0;
        int maxGot = new ItemStack(gotItem).getMaxStackSize();
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) empty++;
            else if (st.is(gotItem) && st.getCount() < maxGot) partial += maxGot - st.getCount();
        }
        int reserved = 0;
        for (int i = 0; i < 2; i++) {
            ItemStack pay = m.slots.get(i).getItem();
            if (!pay.isEmpty() && partialRoomFor(p, pay) < pay.getCount()) reserved++;
        }
        return partial + Math.max(0, empty - reserved) * maxGot;
    }

    private static int partialRoomFor(LocalPlayer p, ItemStack stack) {
        int room = 0;
        int max = stack.getMaxStackSize();
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, stack) && st.getCount() < max) {
                room += max - st.getCount();
            }
        }
        return room;
    }

    private static int maxQuickItems(MerchantMenu m, MerchantOffer o, int perTrade) {
        int remaining = Math.max(1, o.getMaxUses() - o.getUses());
        int byA = o.getCostA().getCount() > 0 ? m.slots.get(0).getItem().getCount() / o.getCostA().getCount() : remaining;
        int byB = (!o.getCostB().isEmpty() && o.getCostB().getCount() > 0)
                ? m.slots.get(1).getItem().getCount() / o.getCostB().getCount() : remaining;
        int byStack = Math.max(1, m.slots.get(2).getItem().getMaxStackSize() / perTrade);
        int maxTrades = Math.max(1, Math.min(remaining, Math.min(Math.min(byA, byB), byStack)));
        return maxTrades * perTrade;
    }

    /** Finds a player-inventory slot in {@code m.slots} (3..38) that can absorb the whole stack {@code res} in one click. */
    private static int findInventorySlotFor(MerchantMenu m, ItemStack res) {
        int empty = -1;
        for (int i = 3; i < Math.min(39, m.slots.size()); i++) {
            ItemStack st = m.slots.get(i).getItem();
            if (st.isEmpty()) {
                if (empty < 0) empty = i;
            } else if (ItemStack.isSameItemSameComponents(st, res) && st.getCount() + res.getCount() <= st.getMaxStackSize()) {
                return i;
            }
        }
        return empty;
    }

    /** The payment item in the inventory plus what already lies in the trade's payment slots. */
    private static int available(LocalPlayer p, MerchantMenu m, Item item) {
        int n = CraftProcess.countOf(p, item);
        for (int i = 0; i < 2; i++) {
            ItemStack st = m.slots.get(i).getItem();
            if (st.is(item)) n += st.getCount();
        }
        return n;
    }

    /** The first offer that matches {@link #spec}, is not sold out, hasn't been exhausted here, and is affordable. */
    private int pick(MerchantMenu m, LocalPlayer p) {
        for (int i = 0; i < m.getOffers().size(); i++) {
            if (triedOffers.contains(i)) continue;
            MerchantOffer o = m.getOffers().get(i);
            if (!spec.matches(o) || o.isOutOfStock()) continue;
            if (available(p, m, spec.costA()) < o.getCostA().getCount()) continue;
            if (spec.costB() != null && available(p, m, spec.costB()) < o.getCostB().getCount()) continue;
            return i;
        }
        return -1;
    }

    /** Switches to the next matching affordable offer in the same open trade window, if one exists. */
    private boolean advanceOffer(MerchantMenu m, LocalPlayer p) {
        traded += offerTraded;
        offerTraded = 0;
        if (offerIndex >= 0) triedOffers.add(offerIndex);
        if (rounds >= MAX_ROUNDS) return false;
        int next = pick(m, p);
        if (next < 0) return false;
        offerIndex = next;
        MerchantOffer no = m.getOffers().get(offerIndex);
        gotItem = no.getResult().getItem();
        usesBefore = no.getUses();
        timer = 0;
        return true;
    }

    private void showDetail(MerchantMenu m, MerchantOffer o) {
        ItemStack a = o.getCostA();
        ItemStack b = o.getCostB();
        String cost = a.getCount() + " " + ChestOp.name(a.getItem())
                + (b.isEmpty() ? "" : " + " + b.getCount() + " " + ChestOp.name(b.getItem()));
        HeadlessContainers.setDetail(cost + " -> " + o.getResult().getCount() + " "
                + ChestOp.name(o.getResult().getItem()) + "  (" + o.getUses() + "/" + o.getMaxUses() + ", got " + gotTotal + ")");
    }

    /**
     * Close enough to talk to it. No line of sight is needed (the server does not check it): a villager behind glass or
     * its workstation is still in reach.
     */
    private static boolean inReach(LocalPlayer p, Villager v) {
        return p.isWithinEntityInteractionRange(v, 0.0);
    }

    /** Turns the player (not the user's camera, see FreeLook) toward the villager's head. */
    private static void aimAt(LocalPlayer p, Villager v) {
        Vec3 eye = p.getEyePosition();
        Vec3 to = v.getEyePosition();
        double dx = to.x - eye.x, dy = to.y - eye.y, dz = to.z - eye.z;
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) -(Mth.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * (180.0 / Math.PI));
        BodyController.INSTANCE.aimSmooth(p, yaw, pitch);
    }

    private void end(String why) {
        if (pathing) {
            EngineSelector.current().cancel();
            pathing = false;
        }
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null && p.containerMenu instanceof MerchantMenu) p.closeContainer();
        if (breakBefore != null) { dev.buildtools.Api.setOwnBreak(breakBefore); breakBefore = null; }
        if (placeBefore != null) { EngineSelector.current().setAllowPlace(placeBefore); placeBefore = null; }
        failure = why;
        state = State.IDLE;
        goalAt = null;
        xpGoal = null;
        if (why == null && gotTotal > 0) Util.msg("Traded with the " + who + ": got " + gotTotal + " " + gotName() + (xp() > 0 ? " and " + xp() + " XP" : "") + (soldOut ? " (sold out)." : "."));
    }
}

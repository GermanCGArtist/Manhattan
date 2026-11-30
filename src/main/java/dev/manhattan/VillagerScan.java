package dev.manhattan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Finds the villagers in an area and remembers, per villager and item, what their trade window showed the last time
 * it was open: whether they buy that item at all, and when that offer was sold out. A sold-out villager is skipped
 * until {@link #RECHECK_TICKS} have passed (villagers restock at their workstation up to twice a day); one that does
 * not buy the item is skipped for {@link #NO_OFFER_TICKS} (it may level up and learn the trade).
 */
final class VillagerScan {
    private VillagerScan() {}

    static final long RECHECK_TICKS = 20 * 120;
    static final long NO_OFFER_TICKS = 20 * 60 * 20;

    /** What a villager's window showed for one item. */
    private static final class Memo {
        boolean hasOffer;
        long seenAt;        // game time of the last look
        boolean soldOut;
    }

    private static final Map<UUID, Map<String, Memo>> memory = new HashMap<>();

    /** Every villager (with a profession, not a baby) standing inside the boxes of the area. */
    static List<Villager> inArea(List<int[]> boxes) {
        Minecraft mc = Minecraft.getInstance();
        List<Villager> out = new ArrayList<>();
        if (mc == null || mc.level == null || boxes == null) return out;
        for (int[] b : boxes) {
            AABB box = new AABB(Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                    Math.max(b[0], b[3]) + 1, Math.max(b[1], b[4]) + 1, Math.max(b[2], b[5]) + 1);
            for (Villager v : mc.level.getEntitiesOfClass(Villager.class, box, e -> e.isAlive() && !e.isBaby())) {
                if (!out.contains(v)) out.add(v);
            }
        }
        return out;
    }

    /**
     * The villagers worth visiting for selling {@code item} (null = every villager): not known to lack the trade, not
     * seen sold out lately. Nearest first.
     */
    static List<Villager> candidates(List<int[]> boxes, Item item) {
        return candidates(boxes, item == null ? null : TradeSpec.sellOnly(item));
    }

    /**
     * The villagers worth visiting for {@code spec} (null = every villager): not known to lack the trade, not seen
     * sold out lately. Nearest first.
     */
    static List<Villager> candidates(List<int[]> boxes, TradeSpec spec) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc == null ? null : mc.player;
        long now = mc == null || mc.level == null ? 0 : mc.level.getGameTime();
        String key = spec == null ? null : spec.cacheKey();
        List<Villager> out = new ArrayList<>();
        for (Villager v : inArea(boxes)) {
            if (key != null) {
                Memo m = memo(v.getUUID(), key, false);
                if (m != null && !m.hasOffer && now - m.seenAt < NO_OFFER_TICKS) continue;
                if (m != null && m.hasOffer && m.soldOut && now - m.seenAt < RECHECK_TICKS) continue;
            }
            out.add(v);
        }
        if (p != null) out.sort(Comparator.comparingDouble(v -> v.distanceToSqr(p)));
        return out;
    }

    /** True when the area has villagers that buy {@code item} and every one of them was seen sold out lately. */
    static boolean allSoldOut(List<int[]> boxes, Item item) {
        return item != null && allSoldOut(boxes, TradeSpec.sellOnly(item));
    }

    /** True when the area has villagers with a matching offer for {@code spec} and every one was seen sold out lately. */
    static boolean allSoldOut(List<int[]> boxes, TradeSpec spec) {
        if (spec == null) return false;
        String key = spec.cacheKey();
        boolean anyBuyer = false;
        for (Villager v : inArea(boxes)) {
            Memo m = memo(v.getUUID(), key, false);
            if (m == null) return false;   // not looked at yet
            if (m.hasOffer) anyBuyer = true;
        }
        return anyBuyer && candidates(boxes, spec).isEmpty();
    }

    /** Notes what an open trade window shows for {@code item}. */
    static void note(UUID villager, Item item, MerchantOffers offers) {
        if (item != null) note(villager, TradeSpec.sellOnly(item), offers);
    }

    /** Notes what an open trade window shows for {@code spec}. */
    static void note(UUID villager, TradeSpec spec, MerchantOffers offers) {
        if (spec == null) return;
        Minecraft mc = Minecraft.getInstance();
        Memo m = memo(villager, spec.cacheKey(), true);
        m.seenAt = mc == null || mc.level == null ? 0 : mc.level.getGameTime();
        m.hasOffer = false;
        m.soldOut = true;
        for (MerchantOffer o : offers) {
            if (!spec.matches(o)) continue;
            m.hasOffer = true;
            if (!o.isOutOfStock()) m.soldOut = false;
        }
    }

    /** Forgets everything (a new world, or the script asks). */
    static void forget() {
        memory.clear();
    }

    private static Memo memo(UUID id, String key, boolean create) {
        Map<String, Memo> byKey = create ? memory.computeIfAbsent(id, k -> new HashMap<>()) : memory.get(id);
        if (byKey == null) return null;
        return create ? byKey.computeIfAbsent(key, k -> new Memo()) : byKey.get(key);
    }

    /** "armorer", "toolsmith" ... */
    static String profession(Villager v) {
        return v.getVillagerData().profession().unwrapKey().map(k -> k.identifier().getPath()).orElse("none");
    }

    static Villager byId(UUID id) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || id == null) return null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e instanceof Villager v && id.equals(v.getUUID()) && v.isAlive()) return v;
        }
        return null;
    }

    static String itemName(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    static BlockPos posOf(Villager v) {
        return v.blockPosition();
    }
}

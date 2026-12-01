package dev.manhattan;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * One chest job of a script: take(chest, "dirt", 64), take_upto(chest, "dirt", 512), put(chest, "dirt"), dump(chest).
 */
final class ChestOp {
    enum Kind { GET, PUT, DUMP }

    final String chest;    // how the chest is called in messages
    final Kind kind;
    final Item item;       // null for DUMP and for any food
    final boolean anyFood; // GET: every kind of good food counts (take(chest, "food", 16))
    final int count;       // -1 = all, 0 = one stack (get), otherwise that many
    final boolean topUp;   // get ... up to count
    final boolean soft;    // one chest of a list: nothing to take, or no room, is not a failure

    ChestOp(String chest, Kind kind, Item item, int count, boolean topUp) {
        this(chest, kind, item, count, topUp, false);
    }

    ChestOp(String chest, Kind kind, Item item, int count, boolean topUp, boolean soft) {
        this(chest, kind, item, count, topUp, soft, false);
    }

    /** take(chest, "food", n): any good food (see {@link #isGoodFood}), as many as {@code count} in all. */
    static ChestOp anyFood(String chest, int count, boolean topUp) {
        return new ChestOp(chest, Kind.GET, null, count, topUp, false, true);
    }

    private ChestOp(String chest, Kind kind, Item item, int count, boolean topUp, boolean soft, boolean anyFood) {
        this.anyFood = anyFood;
        this.soft = soft;
        this.chest = chest;
        this.kind = kind;
        this.item = item;
        this.count = count;
        this.topUp = topUp;
    }

    static Item itemOf(String word) {
        String w = word.toLowerCase().trim();
        Identifier id = Identifier.tryParse(w.contains(":") ? w : "minecraft:" + w);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return null;
        Item item = BuiltInRegistries.ITEM.getValue(id);
        return item == Items.AIR ? null : item;
    }

    /** Food a mob drops or that makes you sick: never taken as food, never kept by a dump. */
    static final java.util.Set<String> JUNK_FOOD = java.util.Set.of(
            "rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish", "chicken");

    /** Edible and not junk (rotten flesh, spider eyes, raw chicken ...). */
    static boolean isGoodFood(ItemStack st) {
        return !st.isEmpty() && st.has(net.minecraft.core.component.DataComponents.FOOD)
                && !JUNK_FOOD.contains(BuiltInRegistries.ITEM.getKey(st.getItem()).getPath());
    }

    /** Whether a stack is what this op moves. */
    boolean matches(ItemStack st) {
        return anyFood ? isGoodFood(st) : item != null && st.is(item);
    }

    /** The item for messages: "bread", or "food" for any food. */
    String itemName() {
        return anyFood ? "food" : name(item);
    }

    String describe() {
        return switch (kind) {
            case GET -> "take " + (topUp ? "up to " + count : count < 0 ? "all" : count == 0 ? "a stack of" : count) + " " + itemName() + " from " + chest;
            case PUT -> "put " + (count < 0 ? "all" : count) + " " + itemName() + " into " + chest;
            case DUMP -> "empty the inventory (keeping the wanted tools, good food and the keep rules) into " + chest;
        };
    }

    static String name(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).getPath();
    }
}

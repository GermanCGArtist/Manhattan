package dev.manhattan;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Catalog of all 13 vanilla villager professions, common trades, enchantments, and 3x3 storage block pairs.
 */
public final class VillagerTradeCatalog {

    public record TradeEntry(
            String id,
            String profession,
            String label,
            String costA,
            String costB,
            String result,
            boolean enchantable,
            int tier
    ) {}

    private static final List<String> PROFESSIONS = List.of(
            "armorer",
            "butcher",
            "cartographer",
            "cleric",
            "farmer",
            "fisherman",
            "fletcher",
            "leatherworker",
            "librarian",
            "mason",
            "shepherd",
            "toolsmith",
            "weaponsmith"
    );

    private static final List<String> ENCHANTMENTS = List.of(
            "mending",
            "unbreaking",
            "efficiency",
            "fortune",
            "silk_touch",
            "sharpness",
            "smite",
            "looting",
            "protection",
            "feather_falling",
            "depth_strider",
            "respiration",
            "aqua_affinity",
            "power",
            "infinity",
            "flame",
            "punch",
            "thorns",
            "fire_aspect",
            "knockback",
            "sweeping_edge",
            "frost_walker",
            "soul_speed",
            "swift_sneak"
    );

    private static final List<TradeEntry> ENTRIES;
    private static final Map<String, TradeEntry> BY_ID;
    private static final Map<String, String> ITEM_TO_BLOCK;
    private static final Map<String, String> BLOCK_TO_ITEM;

    static {
        List<TradeEntry> list = new ArrayList<>();
        // Armorer
        list.add(new TradeEntry("armorer:coal->emerald", "armorer", "Sell Coal -> Emerald", "coal", "", "emerald", false, 1));
        list.add(new TradeEntry("armorer:iron_ingot->emerald", "armorer", "Sell Iron Ingot -> Emerald", "iron_ingot", "", "emerald", false, 2));
        list.add(new TradeEntry("armorer:lava_bucket->emerald", "armorer", "Sell Lava Bucket -> Emerald", "lava_bucket", "", "emerald", false, 3));
        list.add(new TradeEntry("armorer:diamond->emerald", "armorer", "Sell Diamond -> Emerald", "diamond", "", "emerald", false, 4));
        list.add(new TradeEntry("armorer:emerald->diamond_boots", "armorer", "Buy Diamond Boots", "emerald", "", "diamond_boots", true, 4));
        list.add(new TradeEntry("armorer:emerald->diamond_leggings", "armorer", "Buy Diamond Leggings", "emerald", "", "diamond_leggings", true, 4));
        list.add(new TradeEntry("armorer:emerald->diamond_chestplate", "armorer", "Buy Diamond Chestplate", "emerald", "", "diamond_chestplate", true, 5));
        list.add(new TradeEntry("armorer:emerald->diamond_helmet", "armorer", "Buy Diamond Helmet", "emerald", "", "diamond_helmet", true, 5));

        // Butcher
        list.add(new TradeEntry("butcher:chicken->emerald", "butcher", "Sell Raw Chicken -> Emerald", "chicken", "", "emerald", false, 1));
        list.add(new TradeEntry("butcher:porkchop->emerald", "butcher", "Sell Raw Porkchop -> Emerald", "porkchop", "", "emerald", false, 1));
        list.add(new TradeEntry("butcher:coal->emerald", "butcher", "Sell Coal -> Emerald", "coal", "", "emerald", false, 2));
        list.add(new TradeEntry("butcher:kelp->emerald", "butcher", "Sell Dried Kelp Block -> Emerald", "dried_kelp_block", "", "emerald", false, 4));
        list.add(new TradeEntry("butcher:sweet_berries->emerald", "butcher", "Sell Sweet Berries -> Emerald", "sweet_berries", "", "emerald", false, 5));
        list.add(new TradeEntry("butcher:emerald->cooked_porkchop", "butcher", "Buy Cooked Porkchop", "emerald", "", "cooked_porkchop", false, 2));

        // Cartographer
        list.add(new TradeEntry("cartographer:paper->emerald", "cartographer", "Sell Paper -> Emerald", "paper", "", "emerald", false, 1));
        list.add(new TradeEntry("cartographer:glass_pane->emerald", "cartographer", "Sell Glass Pane -> Emerald", "glass_pane", "", "emerald", false, 3));
        list.add(new TradeEntry("cartographer:compass->emerald", "cartographer", "Sell Compass -> Emerald", "compass", "", "emerald", false, 4));
        list.add(new TradeEntry("cartographer:emerald->item_frame", "cartographer", "Buy Item Frame", "emerald", "", "item_frame", false, 4));

        // Cleric
        list.add(new TradeEntry("cleric:rotten_flesh->emerald", "cleric", "Sell Rotten Flesh -> Emerald", "rotten_flesh", "", "emerald", false, 1));
        list.add(new TradeEntry("cleric:gold_ingot->emerald", "cleric", "Sell Gold Ingot -> Emerald", "gold_ingot", "", "emerald", false, 2));
        list.add(new TradeEntry("cleric:scute->emerald", "cleric", "Sell Turtle Scute -> Emerald", "turtle_scute", "", "emerald", false, 4));
        list.add(new TradeEntry("cleric:nether_wart->emerald", "cleric", "Sell Nether Wart -> Emerald", "nether_wart", "", "emerald", false, 5));
        list.add(new TradeEntry("cleric:emerald->redstone", "cleric", "Buy Redstone", "emerald", "", "redstone", false, 1));
        list.add(new TradeEntry("cleric:emerald->lapis_lazuli", "cleric", "Buy Lapis Lazuli", "emerald", "", "lapis_lazuli", false, 2));
        list.add(new TradeEntry("cleric:emerald->ender_pearl", "cleric", "Buy Ender Pearl", "emerald", "", "ender_pearl", false, 4));
        list.add(new TradeEntry("cleric:emerald->experience_bottle", "cleric", "Buy Bottle o' Enchanting", "emerald", "", "experience_bottle", false, 5));

        // Farmer
        list.add(new TradeEntry("farmer:wheat->emerald", "farmer", "Sell Wheat -> Emerald", "wheat", "", "emerald", false, 1));
        list.add(new TradeEntry("farmer:potato->emerald", "farmer", "Sell Potato -> Emerald", "potato", "", "emerald", false, 1));
        list.add(new TradeEntry("farmer:carrot->emerald", "farmer", "Sell Carrot -> Emerald", "carrot", "", "emerald", false, 1));
        list.add(new TradeEntry("farmer:beetroot->emerald", "farmer", "Sell Beetroot -> Emerald", "beetroot", "", "emerald", false, 1));
        list.add(new TradeEntry("farmer:pumpkin->emerald", "farmer", "Sell Pumpkin -> Emerald", "pumpkin", "", "emerald", false, 2));
        list.add(new TradeEntry("farmer:melon->emerald", "farmer", "Sell Melon -> Emerald", "melon", "", "emerald", false, 3));
        list.add(new TradeEntry("farmer:emerald->bread", "farmer", "Buy Bread", "emerald", "", "bread", false, 1));
        list.add(new TradeEntry("farmer:emerald->golden_carrot", "farmer", "Buy Golden Carrot", "emerald", "", "golden_carrot", false, 5));

        // Fisherman
        list.add(new TradeEntry("fisherman:string->emerald", "fisherman", "Sell String -> Emerald", "string", "", "emerald", false, 1));
        list.add(new TradeEntry("fisherman:coal->emerald", "fisherman", "Sell Coal -> Emerald", "coal", "", "emerald", false, 1));
        list.add(new TradeEntry("fisherman:cod->emerald", "fisherman", "Sell Raw Cod -> Emerald", "cod", "", "emerald", false, 2));
        list.add(new TradeEntry("fisherman:salmon->emerald", "fisherman", "Sell Raw Salmon -> Emerald", "salmon", "", "emerald", false, 3));
        list.add(new TradeEntry("fisherman:tropical_fish->emerald", "fisherman", "Sell Tropical Fish -> Emerald", "tropical_fish", "", "emerald", false, 4));

        // Fletcher
        list.add(new TradeEntry("fletcher:stick->emerald", "fletcher", "Sell Stick -> Emerald", "stick", "", "emerald", false, 1));
        list.add(new TradeEntry("fletcher:flint->emerald", "fletcher", "Sell Flint -> Emerald", "flint", "", "emerald", false, 2));
        list.add(new TradeEntry("fletcher:string->emerald", "fletcher", "Sell String -> Emerald", "string", "", "emerald", false, 3));
        list.add(new TradeEntry("fletcher:feather->emerald", "fletcher", "Sell Feather -> Emerald", "feather", "", "emerald", false, 4));
        list.add(new TradeEntry("fletcher:emerald->arrow", "fletcher", "Buy Arrow", "emerald", "", "arrow", false, 1));

        // Leatherworker
        list.add(new TradeEntry("leatherworker:leather->emerald", "leatherworker", "Sell Leather -> Emerald", "leather", "", "emerald", false, 1));
        list.add(new TradeEntry("leatherworker:flint->emerald", "leatherworker", "Sell Flint -> Emerald", "flint", "", "emerald", false, 2));
        list.add(new TradeEntry("leatherworker:rabbit_hide->emerald", "leatherworker", "Sell Rabbit Hide -> Emerald", "rabbit_hide", "", "emerald", false, 3));
        list.add(new TradeEntry("leatherworker:scute->emerald", "leatherworker", "Sell Turtle Scute -> Emerald", "turtle_scute", "", "emerald", false, 4));
        list.add(new TradeEntry("leatherworker:emerald->saddle", "leatherworker", "Buy Saddle", "emerald", "", "saddle", false, 5));

        // Librarian
        list.add(new TradeEntry("librarian:paper->emerald", "librarian", "Sell Paper -> Emerald", "paper", "", "emerald", false, 1));
        list.add(new TradeEntry("librarian:book->emerald", "librarian", "Sell Book -> Emerald", "book", "", "emerald", false, 2));
        list.add(new TradeEntry("librarian:ink_sac->emerald", "librarian", "Sell Ink Sac -> Emerald", "ink_sac", "", "emerald", false, 3));
        list.add(new TradeEntry("librarian:writable_book->emerald", "librarian", "Sell Book and Quill -> Emerald", "writable_book", "", "emerald", false, 4));
        list.add(new TradeEntry("librarian:emerald+book->enchanted_book", "librarian", "Buy Enchanted Book", "emerald", "book", "enchanted_book", true, 1));
        list.add(new TradeEntry("librarian:emerald->bookshelf", "librarian", "Buy Bookshelf", "emerald", "", "bookshelf", false, 1));
        list.add(new TradeEntry("librarian:emerald->glass", "librarian", "Buy Glass", "emerald", "", "glass", false, 3));
        list.add(new TradeEntry("librarian:emerald->name_tag", "librarian", "Buy Name Tag", "emerald", "", "name_tag", false, 5));

        // Mason
        list.add(new TradeEntry("mason:clay_ball->emerald", "mason", "Sell Clay -> Emerald", "clay_ball", "", "emerald", false, 1));
        list.add(new TradeEntry("mason:stone->emerald", "mason", "Sell Stone -> Emerald", "stone", "", "emerald", false, 2));
        list.add(new TradeEntry("mason:granite->emerald", "mason", "Sell Granite -> Emerald", "granite", "", "emerald", false, 3));
        list.add(new TradeEntry("mason:andesite->emerald", "mason", "Sell Andesite -> Emerald", "andesite", "", "emerald", false, 3));
        list.add(new TradeEntry("mason:diorite->emerald", "mason", "Sell Diorite -> Emerald", "diorite", "", "emerald", false, 3));
        list.add(new TradeEntry("mason:quartz->emerald", "mason", "Sell Nether Quartz -> Emerald", "quartz", "", "emerald", false, 4));
        list.add(new TradeEntry("mason:emerald->quartz_block", "mason", "Buy Quartz Block", "emerald", "", "quartz_block", false, 5));

        // Shepherd
        list.add(new TradeEntry("shepherd:white_wool->emerald", "shepherd", "Sell White Wool -> Emerald", "white_wool", "", "emerald", false, 1));
        list.add(new TradeEntry("shepherd:white_dye->emerald", "shepherd", "Sell White Dye -> Emerald", "white_dye", "", "emerald", false, 2));
        list.add(new TradeEntry("shepherd:emerald->painting", "shepherd", "Buy Painting", "emerald", "", "painting", false, 5));

        // Toolsmith
        list.add(new TradeEntry("toolsmith:coal->emerald", "toolsmith", "Sell Coal -> Emerald", "coal", "", "emerald", false, 1));
        list.add(new TradeEntry("toolsmith:iron_ingot->emerald", "toolsmith", "Sell Iron Ingot -> Emerald", "iron_ingot", "", "emerald", false, 2));
        list.add(new TradeEntry("toolsmith:flint->emerald", "toolsmith", "Sell Flint -> Emerald", "flint", "", "emerald", false, 3));
        list.add(new TradeEntry("toolsmith:diamond->emerald", "toolsmith", "Sell Diamond -> Emerald", "diamond", "", "emerald", false, 4));
        list.add(new TradeEntry("toolsmith:emerald->diamond_axe", "toolsmith", "Buy Diamond Axe", "emerald", "", "diamond_axe", true, 4));
        list.add(new TradeEntry("toolsmith:emerald->diamond_shovel", "toolsmith", "Buy Diamond Shovel", "emerald", "", "diamond_shovel", true, 4));
        list.add(new TradeEntry("toolsmith:emerald->diamond_pickaxe", "toolsmith", "Buy Diamond Pickaxe", "emerald", "", "diamond_pickaxe", true, 5));

        // Weaponsmith
        list.add(new TradeEntry("weaponsmith:coal->emerald", "weaponsmith", "Sell Coal -> Emerald", "coal", "", "emerald", false, 1));
        list.add(new TradeEntry("weaponsmith:iron_ingot->emerald", "weaponsmith", "Sell Iron Ingot -> Emerald", "iron_ingot", "", "emerald", false, 2));
        list.add(new TradeEntry("weaponsmith:flint->emerald", "weaponsmith", "Sell Flint -> Emerald", "flint", "", "emerald", false, 3));
        list.add(new TradeEntry("weaponsmith:diamond->emerald", "weaponsmith", "Sell Diamond -> Emerald", "diamond", "", "emerald", false, 4));
        list.add(new TradeEntry("weaponsmith:emerald->diamond_sword", "weaponsmith", "Buy Diamond Sword", "emerald", "", "diamond_sword", true, 5));
        list.add(new TradeEntry("weaponsmith:emerald->diamond_axe", "weaponsmith", "Buy Diamond Axe", "emerald", "", "diamond_axe", true, 4));

        ENTRIES = List.copyOf(list);
        Map<String, TradeEntry> map = new LinkedHashMap<>();
        for (TradeEntry e : ENTRIES) {
            map.put(e.id(), e);
        }
        BY_ID = Map.copyOf(map);

        Map<String, String> i2b = new LinkedHashMap<>();
        i2b.put("iron_ingot", "iron_block");
        i2b.put("emerald", "emerald_block");
        i2b.put("gold_ingot", "gold_block");
        i2b.put("diamond", "diamond_block");
        i2b.put("redstone", "redstone_block");
        i2b.put("lapis_lazuli", "lapis_block");
        i2b.put("coal", "coal_block");
        i2b.put("netherite_ingot", "netherite_block");
        ITEM_TO_BLOCK = Map.copyOf(i2b);

        Map<String, String> b2i = new LinkedHashMap<>();
        for (var e : i2b.entrySet()) {
            b2i.put(e.getValue(), e.getKey());
        }
        BLOCK_TO_ITEM = Map.copyOf(b2i);
    }

    private VillagerTradeCatalog() {}

    public static List<String> professions() {
        return PROFESSIONS;
    }

    public static String professionDisplayName(String profession) {
        if (profession == null || profession.isBlank()) return "All";
        String lower = profession.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(lower)) return "All";
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    public static List<TradeEntry> tradesFor(String profession) {
        if (profession == null || profession.isBlank() || "all".equalsIgnoreCase(profession.trim())) {
            return ENTRIES;
        }
        String p = profession.trim().toLowerCase(Locale.ROOT);
        List<TradeEntry> out = new ArrayList<>();
        for (TradeEntry e : ENTRIES) {
            if (e.profession().equals(p)) out.add(e);
        }
        return out;
    }

    public static TradeEntry byId(String id) {
        if (id == null) return null;
        return BY_ID.get(id);
    }

    public static List<String> commonEnchantments() {
        return ENCHANTMENTS;
    }

    public static String storageBlockOf(String item) {
        if (item == null || item.isBlank()) return null;
        return ITEM_TO_BLOCK.get(item.trim().toLowerCase(Locale.ROOT));
    }

    public static String itemOfBlock(String block) {
        if (block == null || block.isBlank()) return null;
        return BLOCK_TO_ITEM.get(block.trim().toLowerCase(Locale.ROOT));
    }
}

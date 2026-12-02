package dev.westside.recipe;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The recipes Westside knows, by what they make. The server's own list (sent by the fleet server companion, see
 * {@link #setServerRecipes}) wins; without it a built-in table of vanilla recipes is used. The client cannot read the
 * server's recipes by itself (the recipe book only holds unlocked ones), so the table is the fallback.
 */
public final class Recipes {
    private Recipes() {}

    private static Map<String, List<Recipe>> builtin;
    private static volatile Map<String, List<Recipe>> server;

    /** Every known recipe by output id; the server's list when the companion sent one. */
    public static Map<String, List<Recipe>> byOutput() {
        Map<String, List<Recipe>> s = server;
        if (s != null && !s.isEmpty()) return s;
        if (builtin == null) builtin = buildBuiltin();
        return builtin;
    }

    public static boolean fromServer() {
        Map<String, List<Recipe>> s = server;
        return s != null && !s.isEmpty();
    }

    /** The companion's recipe list (null = forget it, back to the built-in table). */
    public static void setServerRecipes(List<Recipe> list) {
        if (list == null) { server = null; return; }
        Map<String, List<Recipe>> m = new HashMap<>();
        for (Recipe r : list) m.computeIfAbsent(r.output(), k -> new ArrayList<>()).add(r);
        server = m;
    }

    /** Storage blocks: block id -> item id (9 items each), for compact(). */
    public static Map<String, String> storageBlocks() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String[] p : STORAGE) m.put(id(p[0]), id(p[1]));
        return m;
    }

    // ------------------------------------------------------------------ the built-in table

    private static final String[][] STORAGE = {
            {"iron_block", "iron_ingot"}, {"gold_block", "gold_ingot"}, {"emerald_block", "emerald"},
            {"diamond_block", "diamond"}, {"redstone_block", "redstone"}, {"lapis_block", "lapis_lazuli"},
            {"coal_block", "coal"}, {"netherite_block", "netherite_ingot"}, {"copper_block", "copper_ingot"},
            {"raw_iron_block", "raw_iron"}, {"raw_gold_block", "raw_gold"}, {"raw_copper_block", "raw_copper"},
            {"slime_block", "slime_ball"}, {"bone_block", "bone_meal"}, {"hay_block", "wheat"},
            {"dried_kelp_block", "dried_kelp"},
    };

    private static String id(String path) {
        return path.contains(":") ? path : "minecraft:" + path;
    }

    private static boolean exists(String path) {
        Identifier i = Identifier.tryParse(id(path));
        return i != null && BuiltInRegistries.ITEM.containsKey(i) && BuiltInRegistries.ITEM.getValue(i) != Items.AIR;
    }

    private static Set<String> one(String path) {
        return Set.of(id(path));
    }

    private static Set<String> any(String... paths) {
        Set<String> s = new LinkedHashSet<>();
        for (String p : paths) if (exists(p)) s.add(id(p));
        return s;
    }

    private static final class Table {
        final Map<String, List<Recipe>> m = new HashMap<>();

        void add(Recipe r) {
            m.computeIfAbsent(r.output(), k -> new ArrayList<>()).add(r);
        }

        /** Shaped from rows ("PPP", "CIC", "CRC"), key char -> ingredient. */
        void shaped(String out, int count, Map<Character, Set<String>> key, String... rows) {
            if (!exists(out)) return;
            List<Set<String>> cells = new ArrayList<>();
            for (String r : rows) for (char c : r.toCharArray()) cells.add(c == ' ' ? null : key.get(c));
            for (Set<String> c : cells) if (c != null && c.isEmpty()) return;   // an item this version lacks
            add(Recipe.shaped(id(out), count, rows[0].length(), cells, "builtin"));
        }

        @SafeVarargs
        final void shapeless(String out, int count, Set<String>... cells) {
            if (!exists(out)) return;
            for (Set<String> c : cells) if (c.isEmpty()) return;
            add(Recipe.shapeless(id(out), count, List.of(cells), "builtin"));
        }
    }

    private static Map<String, List<Recipe>> buildBuiltin() {
        Table t = new Table();
        for (String[] p : STORAGE) {
            if (!exists(p[0]) || !exists(p[1])) continue;
            t.shapeless(p[1], 9, one(p[0]));
            Set<String> I = one(p[1]);
            t.shaped(p[0], 1, Map.of('I', I), "III", "III", "III");
        }
        t.shaped("iron_ingot", 1, Map.of('N', one("iron_nugget")), "NNN", "NNN", "NNN");
        t.shaped("gold_ingot", 1, Map.of('N', one("gold_nugget")), "NNN", "NNN", "NNN");
        t.shapeless("iron_nugget", 9, one("iron_ingot"));
        t.shapeless("gold_nugget", 9, one("gold_ingot"));
        t.shapeless("netherite_ingot", 1, one("netherite_scrap"), one("netherite_scrap"), one("netherite_scrap"), one("netherite_scrap"),
                one("gold_ingot"), one("gold_ingot"), one("gold_ingot"), one("gold_ingot"));

        // wood: planks from any log of their wood, the rest from any planks
        Set<String> planks = new LinkedHashSet<>();
        for (var key : BuiltInRegistries.ITEM.keySet()) {
            if (!key.getNamespace().equals("minecraft") || !key.getPath().endsWith("_planks")) continue;
            String wood = key.getPath().substring(0, key.getPath().length() - "_planks".length());
            planks.add(key.toString());
            Set<String> logs = new LinkedHashSet<>();
            for (String form : new String[]{"%s_log", "%s_wood", "%s_stem", "%s_hyphae", "%s_block"}) {
                for (String n : new String[]{form.formatted(wood), "stripped_" + form.formatted(wood)}) {
                    if (exists(n)) logs.add(id(n));
                }
            }
            if (!logs.isEmpty()) t.shapeless(key.getPath(), wood.equals("bamboo") ? 2 : 4, logs);
        }
        Set<String> P = planks, S = one("stick"), R = one("redstone"), I = one("iron_ingot");
        Set<String> C = any("cobblestone", "cobbled_deepslate", "blackstone");
        Set<String> K = one("cobblestone"), Q = one("quartz"), T = one("string");
        t.shaped("stick", 4, Map.of('P', P), "P", "P");
        t.shaped("crafting_table", 1, Map.of('P', P), "PP", "PP");
        t.shaped("chest", 1, Map.of('P', P), "PPP", "P P", "PPP");
        t.shaped("barrel", 1, Map.of('P', P, 'L', any("oak_slab", "spruce_slab", "birch_slab", "jungle_slab", "acacia_slab", "dark_oak_slab", "mangrove_slab", "cherry_slab", "bamboo_slab", "crimson_slab", "warped_slab", "pale_oak_slab")), "PLP", "P P", "PLP");
        t.shaped("torch", 4, Map.of('C', any("coal", "charcoal"), 'S', S), "C", "S");
        t.shaped("furnace", 1, Map.of('C', C), "CCC", "C C", "CCC");
        t.shaped("bow", 1, Map.of('S', S, 'T', T), " ST", "S T", " ST");
        t.shaped("dispenser", 1, Map.of('C', K, 'B', one("bow"), 'R', R), "CCC", "CBC", "CRC");
        t.shaped("dropper", 1, Map.of('C', K, 'R', R), "CCC", "C C", "CRC");
        t.shaped("hopper", 1, Map.of('I', I, 'H', one("chest")), "I I", "IHI", " I ");
        t.shaped("piston", 1, Map.of('P', P, 'C', C, 'I', I, 'R', R), "PPP", "CIC", "CRC");
        t.shaped("sticky_piston", 1, Map.of('S', one("slime_ball"), 'P', one("piston")), "S", "P");
        t.shaped("note_block", 1, Map.of('P', P, 'R', R), "PPP", "PRP", "PPP");
        t.shaped("observer", 1, Map.of('K', K, 'R', R, 'Q', Q), "KKK", "RRQ", "KKK");
        t.shaped("redstone_torch", 1, Map.of('R', R, 'S', S), "R", "S");
        t.shaped("repeater", 1, Map.of('T', one("redstone_torch"), 'R', R, 'X', one("stone")), "TRT", "XXX");
        t.shaped("comparator", 1, Map.of('T', one("redstone_torch"), 'Q', Q, 'X', one("stone")), " T ", "TQT", "XXX");
        t.shaped("lever", 1, Map.of('S', S, 'C', K), "S", "C");
        t.shaped("rail", 16, Map.of('I', I, 'S', S), "I I", "ISI", "I I");
        t.shaped("powered_rail", 6, Map.of('G', one("gold_ingot"), 'S', S, 'R', R), "G G", "GSG", "GRG");
        t.shaped("iron_bars", 16, Map.of('I', I), "III", "III");
        t.shaped("bucket", 1, Map.of('I', I), "I I", " I ");
        t.shaped("glass_pane", 16, Map.of('G', one("glass")), "GGG", "GGG");
        t.shaped("ladder", 3, Map.of('S', S), "S S", "SSS", "S S");
        t.shaped("paper", 3, Map.of('C', one("sugar_cane")), "CCC");
        t.shapeless("book", 1, one("paper"), one("paper"), one("paper"), one("leather"));
        t.shaped("bookshelf", 1, Map.of('P', P, 'B', one("book")), "PPP", "BBB", "PPP");
        t.shaped("stone_bricks", 4, Map.of('S', one("stone")), "SS", "SS");
        t.shapeless("sugar", 1, one("sugar_cane"));
        t.shapeless("bone_meal", 3, one("bone"));
        t.shaped("tnt", 1, Map.of('G', one("gunpowder"), 'S', any("sand", "red_sand")), "GSG", "SGS", "GSG");
        return t.m;
    }

    /** The item of an id, or null. */
    public static Item item(String id) {
        Identifier i = Identifier.tryParse(id(id));
        if (i == null || !BuiltInRegistries.ITEM.containsKey(i)) return null;
        Item it = BuiltInRegistries.ITEM.getValue(i);
        return it == Items.AIR ? null : it;
    }

    public static String idOf(Item it) {
        return BuiltInRegistries.ITEM.getKey(it).toString();
    }
}

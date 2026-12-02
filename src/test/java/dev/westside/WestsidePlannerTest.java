package dev.westside;

import dev.westside.own.Ledger;
import dev.westside.plan.Chain;
import dev.westside.plan.CraftPlanner;
import dev.westside.plan.CraftPlanner.Plan;
import dev.westside.recipe.Recipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Offline tests for the Westside craft planner and ledger (gradlew westsideTest). */
public class WestsidePlannerTest {
    private static int passes = 0;

    private static void eq(String name, Object actual, Object expected) {
        if (!java.util.Objects.equals(actual, expected)) throw new AssertionError("FAIL [" + name + "]: expected <" + expected + "> but got <" + actual + ">");
        passes++;
    }

    private static void ok(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAIL [" + name + "]");
        passes++;
    }

    private static Set<String> one(String id) {
        return Set.of("minecraft:" + id);
    }

    private static String id(String s) {
        return "minecraft:" + s;
    }

    /** A shaped recipe from rows like "PPP", "CIC" and a key char -> item. */
    private static Recipe shaped(String out, int count, Map<Character, Set<String>> key, String... rows) {
        List<Set<String>> cells = new ArrayList<>();
        for (String r : rows) for (char c : r.toCharArray()) cells.add(c == ' ' ? null : key.get(c));
        return Recipe.shaped(id(out), count, rows[0].length(), cells, "test");
    }

    private static Recipe shapeless(String out, int count, Set<String>... cells) {
        return Recipe.shapeless(id(out), count, Arrays.asList(cells), "test");
    }

    private static Map<String, Integer> m(Object... kv) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) out.put(id((String) kv[i]), (Integer) kv[i + 1]);
        return out;
    }

    private static final Map<String, List<Recipe>> R = new HashMap<>();
    private static final Map<String, Integer> STACK = new HashMap<>();

    private static void add(Recipe r) {
        R.computeIfAbsent(r.output(), k -> new ArrayList<>()).add(r);
    }

    private static int stack(String id) {
        return STACK.getOrDefault(id, 64);
    }

    /** The drawn chain: iron blocks and redstone blocks -> iron and redstone -> pistons -> sticky pistons. */
    private static void chainTests(Set<String> planks) {
        add(shaped("iron_ingot", 1, Map.of('N', one("iron_nugget")), "NNN", "NNN", "NNN"));
        add(shapeless("redstone", 9, one("redstone_block")));
        add(shaped("redstone_block", 1, Map.of('R', one("redstone")), "RRR", "RRR", "RRR"));
        add(shaped("piston", 1, Map.of('P', planks, 'C', one("cobblestone"), 'I', one("iron_ingot"), 'R', one("redstone")), "PPP", "CIC", "CRC"));
        add(shapeless("sticky_piston", 1, one("slime_ball"), one("piston")));

        Set<String> chain = new LinkedHashSet<>();
        for (String x : new String[]{"iron_block", "redstone_block", "iron_ingot", "redstone", "oak_planks", "cobblestone", "piston", "slime_ball", "sticky_piston"}) chain.add(id(x));
        eq("chain crafted", Chain.crafted(R, chain, id("sticky_piston")), Set.of(id("iron_ingot"), id("redstone"), id("piston"), id("sticky_piston")));
        List<Set<String>> rows = new ArrayList<>();
        for (List<String> r : Chain.rows(R, chain, id("sticky_piston"))) rows.add(new HashSet<>(r));
        eq("chain rows", rows, List.of(Set.of(id("iron_block"), id("redstone_block")),
                Set.of(id("iron_ingot"), id("redstone"), id("oak_planks"), id("cobblestone")),
                Set.of(id("piston"), id("slime_ball")), Set.of(id("sticky_piston"))));
        ok("piston edge", Chain.edges(R, chain, id("sticky_piston")).contains(new Chain.Edge(id("piston"), id("sticky_piston"))));
        ok("no spruce edge", Chain.edges(R, chain, id("sticky_piston")).stream().noneMatch(e -> e.from().equals(id("spruce_planks"))));

        Map<String, List<Recipe>> cut = Chain.restrict(R, chain, id("sticky_piston"));
        eq("iron only from blocks in the chain", cut.get(id("iron_ingot")).size(), 1);
        eq("planks cut to oak", cut.get(id("piston")).get(0).cells().get(0), Set.of(id("oak_planks")));
        ok("inputs are not crafted", !cut.containsKey(id("oak_planks")) && !cut.containsKey(id("iron_block")));
        CraftPlanner cp = new CraftPlanner(cut, WestsidePlannerTest::stack, Set.of());
        Plan sp = cp.plan(id("sticky_piston"), 9, Map.of(),
                m("iron_block", 5, "redstone_block", 5, "oak_planks", 64, "cobblestone", 64, "slime_ball", 9, "iron_nugget", 999));
        ok("sticky pistons feasible", sp.feasible());
        eq("one block of each", List.of(sp.fetch().get(id("iron_block")), sp.fetch().get(id("redstone_block"))), List.of(1, 1));
        ok("nuggets never fetched", !sp.fetch().containsKey(id("iron_nugget")));

        Set<String> noPiston = new LinkedHashSet<>(chain);
        noPiston.remove(id("piston"));
        eq("prune after removing piston", Chain.prune(R, noPiston, id("sticky_piston")), Set.of(id("sticky_piston")));
        Set<String> noIronBlock = new LinkedHashSet<>(chain);
        noIronBlock.remove(id("iron_block"));
        eq("prune keeps the rest", Chain.prune(R, noIronBlock, id("sticky_piston")).size(), 8);
        eq("alternatives to oak planks", Chain.alternatives(R, chain, id("sticky_piston"), id("oak_planks")), List.of(id("spruce_planks")));
        eq("expand piston", new HashSet<>(Chain.expand(R.get(id("piston")).get(0), Set.of(id("piston")), Chain::preferred)),
                Set.of(id("oak_planks"), id("cobblestone"), id("iron_ingot"), id("redstone")));
    }

    public static void main(String[] args) {
        // storage blocks both ways
        add(shapeless("gold_ingot", 9, one("gold_block")));
        add(shaped("gold_block", 1, Map.of('G', one("gold_ingot")), "GGG", "GGG", "GGG"));
        add(shapeless("netherite_ingot", 1, one("netherite_scrap"), one("netherite_scrap"), one("netherite_scrap"), one("netherite_scrap"),
                one("gold_ingot"), one("gold_ingot"), one("gold_ingot"), one("gold_ingot")));
        add(shaped("netherite_block", 1, Map.of('N', one("netherite_ingot")), "NNN", "NNN", "NNN"));
        add(shapeless("netherite_ingot", 9, one("netherite_block")));
        add(shaped("iron_block", 1, Map.of('I', one("iron_ingot")), "III", "III", "III"));
        add(shapeless("iron_ingot", 9, one("iron_block")));
        // wood, bows, dispensers
        Set<String> planks = Set.of(id("oak_planks"), id("spruce_planks"));
        add(shapeless("oak_planks", 4, one("oak_log")));
        add(shapeless("spruce_planks", 4, one("spruce_log")));
        add(shaped("stick", 4, Map.of('P', planks), "P", "P"));
        add(shaped("bow", 1, Map.of('S', one("stick"), 'T', one("string")), " ST", "S T", " ST"));
        add(shaped("dispenser", 1, Map.of('C', one("cobblestone"), 'B', one("bow"), 'R', one("redstone")), "CCC", "CBC", "CRC"));
        add(shaped("torch", 4, Map.of('C', one("coal"), 'S', one("stick")), "C", "S"));
        add(shapeless("honey_block", 1, one("honey_bottle"), one("honey_bottle"), one("honey_bottle"), one("honey_bottle"))
                .withRemainders(Map.of(id("honey_bottle"), id("glass_bottle"))));
        STACK.put(id("bow"), 1);
        STACK.put(id("honey_bottle"), 16);

        CraftPlanner pl = new CraftPlanner(R, WestsidePlannerTest::stack, Set.of());

        // multi-step: gold blocks -> ingots -> netherite ingots -> netherite block
        Plan nb = pl.plan(id("netherite_block"), 1, m("gold_block", 4, "netherite_scrap", 36), Map.of());
        ok("netherite feasible", nb.feasible());
        eq("netherite steps", nb.steps().stream().map(s -> s.recipe().output().substring(10) + "x" + s.crafts()).toList(),
                List.of("gold_ingotx4", "netherite_ingotx9", "netherite_blockx1"));
        eq("netherite nothing fetched", nb.fetch(), Map.of());

        // ... and from storage: fetched, not owned
        Plan nb2 = pl.plan(id("netherite_block"), 1, Map.of(), m("gold_ingot", 100, "netherite_scrap", 100));
        eq("netherite fetch", nb2.fetch(), m("gold_ingot", 36, "netherite_scrap", 36));

        // a storage-block loop never decompacts what it is making
        Plan ib = pl.plan(id("iron_block"), 1, m("iron_block", 1), Map.of());
        ok("no iron block from an iron block", !ib.feasible());
        eq("iron missing", ib.missing(), m("iron_ingot", 9));

        // count more than already held
        Plan nb3 = pl.plan(id("netherite_block"), 1, m("netherite_block", 2, "netherite_ingot", 9), Map.of());
        ok("held target does not count", nb3.feasible() && nb3.steps().size() == 1 && nb3.steps().get(0).crafts() == 1);

        // dispensers: bows do not stack, so a batch of 64 does not fit; the batch shrinks until it does
        Map<String, Integer> store = m("cobblestone", 10000, "redstone", 1000, "string", 3000, "oak_log", 1000);
        Plan full = pl.plan(id("dispenser"), 64, Map.of(), store);
        ok("64 dispensers possible", full.feasible());
        ok("64 dispensers overflow 27 slots", full.peakSlots() > 27);
        Plan b = pl.batch(id("dispenser"), 64, Map.of(), store, 27);
        ok("a dispenser batch fits", b != null && b.peakSlots() <= 27 && b.count() > 0 && b.count() < 64);
        ok("the batch is the biggest that fits", pl.plan(id("dispenser"), b.count() + 1, Map.of(), store).peakSlots() > 27);
        eq("bows per batch fetch string", b.fetch().get(id("string")), b.count() * 3);
        System.out.println("  dispenser batch for 27 free slots: " + b.count() + " (peak " + b.peakSlots() + ")");

        // sticks come four at a time: the leftovers are used, not crafted again
        Plan bows = pl.plan(id("bow"), 4, Map.of(), store);
        int stickCrafts = bows.steps().stream().filter(s -> s.recipe().output().equals(id("stick"))).mapToInt(CraftPlanner.Step::crafts).sum();
        eq("12 sticks = 3 crafts", stickCrafts, 3);

        // shortfall: craft what is possible
        Map<String, Integer> few = m("cobblestone", 70, "redstone", 1000, "string", 3000, "oak_log", 1000);
        eq("10 dispensers from 70 cobblestone", pl.maxPossible(id("dispenser"), 64, Map.of(), few), 10);
        Plan shortP = pl.plan(id("dispenser"), 64, Map.of(), few);
        eq("missing cobblestone", shortP.missing(), m("cobblestone", 64 * 7 - 70));

        // torches: 2 input slots make 4 output slots
        Plan t = pl.plan(id("torch"), 256, m("coal", 64, "stick", 64), Map.of());
        eq("torches peak", t.peakSlots(), 4);

        // remainders: honey bottles leave glass bottles
        Plan h = pl.plan(id("honey_block"), 16, m("honey_bottle", 64), Map.of());
        Map<String, Integer> after = pl.after(m("honey_bottle", 64), h.fetch(), h.steps());
        eq("honey after", after, m("honey_block", 16, "glass_bottle", 64));

        // either planks: mixed wood is used
        Plan sticks = pl.plan(id("stick"), 8, m("oak_planks", 2, "spruce_planks", 2), Map.of());
        ok("mixed planks feasible", sticks.feasible() && sticks.fetch().isEmpty());

        // the ledger: only what was credited, never more than is there
        Ledger led = new Ledger();
        led.observe(m("stone", 10), true);           // first look: what is there already is not ours
        eq("before is not owned", led.owned(id("stone")), 0);
        led.observe(m("stone", 30), true);
        eq("picked up 20", led.owned(id("stone")), 20);
        led.observe(m("stone", 40), false);
        eq("not crediting", led.owned(id("stone")), 20);
        led.observe(m("stone", 5), true);
        eq("used: capped", led.owned(id("stone")), 5);
        led.observe(m(), true);
        ok("gone: deleted", led.all().isEmpty());
        // Westside moves 20 of a stack of 64 (20 owned) into a grid: the 44 left are not owned
        Ledger mix = new Ledger();
        mix.observe(m("cobblestone", 44), false);
        mix.observe(m("cobblestone", 64), true);
        eq("20 fetched", mix.owned(id("cobblestone")), 20);
        mix.observe(m("cobblestone", 44), false, true);
        eq("grid took the owned ones", mix.owned(id("cobblestone")), 0);
        mix.observe(m("cobblestone", 50), true, true);
        eq("6 back from the grid", mix.owned(id("cobblestone")), 6);
        // unowned items are never planned with
        Plan unowned = pl.plan(id("stick"), 4, led.all(), Map.of());
        ok("unowned planks are not used", !unowned.feasible());

        chainTests(planks);

        System.out.println("WestsidePlannerTest: " + passes + " checks passed");
    }
}

package dev.westside.plan;

import dev.westside.recipe.Recipe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A crafting chain as the user draws it: a set of items, the target among them. An item of the chain is
 * <b>crafted</b> when one of its recipes has every ingredient in the chain (iron ingot with iron block in the chain),
 * otherwise it is an <b>input</b> and only ever fetched (redstone without redstone block in the chain). Recipes that
 * leave the chain are not used: with iron blocks drawn, iron ingots are never made from nuggets.
 * <p>
 * Pure, so the editor's graph and the planner agree and both are tested without a game.
 */
public final class Chain {
    private Chain() {}

    /** One arrow of the graph: {@code from} goes into {@code to}. */
    public record Edge(String from, String to) {}

    /**
     * The chain's recipes, each cell cut down to the chain items it may take. Direction comes from the target: a walk
     * from the target up through the ingredients, where an ingredient already on the walk's path is a loop and not
     * used (with iron ingots and iron blocks both in a piston chain, ingots are made from blocks, never blocks from
     * ingots). Items the walk does not reach are inputs. Without a target the walk starts from every item in order.
     * An empty chain means no limit: the recipes as they are.
     */
    public static Map<String, List<Recipe>> restrict(Map<String, List<Recipe>> recipes, Set<String> chain, String target) {
        if (chain == null || chain.isEmpty()) return recipes;
        Set<String> done = new LinkedHashSet<>();
        Set<String> path = new LinkedHashSet<>();
        Set<Edge> back = new HashSet<>();
        if (target != null && chain.contains(target)) walk(recipes, chain, target, done, path, back);
        else for (String id : chain) walk(recipes, chain, id, done, path, back);

        Map<String, List<Recipe>> m = new HashMap<>();
        for (String id : chain) {
            if (!done.contains(id)) continue;
            List<Recipe> rs = new ArrayList<>();
            for (Recipe r : recipes.getOrDefault(id, List.of())) {
                List<Set<String>> cells = new ArrayList<>();
                boolean ok = true;
                for (Set<String> c : r.cells()) {
                    if (c == null) { cells.add(null); continue; }
                    Set<String> cut = new LinkedHashSet<>();
                    for (String x : c) if (chain.contains(x) && !x.equals(id) && !back.contains(new Edge(x, id))) cut.add(x);
                    if (cut.isEmpty()) { ok = false; break; }
                    cells.add(cut);
                }
                if (ok) rs.add(new Recipe(r.output(), r.count(), r.shaped(), r.width(), r.height(), cells, r.remainders(), r.source()));
            }
            if (!rs.isEmpty()) m.put(id, rs);
        }
        return m;
    }

    private static void walk(Map<String, List<Recipe>> recipes, Set<String> chain, String id,
                             Set<String> done, Set<String> path, Set<Edge> back) {
        if (done.contains(id)) return;
        path.add(id);
        for (Recipe r : recipes.getOrDefault(id, List.of())) {
            for (Set<String> cell : r.ingredients().keySet()) {
                for (String x : cell) {
                    if (!chain.contains(x) || x.equals(id)) continue;
                    if (path.contains(x)) back.add(new Edge(x, id));
                    else walk(recipes, chain, x, done, path, back);
                }
            }
        }
        path.remove(id);
        done.add(id);
    }

    /** The items of the chain that are crafted (the rest are inputs, only fetched). */
    public static Set<String> crafted(Map<String, List<Recipe>> recipes, Set<String> chain, String target) {
        Map<String, List<Recipe>> cut = restrict(recipes, chain, target);
        Set<String> out = new LinkedHashSet<>();
        for (String id : chain) if (cut.containsKey(id)) out.add(id);
        return out;
    }

    /** The arrows of the chain: every chain item into the crafted chain items whose chain recipe uses it. */
    public static List<Edge> edges(Map<String, List<Recipe>> recipes, Set<String> chain, String target) {
        Map<String, List<Recipe>> cut = restrict(recipes, chain, target);
        List<Edge> out = new ArrayList<>();
        for (String to : chain) {
            Set<String> from = new LinkedHashSet<>();
            for (Recipe r : cut.getOrDefault(to, List.of())) {
                for (Set<String> cell : r.ingredients().keySet()) from.addAll(cell);
            }
            for (String f : from) out.add(new Edge(f, to));
        }
        return out;
    }

    /**
     * Rows for drawing, top to bottom: the target is the last row, every item one row above the lowest item it goes
     * into (so iron blocks sit above iron ingots, above pistons, above sticky pistons). Items that go nowhere are put
     * in the top row.
     */
    public static List<List<String>> rows(Map<String, List<Recipe>> recipes, Set<String> chain, String target) {
        Map<String, Integer> depth = new LinkedHashMap<>();
        List<Edge> edges = edges(recipes, chain, target);
        if (target != null && chain.contains(target)) depth.put(target, 0);
        // longest path from the target, along the arrows backwards (the arrows have no loops; the guard is cheap)
        for (int pass = 0; pass <= chain.size(); pass++) {
            boolean changed = false;
            for (Edge e : edges) {
                Integer d = depth.get(e.to());
                if (d == null) continue;
                Integer f = depth.get(e.from());
                if (f == null || f < d + 1) {
                    if (d + 1 > chain.size()) continue;
                    depth.put(e.from(), d + 1);
                    changed = true;
                }
            }
            if (!changed) break;
        }
        int max = 0;
        for (int d : depth.values()) max = Math.max(max, d);
        for (String id : chain) if (!depth.containsKey(id)) depth.put(id, max + (max == 0 && depth.isEmpty() ? 0 : 1));
        int top = 0;
        for (int d : depth.values()) top = Math.max(top, d);
        List<List<String>> rows = new ArrayList<>();
        for (int d = top; d >= 0; d--) {
            List<String> row = new ArrayList<>();
            for (var e : depth.entrySet()) if (e.getValue() == d) row.add(e.getKey());
            if (!row.isEmpty()) rows.add(row);
        }
        return rows;
    }

    /** The chain without items that no longer lead into the target (after the user removed a node). */
    public static Set<String> prune(Map<String, List<Recipe>> recipes, Set<String> chain, String target) {
        if (target == null || !chain.contains(target)) return new LinkedHashSet<>(chain);
        Set<String> keep = new LinkedHashSet<>();
        keep.add(target);
        List<Edge> edges = edges(recipes, chain, target);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Edge e : edges) if (keep.contains(e.to()) && keep.add(e.from())) changed = true;
        }
        Set<String> out = new LinkedHashSet<>();
        for (String id : chain) if (keep.contains(id)) out.add(id);
        return out;
    }

    /**
     * Other items that can stand in for {@code item} in the chain: every alternative of the cells it fills in the
     * recipes it goes into (spruce planks for oak planks in a piston). Sorted, without chain items.
     */
    public static List<String> alternatives(Map<String, List<Recipe>> recipes, Set<String> chain, String target, String item) {
        Set<String> alt = new TreeSet<>();
        for (Edge e : edges(recipes, chain, target)) {
            if (!e.from().equals(item)) continue;
            for (Recipe r : recipes.getOrDefault(e.to(), List.of())) {
                for (Set<String> cell : r.ingredients().keySet()) if (cell.contains(item)) alt.addAll(cell);
            }
        }
        alt.removeAll(chain);
        return new ArrayList<>(alt);
    }

    /**
     * The items to add when the user expands {@code item} with {@code recipe}: one item per ingredient cell, an item
     * already in the chain if the cell takes one, else the preferred one ({@code prefer}: oak planks before acacia).
     */
    public static List<String> expand(Recipe recipe, Set<String> chain, java.util.function.Function<Set<String>, String> prefer) {
        List<String> out = new ArrayList<>();
        for (Set<String> cell : recipe.ingredients().keySet()) {
            String pick = null;
            for (String id : cell) if (chain.contains(id)) { pick = id; break; }
            if (pick == null) pick = prefer.apply(cell);
            if (pick != null && !out.contains(pick)) out.add(pick);
        }
        return out;
    }

    /** The usual choice from a cell: oak or plain cobblestone over the rest, else the first. */
    public static String preferred(Set<String> cell) {
        for (String p : new String[]{"minecraft:oak_planks", "minecraft:oak_log", "minecraft:cobblestone", "minecraft:coal", "minecraft:sand"}) {
            if (cell.contains(p)) return p;
        }
        return cell.isEmpty() ? null : cell.iterator().next();
    }
}

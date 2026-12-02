package dev.westside.plan;

import dev.westside.recipe.Recipe;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

/**
 * Plans a craft job without a game: expands what is wanted into crafting steps (multi-step: gold block -> ingots
 * -> netherite ingot -> netherite block), takes what the bot owns first, then what the storage holds, and sizes
 * batches so that everything a batch fetches, makes and leaves over fits the free inventory slots (bows do not
 * stack: a batch of dispensers only fetches as many bow parts as fit).
 * <p>
 * Every id is a full item id ("minecraft:stick"). The planner never touches items it was not given: {@code owned}
 * is only what the bot may use (see {@link dev.westside.own.Ledger}).
 */
public final class CraftPlanner {
    /** One crafting step: {@code crafts} times {@code recipe}, using exactly {@code uses}. */
    public record Step(Recipe recipe, int crafts, Map<String, Integer> uses) {
        public int made() {
            return crafts * recipe.count();
        }
    }

    /**
     * A plan for {@code count} of the target: what to fetch from storage, the steps in order (ingredients before
     * what they go into), what is missing (empty when it works out) and the most inventory slots used at once.
     */
    public record Plan(String target, int count, Map<String, Integer> fetch, List<Step> steps,
                       Map<String, Integer> missing, int peakSlots) {
        public boolean feasible() {
            return missing.isEmpty();
        }
    }

    private final Map<String, List<Recipe>> recipes;
    private final ToIntFunction<String> maxStack;
    /** Items never crafted on the way (they are only fetched): storage-block loops, things the script excludes. */
    private final Set<String> noCraft;

    public CraftPlanner(Map<String, List<Recipe>> recipesByOutput, ToIntFunction<String> maxStack, Set<String> noCraft) {
        this.recipes = recipesByOutput;
        this.maxStack = maxStack;
        this.noCraft = noCraft == null ? Set.of() : noCraft;
    }

    // ------------------------------------------------------------------ one plan

    /** Plans {@code count} of {@code target}; missing items are recorded instead of failing. */
    public Plan plan(String target, int count, Map<String, Integer> owned, Map<String, Integer> storage) {
        Sim s = new Sim(owned, storage, true);
        s.ensure(target, s.have(target) + count, true);   // count more than the bot holds already
        return new Plan(target, count, s.fetch, s.steps, s.missing, peakSlots(owned, s.fetch, s.steps));
    }

    /** Whether {@code count} can be made from what is owned and stored (no slot limit). */
    public boolean possible(String target, int count, Map<String, Integer> owned, Map<String, Integer> storage) {
        Sim s = new Sim(owned, storage, false);
        return s.ensure(target, s.have(target) + count, true);
    }

    /** The most of the target that owned items and storage allow, up to {@code limit}. */
    public int maxPossible(String target, int limit, Map<String, Integer> owned, Map<String, Integer> storage) {
        int lo = 0, hi = limit;
        while (lo < hi) {
            int mid = lo + (hi - lo + 1) / 2;
            if (possible(target, mid, owned, storage)) lo = mid; else hi = mid - 1;
        }
        return lo;
    }

    /**
     * The biggest batch (at most {@code limit}) whose plan is possible and fits in {@code freeSlots} at its fullest
     * moment; null when not even one fits. {@code freeSlots} counts empty slots plus the slots the owned items fill.
     */
    public Plan batch(String target, int limit, Map<String, Integer> owned, Map<String, Integer> storage, int freeSlots) {
        int max = maxPossible(target, limit, owned, storage);
        if (max <= 0) return null;
        // the fullest moment grows with the batch (more stacks of everything): search for the biggest that fits
        int lo = 0, hi = max;
        Plan best = null;
        while (lo < hi) {
            int mid = lo + (hi - lo + 1) / 2;
            Plan p = plan(target, mid, owned, storage);
            if (p.feasible() && p.peakSlots() <= freeSlots) { lo = mid; best = p; } else hi = mid - 1;
        }
        return best;
    }

    // ------------------------------------------------------------------ slots

    /** Inventory slots the items take (each kind fills whole stacks; unstackables one slot each). */
    public int slots(Map<String, Integer> items) {
        int n = 0;
        for (var e : items.entrySet()) {
            int c = e.getValue();
            if (c <= 0) continue;
            int max = Math.max(1, maxStack.applyAsInt(e.getKey()));
            n += (c + max - 1) / max;
        }
        return n;
    }

    /**
     * The most slots in use at once: after fetching everything for the batch, then after each step (the step's
     * inputs leave, its output and remainders arrive). During a step the grid holds the inputs, so a step never
     * needs more than the bigger of before and after.
     */
    public int peakSlots(Map<String, Integer> owned, Map<String, Integer> fetch, List<Step> steps) {
        int[] peak = {0};
        replay(owned, fetch, steps, st -> peak[0] = Math.max(peak[0], slots(st)));
        return peak[0];
    }

    /** What the owned items are after the batch has run (the products, leftovers and remainders included). */
    public Map<String, Integer> after(Map<String, Integer> owned, Map<String, Integer> fetch, List<Step> steps) {
        Map<String, Integer> out = replay(owned, fetch, steps, st -> {});
        out.values().removeIf(v -> v <= 0);
        return out;
    }

    private Map<String, Integer> replay(Map<String, Integer> owned, Map<String, Integer> fetch, List<Step> steps,
                                        java.util.function.Consumer<Map<String, Integer>> each) {
        Map<String, Integer> st = new HashMap<>(owned);
        fetch.forEach((k, v) -> st.merge(k, v, Integer::sum));
        each.accept(st);
        for (Step s : steps) {
            s.uses().forEach((k, v) -> st.merge(k, -v, Integer::sum));
            st.merge(s.recipe().output(), s.made(), Integer::sum);
            for (var r : s.recipe().remainders().entrySet()) {
                Integer used = s.uses().get(r.getKey());
                if (used != null && used > 0) st.merge(r.getValue(), used, Integer::sum);
            }
            each.accept(st);
        }
        return st;
    }

    // ------------------------------------------------------------------ simulation

    /** What one plan does to the inventory and the storage, step by step. */
    private final class Sim {
        Map<String, Integer> inv, store;
        Map<String, Integer> fetch = new LinkedHashMap<>();
        Map<String, Integer> missing = new LinkedHashMap<>();
        List<Step> steps = new ArrayList<>();
        final Deque<String> making = new ArrayDeque<>();
        final boolean record;   // record what is missing and go on, instead of failing

        Sim(Map<String, Integer> owned, Map<String, Integer> storage, boolean record) {
            inv = new HashMap<>(owned);
            store = new HashMap<>(storage);
            this.record = record;
        }

        Sim copy() {
            Sim c = new Sim(Map.of(), Map.of(), record);
            c.inv = new HashMap<>(inv);
            c.store = new HashMap<>(store);
            c.fetch = new LinkedHashMap<>(fetch);
            c.missing = new LinkedHashMap<>(missing);
            c.steps = new ArrayList<>(steps);
            c.making.addAll(making);
            return c;
        }

        void take(Sim o) {
            inv = o.inv;
            store = o.store;
            fetch = o.fetch;
            missing = o.missing;
            steps = o.steps;
        }

        int have(String id) {
            return inv.getOrDefault(id, 0);
        }

        int stored(String id) {
            return store.getOrDefault(id, 0);
        }

        /** Makes sure the inventory holds {@code n} of the item: from storage, else crafted. False if it cannot. */
        boolean ensure(String id, int n, boolean top) {
            int deficit = n - have(id);
            if (deficit <= 0) return true;
            if (!top) {   // the target itself is always crafted, never fetched
                int s = Math.min(deficit, stored(id));
                if (s > 0) {
                    store.merge(id, -s, Integer::sum);
                    inv.merge(id, s, Integer::sum);
                    fetch.merge(id, s, Integer::sum);
                    deficit -= s;
                }
                if (deficit <= 0) return true;
            }
            List<Recipe> rs = (top || !noCraft.contains(id)) && !making.contains(id) ? recipes.getOrDefault(id, List.of()) : List.of();
            // the first recipe that works without anything missing; recording: the first one, with what it misses
            for (int pass = 0; pass < 2; pass++) {
                for (Recipe r : rs) {
                    Sim t = copy();
                    t.missing = new LinkedHashMap<>();
                    boolean strict = pass == 0;
                    if (t.craft(r, deficit, strict)) {
                        Map<String, Integer> miss = t.missing;
                        // a recipe that only misses what is being made further up is a loop (iron block from an
                        // iron block): report this item as missing instead
                        if (!strict && (miss.containsKey(id) || !java.util.Collections.disjoint(miss.keySet(), making))) continue;
                        t.missing = missing;
                        if (strict || record) {
                            miss.forEach((k, v) -> t.missing.merge(k, v, Integer::sum));
                            take(t);
                            return true;
                        }
                    }
                }
                if (!record) break;
            }
            if (record) {
                missing.merge(id, deficit, Integer::sum);
                inv.merge(id, deficit, Integer::sum);   // as if it were there, so the rest of the plan goes on
                return true;
            }
            return false;
        }

        /** Crafts enough of the recipe for {@code deficit} more of its output. */
        boolean craft(Recipe r, int deficit, boolean strict) {
            int crafts = (deficit + r.count() - 1) / r.count();
            making.push(r.output());
            Map<String, Integer> uses = new LinkedHashMap<>();
            try {
                for (var ing : r.ingredients().entrySet()) {
                    if (!consumeAny(ing.getKey(), ing.getValue() * crafts, uses, strict)) return false;
                }
            } finally {
                making.pop();
            }
            if (strict && !missing.isEmpty()) return false;
            inv.merge(r.output(), crafts * r.count(), Integer::sum);
            for (var rem : r.remainders().entrySet()) {
                Integer used = uses.get(rem.getKey());
                if (used != null && used > 0) inv.merge(rem.getValue(), used, Integer::sum);
            }
            steps.add(new Step(r, crafts, uses));
            return true;
        }

        /** Takes {@code need} items of any kind in the set out of the inventory (fetching or crafting them first). */
        boolean consumeAny(Set<String> all, int need, Map<String, Integer> uses, boolean strict) {
            // never an item that is being made further up (an iron block is not broken up to make an iron block)
            Set<String> set = new java.util.LinkedHashSet<>(all);
            set.removeAll(making);
            if (set.isEmpty()) set = all;   // only for the "missing" report below
            boolean blocked = !java.util.Collections.disjoint(all, making) && set == all;
            // what is owned or stored first, the kind there is most of first
            while (need > 0 && !blocked) {
                String best = null;
                int bestN = 0;
                for (String id : set) {
                    int a = have(id) + stored(id);
                    if (a > bestN) { best = id; bestN = a; }
                }
                if (best == null) break;
                int n = Math.min(need, bestN);
                ensure(best, n, false);
                inv.merge(best, -n, Integer::sum);
                uses.merge(best, n, Integer::sum);
                need -= n;
            }
            if (need == 0) return true;
            // then crafted: the first kind that can be made in full
            for (String id : blocked ? Set.<String>of() : set) {
                Sim t = copy();
                t.missing = new LinkedHashMap<>();
                if (t.ensure(id, t.have(id) + need, false) && t.missing.isEmpty()) {
                    Map<String, Integer> keep = missing;
                    take(t);
                    missing = keep;
                    inv.merge(id, -need, Integer::sum);
                    uses.merge(id, need, Integer::sum);
                    return true;
                }
            }
            if (strict || blocked) {
                missing.merge(first(set), need, Integer::sum);
                return !strict && record;
            }
            // recording: the first kind, with whatever it misses
            String id = first(set);
            ensure(id, have(id) + need, false);
            inv.merge(id, -need, Integer::sum);
            uses.merge(id, need, Integer::sum);
            return true;
        }

        private String first(Set<String> set) {
            return set.iterator().next();
        }
    }
}

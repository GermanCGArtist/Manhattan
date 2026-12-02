package dev.westside.own;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What Westside may use: items it crafted or fetched from a chest itself, and (when allowed) what was picked up
 * while a script ran. Everything else in the inventory (the player's own tools, an enchanted bow, what was there
 * before the script) is never touched.
 * <p>
 * Items stack, so the ledger keeps counts per item id, not stacks. It is fed the inventory counts every tick
 * ({@link #observe}): a rise is credited when something is crediting ({@code credit}), and an item that is no longer
 * there (used, dropped, died) leaves the ledger, so it never says more than the inventory holds. An entry that
 * reaches zero is deleted.
 */
public final class Ledger {
    private final Map<String, Integer> owned = new LinkedHashMap<>();
    private Map<String, Integer> last;   // the counts at the previous observe (null = first call)

    /**
     * Takes the inventory counts of this tick (plain items only: ones with an enchantment, a name or damage are not
     * counted, so they are never used). Rises since the last call are credited when {@code credit} is true.
     */
    public synchronized void observe(Map<String, Integer> now, boolean credit) {
        observe(now, credit, false);
    }

    /**
     * As {@link #observe(Map, boolean)}; {@code ours}: Westside itself is moving items now (filling a crafting grid,
     * putting into a chest), so whatever leaves the inventory leaves the owned count first. Otherwise a drop only
     * caps it: 20 owned of a stack of 64 put into a grid leave 44 unowned, not 20 owned and 24 more.
     */
    public synchronized void observe(Map<String, Integer> now, boolean credit, boolean ours) {
        if (last != null && (credit || ours)) {
            Set<String> ids = new java.util.HashSet<>(now.keySet());
            ids.addAll(last.keySet());
            for (String id : ids) {
                int change = now.getOrDefault(id, 0) - last.getOrDefault(id, 0);
                if (change > 0 && credit) owned.merge(id, change, Integer::sum);
                else if (change < 0 && ours && owned.containsKey(id)) owned.merge(id, change, Integer::sum);
            }
        }
        // never more than is there
        owned.replaceAll((k, v) -> Math.min(v, now.getOrDefault(k, 0)));
        owned.values().removeIf(v -> v <= 0);
        last = new HashMap<>(now);
    }

    /** How many of the item may be used. */
    public synchronized int owned(String id) {
        return owned.getOrDefault(id, 0);
    }

    /** Everything that may be used (a copy). */
    public synchronized Map<String, Integer> all() {
        return new LinkedHashMap<>(owned);
    }

    /** Marks {@code n} more of the item as usable (capped by the next observe). */
    public synchronized void credit(String id, int n) {
        if (n > 0) owned.merge(id, n, Integer::sum);
    }

    public synchronized void clear() {
        owned.clear();
    }

    /** For saving: the owned counts. */
    public synchronized Map<String, Integer> snapshot() {
        return all();
    }

    /** Restores saved counts (the next observe caps them by the inventory). */
    public synchronized void restore(Map<String, Integer> saved) {
        owned.clear();
        if (saved != null) saved.forEach((k, v) -> { if (v != null && v > 0) owned.put(k, v); });
        last = null;
    }
}

package dev.westside.recipe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One crafting recipe, in plain item ids ("minecraft:piston") so the planner runs without a game. {@code cells} is
 * the pattern row by row, {@code width} x {@code height} (null = empty cell); every cell is a set of items that may
 * lie there (any planks ...). A shapeless recipe is one row. {@code remainders} says what an ingredient leaves in the
 * grid after a craft (milk bucket -> bucket).
 */
public record Recipe(String output, int count, boolean shaped, int width, int height, List<Set<String>> cells,
                     Map<String, String> remainders, String source) {

    public Recipe {
        cells = java.util.Collections.unmodifiableList(new ArrayList<>(cells));
        remainders = remainders == null ? Map.of() : Map.copyOf(remainders);
    }

    /** Shaped recipe from rows of cells (each row the same length). */
    public static Recipe shaped(String output, int count, int width, List<Set<String>> cells, String source) {
        return new Recipe(output, count, true, width, cells.size() / width, cells, Map.of(), source);
    }

    public static Recipe shapeless(String output, int count, List<Set<String>> cells, String source) {
        return new Recipe(output, count, false, cells.size(), 1, cells, Map.of(), source);
    }

    public Recipe withRemainders(Map<String, String> rem) {
        return new Recipe(output, count, shaped, width, height, cells, rem, source);
    }

    /** Cells that are not empty. */
    public int filledCells() {
        int n = 0;
        for (Set<String> c : cells) if (c != null) n++;
        return n;
    }

    /** True when the recipe does not fit the inventory's own 2x2 grid. */
    public boolean needsTable() {
        return shaped ? width > 2 || height > 2 : filledCells() > 4;
    }

    /**
     * The grid slot (0..8 of a 3x3 grid, row by row) of every filled cell, in cell order; for the 2x2 grid
     * {@code gridWidth} is 2 (slots 0..3). Shapeless cells are laid out left to right, row by row.
     */
    public int[] gridSlots(int gridWidth) {
        List<Integer> out = new ArrayList<>();
        int k = 0;
        for (int i = 0; i < cells.size(); i++) {
            if (cells.get(i) == null) continue;
            if (shaped) out.add((i / width) * gridWidth + i % width);
            else out.add(k++);
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /** The filled cells, in the order of {@link #gridSlots}. */
    public List<Set<String>> filled() {
        List<Set<String>> out = new ArrayList<>();
        for (Set<String> c : cells) if (c != null) out.add(c);
        return out;
    }

    /** Each distinct ingredient set and how many cells of one craft need it. */
    public Map<Set<String>, Integer> ingredients() {
        Map<Set<String>, Integer> m = new LinkedHashMap<>();
        for (Set<String> c : cells) if (c != null) m.merge(c, 1, Integer::sum);
        return m;
    }
}

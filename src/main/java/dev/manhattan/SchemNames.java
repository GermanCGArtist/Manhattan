package dev.manhattan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** How the words of schem_build("...") name placements. Pure Java, unit-tested in {@code VitruviusImportTest}. */
final class SchemNames {
    private SchemNames() {}

    /**
     * The parts of a comma-separated selection. A name that contains commas itself (Vitruvius calls array copies
     * "Pier #1,0,0") stays one part: the longest run of parts that is a placement's name wins.
     */
    static List<String> split(String sel, List<String> names) {
        String[] raw = sel.split(",", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < raw.length; ) {
            int end = i + 1;
            for (int j = raw.length; j > i + 1; j--) {
                String joined = String.join(",", List.of(raw).subList(i, j)).trim();
                if (names.stream().anyMatch(n -> n != null && n.trim().equalsIgnoreCase(joined))) {
                    end = j;
                    break;
                }
            }
            String part = String.join(",", List.of(raw).subList(i, end)).trim();
            if (!part.isEmpty()) out.add(part);
            i = end;
        }
        return out;
    }

    /**
     * How well a placement fits one part: 3 its name, 2 its name apart from case, spaces and punctuation, 1 its file's
     * name, 0 not at all. Only the best fit counts, so "House" does not also take a "Wall" that comes from house.litematic.
     */
    static int fit(String part, String name, String fileName) {
        if (name == null) return 0;
        boolean prefix = part.endsWith("*");
        String pat = (prefix ? part.substring(0, part.length() - 1) : part).trim().toLowerCase(Locale.ROOT);
        String norm = normalize(pat), n = name.trim().toLowerCase(Locale.ROOT), file = normalize(fileName);
        if (prefix) return n.startsWith(pat) || normalize(n).startsWith(norm) ? 3 : file.startsWith(norm) && !file.isEmpty() ? 1 : 0;
        if (n.equals(pat)) return 3;
        if (norm.isEmpty()) return 0;
        return normalize(n).equals(norm) ? 2 : file.equals(norm) ? 1 : 0;
    }

    /** Whether a task's selection takes a placement of this name (nothing and "all" take every one). */
    static boolean names(String sel, String name) {
        if (name == null) return false;
        if (sel == null || sel.isBlank() || sel.trim().equalsIgnoreCase("all")) return true;
        return split(sel, List.of(name)).stream().anyMatch(part -> fit(part, name, null) > 0);
    }

    static String normalize(String s) {
        if (s == null) return "";
        String lower = s.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".litematic")) lower = lower.substring(0, lower.length() - ".litematic".length());
        return lower.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
    }
}

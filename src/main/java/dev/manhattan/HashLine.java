package dev.manhattan;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** A "#..." line was a Baritone command before 2.12. They are errors now; this says what to write instead. */
final class HashLine {
    private HashLine() {}

    /** Baritone settings that never did anything on Midtown. */
    private static final Set<String> IGNORED = Set.of("acceptablethrowawayitems", "allowinventory", "buildinlayers", "layerorder");

    /** The parse error for the line; {@code text} is the line without its '#'. */
    static String error(String text) {
        if (text.isEmpty()) return "'#' does not start a line. Write // for a comment.";
        String first = text.split("\\s+")[0];
        if (IGNORED.contains(first.toLowerCase())) return "'#' lines were removed, and #" + first + " never did anything. Delete this line.";
        String now = replacement(text);
        return now == null ? "'#' lines were removed. Use a function such as goto(), mine() or clear_area(), or // for a comment."
                : "'#' lines were removed. Write " + now + " instead.";
    }

    /** The function call that does the same as the old command, or null when there is none. */
    static String replacement(String text) {
        String[] w = text.trim().split("\\s+");
        String[] args = java.util.Arrays.copyOfRange(w, 1, w.length);
        switch (w[0].toLowerCase()) {
            case "goto" -> { return args.length >= 1 && args.length <= 3 ? call("goto", args) : "goto(x, y, z)"; }
            case "mine", "m" -> { return args.length > 0 ? call("mine", args) : "mine(\"block\")"; }
            case "stop", "cancel" -> { return "cancel()"; }
            case "follow" -> { return "follow()"; }
            case "tunnel" -> { return "tunnel()"; }
            case "p", "pause" -> { return "midtown(\"pause\")"; }
            case "r", "resume", "unpause" -> { return "midtown(\"resume\")"; }
            case "set" -> { return args.length == 2 ? call("set", args) : "set(\"setting\", value)"; }
            case "sel", "selection" -> { return selection(args); }
            default -> { return args.length == 1 && Util.settingName(w[0]) != null ? call("set", w) : null; }
        }
    }

    private static String selection(String[] a) {
        String sub = a.length == 0 ? "" : a[0].toLowerCase();
        return switch (sub) {
            case "ca", "cleararea" -> "clear_area()";
            case "clear", "c", "clearall" -> "clear_selection()";
            case "replace" -> a.length >= 3 && a[a.length - 1].toLowerCase().endsWith("air")
                    ? call("mine", java.util.Arrays.copyOfRange(a, 1, a.length - 1)) : null;
            default -> "select(corner1, corner2)";
        };
    }

    private static String call(String name, String[] words) {
        List<String> out = new ArrayList<>();
        for (String s : words) out.add(value(s));
        return name + "(" + String.join(", ", out) + ")";
    }

    /** {x} is the variable x; numbers, true and false stay; everything else is a text. */
    private static String value(String s) {
        if (s.length() > 2 && s.startsWith("{") && s.endsWith("}")) return s.substring(1, s.length() - 1);
        if (s.matches("-?\\d+(\\.\\d+)?|true|false")) return s;
        return "\"" + s.replace("\"", "") + "\"";
    }
}

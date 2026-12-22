package dev.manhattan;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The helpers that used to be separate addons and now live in this mod: SurvivalKit (eat, sleep, defence, restock,
 * respawn, reconnect), BuildTools (water fill, drain, scaffolding, safe areas, water escape) and LoadChest (unload,
 * pickup). This class reaches their settings for option() and says whether any of them is busy.
 */
final class Modules {
    private Modules() {}

    /** An action that ended without doing its job: the script gets an error (catchable with try/catch). */
    record Failure(String why) {}

    static boolean busy() {
        return dev.survivalkit.Api.busy() || dev.buildtools.Api.busy() || dev.loadchest.LoadChestMod.unloading() || QueueMod.schem.working();
    }

    // ------------------------------------------------------------------ option("group.name", value)

    private record Group(String name, java.util.function.Supplier<Object> config, Runnable save) {}

    private static List<Group> groups() {
        return List.of(
                new Group("survival", dev.survivalkit.Api::config, dev.survivalkit.Api::save),
                new Group("buildtools", dev.buildtools.Api::config, dev.buildtools.Api::save),
                new Group("loadchest", dev.loadchest.LoadChestMod::config, dev.loadchest.LoadChestMod::saveSettings),
                new Group("queue", () -> Config.cfg, Config::save),
                new Group("roads", dev.harlem.Harlem::config, () -> dev.harlem.Harlem.config().save()));
    }

    private static boolean settable(Field f) {
        if (Modifier.isStatic(f.getModifiers()) || Modifier.isTransient(f.getModifiers())) return false;
        Class<?> t = f.getType();
        return t == boolean.class || t == int.class || t == double.class || t == String.class || t == int[].class;
    }

    /** Every option: "group.name" -> current value as text. */
    static Map<String, String> all() {
        Map<String, String> out = new TreeMap<>();
        for (Group g : groups()) {
            Object cfg = g.config.get();
            for (Field f : cfg.getClass().getDeclaredFields()) {
                if (!settable(f)) continue;
                if (g.name.equals("queue")
                        && !f.getName().equals("stallMinutes")
                        && !f.getName().equals("logoffOnDone")
                        && !f.getName().equals("logoffOnError")) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(cfg);
                    out.put(g.name + "." + f.getName(), v instanceof int[] a ? a[0] + " " + a[1] + " " + a[2] : String.valueOf(v));
                } catch (Exception ignored) {
                }
            }
        }
        out.put("ui.layout", uiLayout());
        out.put("chunk.enabled", String.valueOf(Config.cfg.chunkEnabled));
        out.put("chunk.size", String.valueOf(Config.cfg.chunkSize));
        out.put("chunk.sizeY", String.valueOf(Config.cfg.chunkSizeY));
        out.put("chunk.gap", String.valueOf(Config.cfg.chunkGap));
        out.put("chunk.order", Config.cfg.chunkOrder);
        out.put("engine", dev.midtown.api.EngineSelector.selectedName());
        return out;
    }

    /** ui.layout: "monitor" when key J opens the Monitor page, "edit" for every other page. */
    private static String uiLayout() {
        return "monitor".equals(Config.cfg.uiLastPage) ? "monitor" : "edit";
    }

    private static Object[] find(String key, int line) {
        String k = key.trim();
        if (k.equalsIgnoreCase("ui.layout") || k.equalsIgnoreCase("ui.mode")) {
            try {
                Field f = Config.class.getDeclaredField("uiLastPage");
                f.setAccessible(true);
                return new Object[]{Config.cfg, f, new Group("ui", () -> Config.cfg, Config::save)};
            } catch (NoSuchFieldException e) {
                throw new RuntimeException(e);
            }
        }
        if (k.equalsIgnoreCase("chunk.enabled") || k.equalsIgnoreCase("chunk.size") || k.equalsIgnoreCase("chunk.order")
                || k.equalsIgnoreCase("chunk.sizeY") || k.equalsIgnoreCase("chunk.gap")) {
            String fieldName = switch (k.toLowerCase(java.util.Locale.ROOT)) {
                case "chunk.enabled" -> "chunkEnabled";
                case "chunk.size" -> "chunkSize";
                case "chunk.sizey" -> "chunkSizeY";
                case "chunk.gap" -> "chunkGap";
                default -> "chunkOrder";
            };
            try {
                Field f = Config.class.getDeclaredField(fieldName);
                f.setAccessible(true);
                return new Object[]{Config.cfg, f, new Group("chunk", () -> Config.cfg, Config::save)};
            } catch (NoSuchFieldException e) {
                throw new RuntimeException(e);
            }
        }
        int dot = k.indexOf('.');
        if (dot < 0) throw Values.error("An option is named group.name, for example \"survival.eat\". Groups: survival, buildtools, loadchest, chunk, roads. option_list() shows all.", line);
        String group = k.substring(0, dot).toLowerCase(), name = k.substring(dot + 1);
        if (group.equals("chunk")) {
            throw Values.error("'chunk' has no option '" + name + "'. It has: enabled, size, order", line);
        }
        if (group.equals("survivalkit")) group = "survival";
        for (Group g : groups()) {
            if (!g.name.equals(group)) continue;
            Object cfg = g.config.get();
            for (Field f : cfg.getClass().getDeclaredFields()) {
                if (settable(f) && f.getName().equalsIgnoreCase(name)) {
                    f.setAccessible(true);
                    return new Object[]{cfg, f, g};
                }
            }
            List<String> names = new ArrayList<>();
            for (Field f : cfg.getClass().getDeclaredFields()) if (settable(f)) names.add(f.getName());
            throw Values.error("'" + group + "' has no option '" + name + "'. It has: " + String.join(", ", names), line);
        }
        throw Values.error("Unknown option group '" + group + "'. Groups: survival, buildtools, loadchest, chunk, roads.", line);
    }

    static Object get(String key, int line) {
        String k = key.trim();
        if (k.equalsIgnoreCase("engine") || k.equalsIgnoreCase("queue.engine")) {
            String opt = dev.midtown.api.EngineSelector.getOption();
            return opt != null ? opt : dev.midtown.api.EngineSelector.selectedName();
        }
        Object[] r = find(key, line);
        try {
            if (((Field) r[1]).getName().equals("uiLastPage")) return uiLayout();
            Object v = ((Field) r[1]).get(r[0]);
            if (v instanceof Integer i) return (double) i;
            if (v instanceof int[] a) return new Values.Pos(a[0], a[1], a[2]);
            return v;
        } catch (IllegalAccessException e) {
            throw Values.error("Cannot read " + key + ".", line);
        }
    }

    static void set(String key, Object value, int line) {
        String k = key.trim();
        if (k.equalsIgnoreCase("engine") || k.equalsIgnoreCase("queue.engine")) {
            if (value == null) {
                dev.midtown.api.EngineSelector.clearOption();
                return;
            }
            String s = Values.str(value);
            try {
                dev.midtown.api.EngineSelector.setOption(s);
            } catch (IllegalArgumentException e) {
                throw Values.error(e.getMessage(), line);
            }
            return;
        }
        Object[] r = find(key, line);
        Field f = (Field) r[1];
        Class<?> t = f.getType();
        try {
            if (t == boolean.class) {
                if (!(value instanceof Boolean b)) throw Values.error(key + " is on/off: use true or false.", line);
                f.setBoolean(r[0], b);
            } else if (t == int.class) {
                int v = Values.toInt(value, key, line);
                if (f.getName().equals("chunkSize")) v = Math.max(8, Math.min(128, v));
                if (f.getName().equals("chunkSizeY")) v = v <= 0 ? 0 : Math.max(4, Math.min(320, v));
                if (f.getName().equals("chunkGap")) v = v < 0 ? -1 : Math.min(256, v);
                f.setInt(r[0], v);
            } else if (t == double.class) {
                f.setDouble(r[0], Values.toNum(value, key, line));
            } else if (t == String.class) {
                String s = value == null ? null : Values.str(value);
                if (f.getName().equals("uiLastPage")) {
                    if (s == null || (!s.equals("edit") && !s.equals("monitor"))) {
                        throw Values.error("ui.layout is \"edit\" (key J opens the script editor) or \"monitor\".", line);
                    }
                    if (s.equals("edit")) s = "scripts";
                }
                if (r[0] instanceof dev.harlem.HarlemConfig && f.getName().equals("mode")) {
                    s = s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT);
                    if (!s.equals("auto") && !s.equals("always") && !s.equals("never")) {
                        throw Values.error("roads.mode must be \"auto\", \"always\" or \"never\".", line);
                    }
                }
                if (f.getName().equals("chunkOrder")) {
                    s = s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT);
                    if (!s.equals("serpentine") && !s.equals("nearest")) {
                        throw Values.error("chunk.order must be \"serpentine\" or \"nearest\".", line);
                    }
                }
                f.set(r[0], s);
            } else if (t == int[].class) {
                if (value == null) f.set(r[0], null);
                else if (value instanceof Values.Pos p) f.set(r[0], new int[]{p.x(), p.y(), p.z()});
                else throw Values.error(key + " is a place: use pos(x, y, z), or null to clear it.", line);
            }
        } catch (IllegalAccessException e) {
            throw Values.error("Cannot change " + key + ".", line);
        }
        ((Group) r[2]).save.run();
    }
}

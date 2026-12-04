package dev.manhattan.fleet;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * What the bot was going through when it gave a chunk up: its last notable messages, sent with every chunk report
 * that is not DONE (and kept by the server per attempt), so "why did this chunk fail" can be answered without digging
 * through the bot's log - which rotates on every restart and is gone after a crash.
 *
 * <p>The messages are read off the game log (a log4j appender), so every helper's chat ([BuildTools], [SurvivalKit],
 * ...), the queue, the fleet and the path planner's replans are covered without touching each message call.
 * Repeats fold into one line ("23x Breathing again - swimming to dry land at 949, 44, 1278"), numbers ignored, so a
 * loop that runs for hours still fits.
 *
 * <p>Each such report is also appended to {@code <game dir>/manhattan-failures.jsonl} on the bot itself.
 */
public final class FailureContext {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet");
    static final int KEEP = 64;
    /** Lines sent with a report. */
    static final int SEND = 20;
    /** Only lines this recent are sent. */
    static final long MAX_AGE_MS = 20 * 60_000L;
    /** Repeats fold into a line when they match one of the last this many lines. */
    private static final int FOLD_WINDOW = 4;
    static final long LOCAL_FILE_MAX_BYTES = 8L * 1024 * 1024;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    static final class Entry {
        String text;
        final String key;
        int count = 1;
        long lastMs;

        Entry(String text, String key, long ms) {
            this.text = text;
            this.key = key;
            this.lastMs = ms;
        }

        String format() {
            return TIME.format(Instant.ofEpochMilli(lastMs)) + " " + (count > 1 ? count + "x " : "") + text;
        }
    }

    private static final ArrayDeque<Entry> ENTRIES = new ArrayDeque<>();
    private static boolean installed;

    private FailureContext() {}

    /** Hooks into the game log once (client start). Harmless when log4j is not there: then nothing is collected. */
    public static synchronized void install() {
        if (installed) return;
        installed = true;
        try {
            LogTap.install();
        } catch (Throwable t) {
            LOG.warn("[Fleet] Failure context not available (no log4j tap): {}", t.toString());
        }
    }

    /** A log line: kept if it says something about what the bot does or why it struggles. */
    public static void offer(String level, String message, long ms) {
        String text = notable(level, message);
        if (text == null) return;
        String key = text.replaceAll("-?\\d+(?:[.,]\\d+)?", "#");
        synchronized (ENTRIES) {
            int i = 0;
            for (Iterator<Entry> it = ENTRIES.descendingIterator(); it.hasNext() && i < FOLD_WINDOW; i++) {
                Entry e = it.next();
                if (e.key.equals(key)) {
                    e.count++;
                    e.text = text;
                    e.lastMs = ms;
                    return;
                }
            }
            ENTRIES.addLast(new Entry(text, key, ms));
            while (ENTRIES.size() > KEEP) ENTRIES.removeFirst();
        }
    }

    /** The text worth keeping, or null for noise. */
    public static String notable(String level, String message) {
        if (message == null) return null;
        String m = message.strip();
        if (m.startsWith("[STDOUT]:")) m = m.substring(9).strip();
        if (m.isEmpty()) return null;
        boolean warn = "WARN".equals(level) || "ERROR".equals(level) || "FATAL".equals(level);
        int chat = m.indexOf("[CHAT] ");
        if (chat >= 0) {
            String c = m.substring(chat + 7).strip();
            if (c.startsWith("[")) return clip(c);                          // a helper's own message
            String lc = c.toLowerCase(java.util.Locale.ROOT);
            if (lc.contains(" joined the game") || lc.contains(" left the game") || c.startsWith("<")) return null;
            if (lc.matches(".*\\b(drowned|died|was slain|was shot|burned|fell|suffocated|blew up|was killed|starved|"
                    + "hit the ground|tried to swim in lava|went up in flames|withered|froze)\\b.*")) return clip(c);
            return null;
        }
        if (m.startsWith("[MidtownEngine]")) return null;               // every state change: far too much
        if (m.startsWith("[Queue] clear_area stop ")) return null;      // every stop of a clear: too much
        if (m.startsWith("[Queue]") || m.startsWith("[Fleet]") || m.startsWith("[MidtownCoordinator]")
                || m.startsWith("[BuildTools]") || m.startsWith("[SurvivalKit]") || m.startsWith("[Westside]")) {
            return clip(m);
        }
        if (warn && (m.startsWith("[Harlem]") || m.startsWith("[Midtown") || m.startsWith("[Manhattan"))) return clip(m);
        return null;
    }

    private static String clip(String s) {
        return s.length() <= 220 ? s : s.substring(0, 217) + "...";
    }

    /** The last notable lines (oldest first), as sent with a report. */
    public static List<String> recent() {
        return recent(System.currentTimeMillis());
    }

    public static List<String> recent(long now) {
        List<String> out = new ArrayList<>();
        synchronized (ENTRIES) {
            for (Entry e : ENTRIES) {
                if (now - e.lastMs <= MAX_AGE_MS) out.add(e.format());
            }
        }
        return out.size() <= SEND ? out : new ArrayList<>(out.subList(out.size() - SEND, out.size()));
    }

    public static void clearForTest() {
        synchronized (ENTRIES) {
            ENTRIES.clear();
        }
    }

    /**
     * The {@code ctx} object of a chunk report: the bot's step, dimension, position and last notable lines.
     * Null fields are left out; never throws (no player in tests, ...).
     */
    public static JsonObject reportContext() {
        JsonObject ctx = new JsonObject();
        try {
            String step = dev.midtown.api.RuntimeBus.currentStep();
            if (step != null && !step.isBlank()) ctx.addProperty("step", step);
        } catch (Throwable ignored) {
            // no runtime: no step
        }
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                JsonArray pos = new JsonArray();
                pos.add(mc.player.getBlockX());
                pos.add(mc.player.getBlockY());
                pos.add(mc.player.getBlockZ());
                ctx.add("pos", pos);
                if (mc.level != null) ctx.addProperty("dimension", mc.level.dimension().identifier().toString());
            }
        } catch (Throwable ignored) {
            // no game (tests): no position
        }
        JsonArray events = new JsonArray();
        for (String e : recent()) events.add(e);
        ctx.add("events", events);
        return ctx;
    }

    /** Appends a handed-back chunk to the bot's own {@code manhattan-failures.jsonl} (never throws). */
    public static void writeLocal(String jobId, String chunkKey, String outcome, String reason, JsonObject ctx) {
        try {
            Path dir = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
            if (dir == null) return;
            JsonObject o = new JsonObject();
            o.addProperty("ts", System.currentTimeMillis());
            o.addProperty("jobId", jobId);
            o.addProperty("chunk", chunkKey);
            o.addProperty("outcome", outcome);
            o.addProperty("reason", reason == null ? "" : reason);
            if (ctx != null) o.add("ctx", ctx);
            Path file = dir.resolve("manhattan-failures.jsonl");
            if (Files.exists(file) && Files.size(file) > LOCAL_FILE_MAX_BYTES) {
                Files.move(file, file.resolveSibling("manhattan-failures.jsonl.1"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(file, o + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable t) {
            LOG.debug("[Fleet] Could not write manhattan-failures.jsonl: {}", t.toString());
        }
    }

    /** The log4j part, in its own class so a missing log4j-core only fails {@link #install}. */
    private static final class LogTap extends org.apache.logging.log4j.core.appender.AbstractAppender {
        private LogTap() {
            super("ManhattanFailureContext", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY);
        }

        static void install() {
            var ctx = (org.apache.logging.log4j.core.LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
            var config = ctx.getConfiguration();
            LogTap tap = new LogTap();
            tap.start();
            config.addAppender(tap);
            config.getRootLogger().addAppender(tap, org.apache.logging.log4j.Level.INFO, null);
            ctx.updateLoggers();
        }

        @Override
        public void append(org.apache.logging.log4j.core.LogEvent event) {
            try {
                FailureContext.offer(event.getLevel().name(), event.getMessage().getFormattedMessage(), event.getTimeMillis());
            } catch (Throwable ignored) {
                // never break logging
            }
        }
    }
}

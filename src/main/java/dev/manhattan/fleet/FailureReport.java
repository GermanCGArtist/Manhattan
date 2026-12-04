package dev.manhattan.fleet;

import dev.manhattan.fleet.FleetProtocol.Attempt;
import dev.manhattan.fleet.FleetProtocol.ChunkFailure;
import dev.manhattan.fleet.FleetProtocol.FailureLog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a job's {@link FailureLog} into a readable report (Markdown): chunks grouped by failure category, each with
 * its attempts - who, when, how long, the outcome, where the bot was, its step and its last messages. "Copy report"
 * in the Fleet panel puts it on the clipboard and saves it under {@code <game dir>/manhattan-failures/}.
 */
public final class FailureReport {
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter FILE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private FailureReport() {}

    /** Category name -> the chunks in it, largest group first (failed chunks before handed-back ones inside). */
    public static Map<String, List<ChunkFailure>> byCategory(FailureLog log) {
        Map<String, List<ChunkFailure>> groups = new LinkedHashMap<>();
        if (log == null || log.chunks == null) return groups;
        for (ChunkFailure c : log.chunks) {
            String cat = c.category == null || c.category.isBlank() ? "OTHER" : c.category;
            groups.computeIfAbsent(cat, k -> new ArrayList<>()).add(c);
        }
        List<Map.Entry<String, List<ChunkFailure>>> sorted = new ArrayList<>(groups.entrySet());
        sorted.sort((a, b) -> b.getValue().size() - a.getValue().size());
        Map<String, List<ChunkFailure>> out = new LinkedHashMap<>();
        for (var e : sorted) out.put(e.getKey(), e.getValue());
        return out;
    }

    /** One attempt on one line: "12-04 04:48 manhat_01 DEFERRED [EMERGENCY] reason · 10 min · at x, y, z · step". */
    public static String attemptLine(Attempt a) {
        StringBuilder sb = new StringBuilder();
        sb.append(a.endMs > 0 ? WHEN.format(Instant.ofEpochMilli(a.endMs)) : "?").append(' ');
        sb.append(a.bot == null || a.bot.isBlank() ? "?" : a.bot).append(' ');
        sb.append(a.outcome == null ? "?" : a.outcome);
        if (a.category != null && !a.category.isBlank()) sb.append(" [").append(a.category).append(']');
        if (a.reason != null && !a.reason.isBlank()) sb.append(' ').append(a.reason);
        if (a.startMs > 0 && a.endMs >= a.startMs) sb.append(" · ").append(duration(a.endMs - a.startMs));
        if (a.pos != null && a.pos.length == 3) {
            sb.append(" · at ").append(a.pos[0]).append(", ").append(a.pos[1]).append(", ").append(a.pos[2]);
        }
        if (a.dimension != null && !a.dimension.isBlank() && !"minecraft:overworld".equals(a.dimension)) {
            sb.append(" (").append(a.dimension).append(')');
        }
        if (a.step != null && !a.step.isBlank()) sb.append(" · step: ").append(a.step);
        return sb.toString();
    }

    public static String duration(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + " s";
        if (s < 3600) return (s / 60) + " min";
        return (s / 3600) + " h " + (s % 3600) / 60 + " min";
    }

    public static String format(FailureLog log) {
        StringBuilder sb = new StringBuilder();
        String name = log.projectName == null || log.projectName.isBlank() ? log.jobId : log.projectName;
        sb.append("# Failure record: ").append(name).append(" (").append(log.jobId).append(")\n\n");
        sb.append("Generated ").append(WHEN.format(Instant.ofEpochMilli(log.generatedAtMs > 0 ? log.generatedAtMs
                : System.currentTimeMillis()))).append(" · ").append(log.failedChunks).append(" failed, ")
                .append(log.retryingChunks).append(" handed back at least once\n");
        for (var group : byCategory(log).entrySet()) {
            sb.append("\n## ").append(group.getKey()).append(" (").append(group.getValue().size()).append(")\n");
            for (ChunkFailure c : group.getValue()) {
                sb.append("\n### ").append(c.chunkKey).append(" · ").append(c.state).append(" · ").append(c.tries)
                        .append(c.tries == 1 ? " try" : " tries").append(" · near ").append(c.centerX).append(", ")
                        .append(c.centerZ).append('\n');
                if (c.reason != null && !c.reason.isBlank()) sb.append("Reason: ").append(c.reason).append('\n');
                if (c.attempts == null || c.attempts.isEmpty()) {
                    sb.append("(no attempts recorded: failed before the server kept them)\n");
                    continue;
                }
                for (Attempt a : c.attempts) {
                    sb.append("- ").append(attemptLine(a)).append('\n');
                    if (a.events != null) {
                        for (String e : a.events) sb.append("    ").append(e).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    /** Writes the report to {@code dir/<jobId>-<time>.md}; returns the file. */
    public static Path save(FailureLog log, Path dir) throws java.io.IOException {
        Files.createDirectories(dir);
        String safeId = (log.jobId == null ? "job" : log.jobId).replaceAll("[^A-Za-z0-9_.-]", "_");
        Path file = dir.resolve(safeId + "-" + FILE.format(Instant.now()) + ".md");
        Files.writeString(file, format(log), StandardCharsets.UTF_8);
        return file;
    }
}

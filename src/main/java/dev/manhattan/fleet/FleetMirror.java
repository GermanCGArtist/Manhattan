package dev.manhattan.fleet;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.FleetProtocol.FailureLog;
import dev.manhattan.fleet.FleetProtocol.FleetSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * What this client knows about the fleet, mirrored to {@code <game dir>/manhattan-fleet/} for the local MCP bridge
 * ({@code mcp/server.mjs}). The fleet server usually runs elsewhere, so the client is the MCP's way in:
 * <ul>
 *   <li>{@code status.json}: the latest fleet snapshot (jobs, bots, why jobs wait) plus this client's version and
 *       connection, rewritten every {@link #STATUS_EVERY_MS};</li>
 *   <li>{@code failures/<jobId>.json}: each failure record the server sends, as JSON (the same data as the
 *       Markdown "Failure record", without the formatting);</li>
 *   <li>{@code requests/<id>.json}: the MCP asks for something here ({@code {"action":"failures","jobId":"job_204"}},
 *       {@code "failures_all"}, {@code "status"}); the client reads it within {@link #POLL_EVERY_MS}, deletes it and
 *       answers in {@code responses/<id>.json}. Only these read actions exist: the MCP cannot steer the fleet.</li>
 * </ul>
 * Never throws: a disk problem is logged once and the game carries on.
 */
public final class FleetMirror {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet");
    static final long STATUS_EVERY_MS = 15_000L;
    static final long POLL_EVERY_MS = 2_000L;
    /** Requests older than this are dropped unanswered (the MCP has given up on them). */
    static final long REQUEST_MAX_AGE_MS = 5 * 60_000L;
    static final int MAX_REQUESTS_PER_POLL = 16;
    public static final int SCHEMA = 1;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static FleetMirror instance;

    /** One request from the MCP. */
    public record Request(String id, String action, String jobId) {}

    /** What the client says about itself next to the snapshot. */
    public record ClientInfo(String manhattanVersion, boolean connected, String mode, boolean editor, String worldId,
                             String notice, boolean noticeError, int pendingReports, String activeJobId,
                             String activeChunkKey) {}

    private final Path dir;
    private long lastStatusMs;
    private long lastPollMs;
    private boolean warned;

    public FleetMirror(Path dir) {
        this.dir = dir;
    }

    public static synchronized FleetMirror instance() {
        if (instance == null) {
            Path game;
            try {
                game = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
            } catch (Throwable t) {
                game = Path.of(".");
            }
            instance = new FleetMirror(game.resolve("manhattan-fleet"));
        }
        return instance;
    }

    public Path dir() {
        return dir;
    }

    /** True when the status file is due (first call, or {@link #STATUS_EVERY_MS} since the last write). */
    public boolean statusDue(long now) {
        return lastStatusMs == 0L || now - lastStatusMs >= STATUS_EVERY_MS;
    }

    /** Writes {@code status.json} now. */
    public void writeStatus(FleetSnapshot snapshot, ClientInfo client, long now) {
        lastStatusMs = now;
        JsonObject o = new JsonObject();
        o.addProperty("schema", SCHEMA);
        o.addProperty("writtenAtMs", now);
        o.add("client", GSON.toJsonTree(client));
        o.add("snapshot", snapshot == null ? new JsonObject() : GSON.toJsonTree(snapshot));
        write(dir.resolve("status.json"), GSON.toJson(o));
    }

    /** Writes {@code failures/<jobId>.json}, replacing the older record of that job. */
    public void writeFailureLog(FailureLog log, long now) {
        if (log == null || log.jobId == null || log.jobId.isBlank()) return;
        JsonObject o = GSON.toJsonTree(log).getAsJsonObject();
        o.addProperty("schema", SCHEMA);
        o.addProperty("receivedAtMs", now);
        write(dir.resolve("failures").resolve(safeName(log.jobId) + ".json"), GSON.toJson(o));
    }

    /**
     * The MCP's waiting requests, oldest first, each file deleted as it is read; at most once per
     * {@link #POLL_EVERY_MS}. Broken or stale files are deleted and skipped.
     */
    public List<Request> takeRequests(long now) {
        List<Request> out = new ArrayList<>();
        if (now - lastPollMs < POLL_EVERY_MS) return out;
        lastPollMs = now;
        Path reqDir = dir.resolve("requests");
        if (!Files.isDirectory(reqDir)) return out;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(reqDir, "*.json")) {
            for (Path p : ds) files.add(p);
        } catch (IOException e) {
            warn("read " + reqDir, e);
            return out;
        }
        files.sort((a, b) -> Long.compare(mtime(a), mtime(b)));
        for (Path p : files) {
            if (out.size() >= MAX_REQUESTS_PER_POLL) break;
            String name = p.getFileName().toString();
            String id = name.substring(0, name.length() - ".json".length());
            try {
                boolean stale = now - mtime(p) > REQUEST_MAX_AGE_MS;
                String text = Files.readString(p, StandardCharsets.UTF_8);
                Files.deleteIfExists(p);
                if (stale) continue;
                JsonElement el = JsonParser.parseString(text);
                if (!el.isJsonObject()) {
                    respond(id, false, "A request must be a JSON object.");
                    continue;
                }
                JsonObject o = el.getAsJsonObject();
                String action = o.has("action") ? o.get("action").getAsString() : "";
                String jobId = o.has("jobId") && !o.get("jobId").isJsonNull() ? o.get("jobId").getAsString() : "";
                out.add(new Request(id, action, jobId));
            } catch (Exception e) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // left for the next poll
                }
                respond(id, false, "Could not read the request: " + e.getMessage());
            }
        }
        return out;
    }

    /** Answers a request in {@code responses/<id>.json}. */
    public void respond(String id, boolean ok, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("ok", ok);
        o.addProperty("message", message == null ? "" : message);
        o.addProperty("atMs", System.currentTimeMillis());
        write(dir.resolve("responses").resolve(safeName(id) + ".json"), GSON.toJson(o));
    }

    static String safeName(String s) {
        String out = s == null ? "" : s.replaceAll("[^A-Za-z0-9_.-]", "_");
        while (out.startsWith(".")) out = out.substring(1);
        return out.isBlank() ? "_" : out;
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private void write(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            warn("write " + file, e);
        }
    }

    private void warn(String what, Exception e) {
        if (warned) return;
        warned = true;
        LOG.warn("[Fleet] Could not {} for the MCP bridge: {}", what, e.toString());
    }
}

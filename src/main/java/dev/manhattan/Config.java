package dev.manhattan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Persisted settings (config/manhattan.json; an old config/baritonequeue.json is copied over once). */
final class Config {
    /** The commands as typed, one per line. */
    List<String> script = new ArrayList<>();

    /** A step that makes no progress for this many minutes is stopped and skipped (0 = never). */
    int stallMinutes = 30;

    /** Disconnect from the server when a script finishes normally. */
    boolean logoffOnDone = false;

    /** Disconnect from the server when a script stops due to an error. */
    boolean logoffOnError = false;

    /** Named chests for the chest lines of a script: name -> {x, y, z}. */
    java.util.Map<String, int[]> chests = new java.util.LinkedHashMap<>();

    /** Saved areas: name -> boxes {x1,y1,z1,x2,y2,z2}; lastArea is the latest selection, remembered by itself. */
    java.util.Map<String, List<int[]>> areas = new java.util.LinkedHashMap<>();
    List<int[]> lastArea = new ArrayList<>();

    /** Who wrote a saved area and what it is for; missing = an area from before this existed (treated as manual). */
    java.util.Map<String, AreaMeta> areaMeta = new java.util.LinkedHashMap<>();

    static final class AreaMeta {
        String owner = "manual";   // "manual" | "script" | "heavymatica"
        String role = "custom";    // "dig" | "clear" | "flood" | "fill" | "protect" | "custom"
        long updated;              // System.currentTimeMillis() of the last write
    }

    /** Capture sheets (the capture menu, key K): folder ("" = <game folder>/manhattan-context), the open set, options. */
    String captureDir = "";
    String captureSet = "main";
    boolean captureShow = true;
    /** Draw the planned path in the world (red line, green boxes on blocks to break, blue goal). */
    boolean showPath = true;
    /** Bot messages in their own chat box (bottom right) instead of the normal chat. */
    boolean botChatSeparate = true;
    /** Client-side 3D world visualization of chests, beds, safe areas and task areas (with live block verification). */
    boolean showWorldOverlay = true;
    boolean overlayShowWhenIdle = false;
    boolean showOverlayBeds = true;
    boolean showOverlayChests = true;
    boolean showOverlaySafeAreas = true;
    boolean showOverlayTaskAreas = true;
    boolean showOverlayAreaFill = false;
    boolean showOverlayLabels = true;
    boolean showOverlayThroughWalls = true;
    boolean showOverlayProblemsOnly = false;
    /** Off: a saved area (e.g. a Heavymatic) is drawn only while an active job or the running script uses it. */
    boolean overlayAllSavedAreas = false;
    java.util.Set<String> overlayHiddenAreas = new java.util.LinkedHashSet<>();
    java.util.Set<String> overlayHiddenPoints = new java.util.LinkedHashSet<>();
    boolean captureRapid = false;
    String captureType = "dump";

    /** The page of the workspace that J opens, see {@link Shell.Page} (lower case). */
    String uiLastPage = "jobs";
    /** Quick tasks kept at the top of the list, and the ones run last (newest first); "drive/id". */
    List<String> pinnedQuickTasks = new ArrayList<>();
    List<String> recentQuickTasks = new ArrayList<>();

    /** UI scale: 1.0f, 1.25f, 1.5f. */
    float uiScale = 1.0f;

    /** Fleet multi-bot client mode ("LOCAL", "EDITOR", "WORKER", "BOTH") and worker pool tags. */
    public String fleetMode = "LOCAL";
    public List<String> fleetTags = new ArrayList<>();
    /** A fleet worker hands its chunk back after this many minutes without progress (0 = never). */
    public int fleetStallMinutes = 10;

    /** Spatial chunking settings for large area/schematic tasks. */
    public boolean chunkEnabled = true;
    public int chunkSize = 16;
    public String chunkOrder = "serpentine";
    /** clear_area also cuts the hole into bands this tall (top first), so each band is dug out, then the next. 0 = off. */
    public int chunkSizeY = 0;
    /** Boxes further apart than this many blocks (in any direction) are separate regions, each dug on its own. -1 = off. */
    public int chunkGap = 8;

    /**
     * While a job or script runs, keep the chunks of the base (beds, chests, supply/dump/return areas) force-loaded,
     * so hoppers and furnaces there keep working while the bot is away. On a server this needs /forceload (operator).
     */
    public boolean keepBaseLoaded = true;
    /** Chunks of padding around every bed, chest and base area (hoppers and farms next to the chests). */
    public int baseLoadRadius = 1;
    /** Never force more than this many chunks. */
    public int baseLoadMaxChunks = 64;

    /** clear_area puts wall torches up in a tunnel it digs, wherever the floor gets dark enough for monsters. */
    public boolean tunnelTorches = true;

    /** The helpers' automatic triggers were switched off once (2026-11-07: the user wants the script to call them). */
    boolean helpersManual = false;


    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static Config cfg = new Config();

    private static Path path() {
        try {
            if (dev.liskov.core.LiskovFs.isInitialized()) {
                Path p = dev.liskov.core.LiskovFs.get().manhattanDir().resolve("config").resolve("manhattan.json");
                Files.createDirectories(p.getParent());
                return p;
            }
        } catch (Throwable ignored) {
        }
        return Migrate.fromOldName("baritonequeue.json", "manhattan.json");
    }

    static void load() {
        try {
            Path p = path();
            if (Files.exists(p)) {
                keepRetired(p);
                try (Reader r = Files.newBufferedReader(p)) {
                    Config c = GSON.fromJson(r, Config.class);
                    if (c != null) cfg = c;
                    if (cfg.script == null) cfg.script = new ArrayList<>();
                    if (cfg.chests == null) cfg.chests = new java.util.LinkedHashMap<>();
                    if (cfg.areas == null) cfg.areas = new java.util.LinkedHashMap<>();
                    if (cfg.areaMeta == null) cfg.areaMeta = new java.util.LinkedHashMap<>();
                    if (cfg.captureDir == null) cfg.captureDir = "";
                    if (cfg.captureSet == null || cfg.captureSet.isBlank()) cfg.captureSet = "main";
                    if (cfg.captureType == null) cfg.captureType = "dump";
                    if (cfg.pinnedQuickTasks == null) cfg.pinnedQuickTasks = new ArrayList<>();
                    if (cfg.recentQuickTasks == null) cfg.recentQuickTasks = new ArrayList<>();
                    cfg.uiLastPage = Shell.Page.byName(cfg.uiLastPage).name().toLowerCase(java.util.Locale.ROOT);
                    if (cfg.uiScale <= 0.5f || cfg.uiScale > 2.5f) cfg.uiScale = 1.0f;
                    if (cfg.chunkSize < 8 || cfg.chunkSize > 128) {
                        cfg.chunkSize = cfg.chunkSize <= 0 ? 16 : Math.max(8, Math.min(128, cfg.chunkSize));
                    }
                    if (cfg.chunkSizeY != 0 && (cfg.chunkSizeY < 4 || cfg.chunkSizeY > 320)) cfg.chunkSizeY = cfg.chunkSizeY < 0 ? 0 : Math.max(4, Math.min(320, cfg.chunkSizeY));
                    if (cfg.chunkGap < -1 || cfg.chunkGap > 256) cfg.chunkGap = cfg.chunkGap < 0 ? -1 : 256;
                    if (cfg.chunkOrder == null || (!cfg.chunkOrder.equalsIgnoreCase("serpentine") && !cfg.chunkOrder.equalsIgnoreCase("nearest"))) {
                        cfg.chunkOrder = "serpentine";
                    }
                    if (cfg.lastArea == null) cfg.lastArea = new ArrayList<>();
                    if (cfg.fleetMode == null || cfg.fleetMode.isBlank()) cfg.fleetMode = "LOCAL";
                    if (cfg.fleetTags == null) cfg.fleetTags = new ArrayList<>();
                    if (cfg.overlayHiddenAreas == null) cfg.overlayHiddenAreas = new java.util.LinkedHashSet<>();
                    if (cfg.overlayHiddenPoints == null) cfg.overlayHiddenPoints = new java.util.LinkedHashSet<>();
                }
            } else {
                save();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * Saved snippets and the pre-2.0 script are no longer read, and the next save drops them from the file. Copies the
     * file once to manhattan-before-3.2.json next to it, so nothing the user wrote is lost.
     */
    static void keepRetired(Path file) throws java.io.IOException {
        Path backup = file.resolveSibling("manhattan-before-3.2.json");
        if (Files.exists(backup)) return;
        String text = Files.readString(file);
        if (text.contains("\"presets\"") || text.contains("\"scriptBeforeV2\"")) Files.copy(file, backup);
    }

    static void save() {
        Path p;
        try {
            p = path();
        } catch (Throwable ignored) {
            return;   // offline tests outside Fabric
        }
        try (Writer w = Files.newBufferedWriter(p)) {
            GSON.toJson(cfg, w);
        } catch (Exception e) {
            e.printStackTrace();
        }
        if (dev.liskov.ui.host.LiskovUiHost.isInitialized()
                && Math.abs(dev.liskov.ui.host.LiskovUiHost.scale() - cfg.uiScale) > 0.01f) {
            cfg.uiScale = dev.liskov.ui.host.LiskovUiHost.scale();
        }
    }
}

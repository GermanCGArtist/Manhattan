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

    /** Workspace layout J opens: "edit" (script editor first) or "monitor" (run telemetry first). */
    String uiLastMode = "edit";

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
    public int chunkSizeY = 16;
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

    /** Which default presets were already offered; newer ones are added once on load (deleted ones stay deleted). */
    int presetsVersion = 1;

    /** 0/1 = scripts of the old one-command-per-line kind; 2 = the script language. Old ones are converted on load. */
    int scriptVersion = 0;

    /** The helpers' automatic triggers were switched off once (2026-11-07: the user wants the script to call them). */
    boolean helpersManual = false;

    /** The script as it was before the conversion to the script language (kept, just in case). */
    List<String> scriptBeforeV2 = null;

    /** Saved snippets: name -> lines. Inserted into the script from the editor. */
    java.util.Map<String, List<String>> presets = Presets.defaults();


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
                try (Reader r = Files.newBufferedReader(p)) {
                    Config c = GSON.fromJson(r, Config.class);
                    if (c != null) cfg = c;
                    if (cfg.script == null) cfg.script = new ArrayList<>();
                    if (cfg.presets == null) cfg.presets = Presets.defaults();
                    if (cfg.chests == null) cfg.chests = new java.util.LinkedHashMap<>();
                    if (cfg.areas == null) cfg.areas = new java.util.LinkedHashMap<>();
                    if (cfg.areaMeta == null) cfg.areaMeta = new java.util.LinkedHashMap<>();
                    if (cfg.captureDir == null) cfg.captureDir = "";
                    if (cfg.captureSet == null || cfg.captureSet.isBlank()) cfg.captureSet = "main";
                    if (cfg.captureType == null) cfg.captureType = "dump";
                    if (!"monitor".equals(cfg.uiLastMode)) cfg.uiLastMode = "edit";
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
                if (cfg.scriptVersion < 2) migrate();
                if (cfg.presetsVersion < Presets.VERSION) {   // new default presets: untouched old ones are replaced
                    cfg.presets = Presets.upgrade(cfg.presets);
                    cfg.presetsVersion = Presets.VERSION;
                    save();
                }
            } else {
                cfg.scriptVersion = 2;
                cfg.presetsVersion = Presets.VERSION;
                save();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /** Old scripts and presets into the script language; the new default presets replace the old ones. */
    private static void migrate() {
        if (!cfg.script.isEmpty()) {
            cfg.scriptBeforeV2 = new ArrayList<>(cfg.script);
            cfg.script = new ArrayList<>(Migrate.convert(cfg.script));
            cfg.script.add(0, "// Converted from the old kind of script. The old one is kept in config/manhattan.json (scriptBeforeV2).");
        }
        java.util.Map<String, List<String>> converted = new java.util.LinkedHashMap<>();
        Presets.defaults().forEach(converted::put);
        java.util.Set<String> oldDefaults = java.util.Set.of("Clear trees", "Replace water and lava", "Mine area", "Profile: AFK mining",
                "Profile: building", "Wait for night, then sleep", "Mine diamonds", "Mine iron and coal", "Mine all common ores",
                "Gather wood", "Farm crops", "Explore", "Strip mine (100 blocks)", "Follow me", "Save home / go home",
                "Go to coordinates", "Clear area, then fill with stone", "Timed mining session (6 x 20 min)", "Pause between jobs",
                "Mine all trees, then take down the scaffolding", "Mine the entire area (layers)", "Fill water with dirt, then mine (chests)",
                "Fill water from dry ground (terminator)", "Remove water (layers)");
        cfg.presets.forEach((k, v) -> {
            if (!oldDefaults.contains(k) && !converted.containsKey(k)) converted.put(k, new ArrayList<>(Migrate.convert(v)));
        });
        cfg.presets = converted;
        cfg.presetsVersion = Presets.VERSION;
        cfg.scriptVersion = 2;
        save();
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

package dev.survivalkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persisted settings (config/survivalkit.json). */
final class Config {
    boolean eat = true;
    boolean defence = true;
    boolean respawn = true;

    /** After dying with a task running: get healthy, then run the same Baritone command again. */
    boolean resume = true;

    /** Deaths within 10 minutes that are still resumed; one more stops the task. 0 = never stop (keep-inventory servers). */
    int maxDeaths = 2;
    boolean sleep = true;

    /** A fleet bot that takes a job first clicks the job's bed, so a death respawns it at the job's camp. */
    boolean spawnAtJobBed = true;
    /** The bed last confirmed as this player's respawn point, and on which server (see SpawnProcess.serverId). */
    int[] spawnBed = null;
    String spawnServer = null;

    /** Leave for the bed early enough to be there before mobs spawn, computed from the distance (instead of at dark). */
    boolean bedPlan = true;
    /** Extra seconds of slack on top of the walking time (eating, restocking, detours). */
    int bedLead = 20;
    boolean restock = true;

    /** Use a golden apple when health is low and the food bar is already full (food alone cannot heal then). */
    boolean golden = true;

    /** Keep running when the game window loses focus (second monitor): turns off vanilla's pause-on-lost-focus. */
    boolean background = true;

    /** Eat when the food level (0-20) is at or below this. */
    int eatBelow = 14;

    /**
     * Off (default): every feature stays idle unless a Baritone task is running (#mine, #farm, #build, ...), so the
     * bot never interferes with you playing by hand. On: also act when Baritone is idle.
     */
    boolean always = false;

    /** At the base (within baseRadius of a chest or the bed) also top up stock that is only somewhat low. */
    boolean topUp = true;

    /** Eat while Baritone keeps walking (plain walking only) instead of stopping. */
    boolean walkEat = true;
    int baseRadius = 24;

    /** Thunderstorms count like night: monsters spawn in daylight and beds work, so go to bed. */
    boolean weather = true;
    /** Learned walking pace to the bed (ticks per block of straight-line distance, detours and stops included). */
    double ticksPerBlock = 5.5;

    /** Reconnect by itself after the server dropped the connection, then carry on with the task. */
    boolean reconnect = true;

    /** Disconnect from the server when the saved bed is missing. */
    boolean logoffOnMissingBed = false;

    int[] bed = null;
    /** Optional backup beds used automatically if the primary bed disappears or is destroyed. */
    java.util.List<int[]> extraBeds = new java.util.ArrayList<>();
    int[] supply = null;
    /** More supply chests (the first one is "supply"); the chest index decides which to visit first. */
    java.util.List<int[]> extraSupplies = new java.util.ArrayList<>();
    /** Optional supply chest areas ({@code [x1, y1, z1, x2, y2, z2]}); chests/barrels inside are auto-discovered. */
    java.util.List<int[]> supplyAreas = new java.util.ArrayList<>();

    /** Where worn-out tools are dropped off (optional; without it they go into the supply chest). */
    int[] returnChest = null;
    /** Optional additional return chests for overflow failover when the primary return chest is full or missing. */
    java.util.List<int[]> extraReturnChests = new java.util.ArrayList<>();
    /** Optional return chest areas ({@code [x1, y1, z1, x2, y2, z2]}); chests/barrels inside are auto-discovered. */
    java.util.List<int[]> returnAreas = new java.util.ArrayList<>();

    /** Restock rules: item id fragment (or @food) -> how many to carry. */
    Map<String, Integer> want = new LinkedHashMap<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static Config cfg = new Config();

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("survivalkit.json");
    }

    static void load() {
        try {
            Path p = path();
            if (Files.exists(p)) {
                try (Reader r = Files.newBufferedReader(p)) {
                    Config c = GSON.fromJson(r, Config.class);
                    if (c != null) cfg = c;
                }
            } else {
                cfg.want.put("@food", 16);
                save();
            }
            if (cfg.want == null) cfg.want = new LinkedHashMap<>();
            if (cfg.extraBeds == null) cfg.extraBeds = new java.util.ArrayList<>();
            if (cfg.extraSupplies == null) cfg.extraSupplies = new java.util.ArrayList<>();
            if (cfg.supplyAreas == null) cfg.supplyAreas = new java.util.ArrayList<>();
            if (cfg.extraReturnChests == null) cfg.extraReturnChests = new java.util.ArrayList<>();
            if (cfg.returnAreas == null) cfg.returnAreas = new java.util.ArrayList<>();
        } catch (Exception e) {
            e.printStackTrace();
        }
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
    }
}

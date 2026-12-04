package dev.harlem;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.harlem.route.HarlemRouter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Harlem's settings ({@code config/harlem.json}), also the script options {@code option("roads.<name>", value)}:
 * {@code roads.mode} is auto, always or never.
 */
public final class HarlemConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** auto = take a road when it is cheaper; always = whenever one connects; never = walk straight. */
    public String mode = "auto";
    public boolean autobahn = true;
    public boolean bundesstrasse = true;
    public boolean strasse = true;
    /** In auto, shorter trips never use roads. */
    public int minTripLength = 128;
    /** Entries and exits farther than this from the start or goal are not considered. */
    public int maxApproach = 256;
    /** In auto, the road must save this share of the cost (0.15 = 15 %). */
    public double minSaving = 0.15;
    /** Cost per block of open ground, against 1.0 for a perfect road. */
    public double offroadFactor = 2.5;
    public double autobahnFactor = 0.55;
    public double bundesFactor = 0.70;
    public double strasseFactor = 0.85;
    /** Use measured travel times per piece (Harlem v2): slow pieces cost more, fast ones less. */
    public boolean measuredTimes = true;
    /** Show the roads in the world. */
    public boolean showRoads = true;

    /** 0 for files written before 2.24.1. */
    public int schema;

    private transient Path file;

    public static HarlemConfig load(Path file) {
        HarlemConfig c = null;
        try {
            if (Files.exists(file)) c = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), HarlemConfig.class);
        } catch (Exception ignored) {
        }
        if (c == null) c = new HarlemConfig();
        c.file = file;
        if (c.schema < 2 && c.offroadFactor == 1.6) c.offroadFactor = 2.5; // the old default: roads were too rarely worth it
        c.schema = 2;
        c.mode = HarlemRouter.Mode.parse(c.mode).name().toLowerCase(Locale.ROOT);
        return c;
    }

    public void save() {
        mode = HarlemRouter.Mode.parse(mode).name().toLowerCase(Locale.ROOT);
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    public HarlemRouter.Settings settings(String dimension) {
        HarlemRouter.Settings s = new HarlemRouter.Settings();
        s.mode = HarlemRouter.Mode.parse(mode);
        s.autobahn = autobahn;
        s.bundesstrasse = bundesstrasse;
        s.strasse = strasse;
        s.minTripLength = Math.max(0, minTripLength);
        s.maxApproach = Math.max(8, maxApproach);
        s.minSaving = Math.max(0, Math.min(0.9, minSaving));
        s.offroadFactor = Math.max(0.1, offroadFactor);
        s.autobahnFactor = Math.max(0.05, autobahnFactor);
        s.bundesFactor = Math.max(0.05, bundesFactor);
        s.strasseFactor = Math.max(0.05, strasseFactor);
        if (dimension != null) s.dimension = dimension;
        if (measuredTimes) s.timing = HarlemTimings::factor;
        return s;
    }
}

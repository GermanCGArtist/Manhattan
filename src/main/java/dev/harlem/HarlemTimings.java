package dev.harlem;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measured travel times per road piece ({@code config/harlem-timings.json}, kept per client): how many ticks a bot
 * needed per block, as a running average. The router scales a piece's cost by {@link #factor}: a piece where bots
 * crawl (a climb, a crowd, a bad floor) gets dearer, an easy one a little cheaper.
 */
public final class HarlemTimings {
    /** Ticks per block of an unhindered walk with some sprinting: factor 1. */
    public static final double EXPECTED_TPB = 4.0;
    static final double MIN_FACTOR = 0.75, MAX_FACTOR = 3.0;
    /** Weight of a new measurement in the running average. */
    static final double ALPHA = 0.3;

    /** "carriageway#segment" → {ticks per block, samples}. */
    private static final Map<String, double[]> times = new ConcurrentHashMap<>();
    private static Path file;
    private static boolean dirty;

    private HarlemTimings() {}

    static void load(Path f) {
        file = f;
        times.clear();
        try {
            if (Files.exists(f)) {
                Map<String, double[]> m = new Gson().fromJson(Files.readString(f, StandardCharsets.UTF_8),
                        new TypeToken<Map<String, double[]>>() {}.getType());
                if (m != null) m.forEach((k, v) -> { if (v != null && v.length == 2) times.put(k, v); });
            }
        } catch (Exception ignored) {
        }
    }

    /** One passage: {@code blocks} long, {@code ticks} taken. Very short pieces and stops (over 20 t/b) are ignored. */
    public static void record(String carriageway, int segment, double blocks, int ticks) {
        if (carriageway == null || segment < 0 || blocks < 4 || ticks <= 0) return;
        double tpb = ticks / blocks;
        if (tpb > 20) return;   // stood still (eating, a fight, a stop): not the road's fault
        String k = carriageway + "#" + segment;
        times.compute(k, (key, old) -> old == null ? new double[]{tpb, 1}
                : new double[]{old[0] + ALPHA * (tpb - old[0]), old[1] + 1});
        dirty = true;
    }

    /** The cost factor of a piece: 1 without measurements. */
    public static double factor(String carriageway, int segment) {
        double[] t = times.get(carriageway + "#" + segment);
        if (t == null) return 1;
        return Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, t[0] / EXPECTED_TPB));
    }

    /** Ticks per block measured on a piece, or 0. */
    public static double ticksPerBlock(String carriageway, int segment) {
        double[] t = times.get(carriageway + "#" + segment);
        return t == null ? 0 : t[0];
    }

    /** Forgets a piece's times (it was rebuilt). */
    public static void forget(String carriageway) {
        times.keySet().removeIf(k -> k.startsWith(carriageway + "#"));
        dirty = true;
    }

    /** Writes the file if anything changed (after a trip). */
    public static void save() {
        if (!dirty || file == null) return;
        dirty = false;
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, new Gson().toJson(new HashMap<>(times)), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    /** For tests. */
    static void clearForTest() {
        times.clear();
        file = null;
    }
}

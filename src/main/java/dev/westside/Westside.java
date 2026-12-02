package dev.westside;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import dev.westside.own.Ledger;
import dev.westside.plan.CraftPlanner;
import dev.westside.recipe.Recipes;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Westside, the inventory engine: what the bot may use ({@link Ledger}), the recipes, the craft planner and the
 * settings of craft jobs (where to fetch from, where results go). Ticked by Manhattan every client tick.
 * <p>
 * The ledger is kept per world and player in config/manhattan-westside/(world)-(player).json.
 */
public final class Westside {
    private Westside() {}

    private static final Ledger ledger = new Ledger();
    private static String ledgerKey;
    private static boolean dirty;
    private static int saveTimer;

    private static volatile boolean ownPickups = true;   // what a running script picks up may be used
    private static volatile int jobs;                    // craft jobs running (they credit what they bring in)
    private static volatile List<BlockPos> output = List.of();
    private static volatile List<BlockPos> storage = List.of();
    private static volatile Map<String, Integer> lastMissing = Map.of();
    private static volatile Set<String> chain = Set.of();   // the drawn crafting chain (empty = no limit)
    private static volatile boolean outputFull;              // the last store left products in the inventory

    // ------------------------------------------------------------------ tick

    /**
     * Called every client tick. {@code scriptRunning}: a Manhattan script runs; {@code moving}: a chest, craft or
     * trade helper is moving items for the script (what arrives then was fetched or made, so it is credited).
     */
    public static synchronized void tick(Minecraft mc, boolean scriptRunning, boolean moving) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            if (ledgerKey != null) save();
            ledgerKey = null;
            return;
        }
        String key = key(mc, p);
        if (!key.equals(ledgerKey)) {
            if (ledgerKey != null) save();
            ledgerKey = key;
            load();
        }
        // a helper's last items arrive in the tick it ends: keep crediting a few ticks after
        movingGrace = moving ? GRACE : Math.max(0, movingGrace - 1);
        if (lastScript && !scriptRunning) resetJobSettings();   // a script's craft settings end with it
        lastScript = scriptRunning;
        observe(p);
        if (dirty && ++saveTimer >= 100) save();
    }

    private static final int GRACE = 5;
    private static int movingGrace;
    private static boolean lastScript;

    /** Brings the ledger up to the inventory now (between ticks: what was just fetched counts at once). */
    public static synchronized void sync() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || ledgerKey == null) return;
        observe(mc.player);
    }

    private static void observe(LocalPlayer p) {
        boolean ours = jobs > 0 || movingGrace > 0;
        boolean credit = ours || (lastScript && ownPickups);
        Map<String, Integer> before = ledger.all();
        ledger.observe(plainCounts(p), credit, ours);
        if (!before.equals(ledger.all())) dirty = true;
    }

    /** Plain items in the main inventory and hotbar: no enchantment, name, damage or other changed data. */
    public static Map<String, Integer> plainCounts(LocalPlayer p) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty() || !plain(st)) continue;
            m.merge(Recipes.idOf(st.getItem()), st.getCount(), Integer::sum);
        }
        return m;
    }

    /** A stack Westside may use at all: nothing about it differs from a freshly made one. */
    public static boolean plain(ItemStack st) {
        return st.getComponentsPatch().isEmpty();
    }

    /** How many of the item the bot may use now (owned and in the inventory). */
    public static int usable(LocalPlayer p, Item it) {
        String id = Recipes.idOf(it);
        int have = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.is(it) && plain(st)) have += st.getCount();
        }
        return Math.min(have, ledger.owned(id));
    }

    public static Ledger ledger() {
        return ledger;
    }

    // ------------------------------------------------------------------ jobs and settings

    public static void jobStarted() {
        jobs++;
    }

    public static void jobEnded() {
        jobs = Math.max(0, jobs - 1);
    }

    public static boolean ownPickups() {
        return ownPickups;
    }

    public static void setOwnPickups(boolean on) {
        ownPickups = on;
    }

    /** Where craft jobs put their products, nearest with room first (empty = keep them). */
    public static List<BlockPos> output() {
        return output;
    }

    public static void setOutput(List<BlockPos> chests) {
        output = chests == null ? List.of() : List.copyOf(chests);
        outputFull = false;
    }

    public static boolean outputFull() {
        return outputFull;
    }

    public static void setOutputFull(boolean full) {
        outputFull = full;
    }

    public static Set<String> chain() {
        return chain;
    }

    /** Limits craft jobs to a drawn chain: only its crafted items are made, its inputs only fetched. */
    public static void setChain(Set<String> items) {
        chain = items == null ? Set.of() : Set.copyOf(items);
    }

    /** Settings a script set for its craft jobs; cleared when it ends. */
    public static void resetJobSettings() {
        output = List.of();
        storage = List.of();
        chain = Set.of();
        outputFull = false;
        ownPickups = true;
    }

    public static List<BlockPos> storage() {
        return storage;
    }

    public static void setStorage(List<BlockPos> chests) {
        storage = chests == null ? List.of() : List.copyOf(chests);
    }

    public static Map<String, Integer> lastMissing() {
        return lastMissing;
    }

    public static void setLastMissing(Map<String, Integer> m) {
        lastMissing = m == null ? Map.of() : new LinkedHashMap<>(m);
    }

    /** A planner over the known recipes for making {@code target}; {@code noCraft}: items only ever fetched. */
    public static CraftPlanner planner(String target, Set<String> noCraft) {
        return new CraftPlanner(dev.westside.plan.Chain.restrict(Recipes.byOutput(), chain, target), id -> {
            Item it = Recipes.item(id);
            return it == null ? 64 : new ItemStack(it).getMaxStackSize();
        }, noCraft);
    }

    /** Inventory slots a craft batch may fill: empty ones plus the ones the owned items already fill. */
    public static int freeSlots(LocalPlayer p, CraftPlanner pl) {
        int empty = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getItem(i).isEmpty()) empty++;
        return empty + pl.slots(ledger.all());
    }

    // ------------------------------------------------------------------ saving

    private static final Gson GSON = new Gson();

    private static String key(Minecraft mc, LocalPlayer p) {
        String world = mc.getSingleplayerServer() != null
                ? "sp-" + mc.getSingleplayerServer().getWorldData().getLevelName()
                : "mp-" + (mc.getCurrentServer() != null ? mc.getCurrentServer().ip : "unknown");
        return (world + "-" + p.getGameProfile().name()).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("manhattan-westside").resolve(ledgerKey + ".json");
    }

    private static void load() {
        try {
            Path f = file();
            if (Files.exists(f)) {
                Map<String, Integer> m = GSON.fromJson(Files.readString(f), new TypeToken<Map<String, Integer>>() {}.getType());
                ledger.restore(m);
            } else {
                ledger.restore(null);
            }
        } catch (Exception e) {
            System.out.println("[Westside] could not read the ledger: " + e);
            ledger.restore(null);
        }
        dirty = false;
    }

    private static void save() {
        saveTimer = 0;
        if (!dirty || ledgerKey == null) return;
        dirty = false;
        try {
            Path f = file();
            Files.createDirectories(f.getParent());
            Files.writeString(f, GSON.toJson(ledger.snapshot()));
        } catch (Exception e) {
            System.out.println("[Westside] could not save the ledger: " + e);
        }
    }

    /** Text for messages: "3 cobblestone, 1 bow". */
    public static String describe(Map<String, Integer> items) {
        List<String> parts = new ArrayList<>();
        items.forEach((k, v) -> parts.add(v + " " + k.replace("minecraft:", "")));
        return String.join(", ", parts);
    }
}

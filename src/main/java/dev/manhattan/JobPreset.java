package dev.manhattan;

import dev.liskov.core.sync.SyncWire;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Structured, serializable job preset (.mpreset JSON) for Manhattan's Job Presets UI.
 * Compiles to a clean Manhattan script via {@link JobPresetCompiler} and persists locally or on
 * a Liskov server drive via {@link JobPresetStore}.
 */
public final class JobPreset {

    public enum Template {
        VILLAGER_TRADE("Villager Trading", "TRADE"),
        AREA_MINE("Area Mining", "MINE"),
        FILL_WATER("Fill Water", "FILL"),
        CLEAR_TREES("Clear Trees", "TREES");

        public final String displayName;
        public final String shortTag;

        Template(String displayName, String shortTag) {
            this.displayName = displayName;
            this.shortTag = shortTag;
        }
    }

    public int version = 1;
    public String id = "";
    public String name = "New Preset";
    public Template template = Template.VILLAGER_TRADE;
    public String description = "";
    public String authorName = "";
    public long updatedAtMs = 0L;

    public SafetyConfig safety = new SafetyConfig();
    public VillagerTradeConfig villager = new VillagerTradeConfig();
    public AreaMineConfig areaMine = new AreaMineConfig();
    public FillWaterConfig fillWater = new FillWaterConfig();
    public ClearTreesConfig clearTrees = new ClearTreesConfig();

    public transient String driveId = "local";
    public transient String serverFolderId = "shared";
    public transient String relativePath = "";
    public transient Path sourceFile = null;
    public transient boolean cloudOnly = false;
    public transient SyncWire.RepoEntry cloudEntry = null;

    public static final class PosRef {
        public int x;
        public int y;
        public int z;
        public String label = "";
        public boolean set = false;

        public String summary() {
            if (!set) return "Not set";
            String coords = "(" + x + ", " + y + ", " + z + ")";
            return (label == null || label.isBlank()) ? coords : label + " " + coords;
        }

        public void setPos(int x, int y, int z, String label) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.label = label == null ? "" : label;
            this.set = true;
        }

        public void clear() {
            this.x = 0;
            this.y = 0;
            this.z = 0;
            this.label = "";
            this.set = false;
        }

        public PosRef copy() {
            PosRef c = new PosRef();
            c.x = this.x;
            c.y = this.y;
            c.z = this.z;
            c.label = this.label == null ? "" : this.label;
            c.set = this.set;
            return c;
        }
    }

    public static final class AreaRef {
        public String label = "";
        public List<int[]> boxes = new ArrayList<>();

        public boolean isSet() {
            return boxes != null && !boxes.isEmpty();
        }

        public long totalBlocks() {
            if (boxes == null || boxes.isEmpty()) return 0L;
            long total = 0L;
            for (int[] b : boxes) {
                if (b == null || b.length < 6) continue;
                long dx = Math.abs((long) b[3] - b[0]) + 1L;
                long dy = Math.abs((long) b[4] - b[1]) + 1L;
                long dz = Math.abs((long) b[5] - b[2]) + 1L;
                total += dx * dy * dz;
            }
            return total;
        }

        public String summary() {
            if (!isSet()) return "Not set";
            int[] f = boxes.get(0);
            String boxWord = boxes.size() == 1 ? "1 box" : boxes.size() + " boxes";
            String base = boxWord + ", " + totalBlocks() + " blocks";
            if (f != null && f.length >= 6) {
                base += " (" + f[0] + ", " + f[1] + ", " + f[2] + " -> " + f[3] + ", " + f[4] + ", " + f[5] + ")";
            }
            return (label == null || label.isBlank()) ? base : label + ": " + base;
        }

        public void setSingleBox(int x1, int y1, int z1, int x2, int y2, int z2, String label) {
            if (this.boxes == null) this.boxes = new ArrayList<>();
            this.boxes.clear();
            this.boxes.add(normalizeBox(x1, y1, z1, x2, y2, z2));
            this.label = label == null ? "" : label;
        }

        public void setBoxes(List<int[]> boxes, String label) {
            if (this.boxes == null) this.boxes = new ArrayList<>();
            this.boxes.clear();
            if (boxes != null) {
                for (int[] b : boxes) {
                    if (b != null && b.length >= 6) {
                        this.boxes.add(normalizeBox(b[0], b[1], b[2], b[3], b[4], b[5]));
                    }
                }
            }
            this.label = label == null ? "" : label;
        }

        public void clear() {
            if (this.boxes != null) this.boxes.clear();
            this.label = "";
        }

        public AreaRef copy() {
            AreaRef c = new AreaRef();
            c.label = this.label == null ? "" : this.label;
            c.boxes = new ArrayList<>();
            if (this.boxes != null) {
                for (int[] b : this.boxes) {
                    if (b != null && b.length >= 6) {
                        c.boxes.add(normalizeBox(b[0], b[1], b[2], b[3], b[4], b[5]));
                    }
                }
            }
            return c;
        }

        private static int[] normalizeBox(int x1, int y1, int z1, int x2, int y2, int z2) {
            return new int[]{
                    Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
                    Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2)
            };
        }
    }

    public static final class SafetyConfig {
        public boolean autoEat = true;
        public int eatBelow = 14;
        public PosRef foodChest = new PosRef();
        public String foodItem = "food";   // "food" = any good food the chest has
        public int foodTakeCount = 16;

        public boolean defendMobs = false;
        public int defendMinHealth = 8;
        public int defendRadius = 7;

        public boolean autoSleep = false;
        public PosRef bed = new PosRef();
        public int bedLead = 5;
        public boolean logoffOnMissingBed = false;

        public boolean confineToWorkArea = true;
        public AreaRef protectArea = new AreaRef();
        public boolean allowBreak = false;
        public boolean allowPlace = false;
        public boolean collectXp = true;
        public boolean logoffOnDone = false;
        public boolean logoffOnError = false;

        public SafetyConfig copy() {
            SafetyConfig c = new SafetyConfig();
            c.autoEat = this.autoEat;
            c.eatBelow = this.eatBelow;
            c.foodChest = this.foodChest != null ? this.foodChest.copy() : new PosRef();
            c.foodItem = this.foodItem == null ? "food" : this.foodItem;
            c.foodTakeCount = this.foodTakeCount;
            c.defendMobs = this.defendMobs;
            c.defendMinHealth = this.defendMinHealth;
            c.defendRadius = this.defendRadius;
            c.autoSleep = this.autoSleep;
            c.bed = this.bed != null ? this.bed.copy() : new PosRef();
            c.bedLead = this.bedLead;
            c.logoffOnMissingBed = this.logoffOnMissingBed;
            c.confineToWorkArea = this.confineToWorkArea;
            c.protectArea = this.protectArea != null ? this.protectArea.copy() : new AreaRef();
            c.allowBreak = this.allowBreak;
            c.allowPlace = this.allowPlace;
            c.collectXp = this.collectXp;
            c.logoffOnDone = this.logoffOnDone;
            c.logoffOnError = this.logoffOnError;
            return c;
        }
    }

    public static final class VillagerTradeConfig {
        public String profession = "armorer";
        public String tradeId = "armorer:iron_ingot->emerald";
        public String payItem = "iron_ingot";
        public String payItemB = "";
        public String receiveItem = "emerald";
        public String requiredEnchant = "";
        public boolean unpackPayFromBlock = true;
        public int lowPayThreshold = 64;
        public int minPayPerTrade = 4;
        public boolean compactResult = true;
        public boolean waitOnSoldOut = true;
        public int stopAfterReceived = 0;
        /** Never end on its own: wait for refills and restocks until the user presses Stop. */
        public boolean repeatForever = false;
        public AreaRef tradeHall = new AreaRef();
        public AreaRef sourceChests = new AreaRef();
        public AreaRef secondarySourceChests = new AreaRef();
        public AreaRef returnChests = new AreaRef();
        public PosRef craftingTable = new PosRef();

        public VillagerTradeConfig copy() {
            VillagerTradeConfig c = new VillagerTradeConfig();
            c.profession = nonNull(this.profession, "armorer");
            c.tradeId = nonNull(this.tradeId, "armorer:iron_ingot->emerald");
            c.payItem = nonNull(this.payItem, "iron_ingot");
            c.payItemB = nonNull(this.payItemB, "");
            c.receiveItem = nonNull(this.receiveItem, "emerald");
            c.requiredEnchant = nonNull(this.requiredEnchant, "");
            c.unpackPayFromBlock = this.unpackPayFromBlock;
            c.lowPayThreshold = this.lowPayThreshold;
            c.minPayPerTrade = this.minPayPerTrade;
            c.compactResult = this.compactResult;
            c.waitOnSoldOut = this.waitOnSoldOut;
            c.stopAfterReceived = this.stopAfterReceived;
            c.repeatForever = this.repeatForever;
            c.tradeHall = this.tradeHall != null ? this.tradeHall.copy() : new AreaRef();
            c.sourceChests = this.sourceChests != null ? this.sourceChests.copy() : new AreaRef();
            c.secondarySourceChests = this.secondarySourceChests != null ? this.secondarySourceChests.copy() : new AreaRef();
            c.returnChests = this.returnChests != null ? this.returnChests.copy() : new AreaRef();
            c.craftingTable = this.craftingTable != null ? this.craftingTable.copy() : new PosRef();
            return c;
        }
    }

    public static final class AreaMineConfig {
        public AreaRef workArea = new AreaRef();
        public int layersPerPass = 2;
        public int insetHorizontal = 0;
        public PosRef dumpChest = new PosRef();
        public PosRef toolChest = new PosRef();
        public PosRef returnChest = new PosRef();
        public boolean collectScaffold = true;
        public boolean pickupDrops = true;
        public boolean dumpOnFull = true;
        public boolean restockTools = false;

        public AreaMineConfig copy() {
            AreaMineConfig c = new AreaMineConfig();
            c.workArea = this.workArea != null ? this.workArea.copy() : new AreaRef();
            c.layersPerPass = this.layersPerPass;
            c.insetHorizontal = this.insetHorizontal;
            c.dumpChest = this.dumpChest != null ? this.dumpChest.copy() : new PosRef();
            c.toolChest = this.toolChest != null ? this.toolChest.copy() : new PosRef();
            c.returnChest = this.returnChest != null ? this.returnChest.copy() : new PosRef();
            c.collectScaffold = this.collectScaffold;
            c.pickupDrops = this.pickupDrops;
            c.dumpOnFull = this.dumpOnFull;
            c.restockTools = this.restockTools;
            return c;
        }
    }

    public static final class FillWaterConfig {
        public AreaRef workArea = new AreaRef();
        public int expandHorizontal = 0;
        public String fillBlock = "dirt";
        public PosRef materialChest = new PosRef();
        public boolean putLeftoverBack = true;

        public FillWaterConfig copy() {
            FillWaterConfig c = new FillWaterConfig();
            c.workArea = this.workArea != null ? this.workArea.copy() : new AreaRef();
            c.expandHorizontal = this.expandHorizontal;
            c.fillBlock = nonNull(this.fillBlock, "dirt");
            c.materialChest = this.materialChest != null ? this.materialChest.copy() : new PosRef();
            c.putLeftoverBack = this.putLeftoverBack;
            return c;
        }
    }

    public static final class ClearTreesConfig {
        public AreaRef workArea = new AreaRef();
        public PosRef woodChest = new PosRef();
        public String scaffoldBlock = "dirt";

        public ClearTreesConfig copy() {
            ClearTreesConfig c = new ClearTreesConfig();
            c.workArea = this.workArea != null ? this.workArea.copy() : new AreaRef();
            c.woodChest = this.woodChest != null ? this.woodChest.copy() : new PosRef();
            c.scaffoldBlock = nonNull(this.scaffoldBlock, "dirt");
            return c;
        }
    }

    public static JobPreset newDefault(Template template, String name) {
        JobPreset p = new JobPreset();
        p.template = template != null ? template : Template.VILLAGER_TRADE;
        p.name = (name == null || name.isBlank()) ? p.template.displayName : name.trim();
        p.id = JobPresetStore.sanitizeId(p.name);
        p.updatedAtMs = System.currentTimeMillis();
        if (p.template == Template.AREA_MINE) {
            p.safety.allowBreak = true;
            p.safety.allowPlace = true;
        } else if (p.template == Template.FILL_WATER || p.template == Template.CLEAR_TREES) {
            p.safety.allowBreak = true;
            p.safety.allowPlace = true;
        }
        p.ensureInitialized();
        return p;
    }

    public void ensureInitialized() {
        if (version <= 0) version = 1;
        if (id == null) id = "";
        if (name == null || name.isBlank()) name = "New Preset";
        if (template == null) template = Template.VILLAGER_TRADE;
        if (description == null) description = "";
        if (authorName == null) authorName = "";
        if (driveId == null || driveId.isBlank()) driveId = "local";
        if (serverFolderId == null || serverFolderId.isBlank()) serverFolderId = "shared";
        if (relativePath == null) relativePath = "";

        if (safety == null) safety = new SafetyConfig();
        if (safety.foodChest == null) safety.foodChest = new PosRef();
        if (safety.foodItem == null || safety.foodItem.isBlank()) safety.foodItem = "food";
        if (safety.bed == null) safety.bed = new PosRef();
        if (safety.protectArea == null) safety.protectArea = new AreaRef();
        if (safety.protectArea.boxes == null) safety.protectArea.boxes = new ArrayList<>();

        if (villager == null) villager = new VillagerTradeConfig();
        villager.profession = nonNull(villager.profession, "armorer");
        villager.tradeId = nonNull(villager.tradeId, "armorer:iron_ingot->emerald");
        villager.payItem = nonNull(villager.payItem, "iron_ingot");
        villager.payItemB = nonNull(villager.payItemB, "");
        villager.receiveItem = nonNull(villager.receiveItem, "emerald");
        villager.requiredEnchant = nonNull(villager.requiredEnchant, "");
        if (villager.tradeHall == null) villager.tradeHall = new AreaRef();
        if (villager.tradeHall.boxes == null) villager.tradeHall.boxes = new ArrayList<>();
        if (villager.sourceChests == null) villager.sourceChests = new AreaRef();
        if (villager.sourceChests.boxes == null) villager.sourceChests.boxes = new ArrayList<>();
        if (villager.secondarySourceChests == null) villager.secondarySourceChests = new AreaRef();
        if (villager.secondarySourceChests.boxes == null) villager.secondarySourceChests.boxes = new ArrayList<>();
        if (villager.returnChests == null) villager.returnChests = new AreaRef();
        if (villager.returnChests.boxes == null) villager.returnChests.boxes = new ArrayList<>();
        if (villager.craftingTable == null) villager.craftingTable = new PosRef();

        if (areaMine == null) areaMine = new AreaMineConfig();
        if (areaMine.workArea == null) areaMine.workArea = new AreaRef();
        if (areaMine.workArea.boxes == null) areaMine.workArea.boxes = new ArrayList<>();
        if (areaMine.dumpChest == null) areaMine.dumpChest = new PosRef();
        if (areaMine.toolChest == null) areaMine.toolChest = new PosRef();
        if (areaMine.returnChest == null) areaMine.returnChest = new PosRef();

        if (fillWater == null) fillWater = new FillWaterConfig();
        if (fillWater.workArea == null) fillWater.workArea = new AreaRef();
        if (fillWater.workArea.boxes == null) fillWater.workArea.boxes = new ArrayList<>();
        fillWater.fillBlock = nonNull(fillWater.fillBlock, "dirt");
        if (fillWater.materialChest == null) fillWater.materialChest = new PosRef();

        if (clearTrees == null) clearTrees = new ClearTreesConfig();
        if (clearTrees.workArea == null) clearTrees.workArea = new AreaRef();
        if (clearTrees.workArea.boxes == null) clearTrees.workArea.boxes = new ArrayList<>();
        if (clearTrees.woodChest == null) clearTrees.woodChest = new PosRef();
        clearTrees.scaffoldBlock = nonNull(clearTrees.scaffoldBlock, "dirt");
    }

    public JobPreset deepCopy(String newId, String newName) {
        ensureInitialized();
        JobPreset c = new JobPreset();
        c.version = this.version;
        c.id = (newId == null || newId.isBlank()) ? JobPresetStore.sanitizeId(newName) : newId;
        c.name = (newName == null || newName.isBlank()) ? this.name : newName;
        c.template = this.template;
        c.description = this.description;
        c.authorName = this.authorName;
        c.updatedAtMs = System.currentTimeMillis();
        c.safety = this.safety.copy();
        c.villager = this.villager.copy();
        c.areaMine = this.areaMine.copy();
        c.fillWater = this.fillWater.copy();
        c.clearTrees = this.clearTrees.copy();
        c.driveId = "local";
        c.serverFolderId = this.serverFolderId;
        c.relativePath = "";
        c.sourceFile = null;
        c.cloudOnly = false;
        c.cloudEntry = null;
        return c;
    }

    public void copyLocationsAndSafetyFrom(JobPreset other) {
        if (other == null) return;
        other.ensureInitialized();
        ensureInitialized();
        this.safety = other.safety.copy();
        this.villager.tradeHall = other.villager.tradeHall.copy();
        this.villager.sourceChests = other.villager.sourceChests.copy();
        this.villager.secondarySourceChests = other.villager.secondarySourceChests.copy();
        this.villager.returnChests = other.villager.returnChests.copy();
        this.villager.craftingTable = other.villager.craftingTable.copy();

        this.areaMine.workArea = other.areaMine.workArea.copy();
        this.areaMine.dumpChest = other.areaMine.dumpChest.copy();
        this.areaMine.toolChest = other.areaMine.toolChest.copy();
        this.areaMine.returnChest = other.areaMine.returnChest.copy();

        this.fillWater.workArea = other.fillWater.workArea.copy();
        this.fillWater.materialChest = other.fillWater.materialChest.copy();

        this.clearTrees.workArea = other.clearTrees.workArea.copy();
        this.clearTrees.woodChest = other.clearTrees.woodChest.copy();
    }

    public boolean isServerDrive() {
        return driveId != null && !driveId.isBlank() && !"local".equalsIgnoreCase(driveId);
    }

    public String primaryIconItem() {
        if (template == null) return "emerald";
        return switch (template) {
            case VILLAGER_TRADE -> {
                if (villager != null) {
                    if (villager.receiveItem != null && !villager.receiveItem.isBlank()) yield villager.receiveItem;
                    if (villager.payItem != null && !villager.payItem.isBlank()) yield villager.payItem;
                }
                yield "emerald";
            }
            case AREA_MINE -> "diamond_pickaxe";
            case FILL_WATER -> "water_bucket";
            case CLEAR_TREES -> "oak_log";
        };
    }

    private static String nonNull(String s, String fallback) {
        return s == null ? fallback : s;
    }
}

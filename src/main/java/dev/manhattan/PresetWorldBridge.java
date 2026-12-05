package dev.manhattan;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import static dev.manhattan.Config.cfg;

/**
 * Bridge between the Job Presets UI and the Minecraft world:
 * aiming/picking blocks and areas, reading saved areas/spots, live preflight checks, and 3D Gizmo preview.
 */
public final class PresetWorldBridge {

    public enum CheckSeverity {
        OK,
        WARN,
        ERROR
    }

    public record CheckItem(String label, String detail, CheckSeverity severity) {}

    public record PreflightReport(List<CheckItem> items, boolean canRun) {}

    public record SavedAreaChoice(String name, List<int[]> boxes, String summary) {}

    public record SavedSpotChoice(String name, String kind, int x, int y, int z) {}

    private enum AimKind { NONE, BLOCK, AREA }

    private static Runnable openWindowHook;
    private static Runnable closeWindowHook;
    private static Runnable activeReopenHook;

    private static AimKind aimKind = AimKind.NONE;
    private static String aimPrompt = "";
    private static Values.Pos aimCorner1 = null;
    private static Consumer<JobPreset.PosRef> blockCallback = null;
    private static Consumer<JobPreset.AreaRef> areaCallback = null;

    private PresetWorldBridge() {}

    public static void setWindowHooks(Runnable openWindow, Runnable closeWindow) {
        openWindowHook = openWindow;
        closeWindowHook = closeWindow;
    }

    // ------------------------------------------------------------------ Aiming API

    public static void startAimBlock(String prompt, Consumer<JobPreset.PosRef> onPick) {
        startAimBlock(prompt, closeWindowHook, openWindowHook, onPick);
    }

    public static void startAimBlock(String prompt, Runnable closeSelf, Runnable reopenSelf, Consumer<JobPreset.PosRef> onPick) {
        aimKind = AimKind.BLOCK;
        aimPrompt = (prompt == null || prompt.isBlank()) ? "Look at a block and press J (Esc/K cancels)" : prompt;
        aimCorner1 = null;
        blockCallback = onPick;
        areaCallback = null;
        activeReopenHook = reopenSelf != null ? reopenSelf : openWindowHook;
        if (closeSelf != null) {
            closeSelf.run();
        }
        Util.msg(aimPrompt);
    }

    public static void startAimArea(String prompt, Consumer<JobPreset.AreaRef> onPick) {
        startAimArea(prompt, closeWindowHook, openWindowHook, onPick);
    }

    public static void startAimArea(String prompt, Runnable closeSelf, Runnable reopenSelf, Consumer<JobPreset.AreaRef> onPick) {
        aimKind = AimKind.AREA;
        aimPrompt = (prompt == null || prompt.isBlank()) ? "Aim corner 1 and press J" : prompt;
        aimCorner1 = null;
        blockCallback = null;
        areaCallback = onPick;
        activeReopenHook = reopenSelf != null ? reopenSelf : openWindowHook;
        if (closeSelf != null) {
            closeSelf.run();
        }
        Util.msg(aimPrompt);
    }

    public static boolean isAiming() {
        return aimKind != AimKind.NONE;
    }

    public static String aimPromptText() {
        if (aimKind == AimKind.AREA && aimCorner1 != null) {
            return "Corner 1: (" + aimCorner1.x() + ", " + aimCorner1.y() + ", " + aimCorner1.z() + ") — aim corner 2 and press J";
        }
        return aimPrompt;
    }

    public static void cancelAim() {
        boolean wasAiming = isAiming();
        Runnable reopen = activeReopenHook != null ? activeReopenHook : openWindowHook;
        clearAimState();
        if (wasAiming && reopen != null) {
            reopen.run();
        }
    }

    public static boolean handleAimCapture() {
        if (aimKind == AimKind.NONE) return false;
        Places.Target target = Places.target();
        if (target == null) {
            Util.msg("Look at a block first.");
            return true;
        }

        if (aimKind == AimKind.BLOCK) {
            JobPreset.PosRef ref = new JobPreset.PosRef();
            ref.setPos(target.pos().x(), target.pos().y(), target.pos().z(), target.name());
            Consumer<JobPreset.PosRef> cb = blockCallback;
            Runnable reopen = activeReopenHook != null ? activeReopenHook : openWindowHook;
            clearAimState();
            if (cb != null) cb.accept(ref);
            if (reopen != null) reopen.run();
            return true;
        }

        if (aimKind == AimKind.AREA) {
            if (aimCorner1 == null) {
                aimCorner1 = target.pos();
                Util.msg("Corner 1 set at " + aimCorner1 + ". Look at corner 2 and press J.");
                return true;
            }
            JobPreset.AreaRef area = new JobPreset.AreaRef();
            area.setSingleBox(
                    aimCorner1.x(), aimCorner1.y(), aimCorner1.z(),
                    target.pos().x(), target.pos().y(), target.pos().z(),
                    "Aimed Area"
            );
            Consumer<JobPreset.AreaRef> cb = areaCallback;
            Runnable reopen = activeReopenHook != null ? activeReopenHook : openWindowHook;
            clearAimState();
            if (cb != null) cb.accept(area);
            if (reopen != null) reopen.run();
            return true;
        }
        return false;
    }

    private static void clearAimState() {
        aimKind = AimKind.NONE;
        aimPrompt = "";
        aimCorner1 = null;
        blockCallback = null;
        areaCallback = null;
        activeReopenHook = null;
    }

    // ------------------------------------------------------------------ Direct Fetchers

    public static JobPreset.PosRef fetchLookedAtBlock() {
        try {
            Places.Target t = Places.target();
            if (t == null) return null;
            JobPreset.PosRef ref = new JobPreset.PosRef();
            ref.setPos(t.pos().x(), t.pos().y(), t.pos().z(), t.name());
            return ref;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static JobPreset.AreaRef fetchCurrentSelectionArea() {
        try {
            List<int[]> boxes = Areas.read();
            if (boxes == null || boxes.isEmpty()) return null;
            JobPreset.AreaRef ref = new JobPreset.AreaRef();
            ref.setBoxes(boxes, "Selection");
            return ref;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static List<SavedAreaChoice> listSavedAreas() {
        List<SavedAreaChoice> out = new ArrayList<>();
        try {
            for (AreasView.AreaEntry e : AreasView.list()) {
                List<int[]> boxes = null;
                if (e.isLast() && cfg != null) {
                    boxes = cfg.lastArea;
                } else if (cfg != null && cfg.areas != null) {
                    boxes = cfg.areas.get(e.name());
                }
                if (boxes == null || boxes.isEmpty()) continue;
                List<int[]> copy = new ArrayList<>(boxes.size());
                for (int[] b : boxes) {
                    if (b != null && b.length >= 6) copy.add(b.clone());
                }
                if (!copy.isEmpty()) {
                    out.add(new SavedAreaChoice(e.name(), copy, e.summary()));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static List<SavedSpotChoice> listSavedSpots() {
        List<SavedSpotChoice> out = new ArrayList<>();
        try {
            for (PlacesView.SavedSpot s : PlacesView.spots()) {
                out.add(new SavedSpotChoice(s.name(), s.kind(), s.x(), s.y(), s.z()));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ------------------------------------------------------------------ Live Preflight

    public static PreflightReport evaluatePreflight(JobPreset preset) {
        List<CheckItem> items = new ArrayList<>();
        if (preset == null) {
            items.add(new CheckItem("Preset", "No preset selected", CheckSeverity.ERROR));
            return new PreflightReport(items, false);
        }
        preset.ensureInitialized();

        Level level = currentLevel();

        switch (preset.template) {
            case VILLAGER_TRADE -> evalVillagerTrade(preset, level, items);
            case AREA_MINE -> evalAreaMine(preset, level, items);
            case FILL_WATER -> evalFillWater(preset, level, items);
            case CLEAR_TREES -> evalClearTrees(preset, level, items);
            case CRAFT -> evalCraft(preset, level, items);
        }

        // Common safety checks
        JobPreset.SafetyConfig s = preset.safety;
        if (s.autoEat && s.foodChest.set && level != null) {
            checkStorageBlock(level, "Food chest", s.foodChest, items);
        }
        if (s.autoSleep) {
            if (!s.bed.set) {
                items.add(new CheckItem("Bed", "Auto-sleep is enabled but bed is not set", CheckSeverity.WARN));
            } else if (level != null) {
                BlockPos bp = new BlockPos(s.bed.x, s.bed.y, s.bed.z);
                if (!level.isLoaded(bp)) {
                    items.add(new CheckItem("Bed", "Chunk not loaded at " + s.bed.summary(), CheckSeverity.WARN));
                } else if (!(level.getBlockState(bp).getBlock() instanceof BedBlock)) {
                    items.add(new CheckItem("Bed", "Block at " + s.bed.summary() + " is not a bed", CheckSeverity.WARN));
                } else {
                    items.add(new CheckItem("Bed", "Bed verified at " + s.bed.summary(), CheckSeverity.OK));
                }
            }
        }

        boolean canRun = true;
        for (CheckItem item : items) {
            if (item.severity() == CheckSeverity.ERROR) {
                canRun = false;
                break;
            }
        }
        return new PreflightReport(List.copyOf(items), canRun);
    }

    private static void evalVillagerTrade(JobPreset preset, Level level, List<CheckItem> items) {
        JobPreset.VillagerTradeConfig v = preset.villager;

        if (!v.tradeHall.isSet()) {
            items.add(new CheckItem("Trade Hall", "Not set", CheckSeverity.ERROR));
        } else if (level != null) {
            List<Villager> vs = VillagerScan.inArea(v.tradeHall.boxes);
            if (vs.isEmpty()) {
                items.add(new CheckItem("Trade Hall", "0 villagers detected in area", CheckSeverity.WARN));
            } else {
                String wantProf = v.profession == null ? "" : v.profession.trim().toLowerCase(Locale.ROOT);
                long matching = vs.stream().filter(vil ->
                        wantProf.isEmpty() || "all".equals(wantProf)
                                || wantProf.equals(VillagerScan.profession(vil).toLowerCase(Locale.ROOT))
                ).count();
                items.add(new CheckItem("Trade Hall",
                        vs.size() + " villager(s) found" + (wantProf.isEmpty() ? "" : " (" + matching + " " + wantProf + ")"),
                        matching > 0 || wantProf.isEmpty() ? CheckSeverity.OK : CheckSeverity.WARN));
            }
        } else {
            items.add(new CheckItem("Trade Hall", v.tradeHall.summary(), CheckSeverity.OK));
        }

        evalChestArea("Source Chests", v.sourceChests, level, true, items);
        if (!v.payItemB.isBlank()) {
            evalChestArea("Secondary Chests", v.secondarySourceChests, level, false, items);
        }
        evalChestArea("Return Chests", v.returnChests, level, true, items);

        String compactItem = null;
        for (String r : v.allReceiveItems()) {
            if (VillagerTradeCatalog.storageBlockOf(r) != null) {
                compactItem = r;
                break;
            }
        }
        if (v.compactResult && compactItem != null) {
            if (!v.craftingTable.set) {
                items.add(new CheckItem("Crafting Table", "Required to compact " + compactItem, CheckSeverity.ERROR));
            } else if (level != null) {
                BlockPos tp = new BlockPos(v.craftingTable.x, v.craftingTable.y, v.craftingTable.z);
                if (!level.isLoaded(tp)) {
                    items.add(new CheckItem("Crafting Table", "Chunk not loaded", CheckSeverity.WARN));
                } else if (!(level.getBlockState(tp).getBlock() instanceof CraftingTableBlock)) {
                    items.add(new CheckItem("Crafting Table", "Block at " + v.craftingTable.summary() + " is not a crafting table", CheckSeverity.WARN));
                } else {
                    items.add(new CheckItem("Crafting Table", "Verified at " + v.craftingTable.summary(), CheckSeverity.OK));
                }
            } else {
                items.add(new CheckItem("Crafting Table", v.craftingTable.summary(), CheckSeverity.OK));
            }
        }
    }

    private static void evalAreaMine(JobPreset preset, Level level, List<CheckItem> items) {
        JobPreset.AreaMineConfig m = preset.areaMine;
        if (!m.workArea.isSet()) {
            items.add(new CheckItem("Work Area", "Not set", CheckSeverity.ERROR));
        } else {
            items.add(new CheckItem("Work Area", m.workArea.summary(), CheckSeverity.OK));
        }
        if (m.dumpOnFull) {
            if (!m.dumpChest.set) {
                items.add(new CheckItem("Dump Chest", "Dump on full enabled, chest not set", CheckSeverity.WARN));
            } else if (level != null) {
                checkStorageBlock(level, "Dump Chest", m.dumpChest, items);
            }
        }
        if (m.restockTools && !m.toolChest.set) {
            items.add(new CheckItem("Tool Chest", "Restock tools enabled, chest not set", CheckSeverity.WARN));
        }
    }

    private static void evalFillWater(JobPreset preset, Level level, List<CheckItem> items) {
        JobPreset.FillWaterConfig f = preset.fillWater;
        if (!f.workArea.isSet()) {
            items.add(new CheckItem("Work Area", "Not set", CheckSeverity.ERROR));
        } else {
            items.add(new CheckItem("Work Area", f.workArea.summary(), CheckSeverity.OK));
        }
        if (f.fillBlock == null || f.fillBlock.isBlank()) {
            items.add(new CheckItem("Fill Block", "Not set", CheckSeverity.ERROR));
        } else {
            items.add(new CheckItem("Fill Block", f.fillBlock, CheckSeverity.OK));
        }
        if (f.materialChest.set && level != null) {
            checkStorageBlock(level, "Material Chest", f.materialChest, items);
        }
    }

    private static void evalClearTrees(JobPreset preset, Level level, List<CheckItem> items) {
        JobPreset.ClearTreesConfig c = preset.clearTrees;
        if (!c.workArea.isSet()) {
            items.add(new CheckItem("Work Area", "Not set", CheckSeverity.ERROR));
        } else {
            items.add(new CheckItem("Work Area", c.workArea.summary(), CheckSeverity.OK));
        }
        if (c.woodChest.set && level != null) {
            checkStorageBlock(level, "Wood Chest", c.woodChest, items);
        }
    }

    private static void evalCraft(JobPreset preset, Level level, List<CheckItem> items) {
        JobPreset.CraftConfig c = preset.craft;
        if (c.target == null || c.target.isBlank()) {
            items.add(new CheckItem("Target", "Not set", CheckSeverity.ERROR));
        } else {
            items.add(new CheckItem("Target", c.target + " (" + c.chain.size() + " items in the chain)", CheckSeverity.OK));
        }
        evalChestArea("Supply Chests", c.supplyChests, level, false, items);
        evalChestArea("Output Chests", c.outputChests, level, c.goal != JobPreset.CraftConfig.Goal.COUNT, items);
        if (!c.craftingTable.set) {
            items.add(new CheckItem("Crafting Table", "Not set: only 2x2 recipes", CheckSeverity.WARN));
        } else if (level != null) {
            BlockPos tp = new BlockPos(c.craftingTable.x, c.craftingTable.y, c.craftingTable.z);
            if (!level.isLoaded(tp)) {
                items.add(new CheckItem("Crafting Table", "Chunk not loaded", CheckSeverity.WARN));
            } else if (!(level.getBlockState(tp).getBlock() instanceof CraftingTableBlock)) {
                items.add(new CheckItem("Crafting Table", "Block at " + c.craftingTable.summary() + " is not a crafting table", CheckSeverity.WARN));
            } else {
                items.add(new CheckItem("Crafting Table", "Verified at " + c.craftingTable.summary(), CheckSeverity.OK));
            }
        } else {
            items.add(new CheckItem("Crafting Table", c.craftingTable.summary(), CheckSeverity.OK));
        }
    }

    private static void evalChestArea(String label, JobPreset.AreaRef area, Level level, boolean required, List<CheckItem> items) {
        if (area == null || !area.isSet()) {
            items.add(new CheckItem(label, "Not set", required ? CheckSeverity.ERROR : CheckSeverity.WARN));
            return;
        }
        if (level != null) {
            int count = dev.survivalkit.Api.scanStorageAreas(level, List.of(), area.boxes).size();
            items.add(new CheckItem(label, count + " storage container(s) found",
                    count > 0 ? CheckSeverity.OK : CheckSeverity.WARN));
        } else {
            items.add(new CheckItem(label, area.summary(), CheckSeverity.OK));
        }
    }

    private static void checkStorageBlock(Level level, String label, JobPreset.PosRef pos, List<CheckItem> items) {
        BlockPos bp = new BlockPos(pos.x, pos.y, pos.z);
        if (!level.isLoaded(bp)) {
            items.add(new CheckItem(label, "Chunk not loaded", CheckSeverity.WARN));
            return;
        }
        Block b = level.getBlockState(bp).getBlock();
        if (b instanceof ChestBlock || b instanceof BarrelBlock || b instanceof ShulkerBoxBlock) {
            items.add(new CheckItem(label, "Verified at " + pos.summary(), CheckSeverity.OK));
        } else {
            items.add(new CheckItem(label, "No container at " + pos.summary(), CheckSeverity.WARN));
        }
    }

    private static Level currentLevel() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.level : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 3D World Preview

    public static void renderPreview(JobPreset preset, boolean showPreview) {
        boolean hasCorner = aimKind == AimKind.AREA && aimCorner1 != null;
        if (!hasCorner && (!showPreview || preset == null)) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.levelRenderer == null) return;
        Vec3 me = mc.player != null ? mc.player.position() : Vec3.ZERO;

        try (var ignored = mc.levelRenderer.collectPerFrameRenderThreadGizmos()) {
            if (hasCorner) {
                AABB c1 = new AABB(aimCorner1.x(), aimCorner1.y(), aimCorner1.z(),
                        aimCorner1.x() + 1, aimCorner1.y() + 1, aimCorner1.z() + 1).inflate(0.01);
                Gizmos.cuboid(c1, GizmoStyle.stroke(0xFF00E5FF, 3.0f)).setAlwaysOnTop();
                Gizmos.billboardText("Corner 1", new Vec3(aimCorner1.x() + 0.5, aimCorner1.y() + 1.4, aimCorner1.z() + 0.5),
                        TextGizmo.Style.forColorAndCentered(0xFF00E5FF).withScale(0.32f)).setAlwaysOnTop();
            }

            if (showPreview && preset != null) {
                preset.ensureInitialized();
                if (preset.safety.protectArea.isSet()) {
                    drawArea(preset.safety.protectArea, "SAFE", 0xFF22D3A0, me);
                }
                if (preset.safety.foodChest.set) {
                    drawPoint(preset.safety.foodChest, "Food Chest", 0xFFFACC15, me);
                }
                if (preset.safety.bed.set) {
                    drawPoint(preset.safety.bed, "Bed", 0xFF37E07D, me);
                }

                switch (preset.template) {
                    case VILLAGER_TRADE -> {
                        drawArea(preset.villager.tradeHall, "Trade Hall", 0xFF38BDF8, me);
                        drawArea(preset.villager.sourceChests, "Source Chests", 0xFFFFC107, me);
                        drawArea(preset.villager.secondarySourceChests, "Secondary Chests", 0xFFC084FC, me);
                        drawArea(preset.villager.returnChests, "Return Chests", 0xFFFF8A33, me);
                        drawPoint(preset.villager.craftingTable, "Crafting Table", 0xFFA78BFA, me);
                    }
                    case AREA_MINE -> {
                        drawArea(preset.areaMine.workArea, "Mine Area", 0xFFFB923C, me);
                        drawPoint(preset.areaMine.dumpChest, "Dump Chest", 0xFF29D4FF, me);
                        drawPoint(preset.areaMine.toolChest, "Tool Chest", 0xFFFFC107, me);
                        drawPoint(preset.areaMine.returnChest, "Return Chest", 0xFFFF8A33, me);
                    }
                    case FILL_WATER -> {
                        drawArea(preset.fillWater.workArea, "Fill Area", 0xFF38BDF8, me);
                        drawPoint(preset.fillWater.materialChest, "Material Chest", 0xFFFACC15, me);
                    }
                    case CLEAR_TREES -> {
                        drawArea(preset.clearTrees.workArea, "Tree Area", 0xFF4ADE80, me);
                        drawPoint(preset.clearTrees.woodChest, "Wood Chest", 0xFFFF8A33, me);
                    }
                    case CRAFT -> {
                        drawArea(preset.craft.supplyChests, "Supply Chests", 0xFFFFC107, me);
                        drawArea(preset.craft.outputChests, "Output Chests", 0xFFFF8A33, me);
                        drawPoint(preset.craft.craftingTable, "Crafting Table", 0xFFA78BFA, me);
                    }
                }
            }
        }
    }

    private static void drawArea(JobPreset.AreaRef area, String label, int color, Vec3 me) {
        if (area == null || !area.isSet()) return;
        GizmoStyle style = GizmoStyle.stroke(color, 2.2f);
        for (int i = 0; i < area.boxes.size(); i++) {
            int[] b = area.boxes.get(i);
            if (b == null || b.length < 6) continue;
            double cx = (b[0] + b[3] + 1) / 2.0;
            double cz = (b[2] + b[5] + 1) / 2.0;
            if (me.distanceToSqr(cx, me.y, cz) > 160.0 * 160.0) continue;
            AABB box = new AABB(b[0], b[1], b[2], b[3] + 1, b[4] + 1, b[5] + 1).inflate(0.004);
            Gizmos.cuboid(box, style);
            if (i == 0 && me.distanceToSqr(cx, me.y, cz) <= 72.0 * 72.0) {
                double ly = Math.min(b[4] + 1.35, Math.max(b[1] + 1.35, me.y + 2.5));
                Gizmos.billboardText(label, new Vec3(cx, ly, cz),
                        TextGizmo.Style.forColorAndCentered(color).withScale(0.30f)).setAlwaysOnTop();
            }
        }
    }

    private static void drawPoint(JobPreset.PosRef pos, String label, int color, Vec3 me) {
        if (pos == null || !pos.set) return;
        if (me.distanceToSqr(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5) > 128.0 * 128.0) return;
        AABB box = new AABB(pos.x, pos.y, pos.z, pos.x + 1, pos.y + 1, pos.z + 1).inflate(0.008);
        Gizmos.cuboid(box, GizmoStyle.stroke(color, 2.5f)).setAlwaysOnTop();
        Gizmos.billboardText(label, new Vec3(pos.x + 0.5, pos.y + 1.35, pos.z + 0.5),
                TextGizmo.Style.forColorAndCentered(color).withScale(0.28f)).setAlwaysOnTop();
    }

    /** Renders a 3D wireframe preview for the working Fleet Project in {@link JobStudioWindow}. */
    public static void renderProjectPreview(dev.manhattan.project.Project project, boolean enabled) {
        if (!enabled || project == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) return;
        project.ensureInitialized();
        Vec3 me = mc.player.position();

        // Task areas & stair shafts
        for (var e : project.places.areas.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            String role = project.places.areaRoles.getOrDefault(e.getKey(), "dig");
            int color = switch (role) {
                case "stairs" -> 0xFFC084FC;
                case "fill" -> 0xFF38BDF8;
                case "flood" -> 0xFF60A5FA;
                case "trees" -> 0xFF4ADE80;
                default -> 0xFFFB923C;
            };
            JobPreset.AreaRef ref = new JobPreset.AreaRef();
            ref.setBoxes(e.getValue(), e.getKey());
            drawArea(ref, e.getKey() + " [" + role.toUpperCase(Locale.ROOT) + "]", color, me);
        }

        // Protected areas
        for (var e : project.places.protectedAreas.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            JobPreset.AreaRef ref = new JobPreset.AreaRef();
            ref.setBoxes(e.getValue(), e.getKey());
            drawArea(ref, "PROTECT: " + e.getKey(), 0xFFEF4444, me);
        }

        // Camp storage areas
        drawBoxes(project.places.supplyAreas, "Supply Area", 0xFFFFC107, me);
        drawBoxes(project.places.dumpAreas, "Dump Area", 0xFF29D4FF, me);
        drawBoxes(project.places.returnAreas, "Return Area", 0xFFFF8A33, me);
        drawBoxes(project.places.materialAreas, "Material Area", 0xFFFACC15, me);

        // Camp key blocks
        drawRawPoint(project.places.bed, "Bed", 0xFF93C5FD, me);
        drawRawPoint(project.places.toolChest, "Tool Chest", 0xFFFFC107, me);
        drawRawPoint(project.places.dumpChest, "Dump Chest", 0xFF29D4FF, me);
        drawRawPoint(project.places.returnChest, "Return Chest", 0xFFFF8A33, me);
        drawRawPoint(project.places.scaffoldChest, "Scaffold Chest", 0xFFA78BFA, me);
    }

    private static void drawBoxes(List<int[]> boxes, String label, int color, Vec3 me) {
        if (boxes == null || boxes.isEmpty()) return;
        JobPreset.AreaRef ref = new JobPreset.AreaRef();
        ref.setBoxes(boxes, label);
        drawArea(ref, label, color, me);
    }

    private static void drawRawPoint(int[] p, String label, int color, Vec3 me) {
        if (p == null || p.length < 3) return;
        JobPreset.PosRef ref = new JobPreset.PosRef();
        ref.setPos(p[0], p[1], p[2], label);
        drawPoint(ref, label, color, me);
    }
}

package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectStore;
import dev.manhattan.project.ProjectTask;
import imgui.ImGui;
import imgui.type.ImInt;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Every option of one step of the open job. Changes are saved at once. */
final class StepEditor {
    private StepEditor() {}

    private static final ImString text = new ImString(65536);
    private static final ImInt number = new ImInt();

    /** A new step of this kind at the end of the open job; returns its id. */
    static String add(Project p, ProjectTask.Kind kind) {
        ProjectTask t = new ProjectTask(ProjectPanel.nextTaskId(p), null, kind);
        if (kind == ProjectTask.Kind.FILL_WATER) t.block = "dirt";
        GameProjectRuntime.instance().enqueueTask(t);
        return t.id;
    }

    static String kindName(ProjectTask.Kind k) {
        return switch (k) {
            case FILL_WATER -> "Fill water";
            case CLEAR_AREA -> "Dig";
            case CLEAR_TREES -> "Clear trees";
            case SCHEM_BUILD -> "Build";
            case FLOOD -> "Flood";
            case DRAIN -> "Drain";
            case MINE -> "Mine";
            case STRIP_MINE -> "Strip mine";
            case DUMP -> "Unload at the base";
            case RESTOCK -> "Restock at the base";
            case SCRIPT -> "Script";
        };
    }

    private static int param(ProjectTask t, String key, int def) {
        return t.params.get(key) instanceof Number n ? n.intValue() : def;
    }

    static void draw(Project p, ProjectTask t) {
        float s = Ui.s(), col = 170f * s;
        t.ensureInitialized();
        text("Name", t.label, t.displayLabel(), v -> t.label = v.isBlank() ? null : v, col);
        switch (t.kind) {
            case CLEAR_AREA, FILL_WATER, CLEAR_TREES, FLOOD, DRAIN, MINE, STRIP_MINE -> area(p, t, col);
            case SCHEM_BUILD -> placement(p, t, col);
            case SCRIPT -> script(t, col, s);
            case DUMP, RESTOCK -> Ui.note("Uses the chests and areas under Base and survival.");
        }
        if (t.kind == ProjectTask.Kind.MINE) {
            text("Blocks to mine", String.join(", ", t.mineBlocks), "iron_ore, diamond_ore", v -> setList(t.mineBlocks, v), col);
        }
        if (t.kind == ProjectTask.Kind.STRIP_MINE) {
            text("Ores to take", String.join(", ", t.mineBlocks), "copper_ore, deepslate_copper_ore", v -> setList(t.mineBlocks, v), col);
            var o = dev.manhattan.jobs.StripMine.Options.DEFAULT;
            number("Rock between branches", param(t, "gap", o.gap()), 1, 16, v -> t.params.put("gap", v), col);
            number("Height from level to level", param(t, "step", o.step()), 4, 32, v -> t.params.put("step", v), col);
            number("Length of a branch", param(t, "reach", o.reach()), 8, 128, v -> t.params.put("reach", v), col);
            Ui.note("Fleet only. The area is the ground to look through; the shaft starts on the surface over it. Bots take only ore they have uncovered.");
        }
        if (t.kind == ProjectTask.Kind.CLEAR_AREA) {
            text("Keep these blocks", String.join(", ", t.preserve), "none", v -> setList(t.preserve, v), col);
            number("Layers at a time", t.layers, 1, 32, v -> t.layers = v, col);
            toggle("Collect drops afterwards", t.pickupAfter, v -> t.pickupAfter = v);
            Ui.field("Dig as a tunnel (fleet)", col);
            choice("When it is one", t.tunnel == null, () -> t.tunnel = null,
                    "A long, narrow area under ground is dug from its open ends only, then closed against caves and lit.", true);
            choice("Always##tunnel", "always".equals(t.tunnel), () -> t.tunnel = "always", "Digs from its open ends only, whatever its shape.", false);
            choice("Never##tunnel", "never".equals(t.tunnel), () -> t.tunnel = "never", "Digs anywhere in the area, also straight in from above.", false);
        }
        if (t.kind == ProjectTask.Kind.FILL_WATER) text("Fill with", t.block, "dirt", v -> t.block = v.trim(), col);
        if (t.kind == ProjectTask.Kind.CLEAR_AREA || t.kind == ProjectTask.Kind.FILL_WATER) {
            number("Grow (+) or shrink (-)", t.expand, -16, 16, v -> t.expand = v, col);
        }
        if (t.kind == ProjectTask.Kind.CLEAR_TREES) {
            number("Tree zone (0: job's own)", t.treeZoneDiameter == null ? 0 : t.treeZoneDiameter, 0, 64,
                    v -> t.treeZoneDiameter = v <= 0 ? null : Math.max(3, v), col);
        }
        if (t.areaName != null || t.kind == ProjectTask.Kind.CLEAR_TREES) toggle("Unload at the base afterwards", t.dumpAfter, v -> t.dumpAfter = v);

        Ui.gap(6f);
        Ui.field("Start", col);
        choice("When it fits", t.waitForPrevious == null, () -> t.waitForPrevious = null,
                "Waits when the kind of work changes; steps of the same kind run side by side.", true);
        choice("After all before it", Boolean.TRUE.equals(t.waitForPrevious), () -> t.waitForPrevious = true, "Waits until every earlier step is done.", false);
        choice("Any time", Boolean.FALSE.equals(t.waitForPrevious), () -> t.waitForPrevious = false, "Free bots may start it early.", false);
        Ui.field("If part of it is left", col);
        for (ProjectTask.PartialPolicy v : ProjectTask.PartialPolicy.values()) {
            choice(v == ProjectTask.PartialPolicy.WARN_CONTINUE ? "Continue and warn" : words(v.name()), t.partialPolicy == v, () -> t.partialPolicy = v, null, v.ordinal() == 0);
        }
        Ui.field("If it fails", col);
        for (ProjectTask.ErrorPolicy v : ProjectTask.ErrorPolicy.values()) {
            choice(words(v.name()), t.errorPolicy == v, () -> t.errorPolicy = v, null, v.ordinal() == 0);
        }
        VitruviusImport.stepLink(p, t);
    }

    static String words(String constant) {
        String low = constant.toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(low.charAt(0)) + low.substring(1);
    }

    private static void area(Project p, ProjectTask t, float col) {
        List<int[]> boxes = t.areaName == null || t.areaName.isBlank() ? null : p.places.areas.get(t.areaName);
        if (boxes == null && t.areaName != null) boxes = Config.cfg.areas.get(t.areaName);
        Ui.field("Area", col);
        if (boxes == null || boxes.isEmpty()) UiTheme.textColored(UiTheme.WARN, t.areaName == null || t.areaName.isBlank() ? "Not set" : t.areaName + " (not found here)");
        else UiTheme.textColored(UiTheme.FG, Widgets.fit((t.areaName.startsWith("phase_") ? "" : t.areaName + ", ") + Areas.describe(boxes), ImGui.getContentRegionAvailX()));
        ImGui.setCursorPosX(ImGui.getCursorPosX() + col);
        if (Ui.button("Pick two corners##stArea", Ui.NORMAL)) {
            PresetWorldBridge.startAimArea("the area of " + t.displayLabel(), ref -> {
                if (ref != null && ref.isSet()) setArea(p, t, ref.boxes);
            });
        }
        Ui.sameLine();
        if (Ui.button("Use selection##stSel", Ui.NORMAL)) {
            List<int[]> sel = Areas.read();
            if (sel == null || sel.isEmpty()) MubWidgets.ToastHost.push("Nothing is selected", SemanticColor.WARN);
            else setArea(p, t, sel);
        }
        Ui.sameLine();
        if (Ui.button("Saved area##stSaved", Ui.NORMAL)) ImGui.openPopup("##stSavedPop");
        if (ImGui.beginPopup("##stSavedPop")) {
            List<AreasView.AreaEntry> all = AreasView.list();
            for (AreasView.AreaEntry a : all) {
                if (ImGui.menuItem(a.name() + ", " + a.summary() + "##sa" + a.name())) {
                    t.areaName = a.name();
                    save();
                }
            }
            if (all.isEmpty()) Ui.note("No saved areas yet.");
            ImGui.endPopup();
        }
    }

    private static void setArea(Project p, ProjectTask t, List<int[]> boxes) {
        String key = t.areaName != null && p.places.areas.containsKey(t.areaName) ? t.areaName : ProjectStore.sanitizeId(t.id + "_area");
        t.areaName = key;
        p.places.areas.put(key, new ArrayList<>(boxes));
        save();
    }

    private static void placement(Project p, ProjectTask t, float col) {
        text("Schematic", t.placement, "name, start*, a,b or all", v -> t.placement = v.trim(), col);
        Ui.sameLine();
        if (Ui.button("Choose##stSchem", Ui.NORMAL)) ImGui.openPopup("##stSchemPop");
        if (ImGui.beginPopup("##stSchemPop")) {
            if (ImGui.menuItem("All that are switched on")) set(() -> t.placement = "all");
            for (PlacesView.SchematicEntry sc : PlacesView.schematics()) {
                if (ImGui.menuItem(sc.name() + "##sc" + sc.index())) set(() -> t.placement = sc.name());
            }
            ImGui.endPopup();
        }
        Ui.field("Blocks already there", col);
        choice("Only add", "add".equals(t.schemMode), () -> t.schemMode = "add", null, true);
        choice("Fix wrong ones", "fix".equals(t.schemMode), () -> t.schemMode = "fix", null, false);
        choice("Match exactly", "exact".equals(t.schemMode), () -> t.schemMode = "exact", "Also removes blocks the schematic does not have.", false);
        Ui.field("Missing material", col);
        choice("Skip", "skip".equals(t.schemMissing), () -> t.schemMissing = "skip", null, true);
        choice("Stop", "strict".equals(t.schemMissing), () -> t.schemMissing = "strict", null, false);
        long attached = p.embeddedSchematics.stream().filter(e -> e != null && t.placement != null && t.placement.equals(e.name)).count();
        if (attached > 0) Ui.note(attached + (attached == 1 ? " schematic travels" : " schematics travel") + " with the job.");
    }

    private static void script(ProjectTask t, float col, float s) {
        text("Script tab or file", t.scriptPath, "none: the script below", v -> t.scriptPath = v.isBlank() ? null : v.trim(), col);
        Ui.sameLine();
        if (Ui.button("Choose##stScript", Ui.NORMAL)) ImGui.openPopup("##stScriptPop");
        if (ImGui.beginPopup("##stScriptPop")) {
            for (int i = 0; i < DockedPanels.tabCount(); i++) {
                String name = DockedPanels.tabName(i);
                if (ImGui.menuItem(name + "##tab" + i)) set(() -> t.scriptPath = name);
            }
            ImGui.endPopup();
        }
        if (t.scriptPath != null && !t.scriptPath.isBlank()) return;
        text.set(t.inlineScript == null ? "" : t.inlineScript);
        if (ImGui.inputTextMultiline("##stInline_" + t.id, text, -1f, 160f * s)) t.inlineScript = text.get();
        if (ImGui.isItemDeactivatedAfterEdit()) save();
    }

    // ------------------------------------------------------------------ fields

    private static void text(String label, String value, String hint, Consumer<String> set, float col) {
        Ui.field(label, col);
        text.set(value == null ? "" : value);
        ImGui.setNextItemWidth(Math.min(300f * Ui.s(), Math.max(80f, ImGui.getContentRegionAvailX() - 90f * Ui.s())));
        if (ImGui.inputTextWithHint("##st_" + label, hint, text)) set.accept(text.get());
        if (ImGui.isItemDeactivatedAfterEdit()) save();
    }

    private static void number(String label, int value, int min, int max, IntConsumer set, float col) {
        Ui.field(label, col);
        number.set(value);
        ImGui.setNextItemWidth(110f * Ui.s());
        if (ImGui.inputInt("##st_" + label, number)) {
            set.accept(Math.max(min, Math.min(max, number.get())));
            save();
        }
    }

    private static void toggle(String label, boolean on, Consumer<Boolean> set) {
        if (Ui.check(label + "##st", on)) {
            set.accept(!on);
            save();
        }
    }

    private static void choice(String label, boolean on, Runnable set, String hint, boolean first) {
        if (!first) Ui.flow(label);
        if (Ui.chip(label + "##st", on)) set(set);
        if (hint != null) Ui.tooltip(hint);
    }

    private static void set(Runnable change) {
        change.run();
        save();
    }

    private static void setList(List<String> list, String csv) {
        list.clear();
        for (String part : csv.split(",")) if (!part.isBlank()) list.add(part.trim());
    }

    private static void save() {
        GameProjectRuntime.instance().saveActive();
    }
}

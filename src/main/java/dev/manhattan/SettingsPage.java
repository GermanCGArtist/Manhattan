package dev.manhattan;

import dev.liskov.ui.theme.MubTheme;
import imgui.ImGui;

import java.util.function.Consumer;

import static dev.manhattan.Config.cfg;

/** Settings that belong to this client, not to a job: appearance, bot messages, and what is drawn in the world. */
final class SettingsPage {
    private SettingsPage() {}

    static void render(float x, float w, float h) {
        Ui.page("settings", x, w, h, "Settings", "For this computer only", null, () -> {
            float s = Ui.s(), gap = 14f * s, aw = ImGui.getContentRegionAvailX(), ah = ImGui.getContentRegionAvailY();
            boolean two = aw > 760f * s;
            float cw = two ? (aw - gap) / 2f : aw;
            Ui.tile("##setLook", "Appearance and messages", cw, two ? ah : ah * 0.4f, () -> Ui.scroll("##setLookS", 0f, () -> look(s)));
            if (two) ImGui.sameLine(0f, gap);
            Ui.tile("##setWorld", "Shown in the world", cw, 0f, () -> Ui.scroll("##setWorldS", 0f, () -> world(s)));
        });
    }

    private static void look(float s) {
        Ui.field("Size of the panels", 170f * s);
        for (float v : new float[]{0.75f, 1f, 1.25f, 1.5f, 2f}) {
            String label = Math.round(v * 100) + "%";
            if (v != 0.75f) Ui.flow(label);
            if (Ui.chip(label + "##scale", Math.abs(ImGuiManager.getUiScale() - v) < 0.01f)) ImGuiManager.setUiScale(v);
        }
        Ui.field("Colours", 170f * s);
        if (Ui.button("Next theme##theme", Ui.NORMAL)) MubTheme.cyclePreset();
        Ui.gap(10f);
        toggle("Bot messages in their own chat box (bottom right)", cfg.botChatSeparate, v -> cfg.botChatSeparate = v,
                "Off: the bot writes into the normal chat. Also: /queue botchat on|off|clear");
    }

    private static void world(float s) {
        toggle("Show markers and areas", cfg.showWorldOverlay, v -> cfg.showWorldOverlay = v, null);
        if (!cfg.showWorldOverlay) ImGui.beginDisabled();
        ImGui.indent(16f * s);
        toggle("Also while nothing runs", cfg.overlayShowWhenIdle, v -> cfg.overlayShowWhenIdle = v, null);
        toggle("Only problems", cfg.showOverlayProblemsOnly, v -> cfg.showOverlayProblemsOnly = v,
                "Hides everything that is fine: only missing, wrong or blocked beds and chests stay.");
        toggle("Beds", cfg.showOverlayBeds, v -> cfg.showOverlayBeds = v, null);
        toggle("Chests", cfg.showOverlayChests, v -> cfg.showOverlayChests = v, null);
        toggle("Protected areas", cfg.showOverlaySafeAreas, v -> cfg.showOverlaySafeAreas = v, null);
        toggle("Work areas", cfg.showOverlayTaskAreas, v -> cfg.showOverlayTaskAreas = v, null);
        toggle("Every saved area", cfg.overlayAllSavedAreas, v -> {
            cfg.overlayAllSavedAreas = v;
            WorldOverlay.markAreasDirty();
        }, "Off: a saved area shows only while a job or script uses it, or while you capture areas.\nOn: always (slow with large Heavymatics).");
        toggle("Names", cfg.showOverlayLabels, v -> cfg.showOverlayLabels = v, null);
        toggle("Fill areas with colour", cfg.showOverlayAreaFill, v -> cfg.showOverlayAreaFill = v, "Off: outlines only.");
        toggle("See through walls", cfg.showOverlayThroughWalls, v -> cfg.showOverlayThroughWalls = v, null);
        ImGui.unindent(16f * s);
        if (!cfg.showWorldOverlay) ImGui.endDisabled();
        Ui.gap(6f);
        if (Ui.button("Check beds and chests now##checkBase", Ui.NORMAL)) WorldOverlay.checkReport().forEach(Util::msg);
        Ui.tooltip("Writes into the chat which beds and chests are missing or blocked.");
        Ui.gap(6f);
        ProjectPanel.renderOverlayElementsSection("settings", s);
    }

    private static void toggle(String label, boolean on, Consumer<Boolean> set, String hint) {
        if (Ui.check(label, on)) {
            set.accept(!on);
            Config.save();
        }
        if (hint != null) Ui.tooltip(hint);
    }
}

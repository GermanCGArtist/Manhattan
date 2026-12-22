package dev.manhattan;

import dev.liskov.ui.theme.MubTheme;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;

import java.util.HashMap;
import java.util.Map;

import static dev.manhattan.UiTheme.*;

/** The building blocks every page of the workspace shares: page frame, columns, tiles, buttons, chips, badges, rows. */
final class Ui {
    private Ui() {}

    static final int NORMAL = 0, PRIMARY = 1, DANGER = 2, GHOST = 3;

    static float s() {
        return ImGuiManager.getUiScale();
    }

    // ------------------------------------------------------------------ page frame

    static float headerH(float s) { return 60f * s; }

    /** Width the header's buttons took in the last frame, so that they can sit at the right edge. */
    private static final Map<String, Float> actionWidths = new HashMap<>();

    /** One full page: title left, actions right, a line, and the body below with the page padding. */
    static void page(String id, float x, float w, float h, String title, String sub, Runnable actions, Runnable body) {
        float s = s();
        if (Shell.begin("##page_" + id, x, 0, w, h, BG, 0f, 0f, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse)) {
            float head = headerH(s), pad = 18f * s;
            ImDrawList dl = ImGui.getWindowDrawList();
            dl.addRectFilled(x, 0, x + w, head, u32(PANEL));
            dl.addLine(x, head, x + w, head, u32(LINE), 1f);

            float actW = actions == null ? 0f : actionWidths.getOrDefault(id, 200f * s);
            float textW = Math.max(60f * s, w - actW - pad * 3f);
            UiTheme.push(UiTheme.numM);
            float th = ImGui.getFontSize();
            String shown = Widgets.fit(title, textW);
            dl.addText(x + pad, (head - th) / 2f, u32(FG), shown);
            float tw = ImGui.calcTextSizeX(shown);
            ImGui.popFont();
            if (sub != null && !sub.isEmpty() && textW - tw > 80f * s) {
                dl.addText(x + pad + tw + 14f * s, (head - ImGui.getFontSize()) / 2f + 2f * s, u32(DIM), Widgets.fit(sub, textW - tw - 14f * s));
            }
            if (actions != null) {
                ImGui.setCursorPos(Math.max(pad, w - actW - pad), (head - ImGui.getFrameHeight()) / 2f);
                ImGui.beginGroup();
                actions.run();
                ImGui.endGroup();
                actionWidths.put(id, ImGui.getItemRectSizeX());
            }

            float gap = 14f * s;
            ImGui.setCursorPos(gap, head + gap);
            if (ImGui.beginChild("##body_" + id, w - 2f * gap, h - head - 2f * gap, false)) body.run();
            ImGui.endChild();
        }
        ImGui.end();
    }

    /** A bordered column or tile with a bold title; {@code h} 0 fills the rest of the height. */
    static void tile(String id, String title, float w, float h, Runnable body) {
        tile(id, title, null, w, h, body);
    }

    /** Like {@link #tile(String, String, float, float, Runnable)} with something right-aligned on the title row. */
    static void tile(String id, String title, Runnable right, float w, float h, Runnable body) {
        if (Widgets.beginTile(id, w, h)) {
            if (title != null) heading(title, right, id);
            body.run();
        }
        Widgets.endTile();
    }

    static void heading(String title) {
        heading(title, null, title);
    }

    static void heading(String title, Runnable right, String id) {
        float x = ImGui.getCursorPosX(), y = ImGui.getCursorPosY(), avail = ImGui.getContentRegionAvailX();
        float rw = right == null ? 0f : actionWidths.getOrDefault("t:" + id, 80f * s());
        MubTheme.push(MubTheme.uiBold());
        if (right != null) ImGui.alignTextToFramePadding();
        UiTheme.textColored(FG, Widgets.fit(title, avail - rw - 6f * s()));
        ImGui.popFont();
        if (right != null) {
            float y2 = ImGui.getCursorPosY();
            ImGui.setCursorPos(x + Math.max(0f, avail - rw), y);
            ImGui.beginGroup();
            right.run();
            ImGui.endGroup();
            actionWidths.put("t:" + id, ImGui.getItemRectSizeX());
            ImGui.setCursorPos(x, Math.max(y2, ImGui.getCursorPosY()));
        }
        ImGui.dummy(1f, 2f * s());
    }

    /** A scrolling area inside a tile. */
    static void scroll(String id, float h, Runnable body) {
        if (ImGui.beginChild(id, 0f, h, false)) body.run();
        ImGui.endChild();
    }

    static void gap(float px) {
        ImGui.dummy(1f, px * s());
    }

    static void sameLine() {
        ImGui.sameLine(0f, 8f * s());
    }

    // ------------------------------------------------------------------ buttons, chips, badges

    static float buttonW(String label) {
        int id = label.indexOf("##");
        return ImGui.calcTextSizeX(id >= 0 ? label.substring(0, id) : label) + 24f * s();
    }

    static boolean button(String label, int kind) {
        return button(label, kind, 0f);
    }

    static boolean button(String label, int kind, float w) {
        int bg = kind == PRIMARY ? MubTheme.CTA_BG : BTN;
        int fg = kind == PRIMARY ? MubTheme.CTA_FG : kind == DANGER ? ERR : kind == GHOST ? DIM : FG;
        int border = kind == PRIMARY ? MubTheme.CTA_BG : kind == DANGER ? ERR : BORDER_HI;
        float a = kind == GHOST ? 0f : 1f;
        ImGui.pushStyleVar(ImGuiStyleVar.FramePadding, 12f * s(), 6f * s());
        ImGui.pushStyleVar(ImGuiStyleVar.FrameRounding, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.FrameBorderSize, kind == GHOST ? 0f : 1f);
        ImGui.pushStyleColor(ImGuiCol.Button, u32(bg, a));
        ImGui.pushStyleColor(ImGuiCol.ButtonHovered, u32(kind == PRIMARY ? bg : MubTheme.HOVER, kind == PRIMARY ? 0.85f : 1f));
        ImGui.pushStyleColor(ImGuiCol.ButtonActive, u32(kind == PRIMARY ? bg : SEL, kind == PRIMARY ? 0.7f : 1f));
        ImGui.pushStyleColor(ImGuiCol.Border, u32(border));
        ImGui.pushStyleColor(ImGuiCol.Text, u32(fg));
        boolean clicked = ImGui.button(label, w > 0f ? w : buttonW(label), 0f);
        ImGui.popStyleColor(5);
        ImGui.popStyleVar(3);
        return clicked;
    }

    /** A filter or choice: filled with the accent tint while it is the active one. */
    static boolean chip(String label, boolean on) {
        ImGui.pushStyleVar(ImGuiStyleVar.FramePadding, 9f * s(), 3f * s());
        ImGui.pushStyleVar(ImGuiStyleVar.FrameRounding, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.FrameBorderSize, 1f);
        ImGui.pushStyleColor(ImGuiCol.Button, u32(on ? ACCENT : CHIP, on ? 0.18f : 1f));
        ImGui.pushStyleColor(ImGuiCol.ButtonHovered, u32(on ? ACCENT : MubTheme.HOVER, on ? 0.28f : 1f));
        ImGui.pushStyleColor(ImGuiCol.ButtonActive, u32(SEL));
        ImGui.pushStyleColor(ImGuiCol.Border, u32(on ? ACCENT : LINE2));
        ImGui.pushStyleColor(ImGuiCol.Text, u32(on ? ACCENT : FG));
        boolean clicked = ImGui.button(label);
        ImGui.popStyleColor(5);
        ImGui.popStyleVar(3);
        return clicked;
    }

    /** Puts the next chip on this row while it fits, otherwise on the next one. */
    static void flow(String nextLabel) {
        int id = nextLabel.indexOf("##");
        float w = ImGui.calcTextSizeX(id >= 0 ? nextLabel.substring(0, id) : nextLabel) + 18f * s();
        float right = ImGui.getWindowPosX() + ImGui.getWindowContentRegionMaxX();
        if (ImGui.getItemRectMaxX() + 6f * s() + w < right) ImGui.sameLine(0f, 6f * s());
    }

    /** A small tinted label such as "Running". */
    static void badge(String text, int color) {
        float s = s();
        UiTheme.push(UiTheme.small);
        float tw = ImGui.calcTextSizeX(text), fs = ImGui.getFontSize();
        float x = ImGui.getCursorScreenPosX(), y = ImGui.getCursorScreenPosY();
        float w = tw + 14f * s, h = fs + 6f * s;
        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addRectFilled(x, y, x + w, y + h, u32(color, 0.16f));
        dl.addText(x + 7f * s, y + 3f * s, u32(color), text);
        ImGui.popFont();
        ImGui.dummy(w, h);
    }

    static float badgeW(String text) {
        UiTheme.push(UiTheme.small);
        float w = ImGui.calcTextSizeX(text) + 14f * s();
        ImGui.popFont();
        return w;
    }

    /** Draws a badge at a fixed place without moving the cursor (cards and rows). */
    static void badgeAt(ImDrawList dl, float x, float y, String text, int color) {
        float s = s();
        UiTheme.push(UiTheme.small);
        float w = ImGui.calcTextSizeX(text) + 14f * s, h = ImGui.getFontSize() + 6f * s;
        dl.addRectFilled(x, y, x + w, y + h, u32(color, 0.16f));
        dl.addText(x + 7f * s, y + 3f * s, u32(color), text);
        ImGui.popFont();
    }

    /** A checkbox; true when it was clicked. */
    static boolean check(String label, boolean on) {
        return ImGui.checkbox(label, on);
    }

    static void note(String text) {
        Widgets.wrapped(DIM, text);
    }

    /** Dim label on the left, then the cursor at {@code col} for the field. */
    static void field(String label, float col) {
        float x = ImGui.getCursorPosX();
        ImGui.alignTextToFramePadding();
        UiTheme.textColored(DIM, Widgets.fit(label, col - 8f * s()));
        ImGui.sameLine(x + col);
    }

    // ------------------------------------------------------------------ rows

    /**
     * A clickable card: background, border, accent when selected. The caller draws into the draw list from the returned
     * rectangle (x, y, w, h, clicked, hovered); the cursor ends up below the card.
     */
    static Card card(String id, float h, boolean selected) {
        return card(id, ImGui.getContentRegionAvailX(), h, selected, 0f);
    }

    /** {@code reserve}: width at the right edge that stays free for the card's own buttons. */
    static Card card(String id, float w, float h, boolean selected, float reserve) {
        float x = ImGui.getCursorScreenPosX(), y = ImGui.getCursorScreenPosY();
        boolean clicked = ImGui.invisibleButton(id, Math.max(1f, w - reserve), h);
        boolean hov = ImGui.isItemHovered();
        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addRectFilled(x, y, x + w, y + h, u32(selected ? SEL : hov ? MubTheme.HOVER : PANEL2));
        dl.addRect(x, y, x + w, y + h, u32(selected ? ACCENT : LINE));
        if (selected) dl.addRectFilled(x, y, x + 3f * s(), y + h, u32(ACCENT));
        return new Card(dl, x, y, w, h, clicked, hov);
    }

    record Card(ImDrawList dl, float x, float y, float w, float h, boolean clicked, boolean hovered) {
        /** Moves the cursor below the card. */
        void done(float gap) {
            ImGui.setCursorScreenPos(x, y + h + gap * s());
            ImGui.dummy(1f, 0f);
        }
    }

    /** A thin progress bar inside a card. */
    static void barAt(ImDrawList dl, float x, float y, float w, float h, double frac, int color) {
        dl.addRectFilled(x, y, x + w, y + h, u32(TRACK));
        float f = (float) Math.max(0.0, Math.min(1.0, frac));
        if (f > 0f) dl.addRectFilled(x, y, x + Math.max(2f, w * f), y + h, u32(color));
    }

    static void tooltip(String text) {
        if (ImGui.isItemHovered()) ImGui.setTooltip(text);
    }

    /** An empty place: what is missing, centred, with room below for a button. */
    static void empty(String title, String hint) {
        gap(24f);
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(DIM, title);
        ImGui.popFont();
        if (hint != null) note(hint);
        gap(6f);
    }
}

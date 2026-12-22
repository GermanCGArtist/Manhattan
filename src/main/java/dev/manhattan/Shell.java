package dev.manhattan;

import dev.liskov.ui.explorer.LiskovExplorer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiPopupFlags;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;

import java.util.Locale;

import static dev.manhattan.Config.cfg;
import static dev.manhattan.UiTheme.*;

/**
 * The workspace (key J): a menu on the left, one page beside it, a status line below.
 * <ul>
 *   <li>Jobs, Fleet, Quick tasks (G), Places (K) and Settings are full pages; they cover the game.</li>
 *   <li>Monitor and Scripts show the live game next to their panels.</li>
 * </ul>
 * Closed, the game is full-size and {@link Overlay} shows a small status pill.
 */
final class Shell {
    private Shell() {}

    enum Page {
        JOBS("Jobs", "PROJECTS"), NEW_JOB("New job", "PROJECTS"), FLEET("Fleet", "FLEET"), MONITOR("Monitor", "MONITOR"),
        LOG("Log", "LOG"), QUICK("Quick tasks", "QUICK"), PLACES("Places", "PLACES"), SCRIPTS("Scripts", "EDITOR"),
        SETTINGS("Settings", "SETTINGS");

        final String title, icon;

        Page(String title, String icon) {
            this.title = title;
            this.icon = icon;
        }

        /** The page this one belongs to: Esc goes there, and the menu marks it. */
        Page parent() {
            return this == NEW_JOB ? JOBS : this == LOG ? MONITOR : null;
        }

        /** Whether the live game is part of the page. */
        boolean showsGame() {
            return this == MONITOR || this == SCRIPTS;
        }

        static Page byName(String name) {
            if (name != null) {
                for (Page p : values()) if (p.name().equalsIgnoreCase(name.trim())) return p;
            }
            return JOBS;
        }
    }

    private static boolean open;
    private static Page page = Page.JOBS;
    /** Set while the shell is closed for aiming in the world: J reopens it on the same page. */
    private static boolean suspended;
    private static boolean popupOpen;

    /** x, y, w, h of the area the game is fitted into (screen coordinates). */
    static float gameX, gameY, gameW, gameH;

    static boolean isOpen() {
        return open;
    }

    static Page page() {
        return page;
    }

    static boolean isOn(Page p) {
        return open && page == p;
    }

    /** True while the game is only a part of the window (Monitor, Scripts). */
    static boolean showsGame() {
        return open && page.showsGame();
    }

    /** The page J opens: the last one used. */
    static Page lastPage() {
        return Page.byName(cfg.uiLastPage);
    }

    /** Switches the open workspace to a page (or sets the page it opens with). */
    static void show(Page p) {
        page = p;
        suspended = false;
        Page keep = p.parent() != null ? p.parent() : p;
        String v = keep.name().toLowerCase(Locale.ROOT);
        if (!v.equals(cfg.uiLastPage)) {
            cfg.uiLastPage = v;
            Config.save();
        }
        switch (p) {   // files may have changed since the page was last shown
            case JOBS -> JobsPage.shown();
            case QUICK -> QuickTasks.shown();
            default -> { }
        }
    }

    static void setOpen(boolean value) {
        open = value;
    }

    /** Closes the workspace so the player can aim at a block; {@link #resume} brings it back as it was. */
    static void suspendForAiming() {
        if (!open) return;
        ImGuiManager.closeShell();
        suspended = true;
    }

    static boolean suspended() {
        return suspended;
    }

    /** Reopens after aiming, on {@code p} or on the page that was open. */
    static void resume(Page p) {
        ImGuiManager.openShell(p != null ? p : page);
    }

    static void resume() {
        resume(null);
    }

    /** Esc: one step back. False when there is nothing to go back to and the workspace should close. */
    static boolean back() {
        if (popupOpen) return true;   // Dear ImGui closes the popup itself
        if (page.parent() == null) return false;
        show(page.parent());
        return true;
    }

    // ------------------------------------------------------------------ layout

    private static final int FIXED = ImGuiWindowFlags.NoTitleBar | ImGuiWindowFlags.NoResize | ImGuiWindowFlags.NoMove
            | ImGuiWindowFlags.NoCollapse | ImGuiWindowFlags.NoSavedSettings | ImGuiWindowFlags.NoBringToFrontOnFocus;

    /** Narrow windows get the icons without their names. */
    private static boolean narrow(float W, float s) { return W < 1100f * s; }
    static float menuW(float W, float s) { return narrow(W, s) ? 52f * s : 176f * s; }
    static float statusH(float s) { return 28f * s; }
    private static float monitorTopH(float s) { return 76f * s; }
    private static float monitorRightW(float W, float s) { return clamp(W * 0.23f, 240f * s, 400f * s); }

    /** Computes the game area for the current page (called whenever the window size or scale may have changed). */
    static void layout(float W, float H, float s) {
        float m = menuW(W, s), sb = statusH(s);
        if (isOn(Page.SCRIPTS)) {
            float rw = clamp(W * 0.3667f, Math.min(340f * s, W * 0.5f), W * 0.45f);
            gameX = W - rw;
            gameY = 0;
            gameW = rw;
            gameH = Math.min(rw * 9f / 16f, (H - sb) * 0.5f);
        } else if (isOn(Page.MONITOR)) {
            float top = monitorTopH(s), gap = 14f * s;
            gameX = m + gap;
            gameY = top + gap;
            gameW = Math.max(1f, W - gameX - monitorRightW(W, s) - gap);
            gameH = Math.max(1f, Math.min(gameW * 9f / 16f, (H - top - sb) * 0.62f));
        } else {
            gameX = 0;
            gameY = 0;
            gameW = W;
            gameH = H;
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------ render

    static void render(ProgressModel.Snapshot snap, float W, float H) {
        float s = ImGuiManager.getUiScale();
        layout(W, H, s);
        DockedPanels.flushConfig(false);   // the last typed text reaches the config file on every page
        float m = menuW(W, s), h = H - statusH(s);
        boolean game = page.showsGame();
        if (game) {
            paintBackdropAroundGame(ImGui.getBackgroundDrawList(), W, H, s);
            drawGameFrame();
        }
        menu(W, H, s);
        statusBar(snap, W, H, s);
        switch (page) {
            case MONITOR -> renderMonitor(snap, W, H, s);
            case SCRIPTS -> renderScripts(snap, W, H, s);
            case JOBS -> JobsPage.render(m, W - m, h);
            case NEW_JOB -> PhaseEditor.render(m, W - m, h);
            case FLEET -> FleetPanel.render(m, W - m, h);
            case LOG -> Ui.page("log", m, W - m, h, "Log", null, () -> {
                if (Ui.button("Back to Monitor", Ui.NORMAL)) show(Page.MONITOR);
            }, DockedPanels::renderLogPanel);
            case QUICK -> QuickTasks.renderPage(m, W - m, h);
            case PLACES -> PlacesPage.render(m, W - m, h);
            case SETTINGS -> SettingsPage.render(m, W - m, h);
        }
        CommandPalette.render(W, H, s);
        if (game) Overlay.drawToasts(gameX, gameY, gameW, gameH, true);
        else Overlay.drawToasts(m, 0, W - m, H, true);
        popupOpen = ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup);
    }

    /** Paints the dot-grid backdrop only outside the game view so the live game stays visible. */
    private static void paintBackdropAroundGame(ImDrawList dl, float W, float H, float s) {
        float[] fit = ImGuiManager.fittedViewportRect();
        float gx = fit[0], gy = fit[1], gw = fit[2], gh = fit[3];
        if (gw <= 1f || gh <= 1f) {
            MubWidgets.paintDotGridBackdrop(dl, 0f, 0f, W, H, s);
            return;
        }
        if (gy > 0.5f) MubWidgets.paintDotGridBackdrop(dl, 0f, 0f, W, gy, s);
        float botY = gy + gh;
        if (H - botY > 0.5f) MubWidgets.paintDotGridBackdrop(dl, 0f, botY, W, H - botY, s);
        if (gx > 0.5f) MubWidgets.paintDotGridBackdrop(dl, 0f, gy, gx, gh, s);
        float rightX = gx + gw;
        if (W - rightX > 0.5f) MubWidgets.paintDotGridBackdrop(dl, rightX, gy, W - rightX, gh, s);
    }

    /** A thin sharp frame around the game: accent while it has the keyboard, grey otherwise. */
    private static void drawGameFrame() {
        float[] fit = ImGuiManager.fittedViewportRect();
        ImDrawList dl = ImGui.getBackgroundDrawList();
        boolean focus = ImGuiManager.isGameFocused();
        dl.addRect(fit[0] - 1f, fit[1] - 1f, fit[0] + fit[2] + 1f, fit[1] + fit[3] + 1f, u32(focus ? ACCENT : BORDER_HI), 0f, 0, 2f);
        UiTheme.push(UiTheme.small);
        String hint = focus ? "Keys go to the game. Esc: back to the panels" : "Click the game to play or chat";
        float x1 = fit[0] + 16 + ImGui.calcTextSizeX(hint), y1 = fit[1] + 12 + ImGui.getFontSize();
        dl.addRectFilled(fit[0] + 8, fit[1] + 8, x1, y1, u32(PANEL, 0.86f), 0f);
        dl.addText(fit[0] + 12, fit[1] + 10, u32(focus ? ACCENT : FG, 0.95f), hint);
        ImGui.popFont();
    }

    static boolean begin(String id, float x, float y, float w, float h, int bg, float padX, float padY, int extraFlags) {
        ImGui.setNextWindowPos(x, y);
        ImGui.setNextWindowSize(w, h);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, padX, padY);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, 0f);
        ImGui.pushStyleColor(ImGuiCol.WindowBg, r(bg), g(bg), b(bg), 1f);
        boolean vis = ImGui.begin(id, FIXED | extraFlags);
        ImGui.popStyleColor();
        ImGui.popStyleVar(3);
        return vis;
    }

    // ------------------------------------------------------------------ menu and status line

    private static void menu(float W, float H, float s) {
        float w = menuW(W, s), h = H - statusH(s);
        boolean icons = narrow(W, s);
        begin("##menu", 0, 0, w, h, PANEL2, 0, 0, ImGuiWindowFlags.NoScrollbar);
        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addLine(w - 1f, 0, w - 1f, h, u32(LINE), 1f);
        float ex = icons ? w / 2f - 11f * s : 16f * s, ey = 19f * s;
        dl.addRectFilled(ex, ey, ex + 22f * s, ey + 22f * s, u32(ACCENT), 0f);
        dl.addPolyline(new imgui.ImVec2[]{
                new imgui.ImVec2(ex + 6f * s, ey + 16f * s), new imgui.ImVec2(ex + 6f * s, ey + 6f * s),
                new imgui.ImVec2(ex + 11f * s, ey + 12f * s), new imgui.ImVec2(ex + 16f * s, ey + 6f * s),
                new imgui.ImVec2(ex + 16f * s, ey + 16f * s)}, 5, u32(ON_ACCENT), 0, 2f * s);
        if (!icons) {
            MubTheme.push(MubTheme.uiBold());
            dl.addText(ex + 32f * s, ey + (22f * s - ImGui.getFontSize()) / 2f, u32(FG), "Manhattan");
            ImGui.popFont();
        }
        ImGui.setCursorPosY(60f * s);
        menuRow(Page.JOBS, "", w, 44f * s, icons, s);
        menuRow(Page.FLEET, "", w, 44f * s, icons, s);
        menuRow(Page.MONITOR, "", w, 44f * s, icons, s);
        menuRow(Page.QUICK, key(QueueMod.presetsKey), w, 44f * s, icons, s);
        float ly = ImGui.getCursorScreenPosY() + 7f * s;
        dl.addLine(12f * s, ly, w - 12f * s, ly, u32(LINE), 1f);
        ImGui.setCursorPosY(ImGui.getCursorPosY() + 14f * s);
        menuRow(Page.PLACES, key(QueueMod.capture), w, 44f * s, icons, s);
        menuRow(Page.SCRIPTS, "", w, 44f * s, icons, s);

        ImGui.setCursorPosY(Math.max(ImGui.getCursorPosY(), h - 76f * s));
        if (row("files", "Files", "FILES", "F8", false, w, 34f * s, icons, s)) LiskovExplorer.get().toggle();
        menuRow(Page.SETTINGS, "", w, 34f * s, icons, s);
        ImGui.end();
    }

    private static String key(net.minecraft.client.KeyMapping k) {
        try {
            return k == null || k.isUnbound() ? "" : k.getTranslatedKeyMessage().getString().toUpperCase(Locale.ROOT);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void menuRow(Page p, String keyHint, float w, float h, boolean icons, float s) {
        boolean on = page == p || page.parent() == p;
        if (row(p.name(), p.title, p.icon, keyHint, on, w, h, icons, s)) show(p);
    }

    private static boolean row(String id, String title, String icon, String keyHint, boolean on, float w, float h, boolean icons, float s) {
        ImDrawList dl = ImGui.getWindowDrawList();
        float x = 0f, y = ImGui.getCursorScreenPosY(), cy = ImGui.getCursorPosY();
        ImGui.setCursorPosX(0f);
        boolean clicked = ImGui.invisibleButton("##menu_" + id, w - 1f, h);
        boolean hov = ImGui.isItemHovered();
        if (hov && icons) ImGui.setTooltip(title + (keyHint.isEmpty() ? "" : "  (" + keyHint + ")"));
        if (on) {
            dl.addRectFilled(x, y, x + w - 1f, y + h, u32(ACCENT, 0.12f));
            dl.addRectFilled(x, y, x + 3f * s, y + h, u32(ACCENT));
        } else if (hov) {
            dl.addRectFilled(x, y, x + w - 1f, y + h, u32(MubTheme.HOVER));
        }
        Icons.draw(dl, icon, icons ? w / 2f : 27f * s, y + h / 2f, 8f * s, u32(on ? ACCENT : hov ? FG : DIM));
        boolean alert = id.equals(Page.MONITOR.name()) && Widgets.failing();
        if (alert) dl.addCircleFilled(icons ? w - 12f * s : 38f * s, y + h / 2f - 8f * s, 3.5f * s, u32(ERR));
        if (!icons) {
            MubTheme.push(on ? MubTheme.uiBold() : MubTheme.ui());
            dl.addText(48f * s, y + (h - ImGui.getFontSize()) / 2f, u32(on || hov ? FG : DIM), title);
            ImGui.popFont();
            if (!keyHint.isEmpty()) {
                UiTheme.push(UiTheme.small);
                dl.addText(w - 16f * s - ImGui.calcTextSizeX(keyHint), y + (h - ImGui.getFontSize()) / 2f, u32(GUTTER), keyHint);
                ImGui.popFont();
            }
        }
        ImGui.setCursorPosY(cy + h);
        return clicked;
    }

    private static void statusBar(ProgressModel.Snapshot snap, float W, float H, float s) {
        float h = statusH(s);
        begin("##status", 0, H - h, W, h, PANEL2, 0, 0, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoInputs);
        ImDrawList dl = ImGui.getWindowDrawList();
        boolean failing = Widgets.failing(), paused = snap.running() && PauseWatch.isPaused();
        String run = !snap.running() ? "Idle" : failing ? "Needs attention" : paused ? "Paused" : "Running";
        int bg = !snap.running() ? CHIP : failing ? ERR : paused ? WARN : ACCENT;
        int fg = !snap.running() ? DIM : failing ? 0x1e0808 : ON_ACCENT;
        UiTheme.push(UiTheme.small);
        float y = H - h, ty = y + (h - ImGui.getFontSize()) / 2f;
        dl.addLine(0, y, W, y, u32(LINE), 1f);
        float rw = ImGui.calcTextSizeX(run) + 30f * s;
        dl.addRectFilled(0, y, rw, H, u32(bg));
        dl.addCircleFilled(11f * s, y + h / 2f, 3f * s, u32(fg));
        dl.addText(19f * s, ty, u32(fg), run);
        String right = key(QueueMod.open) + " full game     " + Platform.shortcutName() + "+Shift+P commands     Esc back";
        float rx = W - ImGui.calcTextSizeX(right) - 14f * s;
        dl.addText(rx, ty, u32(DIM), right);
        dl.addText(rw + 12f * s, ty, u32(snap.running() ? FG : DIM), Widgets.fit(statusText(snap), rx - rw - 30f * s));
        ImGui.popFont();
        ImGui.end();
    }

    private static String statusText(ProgressModel.Snapshot snap) {
        if (!snap.running()) return "Nothing is running";
        String eta = snap.stepEtaText().isEmpty() ? "" : ", " + snap.stepEtaText();
        return Widgets.sourceTitle() + ", step " + snap.currentStep() + " of " + snap.totalSteps() + ", "
                + snap.overallPercent() + "%" + eta + ", running for " + snap.elapsedText();
    }

    // ------------------------------------------------------------------ Scripts

    private static void renderScripts(ProgressModel.Snapshot snap, float W, float H, float s) {
        float m = menuW(W, s), sb = statusH(s);
        if (begin("##editor", m, 0, gameX - m, H - sb, PANEL, 12f * s, 8f * s, 0)) {
            DockedPanels.renderScriptEditorPanel(snap);
        }
        ImGui.end();

        float colY = gameY + gameH;
        if (begin("##editRight", gameX, colY, gameW, H - sb - colY, BG, 12f * s, 12f * s, 0)) {
            float w = ImGui.getContentRegionAvailX(), gap = 10f * s, half = (w - gap) / 2f;
            if (Widgets.beginTile("##now", w, 168f * s)) Widgets.nowRunning(snap);
            Widgets.endTile();
            Ui.tile("##vit", "You", half, 150f * s, () -> Widgets.vitals(snap));
            ImGui.sameLine(0f, gap);
            Ui.tile("##tools", "Tools", half, 150f * s, () -> Widgets.tools(4));
            Ui.tile("##alerts", "Needs attention", w, Math.max(80f * s, ImGui.getContentRegionAvailY()), () -> Widgets.alerts(snap, 3));
        }
        ImGui.end();
    }

    // ------------------------------------------------------------------ Monitor

    private enum Side { STEPS, HANDLERS, INVENTORY, BOTS }

    private static Side side = Side.STEPS;

    private static void renderMonitor(ProgressModel.Snapshot snap, float W, float H, float s) {
        float m = menuW(W, s), sb = statusH(s), top = monitorTopH(s), gap = 14f * s;
        boolean failing = Widgets.failing();

        if (begin("##monTop", m, 0, W - m, top, PANEL, 18f * s, 10f * s, ImGuiWindowFlags.NoScrollbar)) {
            monitorHeader(snap, failing, W - m - 36f * s, top, s);
        }
        ImGui.end();

        float by = gameY + gameH + gap;
        if (begin("##monBottom", gameX, by, gameW, H - sb - by - gap, BG, 0, 0, ImGuiWindowFlags.NoScrollbar)) {
            float h = ImGui.getContentRegionAvailY(), half = (gameW - gap) / 2f;
            Ui.tile("##alertsM", "Needs attention", Widgets::incidentButton, half, h, () -> {
                Widgets.bottlenecksBar();
                Widgets.alerts(snap, 6);
                MonitorActions.retryRow();
            });
            ImGui.sameLine(0f, gap);
            Ui.tile("##logM", "Log", Widgets::logButtons, half, h, Widgets::logList);
        }
        ImGui.end();

        float rw = monitorRightW(W, s);
        if (begin("##monRight", W - rw, top + gap, rw, H - top - sb - 2f * gap, BG, 0, 0, 0)) {
            float w = rw - gap, avail = ImGui.getContentRegionAvailY();
            String chunks = MapLayers.summary();
            Ui.tile("##map", chunks.isEmpty() ? "Map" : "Map, " + chunks, w, Math.min(w, avail * 0.40f), () ->
                    MapView.draw(ImGui.getCursorScreenPosX(), ImGui.getCursorScreenPosY(), ImGui.getContentRegionAvailX(),
                            Math.max(40f, ImGui.getContentRegionAvailY())));
            Ui.tile("##you", "You", w, 176f * s, () -> {
                Widgets.vitals(snap);
                Ui.gap(4f);
                Widgets.tools(2);
            });
            if (Widgets.beginTile("##side", w, Math.max(120f * s, ImGui.getContentRegionAvailY()))) {
                sideChip("Steps", Side.STEPS);
                sideChip("Bots", Side.BOTS);
                sideChip("Inventory", Side.INVENTORY);
                sideChip("Reactions", Side.HANDLERS);
                Ui.tooltip("The script's \"on ...\" blocks and when they last ran.");
                ImGui.newLine();
                Ui.scroll("##sideBody", 0f, () -> {
                    switch (side) {
                        case STEPS -> Widgets.steps(snap, Math.max(3, (int) (ImGui.getContentRegionAvailY() / ImGui.getTextLineHeightWithSpacing()) - 1));
                        case HANDLERS -> Widgets.handlers();
                        case INVENTORY -> Widgets.inventory();
                        case BOTS -> MonitorActions.bots();
                    }
                });
            }
            Widgets.endTile();
        }
        ImGui.end();
    }

    private static void sideChip(String label, Side value) {
        if (Ui.chip(label + "##side_" + value, side == value)) side = value;
        ImGui.sameLine(0f, 5f * Ui.s());
    }

    private static void monitorHeader(ProgressModel.Snapshot snap, boolean failing, float w, float h, float s) {
        float x0 = ImGui.getCursorPosX(), mid = (h - 8f * s) / 2f;
        String pct = Widgets.percentText(snap);
        String pause = PauseWatch.isPaused() ? "Resume" : "Pause";
        float buttons = Ui.buttonW("Skip step") + Ui.buttonW(pause) + Ui.buttonW("Stop") + 16f * s;
        UiTheme.push(UiTheme.numL);
        float pctW = ImGui.calcTextSizeX(pct), pctH = ImGui.getFontSize();
        ImGui.popFont();
        String eta = !snap.running() ? "" : snap.stepEtaText().isEmpty() ? snap.stepPercentText() : snap.stepEtaText();
        float etaW = ImGui.calcTextSizeX(eta);
        float left = Math.max(80f * s, w - buttons - pctW - etaW - 60f * s);

        ImGui.setCursorPos(x0, 10f * s);
        ImGui.beginGroup();
        UiTheme.push(UiTheme.numM);
        ImGui.textUnformatted(Widgets.fit(snap.running() ? Widgets.sourceTitle() : "Nothing is running", left));
        ImGui.popFont();
        String step = snap.running() ? "Step " + snap.currentStep() + " of " + snap.totalSteps() + ": " + Widgets.runningStepText(snap)
                : "Start a job, a quick task or a script; it shows up here.";
        UiTheme.textColored(failing ? ERR : DIM, Widgets.fit(step, left));
        ImGui.endGroup();

        float x = x0 + w - buttons;
        if (snap.running()) {
            ImGui.setCursorPos(x - etaW - pctW - 34f * s, mid - pctH / 2f);
            UiTheme.push(UiTheme.numL);
            UiTheme.textColored(failing ? ERR : ACCENT, pct);
            ImGui.popFont();
            ImGui.setCursorPos(x - etaW - 18f * s, mid - ImGui.getFontSize() / 2f);
            UiTheme.textColored(DIM, eta);
        }
        ImGui.setCursorPos(x, mid - ImGui.getFrameHeight() / 2f);
        if (!snap.running()) ImGui.beginDisabled();
        if (Ui.button("Skip step", Ui.NORMAL)) RunnerView.skip();
        Ui.sameLine();
        if (Ui.button(pause + "##monPause", Ui.NORMAL)) MonitorActions.togglePause();
        Ui.sameLine();
        if (Ui.button("Stop##monStop", Ui.DANGER)) ImGuiManager.triggerStop();
        ImGuiManager.recordStopRect(ImGui.getItemRectMinX(), ImGui.getItemRectMinY(), ImGui.getItemRectSizeX(), ImGui.getItemRectSizeY());
        if (!snap.running()) ImGui.endDisabled();

        ImGui.setCursorPos(x0, h - 12f * s);
        Widgets.segBar(snap, w, 5f * s, failing);
    }
}

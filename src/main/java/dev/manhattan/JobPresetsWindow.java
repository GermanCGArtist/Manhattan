package dev.manhattan;

import com.mojang.blaze3d.platform.InputConstants;
import dev.liskov.core.SemanticColor;
import dev.liskov.ui.host.InputMap;
import dev.liskov.ui.host.LiskovUiHost;
import dev.liskov.ui.host.UiLayer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.ImVec2;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Standalone floating/resizable Job Presets studio ({@link UiLayer}, {@code id="manhattan.job_presets"}, {@code order=35}).
 * Never docks or shrinks the game viewport ({@link #dockedGameViewport()} returns {@code null}).
 */
public final class JobPresetsWindow implements UiLayer {
    private static final JobPresetsWindow INSTANCE = new JobPresetsWindow();

    private enum DriveFilter { ALL, LOCAL, SERVER }
    private enum DetailTab { JOB, LOCATIONS, SAFETY, SCRIPT }

    private static boolean registered = false;
    private boolean open = false;
    private boolean show3dPreview = true;

    private DriveFilter driveFilter = DriveFilter.ALL;
    private JobPreset.Template templateFilter = null; // null = ALL
    private DetailTab activeTab = DetailTab.JOB;
    private String selectedId = null;
    private String selectedDriveId = null;
    private JobPreset workingCopy = null;
    private boolean dirty = false;
    private String saveTargetFolderId = ""; // "" = Local, otherwise server folder id
    private String professionFilter = ""; // "" = ALL

    // Live input buffers synced to workingCopy
    private final ImString searchBuf = new ImString(128);
    private final ImString nameBuf = new ImString(128);
    private final ImString descBuf = new ImString(256);
    private final ImString payItemBuf = new ImString(128);
    private final ImString payItemBBuf = new ImString(128);
    private final ImString receiveItemBuf = new ImString(128);
    private final ImString enchantBuf = new ImString(128);
    private final ImString fillBlockBuf = new ImString(128);
    private final ImString scaffoldBlockBuf = new ImString(128);
    private final ImString foodItemBuf = new ImString(128);
    private final ImString craftTargetBuf = new ImString(128);
    private final ImString craftAddBuf = new ImString(128);
    private final ImInt craftGoalInt = new ImInt(5000);
    private final ImInt craftBatchInt = new ImInt(0);
    private final ImInt craftWaitInt = new ImInt(1);

    private final ImInt lowPayInt = new ImInt(64);
    private final ImInt minPayInt = new ImInt(1);
    private final ImInt stopAfterReceivedInt = new ImInt(0);
    private final ImInt layersPerPassInt = new ImInt(4);
    private final ImInt insetHorizInt = new ImInt(0);
    private final ImInt expandHorizInt = new ImInt(0);
    private final ImInt eatBelowInt = new ImInt(14);
    private final ImInt foodTakeInt = new ImInt(32);
    private final ImInt defendMinHealthInt = new ImInt(8);
    private final ImInt defendRadiusInt = new ImInt(8);
    private final ImInt bedLeadInt = new ImInt(400);

    // Cached preflight & compile
    private PresetWorldBridge.PreflightReport cachedPreflight = null;
    private long lastPreflightMs = 0L;
    private boolean preflightDirty = true;

    private JobPresetsWindow() {}

    public static JobPresetsWindow get() {
        return INSTANCE;
    }

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        LiskovUiHost.register(INSTANCE);
        PresetWorldBridge.setWindowHooks(() -> INSTANCE.setOpen(true), () -> INSTANCE.setOpen(false));
    }

    public static boolean isOpen() {
        return INSTANCE.open;
    }

    public static void toggle() {
        INSTANCE.setOpen(!INSTANCE.open);
    }

    public static boolean showPreview() {
        return INSTANCE.show3dPreview;
    }

    public static JobPreset selectedPreset() {
        return INSTANCE.workingCopy;
    }

    public static void openPreset(JobPreset preset) {
        if (preset != null) {
            INSTANCE.selectPreset(preset);
        }
        INSTANCE.setOpen(true);
    }

    public static void openFromPath(Path path) {
        if (path == null) return;
        JobPreset loaded = JobPresetStore.loadFromPath(path);
        if (loaded != null) {
            JobPresetStore.reload();
            INSTANCE.selectPreset(loaded);
            INSTANCE.setOpen(true);
        } else {
            MubWidgets.ToastHost.push("Failed to load preset: " + path.getFileName(), SemanticColor.DANGER);
        }
    }

    public void setOpen(boolean value) {
        if (this.open == value) return;
        this.open = value;
        if (value) {
            JobPresetStore.reload();
            ensureSelection();
            preflightDirty = true;
            KeyMapping.releaseAll();
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()) {
                mc.mouseHandler.releaseMouse();
            }
        } else {
            LiskovUiHost.regrabMouseIfFree();
        }
    }

    // ------------------------------------------------------------------ UiLayer

    @Override
    public String id() {
        return "manhattan.job_presets";
    }

    @Override
    public int order() {
        return 35;
    }

    @Override
    public boolean visible() {
        return open || PresetWorldBridge.isAiming();
    }

    @Override
    public boolean blocksMouseGrab() {
        return open;
    }

    @Override
    public float[] dockedGameViewport() {
        return null;
    }

    @Override
    public boolean wantsKeyboard() {
        if (!open) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) {
            return LiskovUiHost.imguiWantsTextInput();
        }
        return true;
    }

    @Override
    public boolean wantsMouse() {
        if (!open) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) {
            return LiskovUiHost.imguiWantsMouse();
        }
        return true;
    }

    @Override
    public boolean wantsKey(int key, int scancode, int action, int mods) {
        if (!open) return false;
        // Let Minecraft F1/F2/F3/F11 pass through
        if (key == 290 || key == 291 || key == 292 || key == 300) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) {
            return LiskovUiHost.imguiWantsTextInput();
        }
        return true;
    }

    @Override
    public void onKey(int key, int scancode, int action, int mods) {
        if (!open || action != InputMap.GLFW_PRESS) return;
        Minecraft mc = Minecraft.getInstance();
        boolean screenOpen = mc != null && mc.gui != null && mc.gui.screen() != null;
        boolean textActive = LiskovUiHost.imguiWantsTextInput();
        if (screenOpen && !textActive) return;

        if (!textActive && key == 256 /* Esc */) {
            setOpen(false);
            return;
        }
        if (!textActive && !screenOpen && QueueMod.presetsKey != null) {
            int sdlMods = toSdlMods(mods);
            if (QueueMod.presetsKey.matches(new KeyEvent(scancode, 0, sdlMods))) {
                setOpen(false);
            }
        }
    }

    private static int toSdlMods(int glfwMods) {
        int sdl = 0;
        if ((glfwMods & InputMap.GLFW_MOD_SHIFT) != 0) sdl |= InputConstants.MOD_SHIFT;
        if ((glfwMods & InputMap.GLFW_MOD_CONTROL) != 0) sdl |= InputConstants.MOD_CONTROL;
        if ((glfwMods & InputMap.GLFW_MOD_ALT) != 0) sdl |= InputConstants.MOD_ALT;
        if ((glfwMods & InputMap.GLFW_MOD_SUPER) != 0) sdl |= InputConstants.MOD_SUPER;
        return sdl;
    }

    @Override
    public void draw() {
        UiTheme.syncFromMubTheme();
        if (!open) {
            if (PresetWorldBridge.isAiming()) {
                drawAimingBanner();
            }
            return;
        }

        float s = Math.max(0.75f, LiskovUiHost.scale());
        var vp = ImGui.getMainViewport();
        float vpW = Math.max(800f, vp.getSizeX());
        float vpH = Math.max(540f, vp.getSizeY());
        float initW = Math.min(1120f * s, vpW - 48f * s);
        float initH = Math.min(740f * s, vpH - 48f * s);

        ImGui.setNextWindowPos(vp.getPosX() + (vpW - initW) * 0.5f, vp.getPosY() + (vpH - initH) * 0.5f, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSize(initW, initH, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSizeConstraints(740f * s, 460f * s, vpW, vpH);

        ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 1f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 10f * s, 8f * s);
        ImGui.pushStyleColor(ImGuiCol.WindowBg, UiTheme.r(UiTheme.PANEL), UiTheme.g(UiTheme.PANEL), UiTheme.b(UiTheme.PANEL), 0.98f);
        ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.BORDER_HI), UiTheme.g(UiTheme.BORDER_HI), UiTheme.b(UiTheme.BORDER_HI), 1f);

        int flags = ImGuiWindowFlags.NoTitleBar | ImGuiWindowFlags.NoCollapse;
        if (ImGui.begin("##ManhattanJobPresets", flags)) {
            ensureSelection();
            drawTopBar(s);
            ImGui.separator();

            float availW = ImGui.getContentRegionAvailX();
            float availH = ImGui.getContentRegionAvailY();
            float railW = Math.min(275f * s, Math.max(210f * s, availW * 0.27f));

            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
            if (ImGui.beginChild("##preset_rail", railW, availH, true)) {
                drawLeftRail(s);
            }
            ImGui.endChild();
            ImGui.popStyleColor();

            ImGui.sameLine(0f, 8f * s);

            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.PANEL2), UiTheme.g(UiTheme.PANEL2), UiTheme.b(UiTheme.PANEL2), 1f);
            if (ImGui.beginChild("##preset_detail", 0f, availH, true)) {
                drawRightDetail(s);
            }
            ImGui.endChild();
            ImGui.popStyleColor();
        }
        ImGui.end();

        ImGui.popStyleColor(2);
        ImGui.popStyleVar(3);
    }

    private void drawAimingBanner() {
        String prompt = PresetWorldBridge.aimPromptText();
        if (prompt == null || prompt.isBlank()) return;
        float s = Math.max(0.75f, LiskovUiHost.scale());
        var vp = ImGui.getMainViewport();
        ImDrawList dl = ImGui.getForegroundDrawList();
        MubTheme.push(MubTheme.uiBold());
        ImVec2 sz = ImGui.calcTextSize(prompt);
        float padX = 16f * s;
        float bw = Math.min(vp.getSizeX() - 40f * s, sz.x + padX * 2f + 16f * s);
        float bh = 32f * s;
        float bx = vp.getPosX() + (vp.getSizeX() - bw) * 0.5f;
        float by = vp.getPosY() + 18f * s;
        dl.addRectFilled(bx, by, bx + bw, by + bh, UiTheme.u32(UiTheme.PANEL, 0.94f));
        dl.addRect(bx, by, bx + bw, by + bh, UiTheme.u32(UiTheme.ACCENT));
        dl.addRectFilled(bx, by, bx + 4f * s, by + bh, UiTheme.u32(UiTheme.ACCENT));
        dl.addText(bx + padX, by + (bh - sz.y) * 0.5f, UiTheme.u32(UiTheme.FG), prompt);
        ImGui.popFont();
    }

    // ------------------------------------------------------------------ Top Bar

    private void drawTopBar(float s) {
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "MANHATTAN");
        ImGui.sameLine(0f, 4f * s);
        UiTheme.textColored(UiTheme.DIM, "// JOB PRESETS");
        ImGui.popFont();

        ImGui.sameLine(0f, 14f * s);
        if (MubWidgets.termButton("ALL##drv_all", driveFilter == DriveFilter.ALL ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            driveFilter = DriveFilter.ALL;
        }
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("LOCAL##drv_loc", driveFilter == DriveFilter.LOCAL ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            driveFilter = DriveFilter.LOCAL;
        }
        ImGui.sameLine(0f, 4f * s);
        boolean srvConnected = JobPresetStore.isServerConnected();
        String srvName = JobPresetStore.activeServerName();
        String srvLabel = srvConnected
                ? ("SERVER: " + (srvName == null || srvName.isBlank() ? "ONLINE" : srvName.toUpperCase(Locale.ROOT)))
                : "SERVER (OFFLINE)";
        if (MubWidgets.termButton(srvLabel + "##drv_srv", driveFilter == DriveFilter.SERVER ? SemanticColor.PLAYER : SemanticColor.INK_MUTED)) {
            driveFilter = DriveFilter.SERVER;
        }

        ImGui.sameLine(0f, 10f * s);
        if (MubWidgets.termButton("RELOAD##preset_reload", SemanticColor.INK_MUTED)) {
            JobPresetStore.reload();
            reselectAfterReload();
            MubWidgets.ToastHost.push("Reloaded Job Presets", SemanticColor.MR);
        }
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termToggle("preset_3d", "3D PREVIEW", show3dPreview, SemanticColor.FOCUS)) {
            show3dPreview = !show3dPreview;
        }

        // Right-aligned runner status + STOP + CLOSE
        boolean running = QueueMod.runner.running();
        float closeW = 62f * s;
        float stopW = running ? 68f * s : 0f;
        float badgeW = running ? 76f * s : 52f * s;
        float rightTotal = badgeW + (running ? stopW + 6f * s : 0f) + closeW + 8f * s;
        float cursorX = ImGui.getContentRegionMaxX() - rightTotal;
        if (cursorX > ImGui.getCursorPosX() + 8f * s) {
            ImGui.sameLine(cursorX);
        } else {
            ImGui.sameLine();
        }
        MubWidgets.termBadge(running ? "RUNNING" : "IDLE", running ? SemanticColor.MR : SemanticColor.INK_MUTED);
        if (running) {
            ImGui.sameLine(0f, 6f * s);
            if (MubWidgets.termButton("STOP##preset_stop", SemanticColor.DANGER, stopW, 0f)) {
                ImGuiManager.triggerStop();
            }
        }
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("CLOSE##preset_close", SemanticColor.INK_MUTED, closeW, 0f)) {
            setOpen(false);
        }
    }

    // ------------------------------------------------------------------ Left Rail

    private void drawLeftRail(float s) {
        ImGui.setNextItemWidth(-1f);
        ImGui.inputTextWithHint("##preset_search", "Search presets...", searchBuf);

        // Template filter chips
        drawFilterChip("ALL", null, s);
        ImGui.sameLine(0f, 3f * s);
        drawFilterChip("TRADE", JobPreset.Template.VILLAGER_TRADE, s);
        ImGui.sameLine(0f, 3f * s);
        drawFilterChip("MINE", JobPreset.Template.AREA_MINE, s);
        ImGui.sameLine(0f, 3f * s);
        drawFilterChip("FILL", JobPreset.Template.FILL_WATER, s);
        ImGui.sameLine(0f, 3f * s);
        drawFilterChip("TREES", JobPreset.Template.CLEAR_TREES, s);
        ImGui.sameLine(0f, 3f * s);
        drawFilterChip("CRAFT", JobPreset.Template.CRAFT, s);

        ImGui.separator();

        List<JobPreset> visible = filteredPresets();
        float footerH = 34f * s;
        float listH = Math.max(80f * s, ImGui.getContentRegionAvailY() - footerH);

        if (ImGui.beginChild("##preset_cards", 0f, listH, false)) {
            if (visible.isEmpty()) {
                UiTheme.textColored(UiTheme.DIM, "No presets match.");
                UiTheme.textColored(UiTheme.GUTTER, "Click [+ NEW] below to create one.");
            } else {
                for (int i = 0; i < visible.size(); i++) {
                    drawPresetCard(visible.get(i), i, s);
                }
            }
        }
        ImGui.endChild();

        ImGui.separator();
        // Footer buttons: [+ NEW], [DUP], [DEL]
        float avail = ImGui.getContentRegionAvailX();
        float gap = 4f * s;
        float newW = avail * 0.44f;
        float dupW = avail * 0.28f - gap;
        float delW = Math.max(40f * s, avail - newW - dupW - gap * 2f);

        if (MubWidgets.termButton("+ NEW##preset_new", SemanticColor.CTA, newW, 0f)) {
            ImGui.openPopup("##new_preset_popup");
        }
        if (ImGui.beginPopup("##new_preset_popup")) {
            MubWidgets.sectionHeader("CHOOSE TEMPLATE");
            for (JobPreset.Template t : JobPreset.Template.values()) {
                if (MubWidgets.termButton(templateDisplayName(t) + "##new_t_" + t.name(), templateTone(t), 190f * s, 0f)) {
                    createAndSelectPreset(t);
                    ImGui.closeCurrentPopup();
                }
            }
            ImGui.endPopup();
        }

        ImGui.sameLine(0f, gap);
        boolean hasSel = workingCopy != null;
        if (!hasSel) ImGui.beginDisabled();
        if (MubWidgets.termButton("DUP##preset_dup", SemanticColor.INK_MUTED, dupW, 0f) && workingCopy != null) {
            syncBuffersToWorkingCopy();
            String copyName = (workingCopy.name == null ? "Preset" : workingCopy.name) + " Copy";
            String copyId = JobPresetStore.sanitizeId(copyName + "_" + (System.currentTimeMillis() % 10000));
            JobPreset dup = workingCopy.deepCopy(copyId, copyName);
            JobPreset saved = JobPresetStore.saveLocal(dup);
            selectPreset(saved != null ? saved : dup);
            MubWidgets.ToastHost.push("Duplicated preset locally", SemanticColor.MR);
        }
        ImGui.sameLine(0f, gap);
        if (MubWidgets.termButton("DEL##preset_del", SemanticColor.DANGER, delW, 0f) && workingCopy != null) {
            ImGui.openPopup("##del_preset_confirm");
        }
        if (!hasSel) ImGui.endDisabled();

        if (ImGui.beginPopup("##del_preset_confirm")) {
            UiTheme.textColored(UiTheme.ERR, "Delete preset \"" + (workingCopy != null ? workingCopy.name : "") + "\"?");
            if (MubWidgets.termButton("DELETE##confirm_del", SemanticColor.DANGER)) {
                if (workingCopy != null) {
                    boolean ok = JobPresetStore.delete(workingCopy);
                    if (ok) {
                        MubWidgets.ToastHost.push("Deleted preset", SemanticColor.WARN);
                        workingCopy = null;
                        selectedId = null;
                        selectedDriveId = null;
                        JobPresetStore.reload();
                        ensureSelection();
                    } else {
                        MubWidgets.ToastHost.push("Could not delete preset", SemanticColor.DANGER);
                    }
                }
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (MubWidgets.termButton("CANCEL##cancel_del", SemanticColor.INK_MUTED)) {
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private void drawFilterChip(String label, JobPreset.Template tpl, float s) {
        boolean active = (templateFilter == tpl);
        MubTheme.push(MubTheme.small());
        SemanticColor tone = active ? (tpl == null ? SemanticColor.FOCUS : templateTone(tpl)) : SemanticColor.INK_MUTED;
        if (MubWidgets.termButton(label + "##flt_" + label, tone)) {
            templateFilter = tpl;
        }
        ImGui.popFont();
    }

    private void drawPresetCard(JobPreset preset, int idx, float s) {
        boolean isSel = isSamePreset(preset, workingCopy);
        float w = ImGui.getContentRegionAvailX();
        float h = 50f * s;
        float x0 = ImGui.getCursorScreenPosX();
        float y0 = ImGui.getCursorScreenPosY();
        ImDrawList dl = ImGui.getWindowDrawList();

        SemanticColor tone = templateTone(preset.template);
        int stripeCol = MubTheme.colorFor(tone);
        int bgCol = isSel ? UiTheme.SEL : UiTheme.PANEL2;
        int borderCol = isSel ? UiTheme.ACCENT : UiTheme.LINE;

        dl.addRectFilled(x0, y0, x0 + w, y0 + h, UiTheme.u32(bgCol));
        dl.addRect(x0, y0, x0 + w, y0 + h, UiTheme.u32(borderCol));
        dl.addRectFilled(x0, y0, x0 + 3f * s, y0 + h, UiTheme.u32(stripeCol));

        // 18x18 Minecraft item icon
        float iconSz = 18f * s;
        float ix = x0 + 10f * s;
        float iy = y0 + (h - iconSz) * 0.5f;
        String iconItem = preset.primaryIconItem();
        if (iconItem == null || !ItemIcons.draw(dl, iconItem, ix, iy, ix + iconSz, iy + iconSz)) {
            dl.addRectFilled(ix, iy, ix + iconSz, iy + iconSz, UiTheme.u32(stripeCol, 0.22f));
            dl.addRect(ix, iy, ix + iconSz, iy + iconSz, UiTheme.u32(stripeCol));
        }

        // Right controls: badge + inline run button
        float runW = 24f * s;
        float badgeW = 38f * s;
        float textX = ix + iconSz + 8f * s;
        float textMaxW = Math.max(40f * s, w - (textX - x0) - runW - badgeW - 14f * s);

        String title = (preset.name == null || preset.name.isBlank()) ? preset.id : preset.name;
        String subtitle = presetSubtitle(preset);

        dl.addText(textX, y0 + 8f * s, UiTheme.u32(UiTheme.FG), Widgets.fit(title, textMaxW));
        MubTheme.push(MubTheme.small());
        dl.addText(textX, y0 + 27f * s, UiTheme.u32(UiTheme.DIM), Widgets.fit(subtitle, textMaxW));

        // Source badge (LOC / SRV / CLOUD)
        String srcTag = preset.cloudOnly ? "CLOUD" : (preset.isServerDrive() ? "SRV" : "LOC");
        int srcCol = preset.cloudOnly ? UiTheme.BOT : (preset.isServerDrive() ? UiTheme.PLAYER : UiTheme.GUTTER);
        float bx = x0 + w - runW - badgeW - 8f * s;
        float by = y0 + (h - 16f * s) * 0.5f;
        dl.addRectFilled(bx, by, bx + badgeW, by + 16f * s, UiTheme.u32(srcCol, 0.14f));
        dl.addRect(bx, by, bx + badgeW, by + 16f * s, UiTheme.u32(srcCol, 0.7f));
        ImVec2 bsz = ImGui.calcTextSize(srcTag);
        dl.addText(bx + (badgeW - bsz.x) * 0.5f, by + (16f * s - bsz.y) * 0.5f, UiTheme.u32(srcCol), srcTag);
        ImGui.popFont();

        // Clickable card area (excluding the inline run button)
        ImGui.setCursorScreenPos(x0, y0);
        if (ImGui.invisibleButton("##card_" + idx + "_" + preset.id, w - runW - 8f * s, h)) {
            selectPreset(preset);
        }

        // Inline run button [>]
        ImGui.setCursorScreenPos(x0 + w - runW - 4f * s, y0 + (h - 24f * s) * 0.5f);
        if (MubWidgets.termButton(">##run_card_" + idx, SemanticColor.MR, runW, 24f * s)) {
            selectPreset(preset);
            runWorkingCopy();
        }
        MubWidgets.tooltip("Run Preset", "Compile and run \"" + title + "\" locally.");

        ImGui.setCursorScreenPos(x0, y0 + h + 4f * s);
        ImGui.dummy(1f, 0f);
    }

    // ------------------------------------------------------------------ Right Detail Pane

    private void drawRightDetail(float s) {
        if (workingCopy == null) {
            ImGui.dummy(1f, 20f * s);
            UiTheme.textColored(UiTheme.DIM, "No job preset selected.");
            ImGui.dummy(1f, 8f * s);
            if (MubWidgets.termButton("+ CREATE VILLAGER TRADING PRESET", SemanticColor.CTA)) {
                createAndSelectPreset(JobPreset.Template.VILLAGER_TRADE);
            }
            return;
        }

        workingCopy.ensureInitialized();
        drawActionHeader(s);
        drawPreflightStrip(s);
        ImGui.separator();
        drawTabBar(s);
        ImGui.separator();

        if (ImGui.beginChild("##preset_tab_body", 0f, 0f, false)) {
            switch (activeTab) {
                case JOB -> drawJobTab(s);
                case LOCATIONS -> drawLocationsTab(s);
                case SAFETY -> drawSafetyTab(s);
                case SCRIPT -> drawScriptTab(s);
            }
        }
        ImGui.endChild();
    }

    private void drawActionHeader(float s) {
        // Row 1: Editable name + Save target + SAVE + Primary CTA RUN LOCAL
        MubWidgets.termBadge(templateShortTag(workingCopy.template), templateTone(workingCopy.template));
        ImGui.sameLine(0f, 6f * s);

        ImGui.setNextItemWidth(Math.min(240f * s, Math.max(120f * s, ImGui.getContentRegionAvailX() * 0.30f)));
        if (ImGui.inputText("##preset_name", nameBuf)) {
            workingCopy.name = nameBuf.get();
            markDirty();
        }
        if (dirty) {
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(UiTheme.WARN, "*");
        }

        // Save target selector
        ImGui.sameLine(0f, 8f * s);
        List<JobPresetStore.ServerFolderInfo> folders = JobPresetStore.serverFolders();
        String targetPreview = saveTargetLabel(folders);
        ImGui.setNextItemWidth(135f * s);
        if (ImGui.beginCombo("##save_target", targetPreview)) {
            if (ImGui.selectable("Local", saveTargetFolderId.isEmpty())) {
                saveTargetFolderId = "";
            }
            if (JobPresetStore.isServerConnected()) {
                for (JobPresetStore.ServerFolderInfo f : folders) {
                    boolean sel = f.id().equals(saveTargetFolderId);
                    if (ImGui.selectable("Server: " + f.name(), sel)) {
                        saveTargetFolderId = f.id();
                    }
                }
            }
            ImGui.endCombo();
        }

        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("SAVE##hdr_save", dirty ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            saveWorkingCopy();
        }

        // Primary CTA on the right
        float runW = 112f * s;
        float rightX = ImGui.getContentRegionMaxX() - runW;
        if (rightX > ImGui.getCursorPosX() + 6f * s) {
            ImGui.sameLine(rightX);
        } else {
            ImGui.sameLine();
        }
        if (MubWidgets.termButton("> RUN LOCAL##hdr_run", SemanticColor.CTA, runW, 0f)) {
            runWorkingCopy();
        }

        // Row 2: Secondary actions ([PUSH -> SRV] / [COPY -> LOC], [COPY SETUP FROM v], [OPEN IN EDITOR])
        if (workingCopy.isServerDrive()) {
            if (MubWidgets.termButton("COPY -> LOC##hdr_copyloc", SemanticColor.PLAYER)) {
                syncBuffersToWorkingCopy();
                JobPreset copied = JobPresetStore.copyServerToLocal(workingCopy);
                if (copied != null) {
                    selectPreset(copied);
                    MubWidgets.ToastHost.push("Copied preset to Local", SemanticColor.PLAYER);
                } else {
                    MubWidgets.ToastHost.push("Failed to copy preset to Local", SemanticColor.DANGER);
                }
            }
        } else if (JobPresetStore.isServerConnected()) {
            if (MubWidgets.termButton("PUSH -> SRV##hdr_push", SemanticColor.PLAYER)) {
                if (folders.size() <= 1) {
                    String fid = folders.isEmpty() ? "" : folders.get(0).id();
                    pushToServerFolder(fid);
                } else {
                    ImGui.openPopup("##push_srv_popup");
                }
            }
            if (ImGui.beginPopup("##push_srv_popup")) {
                MubWidgets.sectionHeader("SERVER FOLDER");
                for (JobPresetStore.ServerFolderInfo f : folders) {
                    if (MubWidgets.termButton(f.name() + "##push_f_" + f.id(), SemanticColor.PLAYER, 160f * s, 0f)) {
                        pushToServerFolder(f.id());
                        ImGui.closeCurrentPopup();
                    }
                }
                ImGui.endPopup();
            }
        }

        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("COPY SETUP FROM v##hdr_copysetup", SemanticColor.INK_MUTED)) {
            ImGui.openPopup("##copy_setup_popup");
        }
        MubWidgets.tooltip("Copy Locations & Safety", "Copy shared base locations (chests, beds, areas) and safety rules from another preset.");
        if (ImGui.beginPopup("##copy_setup_popup")) {
            MubWidgets.sectionHeader("COPY LOCATIONS & SAFETY FROM");
            List<JobPreset> all = JobPresetStore.listAll();
            boolean any = false;
            for (JobPreset other : all) {
                if (isSamePreset(other, workingCopy)) continue;
                any = true;
                String lbl = (other.name == null || other.name.isBlank() ? other.id : other.name)
                        + " [" + templateShortTag(other.template) + "]";
                if (ImGui.selectable(lbl + "##cs_" + other.id + "_" + other.driveId)) {
                    workingCopy.copyLocationsAndSafetyFrom(other);
                    syncWorkingCopyToBuffers();
                    markDirty();
                    MubWidgets.ToastHost.push("Copied locations & safety from " + other.name, SemanticColor.MR);
                    ImGui.closeCurrentPopup();
                }
            }
            if (!any) {
                UiTheme.textColored(UiTheme.DIM, "No other presets available.");
            }
            ImGui.endPopup();
        }

        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("OPEN IN EDITOR##hdr_editor", SemanticColor.INK_MUTED)) {
            openCompiledInEditor();
        }
    }

    private void drawPreflightStrip(float s) {
        long now = System.currentTimeMillis();
        if (preflightDirty || cachedPreflight == null || now - lastPreflightMs >= 500L) {
            syncBuffersToWorkingCopy();
            cachedPreflight = PresetWorldBridge.evaluatePreflight(workingCopy);
            lastPreflightMs = now;
            preflightDirty = false;
        }
        if (cachedPreflight == null || cachedPreflight.items() == null || cachedPreflight.items().isEmpty()) {
            return;
        }

        ImGui.dummy(1f, 2f * s);
        float maxRight = ImGui.getWindowPosX() + ImGui.getWindowContentRegionMaxX();
        boolean first = true;
        for (PresetWorldBridge.CheckItem item : cachedPreflight.items()) {
            SemanticColor tone = switch (item.severity()) {
                case OK -> SemanticColor.MR;
                case WARN -> SemanticColor.WARN;
                case ERROR -> SemanticColor.DANGER;
            };
            String prefix = switch (item.severity()) {
                case OK -> "[OK] ";
                case WARN -> "[!] ";
                case ERROR -> "[X] ";
            };
            String text = prefix + item.label();
            MubTheme.push(MubTheme.monoS());
            float chipW = ImGui.calcTextSizeX(text) + 14f;
            ImGui.popFont();

            if (!first) {
                float nextX = ImGui.getItemRectMaxX() + 6f * s + chipW;
                if (nextX < maxRight) {
                    ImGui.sameLine(0f, 6f * s);
                }
            }
            first = false;
            MubWidgets.termBadge(text, tone);
            if (item.detail() != null && !item.detail().isBlank()) {
                MubWidgets.tooltip(item.label(), item.detail());
            }
        }
        ImGui.dummy(1f, 2f * s);
    }

    private void drawTabBar(float s) {
        drawTabBtn("JOB", DetailTab.JOB, s);
        ImGui.sameLine(0f, 6f * s);
        drawTabBtn("LOCATIONS", DetailTab.LOCATIONS, s);
        ImGui.sameLine(0f, 6f * s);
        drawTabBtn("SAFETY", DetailTab.SAFETY, s);
        ImGui.sameLine(0f, 6f * s);
        drawTabBtn("SCRIPT", DetailTab.SCRIPT, s);
    }

    private void drawTabBtn(String label, DetailTab tab, float s) {
        boolean active = (activeTab == tab);
        if (MubWidgets.termButton(label + "##tab_" + label, active ? SemanticColor.FOCUS : SemanticColor.INK_MUTED, 96f * s, 0f)) {
            activeTab = tab;
        }
    }

    // ------------------------------------------------------------------ Tab 1: JOB

    private void drawJobTab(float s) {
        MubWidgets.sectionHeader("PRESET NOTES");
        ImGui.setNextItemWidth(-1f);
        if (ImGui.inputTextWithHint("##preset_desc", "Optional description or notes...", descBuf)) {
            workingCopy.description = descBuf.get();
            markDirty();
        }
        ImGui.dummy(1f, 4f * s);

        switch (workingCopy.template) {
            case VILLAGER_TRADE -> drawVillagerJobForm(s);
            case AREA_MINE -> drawAreaMineJobForm(s);
            case FILL_WATER -> drawFillWaterJobForm(s);
            case CLEAR_TREES -> drawClearTreesJobForm(s);
            case CRAFT -> drawCraftJobForm(s);
        }
    }

    private void drawVillagerJobForm(float s) {
        JobPreset.VillagerTradeConfig v = workingCopy.villager;
        MubWidgets.sectionHeader("VILLAGER TRADE PICKER");

        // Profession filter row
        List<String> profs = VillagerTradeCatalog.professions();
        if (MubWidgets.termButton("ALL##prof_all", professionFilter.isEmpty() ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            professionFilter = "";
        }
        float maxRight = ImGui.getWindowPosX() + ImGui.getWindowContentRegionMaxX();
        for (String p : profs) {
            String disp = VillagerTradeCatalog.professionDisplayName(p);
            float bw = ImGui.calcTextSizeX(disp) + 20f * s;
            if (ImGui.getItemRectMaxX() + 4f * s + bw < maxRight) {
                ImGui.sameLine(0f, 4f * s);
            }
            boolean sel = p.equalsIgnoreCase(professionFilter);
            if (MubWidgets.termButton(disp + "##prof_" + p, sel ? SemanticColor.MR : SemanticColor.INK_MUTED)) {
                professionFilter = p;
            }
        }

        // Trade list
        List<VillagerTradeCatalog.TradeEntry> trades = new ArrayList<>();
        if (professionFilter.isEmpty()) {
            for (String p : profs) trades.addAll(VillagerTradeCatalog.tradesFor(p));
        } else {
            trades.addAll(VillagerTradeCatalog.tradesFor(professionFilter));
        }

        float pickerH = 185f * s;
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##trade_picker", 0f, pickerH, true)) {
            ImDrawList dl = ImGui.getWindowDrawList();
            float availW = ImGui.getContentRegionAvailX();
            float rowH = 28f * s;
            float iconSz = 18f * s;
            for (int i = 0; i < trades.size(); i++) {
                VillagerTradeCatalog.TradeEntry te = trades.get(i);
                String teCostB = te.costB() == null ? "" : te.costB();
                boolean samePay = te.costA().equals(v.payItem) && teCostB.equals(v.payItemB);
                boolean chosen = te.id().equals(v.tradeId) || (samePay && v.allReceiveItems().contains(te.result()));
                float rx = ImGui.getCursorScreenPosX();
                float ry = ImGui.getCursorScreenPosY();

                if (chosen) {
                    dl.addRectFilled(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.SEL));
                    dl.addRect(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.ACCENT));
                }

                if (ImGui.invisibleButton("##tr_" + i + "_" + te.id(), availW, rowH)) {
                    if (ImGui.getIO().getKeyCtrl() && samePay) {
                        List<String> cur = new ArrayList<>(v.allReceiveItems());
                        if (cur.contains(te.result())) {
                            if (cur.size() > 1) {
                                cur.remove(te.result());
                                v.receiveItem = cur.get(0);
                                v.extraReceiveItems = new ArrayList<>(cur.subList(1, cur.size()));
                            }
                        } else {
                            if (!v.extraReceiveItems.contains(te.result()) && !te.result().equals(v.receiveItem)) {
                                v.extraReceiveItems.add(te.result());
                            }
                        }
                    } else {
                        v.tradeId = te.id();
                        v.profession = te.profession();
                        v.payItem = te.costA();
                        v.payItemB = teCostB;
                        v.receiveItem = te.result();
                        v.extraReceiveItems.clear();
                        if (!te.enchantable()) v.requiredEnchant = "";
                    }
                    syncWorkingCopyToBuffers();
                    markDirty();
                }
                if (ImGui.isItemHovered() && !chosen) {
                    dl.addRectFilled(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.SURFACE, 0.7f));
                }

                float cx = rx + 6f * s;
                float iy = ry + (rowH - iconSz) * 0.5f;
                drawItemIconOrBox(dl, te.costA(), cx, iy, iconSz);
                cx += iconSz + 4f * s;

                if (te.costB() != null && !te.costB().isBlank()) {
                    dl.addText(cx, ry + 6f * s, UiTheme.u32(UiTheme.DIM), "+");
                    cx += 11f * s;
                    drawItemIconOrBox(dl, te.costB(), cx, iy, iconSz);
                    cx += iconSz + 4f * s;
                }

                dl.addText(cx, ry + 6f * s, UiTheme.u32(UiTheme.ACCENT), "->");
                cx += 20f * s;
                drawItemIconOrBox(dl, te.result(), cx, iy, iconSz);
                cx += iconSz + 8f * s;

                String tierTxt = "T" + te.tier();
                float tierW = 28f * s;
                float lblMaxW = Math.max(40f * s, availW - (cx - rx) - tierW - 10f * s);
                String profTag = professionFilter.isEmpty() ? ("[" + VillagerTradeCatalog.professionDisplayName(te.profession()) + "] ") : "";
                dl.addText(cx, ry + 6f * s, UiTheme.u32(chosen ? UiTheme.FG : UiTheme.DIM), Widgets.fit(profTag + te.label(), lblMaxW));

                // Tier badge
                float tx = rx + availW - tierW - 4f * s;
                float ty = ry + 5f * s;
                int tCol = te.tier() >= 4 ? UiTheme.META : (te.tier() >= 2 ? UiTheme.PLAYER : UiTheme.GUTTER);
                dl.addRectFilled(tx, ty, tx + tierW, ty + 18f * s, UiTheme.u32(tCol, 0.16f));
                dl.addRect(tx, ty, tx + tierW, ty + 18f * s, UiTheme.u32(tCol, 0.7f));
                MubTheme.push(MubTheme.monoS());
                ImVec2 tsz = ImGui.calcTextSize(tierTxt);
                dl.addText(tx + (tierW - tsz.x) * 0.5f, ty + (18f * s - tsz.y) * 0.5f, UiTheme.u32(tCol), tierTxt);
                ImGui.popFont();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        UiTheme.textColored(UiTheme.DIM, "Click: select trade  |  Ctrl+Click (same pay): toggle multiple receive items");

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("ITEM OVERRIDES & ENCHANTMENT");

        drawItemInputRow("Pay Item A", "##payA", payItemBuf, val -> v.payItem = val, s);
        drawItemInputRow("Pay Item B", "##payB", payItemBBuf, val -> v.payItemB = val, s);
        drawItemInputRow("Receive Item", "##recv", receiveItemBuf, val -> v.receiveItem = val, s);
        List<String> activeRecv = v.allReceiveItems();
        if (activeRecv.size() > 1) {
            UiTheme.textColored(UiTheme.ACCENT, "Multi-trade (" + activeRecv.size() + "): " + String.join(", ", activeRecv));
            if (!v.extraReceiveItems.isEmpty()) {
                ImGui.sameLine(0f, 8f * s);
                if (MubWidgets.termButton("Clear extras##clr_recv", SemanticColor.INK_MUTED)) {
                    v.extraReceiveItems.clear();
                    markDirty();
                }
            }
        }

        VillagerTradeCatalog.TradeEntry curEntry = VillagerTradeCatalog.byId(v.tradeId);
        boolean showEnchant = (curEntry != null && curEntry.enchantable())
                || (v.requiredEnchant != null && !v.requiredEnchant.isBlank())
                || "enchanted_book".equalsIgnoreCase(v.receiveItem);
        if (showEnchant) {
            ImGui.textUnformatted("Enchantment");
            ImGui.sameLine(130f * s);
            ImGui.setNextItemWidth(170f * s);
            String curEnch = v.requiredEnchant == null || v.requiredEnchant.isBlank() ? "(any)" : v.requiredEnchant;
            if (ImGui.beginCombo("##ench_combo", curEnch)) {
                if (ImGui.selectable("(any)", v.requiredEnchant == null || v.requiredEnchant.isBlank())) {
                    v.requiredEnchant = "";
                    enchantBuf.set("");
                    markDirty();
                }
                for (String e : VillagerTradeCatalog.commonEnchantments()) {
                    if (ImGui.selectable(e, e.equalsIgnoreCase(v.requiredEnchant))) {
                        v.requiredEnchant = e;
                        enchantBuf.set(e);
                        markDirty();
                    }
                }
                ImGui.endCombo();
            }
            ImGui.sameLine(0f, 6f * s);
            ImGui.setNextItemWidth(170f * s);
            if (ImGui.inputTextWithHint("##ench_text", "e.g. mending", enchantBuf)) {
                v.requiredEnchant = enchantBuf.get().trim();
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("SUPPLY, CRAFTING & RESTOCK");

        if (MubWidgets.termToggle("repeat_forever", "Repeat infinitely (until you press Stop)", v.repeatForever, SemanticColor.PLAYER)) {
            v.repeatForever = !v.repeatForever;
            markDirty();
        }
        if (v.repeatForever) {
            UiTheme.textColored(UiTheme.DIM, "Out of pay items or all sold out: waits for a refill / restock instead of stopping.");
        }

        String payBlock = VillagerTradeCatalog.storageBlockOf(v.payItem);
        if (MubWidgets.termToggle("unpack_pay", "Unpack pay item from storage block"
                + (payBlock != null ? " (" + payBlock + ")" : ""), v.unpackPayFromBlock, SemanticColor.FOCUS)) {
            v.unpackPayFromBlock = !v.unpackPayFromBlock;
            markDirty();
        }
        if (v.unpackPayFromBlock) {
            // Own row: next to the toggle the field was squeezed to ~1 digit and ran off narrow windows.
            ImGui.textUnformatted("Low threshold:");
            ImGui.sameLine(150f * s);
            ImGui.setNextItemWidth(120f * s);
            if (ImGui.inputInt("##low_pay", lowPayInt)) {
                lowPayInt.set(Math.max(1, lowPayInt.get()));
                v.lowPayThreshold = lowPayInt.get();
                markDirty();
            }
        }

        ImGui.textUnformatted("Min pay per trade:");
        ImGui.sameLine(150f * s);
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("##min_pay", minPayInt)) {
            minPayInt.set(Math.max(1, minPayInt.get()));
            v.minPayPerTrade = minPayInt.get();
            markDirty();
        }

        ImGui.textUnformatted("Stop after received:");
        ImGui.sameLine(150f * s);
        ImGui.setNextItemWidth(120f * s);
        if (v.repeatForever) ImGui.beginDisabled();
        if (ImGui.inputInt("##stop_after_recv", stopAfterReceivedInt)) {
            stopAfterReceivedInt.set(Math.max(0, stopAfterReceivedInt.get()));
            v.stopAfterReceived = stopAfterReceivedInt.get();
            markDirty();
        }
        if (v.repeatForever) ImGui.endDisabled();
        ImGui.sameLine(0f, 8f * s);
        UiTheme.textColored(UiTheme.DIM, v.repeatForever ? "(ignored: repeating infinitely)" : "(0 = until chests empty)");

        String resBlock = VillagerTradeCatalog.storageBlockOf(v.receiveItem);
        if (MubWidgets.termToggle("compact_res", "Compact result into storage block"
                + (resBlock != null ? " (" + resBlock + ")" : ""), v.compactResult, SemanticColor.MR)) {
            v.compactResult = !v.compactResult;
            markDirty();
        }
        if (MubWidgets.termToggle("wait_soldout", "Wait on sold-out trades (restock)", v.waitOnSoldOut, SemanticColor.PLAYER)) {
            v.waitOnSoldOut = !v.waitOnSoldOut;
            markDirty();
        }
    }

    private void drawAreaMineJobForm(float s) {
        JobPreset.AreaMineConfig m = workingCopy.areaMine;
        MubWidgets.sectionHeader("AREA MINING OPTIONS");

        ImGui.textUnformatted("Layers per pass");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##mine_layers", layersPerPassInt)) {
            layersPerPassInt.set(Math.max(1, Math.min(32, layersPerPassInt.get())));
            m.layersPerPass = layersPerPassInt.get();
            markDirty();
        }

        ImGui.textUnformatted("Horizontal inset");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##mine_inset", insetHorizInt)) {
            insetHorizInt.set(Math.max(0, Math.min(16, insetHorizInt.get())));
            m.insetHorizontal = insetHorizInt.get();
            markDirty();
        }

        ImGui.dummy(1f, 4f * s);
        if (MubWidgets.termToggle("mine_scaf", "Collect scaffold", m.collectScaffold, SemanticColor.FOCUS)) {
            m.collectScaffold = !m.collectScaffold;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termToggle("mine_drops", "Pickup drops", m.pickupDrops, SemanticColor.MR)) {
            m.pickupDrops = !m.pickupDrops;
            markDirty();
        }
        if (MubWidgets.termToggle("mine_dump", "Dump on full inventory", m.dumpOnFull, SemanticColor.PLAYER)) {
            m.dumpOnFull = !m.dumpOnFull;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termToggle("mine_tools", "Restock tools", m.restockTools, SemanticColor.WARN)) {
            m.restockTools = !m.restockTools;
            markDirty();
        }
    }

    private void drawFillWaterJobForm(float s) {
        JobPreset.FillWaterConfig f = workingCopy.fillWater;
        MubWidgets.sectionHeader("FILL WATER OPTIONS");

        drawItemInputRow("Fill Block", "##fill_blk", fillBlockBuf, val -> f.fillBlock = val, s);
        ImGui.textUnformatted("Quick pick:");
        for (String blk : new String[]{"sand", "gravel", "dirt", "cobblestone"}) {
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton(blk + "##qfill_" + blk, blk.equalsIgnoreCase(f.fillBlock) ? SemanticColor.PLAYER : SemanticColor.INK_MUTED)) {
                f.fillBlock = blk;
                fillBlockBuf.set(blk);
                markDirty();
            }
        }

        ImGui.textUnformatted("Expand horizontal");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##fill_expand", expandHorizInt)) {
            expandHorizInt.set(Math.max(0, Math.min(32, expandHorizInt.get())));
            f.expandHorizontal = expandHorizInt.get();
            markDirty();
        }

        ImGui.dummy(1f, 4f * s);
        if (MubWidgets.termToggle("fill_leftover", "Put leftover blocks back in material chest", f.putLeftoverBack, SemanticColor.MR)) {
            f.putLeftoverBack = !f.putLeftoverBack;
            markDirty();
        }
    }

    private void drawClearTreesJobForm(float s) {
        JobPreset.ClearTreesConfig c = workingCopy.clearTrees;
        MubWidgets.sectionHeader("CLEAR TREES OPTIONS");

        drawItemInputRow("Scaffold Block", "##tree_scaf", scaffoldBlockBuf, val -> c.scaffoldBlock = val, s);
        ImGui.textUnformatted("Quick pick:");
        for (String blk : new String[]{"dirt", "cobblestone", "netherrack", "oak_planks"}) {
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton(blk + "##qtree_" + blk, blk.equalsIgnoreCase(c.scaffoldBlock) ? SemanticColor.META : SemanticColor.INK_MUTED)) {
                c.scaffoldBlock = blk;
                scaffoldBlockBuf.set(blk);
                markDirty();
            }
        }
    }

    // ------------------------------------------------------------------ Crafting: chain graph

    private String craftNodeMenu = null;          // the node whose menu is open
    private String craftAmountsKey = null;        // what the cached amounts were planned for
    private java.util.Map<String, Integer> craftAmounts = java.util.Map.of();
    private String craftAmountsNote = "";
    private String craftUsesFor = null;
    private List<String[]> craftUses = List.of();   // {output, label} of recipes that use craftUsesFor

    private static String fullId(String id) {
        String t = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() || t.contains(":") ? t : "minecraft:" + t;
    }

    private static String bareId(String id) {
        if (id == null) return "";
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    private java.util.Set<String> craftChainFull(JobPreset.CraftConfig c) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String id : c.chain) if (id != null && !id.isBlank()) out.add(fullId(id));
        if (c.target != null && !c.target.isBlank()) out.add(fullId(c.target));
        return out;
    }

    private void setCraftChain(JobPreset.CraftConfig c, java.util.Collection<String> full) {
        c.chain = new ArrayList<>();
        for (String id : full) c.chain.add(bareId(id));
        markDirty();
    }

    private void setCraftTarget(JobPreset.CraftConfig c, String target) {
        String t = bareId(fullId(target));
        if (t.equals(c.target)) return;
        c.target = t;
        if (!c.chain.contains(t)) c.chain = new ArrayList<>(List.of(t));
        craftTargetBuf.set(t);
        markDirty();
    }

    private void drawCraftJobForm(float s) {
        JobPreset.CraftConfig c = workingCopy.craft;
        java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes = dev.westside.recipe.Recipes.byOutput();

        MubWidgets.sectionHeader("WHAT TO MAKE");
        drawItemInputRow("Target", "##craft_target", craftTargetBuf, val -> {
            String t = bareId(fullId(val));
            c.target = t;
            if (!t.isEmpty() && !c.chain.contains(t)) c.chain = new ArrayList<>(List.of(t));
        }, s);
        ImGui.textUnformatted("Quick pick:");
        for (String q : new String[]{"piston", "sticky_piston", "dispenser", "observer", "hopper", "torch"}) {
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton(q + "##qcraft_" + q, q.equals(c.target) ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
                setCraftTarget(c, q);
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("CRAFTING CHAIN");
        UiTheme.textColored(UiTheme.DIM, "Top: what is fetched. Bottom: the target. Click a node to expand, swap or remove it.");
        drawCraftGraph(c, recipes, s);

        // add an item by hand
        ImGui.setNextItemWidth(200f * s);
        ImGui.inputTextWithHint("##craft_add", "item id, e.g. iron_block", craftAddBuf);
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("+ ADD##craft_add_btn", SemanticColor.MR)) {
            String id = bareId(fullId(craftAddBuf.get()));
            if (!id.isEmpty() && !c.chain.contains(id)) {
                c.chain.add(id);
                markDirty();
            }
            craftAddBuf.set("");
        }
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("AUTO##craft_auto", SemanticColor.PLAYER)) {
            // expand every crafted-capable node once with its first recipe, a few levels deep
            java.util.Set<String> chain = craftChainFull(c);
            String t = fullId(c.target);
            if (recipes.containsKey(t) && !dev.westside.plan.Chain.crafted(recipes, chain, t).contains(t)) {
                chain.addAll(dev.westside.plan.Chain.expand(recipes.get(t).get(0), chain, dev.westside.plan.Chain::preferred));
                setCraftChain(c, chain);
            }
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Fill in what the target is made of (one level).");
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("RESET##craft_reset", SemanticColor.DANGER)) {
            c.chain = new ArrayList<>(List.of(c.target));
            markDirty();
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("GOAL");
        for (JobPreset.CraftConfig.Goal g : JobPreset.CraftConfig.Goal.values()) {
            if (MubWidgets.termButton(g.label + "##craft_goal_" + g.name(), c.goal == g ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
                c.goal = g;
                markDirty();
            }
            ImGui.sameLine(0f, 4f * s);
        }
        ImGui.newLine();
        UiTheme.textColored(UiTheme.DIM, c.goal.help);
        if (c.goal != JobPreset.CraftConfig.Goal.FILL) {
            ImGui.textUnformatted(c.goal == JobPreset.CraftConfig.Goal.KEEP ? "Keep in stock" : "Make");
            ImGui.sameLine(160f * s);
            ImGui.setNextItemWidth(110f * s);
            if (ImGui.inputInt("##craft_goal_n", craftGoalInt, 64, 576)) {
                craftGoalInt.set(Math.max(1, craftGoalInt.get()));
                c.goalCount = craftGoalInt.get();
                markDirty();
            }
            for (int q : new int[]{64, 576, 1000, 5000}) {
                ImGui.sameLine(0f, 4f * s);
                if (MubWidgets.termButton(q + "##craft_q" + q, c.goalCount == q ? SemanticColor.PLAYER : SemanticColor.INK_MUTED)) {
                    c.goalCount = q;
                    craftGoalInt.set(q);
                    markDirty();
                }
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("OPTIONS");
        ImGui.textUnformatted("Batch cap");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(110f * s);
        if (ImGui.inputInt("##craft_batch", craftBatchInt, 16, 64)) {
            craftBatchInt.set(Math.max(0, craftBatchInt.get()));
            c.batchCap = craftBatchInt.get();
            markDirty();
        }
        ImGui.sameLine(0f, 6f * s);
        UiTheme.textColored(UiTheme.DIM, c.batchCap == 0 ? "0 = as much as fits" : "most per round, stores after each");

        if (MubWidgets.termToggle("craft_wait", "Out of ingredients: wait for the supply chests instead of stopping", c.waitForSupply, SemanticColor.MR)) {
            c.waitForSupply = !c.waitForSupply;
            markDirty();
        }
        if (c.waitForSupply || c.goal == JobPreset.CraftConfig.Goal.KEEP) {
            ImGui.textUnformatted("Check every (min)");
            ImGui.sameLine(160f * s);
            ImGui.setNextItemWidth(110f * s);
            if (ImGui.inputInt("##craft_waitmin", craftWaitInt)) {
                craftWaitInt.set(Math.max(1, Math.min(60, craftWaitInt.get())));
                c.waitMinutes = craftWaitInt.get();
                markDirty();
            }
        }
        if (MubWidgets.termToggle("craft_pickups", "Use what the bot picks up while the job runs", c.ownPickups, SemanticColor.MR)) {
            c.ownPickups = !c.ownPickups;
            markDirty();
        }
        UiTheme.textColored(UiTheme.GUTTER, "Items the bot had before the job are never used; fetched and crafted ones always are.");
    }

    /** Raw needs and crafts for the goal, planned as if the supply had everything (cached per chain and goal). */
    private void refreshCraftAmounts(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes,
                                     java.util.Set<String> chain) {
        int n = c.goal == JobPreset.CraftConfig.Goal.FILL ? 1 : Math.max(1, c.goalCount);
        String key = chain + "|" + c.target + "|" + n + "|" + recipes.size();
        if (key.equals(craftAmountsKey)) return;
        craftAmountsKey = key;
        craftAmounts = java.util.Map.of();
        craftAmountsNote = "";
        String t = fullId(c.target);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, t);
        if (!crafted.contains(t)) return;
        try {
            java.util.Map<String, Integer> supply = new java.util.HashMap<>();
            for (String id : chain) if (!crafted.contains(id)) supply.put(id, 1 << 28);
            var pl = new dev.westside.plan.CraftPlanner(dev.westside.plan.Chain.restrict(recipes, chain, t), id -> {
                var it = dev.westside.recipe.Recipes.item(id);
                return it == null ? 64 : new net.minecraft.world.item.ItemStack(it).getMaxStackSize();
            }, java.util.Set.of());
            var plan = pl.plan(t, n, java.util.Map.of(), supply);
            java.util.Map<String, Integer> m = new java.util.HashMap<>(plan.fetch());
            for (var st : plan.steps()) m.merge(st.recipe().output(), st.made(), Integer::sum);
            craftAmounts = m;
            if (!plan.missing().isEmpty()) craftAmountsNote = "Cannot be made from this chain: " + dev.westside.Westside.describe(plan.missing());
        } catch (Exception e) {
            craftAmountsNote = "Could not plan: " + e.getMessage();
        }
    }

    private void drawCraftGraph(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes, float s) {
        java.util.Set<String> chain = craftChainFull(c);
        String target = fullId(c.target);
        if (chain.isEmpty()) {
            UiTheme.textColored(UiTheme.WARN, "Pick a target first.");
            return;
        }
        refreshCraftAmounts(c, recipes, chain);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, target);
        List<List<String>> rows = dev.westside.plan.Chain.rows(recipes, chain, target);
        List<dev.westside.plan.Chain.Edge> edges = dev.westside.plan.Chain.edges(recipes, chain, target);

        float fs = ImGui.getFontSize();
        float nodeH = fs * 2f + 12f * s;
        float vgap = 30f * s;
        float hgap = 12f * s;
        float pad = 10f * s;
        float graphH = pad * 2f + rows.size() * nodeH + Math.max(0, rows.size() - 1) * vgap + ImGui.getStyle().getWindowPaddingY() * 2f;

        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##craft_graph", 0f, graphH, true, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse)) {
            ImDrawList dl = ImGui.getWindowDrawList();
            float ox = ImGui.getCursorScreenPosX();
            float oy = ImGui.getCursorScreenPosY();
            float availW = ImGui.getContentRegionAvailX();

            java.util.Map<String, float[]> box = new java.util.HashMap<>();   // id -> x0, y0, x1, y1
            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                float nodeW = Math.min(150f * s, (availW - hgap * (row.size() - 1) - pad * 2f) / row.size());
                float rowW = nodeW * row.size() + hgap * (row.size() - 1);
                float x = ox + Math.max(pad, (availW - rowW) / 2f);
                float y = oy + pad + r * (nodeH + vgap);
                for (String id : row) {
                    box.put(id, new float[]{x, y, x + nodeW, y + nodeH});
                    x += nodeW + hgap;
                }
            }

            // arrows first, under the nodes: down from the source, across, down into the product
            int arrowCol = UiTheme.u32(UiTheme.DIM, 0.85f);
            for (dev.westside.plan.Chain.Edge e : edges) {
                float[] a = box.get(e.from()), b = box.get(e.to());
                if (a == null || b == null) continue;
                float sx = (a[0] + a[2]) / 2f, sy = a[3];
                float tx = (b[0] + b[2]) / 2f, ty = b[1];
                if (ty <= sy) {   // same or higher row (a loop): a short side hook
                    dl.addLine(a[2], (a[1] + a[3]) / 2f, b[0], (b[1] + b[3]) / 2f, arrowCol, 1.5f * s);
                    continue;
                }
                float midY = ty - vgap / 2f;
                dl.addLine(sx, sy, sx, midY, arrowCol, 1.5f * s);
                dl.addLine(sx, midY, tx, midY, arrowCol, 1.5f * s);
                dl.addLine(tx, midY, tx, ty - 5f * s, arrowCol, 1.5f * s);
                dl.addTriangleFilled(tx - 4f * s, ty - 6f * s, tx + 4f * s, ty - 6f * s, tx, ty, arrowCol);
            }

            for (var en : box.entrySet()) {
                String id = en.getKey();
                float[] b = en.getValue();
                boolean isTarget = id.equals(target);
                boolean isCrafted = crafted.contains(id);
                int border = isTarget ? UiTheme.PLAYER : isCrafted ? UiTheme.ACCENT : UiTheme.LINE2;
                ImGui.setCursorScreenPos(b[0], b[1]);
                ImGui.invisibleButton("##node_" + id, b[2] - b[0], b[3] - b[1]);
                boolean hover = ImGui.isItemHovered();
                if (ImGui.isItemClicked()) {
                    craftNodeMenu = id;
                    ImGui.openPopup("##craft_node_menu");
                }
                if (hover) ImGui.setTooltip(isTarget ? "The target" : isCrafted ? "Crafted in the chain" : "Fetched from the supply chests");
                dl.addRectFilled(b[0], b[1], b[2], b[3], UiTheme.u32(hover ? UiTheme.SEL : UiTheme.SURFACE), 4f * s);
                dl.addRect(b[0], b[1], b[2], b[3], UiTheme.u32(border), 4f * s, 0, isTarget ? 2.2f * s : 1.3f * s);
                float isz = fs + 6f * s;
                drawItemIconOrBox(dl, bareId(id), b[0] + 5f * s, (b[1] + b[3] - isz) / 2f, isz);
                float tx = b[0] + 10f * s + isz;
                String name = clip(prettyItem(id), b[2] - tx - 4f * s);
                dl.addText(tx, b[1] + 5f * s, UiTheme.u32(UiTheme.FG), name);
                Integer amt = craftAmounts.get(id);
                String sub = (isCrafted ? "craft" : "fetch") + (amt != null && c.goal != JobPreset.CraftConfig.Goal.FILL ? " " + String.format(Locale.ROOT, "%,d", amt) : "");
                dl.addText(tx, b[1] + 7f * s + fs, UiTheme.u32(isCrafted ? UiTheme.ACCENT : UiTheme.DIM), clip(sub, b[2] - tx - 4f * s));
            }

            if (ImGui.beginPopup("##craft_node_menu")) {
                if (craftNodeMenu != null && chain.contains(craftNodeMenu)) drawCraftNodeMenu(c, recipes, chain, craftNodeMenu, s);
                ImGui.endPopup();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        if (!crafted.contains(target)) {
            UiTheme.textColored(UiTheme.WARN, "Nothing makes " + prettyItem(target) + " yet: click it and pick what it is made from.");
        } else if (!craftAmountsNote.isEmpty()) {
            UiTheme.textColored(UiTheme.WARN, craftAmountsNote);
        }
    }

    private void drawCraftNodeMenu(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes,
                                   java.util.Set<String> chain, String id, float s) {
        String target = fullId(c.target);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, target);
        MubWidgets.sectionHeader(prettyItem(id).toUpperCase(Locale.ROOT));

        // made from: one entry per distinct way to make it
        List<dev.westside.recipe.Recipe> rs = recipes.getOrDefault(id, List.of());
        if (!rs.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, "Made from");
            java.util.Set<String> seen = new java.util.HashSet<>();
            int shown = 0;
            for (dev.westside.recipe.Recipe r : rs) {
                List<String> add = dev.westside.plan.Chain.expand(r, chain, dev.westside.plan.Chain::preferred);
                add.remove(id);
                if (add.isEmpty()) continue;
                String label = String.join(" + ", add.stream().map(JobPresetsWindow::prettyItem).toList());
                if (!seen.add(label) || shown >= 12) continue;
                shown++;
                boolean inUse = chain.containsAll(add);
                if (ImGui.selectable((inUse ? "[x] " : "      ") + label + "##mk_" + shown)) {
                    java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                    if (inUse) next.removeAll(add);
                    else next.addAll(add);
                    next = dev.westside.plan.Chain.prune(recipes, next, target);
                    setCraftChain(c, next);
                    ImGui.closeCurrentPopup();
                }
            }
        } else {
            UiTheme.textColored(UiTheme.DIM, "No recipe: always fetched.");
        }

        // stand-ins: spruce planks for oak planks
        List<String> alts = dev.westside.plan.Chain.alternatives(recipes, chain, target, id);
        if (!alts.isEmpty() && !id.equals(target)) {
            ImGui.separator();
            UiTheme.textColored(UiTheme.DIM, "Use instead");
            int n = 0;
            for (String alt : alts) {
                if (n++ >= 16) break;
                if (ImGui.selectable(prettyItem(alt) + "##alt_" + alt)) {
                    List<String> next = new ArrayList<>();
                    for (String x : chain) next.add(x.equals(id) ? alt : x);
                    setCraftChain(c, dev.westside.plan.Chain.prune(recipes, new java.util.LinkedHashSet<>(next), target));
                    ImGui.closeCurrentPopup();
                }
            }
        }

        // going further down: what the target can be crafted into (pistons -> sticky pistons)
        if (id.equals(target)) {
            if (!id.equals(craftUsesFor)) {
                craftUsesFor = id;
                List<String[]> uses = new ArrayList<>();
                java.util.Set<String> seenOut = new java.util.HashSet<>();
                for (var e : recipes.entrySet()) {
                    for (dev.westside.recipe.Recipe r : e.getValue()) {
                        boolean uses1 = false;
                        for (java.util.Set<String> cell : r.ingredients().keySet()) if (cell.contains(id)) uses1 = true;
                        if (uses1 && seenOut.add(e.getKey())) uses.add(new String[]{e.getKey(), prettyItem(e.getKey())});
                    }
                }
                uses.sort(java.util.Comparator.comparing(a -> a[1]));
                craftUses = uses;
            }
            if (!craftUses.isEmpty()) {
                ImGui.separator();
                UiTheme.textColored(UiTheme.DIM, "Craft further into");
                if (ImGui.beginChild("##craft_uses", 240f * s, Math.min(craftUses.size(), 8) * (ImGui.getFontSize() + 6f * s) + 4f * s, false)) {
                    for (String[] u : craftUses) {
                        if (ImGui.selectable(u[1] + "##use_" + u[0])) {
                            java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                            next.add(u[0]);
                            for (dev.westside.recipe.Recipe r : recipes.getOrDefault(u[0], List.of())) {
                                boolean uses1 = false;
                                for (java.util.Set<String> cell : r.ingredients().keySet()) if (cell.contains(id)) uses1 = true;
                                if (!uses1) continue;
                                next.addAll(dev.westside.plan.Chain.expand(r, next, dev.westside.plan.Chain::preferred));
                                break;
                            }
                            c.target = bareId(u[0]);
                            craftTargetBuf.set(c.target);
                            setCraftChain(c, next);
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endChild();
            }
        }

        ImGui.separator();
        if (!id.equals(target)) {
            if (crafted.contains(id) && ImGui.selectable("Fetch it, do not craft it##node_fetch")) {
                java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                List<dev.westside.plan.Chain.Edge> edges = dev.westside.plan.Chain.edges(recipes, chain, target);
                for (dev.westside.plan.Chain.Edge e : edges) {
                    if (!e.to().equals(id)) continue;
                    boolean elsewhere = false;
                    for (dev.westside.plan.Chain.Edge o : edges) if (o.from().equals(e.from()) && !o.to().equals(id)) elsewhere = true;
                    if (!elsewhere) next.remove(e.from());
                }
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, next, target));
                ImGui.closeCurrentPopup();
            }
            if (ImGui.selectable("Make this the target##node_target")) {
                c.target = bareId(id);
                craftTargetBuf.set(c.target);
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, chain, id));
                ImGui.closeCurrentPopup();
            }
            if (ImGui.selectable("Remove##node_remove")) {
                java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                next.remove(id);
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, next, target));
                ImGui.closeCurrentPopup();
            }
        }
    }

    /** {@code text} cut with ".." to fit {@code w} pixels. */
    private static String clip(String text, float w) {
        if (ImGui.calcTextSizeX(text) <= w) return text;
        String t = text;
        while (t.length() > 1 && ImGui.calcTextSizeX(t + "..") > w) t = t.substring(0, t.length() - 1);
        return t + "..";
    }

    // ------------------------------------------------------------------ Tab 2: LOCATIONS

    private void drawLocationsTab(float s) {
        switch (workingCopy.template) {
            case VILLAGER_TRADE -> {
                JobPreset.VillagerTradeConfig v = workingCopy.villager;
                MubWidgets.sectionHeader("TRADING HALL & WORKSTATIONS");
                drawAreaRow("v_hall", "Trade Hall Area", v.tradeHall, s);
                drawPosRow("v_craft", "Crafting Table", v.craftingTable, s);

                ImGui.dummy(1f, 6f * s);
                MubWidgets.sectionHeader("CHEST AREAS");
                drawAreaRow("v_src", "Source Chests (" + prettyItem(v.payItem) + ")", v.sourceChests, s);

                if ((v.payItemB != null && !v.payItemB.isBlank()) || v.secondarySourceChests.isSet()) {
                    drawAreaRow("v_src2", "Secondary Chests (" + prettyItem(v.payItemB) + ")", v.secondarySourceChests, s);
                }

                drawAreaRow("v_ret", "Return Chests (" + prettyItem(v.receiveItem) + ")", v.returnChests, s);
            }
            case AREA_MINE -> {
                JobPreset.AreaMineConfig m = workingCopy.areaMine;
                MubWidgets.sectionHeader("MINING AREA & CHESTS");
                drawAreaRow("m_area", "Work Area", m.workArea, s);
                drawPosRow("m_dump", "Dump Chest", m.dumpChest, s);
                drawPosRow("m_tool", "Tool Chest", m.toolChest, s);
                drawPosRow("m_ret", "Return Chest", m.returnChest, s);
            }
            case FILL_WATER -> {
                JobPreset.FillWaterConfig f = workingCopy.fillWater;
                MubWidgets.sectionHeader("WATER FILL AREA & CHEST");
                drawAreaRow("f_area", "Work Area", f.workArea, s);
                drawPosRow("f_mat", "Material Chest", f.materialChest, s);
            }
            case CLEAR_TREES -> {
                JobPreset.ClearTreesConfig c = workingCopy.clearTrees;
                MubWidgets.sectionHeader("TREE CLEARING AREA & CHEST");
                drawAreaRow("c_area", "Work Area", c.workArea, s);
                drawPosRow("c_wood", "Wood Chest", c.woodChest, s);
            }
            case CRAFT -> {
                JobPreset.CraftConfig c = workingCopy.craft;
                MubWidgets.sectionHeader("CRAFTING TABLE & CHESTS");
                drawPosRow("cr_table", "Crafting Table", c.craftingTable, s);
                drawAreaRow("cr_supply", "Supply Chests", c.supplyChests, s);
                drawAreaRow("cr_out", "Output Chests (" + prettyItem(c.target) + ")", c.outputChests, s);
            }
        }
    }

    private void drawAreaRow(String id, String title, JobPreset.AreaRef ref, float s) {
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##arow_" + id, 0f, 54f * s, true)) {
            UiTheme.textColored(ref.isSet() ? UiTheme.OK : UiTheme.WARN, title);
            ImGui.sameLine(170f * s);
            UiTheme.textColored(UiTheme.DIM, ref.summary());

            if (MubWidgets.termButton("Aim##aim_" + id, SemanticColor.FOCUS)) {
                PresetWorldBridge.startAimArea(title, picked -> {
                    if (picked != null && picked.isSet()) {
                        ref.setBoxes(picked.boxes, picked.label);
                        markDirty();
                    }
                });
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Use #sel##sel_" + id, SemanticColor.PLAYER)) {
                JobPreset.AreaRef sel = PresetWorldBridge.fetchCurrentSelectionArea();
                if (sel != null && sel.isSet()) {
                    ref.setBoxes(sel.boxes, sel.label);
                    markDirty();
                    MubWidgets.ToastHost.push("Captured #sel into " + title, SemanticColor.MR);
                } else {
                    MubWidgets.ToastHost.push("No active #sel selection found", SemanticColor.WARN);
                }
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Saved v##sav_" + id, SemanticColor.INK_MUTED)) {
                ImGui.openPopup("##sav_area_" + id);
            }
            if (ImGui.beginPopup("##sav_area_" + id)) {
                List<PresetWorldBridge.SavedAreaChoice> choices = PresetWorldBridge.listSavedAreas();
                if (choices.isEmpty()) {
                    UiTheme.textColored(UiTheme.DIM, "No saved areas found.");
                } else {
                    for (PresetWorldBridge.SavedAreaChoice ch : choices) {
                        if (ImGui.selectable(ch.name() + " (" + ch.summary() + ")##sa_" + ch.name())) {
                            ref.setBoxes(ch.boxes(), ch.name());
                            markDirty();
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endPopup();
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Clear##clr_" + id, SemanticColor.DANGER)) {
                ref.clear();
                markDirty();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    private void drawPosRow(String id, String title, JobPreset.PosRef ref, float s) {
        drawPosRow(id, title, ref, s, false);
    }

    private boolean drawPosRow(String id, String title, JobPreset.PosRef ref, float s, boolean removable) {
        boolean removeClicked = false;
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##prow_" + id, 0f, 54f * s, true)) {
            UiTheme.textColored(ref.set ? UiTheme.OK : UiTheme.WARN, title);
            ImGui.sameLine(170f * s);
            UiTheme.textColored(UiTheme.DIM, ref.summary());

            if (MubWidgets.termButton("Aim##aim_" + id, SemanticColor.FOCUS)) {
                PresetWorldBridge.startAimBlock(title, picked -> {
                    if (picked != null && picked.set) {
                        ref.setPos(picked.x, picked.y, picked.z, picked.label);
                        markDirty();
                    }
                });
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Looked-at##look_" + id, SemanticColor.PLAYER)) {
                JobPreset.PosRef looked = PresetWorldBridge.fetchLookedAtBlock();
                if (looked != null && looked.set) {
                    ref.setPos(looked.x, looked.y, looked.z, looked.label);
                    markDirty();
                    MubWidgets.ToastHost.push("Set " + title + " to " + ref.summary(), SemanticColor.MR);
                } else {
                    MubWidgets.ToastHost.push("Not looking at a block", SemanticColor.WARN);
                }
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Saved v##sav_" + id, SemanticColor.INK_MUTED)) {
                ImGui.openPopup("##sav_pos_" + id);
            }
            if (ImGui.beginPopup("##sav_pos_" + id)) {
                List<PresetWorldBridge.SavedSpotChoice> spots = PresetWorldBridge.listSavedSpots();
                if (spots.isEmpty()) {
                    UiTheme.textColored(UiTheme.DIM, "No saved spots found.");
                } else {
                    for (int i = 0; i < spots.size(); i++) {
                        PresetWorldBridge.SavedSpotChoice sp = spots.get(i);
                        String lbl = sp.name() + " [" + sp.kind() + "] (" + sp.x() + ", " + sp.y() + ", " + sp.z() + ")";
                        if (ImGui.selectable(lbl + "##sp_" + i)) {
                            ref.setPos(sp.x(), sp.y(), sp.z(), sp.name());
                            markDirty();
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endPopup();
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("Clear##clr_" + id, SemanticColor.INK_MUTED)) {
                ref.clear();
                markDirty();
            }
            if (removable) {
                ImGui.sameLine(0f, 4f * s);
                if (MubWidgets.termButton("X##rm_" + id, SemanticColor.DANGER)) {
                    removeClicked = true;
                }
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        return removeClicked;
    }

    // ------------------------------------------------------------------ Tab 3: SAFETY

    private void drawSafetyTab(float s) {
        JobPreset.SafetyConfig sf = workingCopy.safety;

        MubWidgets.sectionHeader("AUTO-EAT");
        if (MubWidgets.termToggle("sf_eat", "Enable Auto-Eat", sf.autoEat, SemanticColor.MR)) {
            sf.autoEat = !sf.autoEat;
            markDirty();
        }
        if (sf.autoEat) {
            ImGui.textUnformatted("Eat below food level");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_eat_below", eatBelowInt)) {
                eatBelowInt.set(Math.max(1, Math.min(19, eatBelowInt.get())));
                sf.eatBelow = eatBelowInt.get();
                markDirty();
            }
            boolean anyFood = sf.foodItem == null || sf.foodItem.isBlank() || sf.foodItem.trim().equalsIgnoreCase("food");
            if (MubWidgets.termToggle("sf_any_food", "Use any food from the food chest", anyFood, SemanticColor.MR)) {
                sf.foodItem = anyFood ? "bread" : "food";
                foodItemBuf.set(sf.foodItem);
                markDirty();
                anyFood = !anyFood;
            }
            if (anyFood) {
                UiTheme.textColored(UiTheme.DIM, "Takes whatever good food the chest has (not rotten flesh, spider eyes ...).");
            } else {
                drawItemInputRow("Food Item", "##sf_food_item", foodItemBuf, val -> sf.foodItem = val, s);
                UiTheme.textColored(UiTheme.DIM, "When it runs out, any other good food in the chest is taken.");
            }
            ImGui.textUnformatted("Take count");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_food_take", foodTakeInt)) {
                foodTakeInt.set(Math.max(1, Math.min(64, foodTakeInt.get())));
                sf.foodTakeCount = foodTakeInt.get();
                markDirty();
            }
            drawPosRow("sf_food_chest", "Food Chest", sf.foodChest, s);
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("MOB DEFENSE");
        if (MubWidgets.termToggle("sf_def", "Enable Mob Defense", sf.defendMobs, SemanticColor.WARN)) {
            sf.defendMobs = !sf.defendMobs;
            markDirty();
        }
        if (sf.defendMobs) {
            ImGui.textUnformatted("Min health");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_def_hp", defendMinHealthInt)) {
                defendMinHealthInt.set(Math.max(1, Math.min(20, defendMinHealthInt.get())));
                sf.defendMinHealth = defendMinHealthInt.get();
                markDirty();
            }
            ImGui.textUnformatted("Defense radius");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_def_rad", defendRadiusInt)) {
                defendRadiusInt.set(Math.max(1, Math.min(32, defendRadiusInt.get())));
                sf.defendRadius = defendRadiusInt.get();
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("ROADS (HARLEM)");
        ImGui.textUnformatted("Use roads");
        ImGui.sameLine(170f * s);
        ImGui.setNextItemWidth(120f * s);
        String roadsMode = sf.roads == null ? "auto" : sf.roads;
        if (ImGui.beginCombo("##sf_roads", roadsMode)) {
            for (String m : new String[]{"auto", "always", "never"}) {
                if (ImGui.selectable(m, m.equalsIgnoreCase(roadsMode))) {
                    sf.roads = m;
                    markDirty();
                }
            }
            ImGui.endCombo();
        }
        UiTheme.textColored(UiTheme.DIM, "auto: a road when it is cheaper than walking straight. The road decides about breaking and fighting on it.");
        if (!"never".equalsIgnoreCase(roadsMode)) {
            if (MubWidgets.termToggle("sf_road_a", "Autobahn", sf.roadsAutobahn, SemanticColor.FOCUS)) {
                sf.roadsAutobahn = !sf.roadsAutobahn;
                markDirty();
            }
            if (MubWidgets.termToggle("sf_road_b", "Bundesstrasse", sf.roadsBundesstrasse, SemanticColor.FOCUS)) {
                sf.roadsBundesstrasse = !sf.roadsBundesstrasse;
                markDirty();
            }
            if (MubWidgets.termToggle("sf_road_s", "Strasse", sf.roadsStrasse, SemanticColor.FOCUS)) {
                sf.roadsStrasse = !sf.roadsStrasse;
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("AUTO-SLEEP");
        if (MubWidgets.termToggle("sf_sleep", "Enable Auto-Sleep", sf.autoSleep, SemanticColor.PLAYER)) {
            sf.autoSleep = !sf.autoSleep;
            markDirty();
        }
        if (sf.autoSleep) {
            drawPosRow("sf_bed", "Bed Location", sf.bed, s);
            ImGui.textUnformatted("Bed lead (ticks)");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(90f * s);
            if (ImGui.inputInt("##sf_bed_lead", bedLeadInt)) {
                bedLeadInt.set(Math.max(0, Math.min(4000, bedLeadInt.get())));
                sf.bedLead = bedLeadInt.get();
                markDirty();
            }
            if (MubWidgets.termToggle("sf_missbed", "Logoff on missing bed", sf.logoffOnMissingBed, SemanticColor.DANGER)) {
                sf.logoffOnMissingBed = !sf.logoffOnMissingBed;
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        MubWidgets.sectionHeader("WORLD & RUN GUARDS");
        if (MubWidgets.termToggle("sf_confine", "Confine to work area", sf.confineToWorkArea, SemanticColor.FOCUS)) {
            sf.confineToWorkArea = !sf.confineToWorkArea;
            markDirty();
        }
        drawAreaRow("sf_protect", "Protect Area (no-break)", sf.protectArea, s);

        if (MubWidgets.termToggle("sf_break", "Allow break", sf.allowBreak, SemanticColor.FOCUS)) {
            sf.allowBreak = !sf.allowBreak;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termToggle("sf_place", "Allow place", sf.allowPlace, SemanticColor.FOCUS)) {
            sf.allowPlace = !sf.allowPlace;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termToggle("sf_xp", "Collect XP", sf.collectXp, SemanticColor.MR)) {
            sf.collectXp = !sf.collectXp;
            markDirty();
        }

        if (MubWidgets.termToggle("sf_logdone", "Logoff on done", sf.logoffOnDone, SemanticColor.WARN)) {
            sf.logoffOnDone = !sf.logoffOnDone;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termToggle("sf_logerr", "Logoff on error", sf.logoffOnError, SemanticColor.DANGER)) {
            sf.logoffOnError = !sf.logoffOnError;
            markDirty();
        }
    }

    // ------------------------------------------------------------------ Tab 4: SCRIPT

    private void drawScriptTab(float s) {
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);

        if (!res.errors().isEmpty()) {
            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.ERR), UiTheme.g(UiTheme.ERR), UiTheme.b(UiTheme.ERR), 0.14f);
            ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.ERR), UiTheme.g(UiTheme.ERR), UiTheme.b(UiTheme.ERR), 0.85f);
            if (ImGui.beginChild("##script_errs", 0f, (res.errors().size() * 18f + 16f) * s, true)) {
                for (String err : res.errors()) {
                    UiTheme.textColored(UiTheme.ERR, "[ERROR] " + err);
                }
            }
            ImGui.endChild();
            ImGui.popStyleColor(2);
        }
        if (!res.warnings().isEmpty()) {
            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.WARN), UiTheme.g(UiTheme.WARN), UiTheme.b(UiTheme.WARN), 0.12f);
            ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.WARN), UiTheme.g(UiTheme.WARN), UiTheme.b(UiTheme.WARN), 0.8f);
            if (ImGui.beginChild("##script_warns", 0f, (res.warnings().size() * 18f + 16f) * s, true)) {
                for (String w : res.warnings()) {
                    UiTheme.textColored(UiTheme.WARN, "[WARN] " + w);
                }
            }
            ImGui.endChild();
            ImGui.popStyleColor(2);
        }

        if (MubWidgets.termButton("Copy Script##scr_copy", SemanticColor.PLAYER)) {
            ImGui.setClipboardText(res.text());
            MubWidgets.ToastHost.push("Copied compiled script to clipboard", SemanticColor.PLAYER);
        }
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("Open in Script Editor (J)##scr_open", SemanticColor.FOCUS)) {
            openCompiledInEditor();
        }
        ImGui.sameLine(0f, 10f * s);
        UiTheme.textColored(UiTheme.DIM, res.lines().size() + " lines");

        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##script_preview", 0f, 0f, true)) {
            MubTheme.push(MubTheme.mono());
            List<String> lines = res.lines();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                UiTheme.textColored(UiTheme.GUTTER, String.format("%3d  ", i + 1));
                ImGui.sameLine(0f, 0f);
                String trimmed = line.trim();
                int col = trimmed.startsWith("//") ? UiTheme.GUTTER
                        : trimmed.startsWith("#") ? UiTheme.PLAYER
                        : trimmed.startsWith("on ") ? UiTheme.BOT
                        : trimmed.startsWith("let ") ? UiTheme.META
                        : UiTheme.FG;
                UiTheme.textColored(col, line);
            }
            ImGui.popFont();
        }
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    // ------------------------------------------------------------------ Helpers

    private void drawItemInputRow(String label, String id, ImString buf, java.util.function.Consumer<String> setter, float s) {
        ImGui.textUnformatted(label);
        ImGui.sameLine(130f * s);
        float iconSz = 18f * s;
        float ix = ImGui.getCursorScreenPosX();
        float iy = ImGui.getCursorScreenPosY() + 2f * s;
        drawItemIconOrBox(ImGui.getWindowDrawList(), buf.get().trim(), ix, iy, iconSz);
        ImGui.dummy(iconSz, iconSz);
        ImGui.sameLine(0f, 6f * s);
        ImGui.setNextItemWidth(220f * s);
        if (ImGui.inputText(id, buf)) {
            setter.accept(buf.get().trim());
            markDirty();
        }
    }

    private static void drawItemIconOrBox(ImDrawList dl, String itemId, float x, float y, float sz) {
        if (itemId == null || itemId.isBlank() || !ItemIcons.draw(dl, itemId, x, y, x + sz, y + sz)) {
            dl.addRectFilled(x, y, x + sz, y + sz, UiTheme.u32(UiTheme.SLOT));
            dl.addRect(x, y, x + sz, y + sz, UiTheme.u32(UiTheme.LINE));
        }
    }

    private void createAndSelectPreset(JobPreset.Template template) {
        String baseName = templateDisplayName(template);
        JobPreset created = JobPreset.newDefault(template, baseName);
        JobPreset saved = JobPresetStore.saveLocal(created);
        selectPreset(saved != null ? saved : created);
        activeTab = DetailTab.JOB;
        MubWidgets.ToastHost.push("Created " + baseName + " preset", SemanticColor.MR);
    }

    private void saveWorkingCopy() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPreset saved;
        if (saveTargetFolderId == null || saveTargetFolderId.isEmpty() || !JobPresetStore.isServerConnected()) {
            saved = JobPresetStore.saveLocal(workingCopy);
            MubWidgets.ToastHost.push("Saved preset locally", SemanticColor.MR);
        } else {
            saved = JobPresetStore.saveToServer(workingCopy, saveTargetFolderId);
            MubWidgets.ToastHost.push("Saved preset to server", SemanticColor.PLAYER);
        }
        if (saved != null) {
            selectPreset(saved);
        } else {
            dirty = false;
        }
    }

    private void pushToServerFolder(String folderId) {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPreset pushed = JobPresetStore.publishLocalToServer(workingCopy, folderId);
        if (pushed != null) {
            selectPreset(pushed);
            MubWidgets.ToastHost.push("Published preset to server", SemanticColor.PLAYER);
        } else {
            MubWidgets.ToastHost.push("Failed to publish preset to server", SemanticColor.DANGER);
        }
    }

    private void runWorkingCopy() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);
        if (!res.ok()) {
            activeTab = DetailTab.SCRIPT;
            MubWidgets.ToastHost.push("Fix " + res.errors().size() + " preset error(s) before running", SemanticColor.DANGER);
            return;
        }
        String err = QueueMod.runner.start(res.lines(), "preset:" + workingCopy.id);
        if (err != null) {
            MubWidgets.ToastHost.push(err, SemanticColor.DANGER);
        } else {
            MubWidgets.ToastHost.push("Running preset: " + workingCopy.name, SemanticColor.MR);
        }
    }

    private void openCompiledInEditor() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);
        String tabName = JobPresetStore.sanitizeId(workingCopy.id != null ? workingCopy.id : workingCopy.name);
        DockedPanels.addScriptTab(tabName, res.text());
        setOpen(false);
        ImGuiManager.openShell(Shell.Mode.EDIT);
        Shell.drawer = Shell.Drawer.NONE;
    }

    private void ensureSelection() {
        if (workingCopy != null) return;
        List<JobPreset> all = filteredPresets();
        if (all.isEmpty()) all = JobPresetStore.listAll();
        if (!all.isEmpty()) {
            selectPreset(all.get(0));
        }
    }

    private void reselectAfterReload() {
        List<JobPreset> all = JobPresetStore.listAll();
        if (selectedId != null) {
            for (JobPreset p : all) {
                if (selectedId.equals(p.id) && (selectedDriveId == null || selectedDriveId.equals(p.driveId))) {
                    selectPreset(p);
                    return;
                }
            }
        }
        workingCopy = null;
        ensureSelection();
    }

    private void selectPreset(JobPreset preset) {
        if (preset == null) {
            workingCopy = null;
            selectedId = null;
            selectedDriveId = null;
            return;
        }
        preset.ensureInitialized();
        workingCopy = preset.deepCopy(preset.id, preset.name);
        workingCopy.driveId = preset.driveId;
        workingCopy.serverFolderId = preset.serverFolderId;
        workingCopy.relativePath = preset.relativePath;
        workingCopy.sourceFile = preset.sourceFile;
        workingCopy.cloudOnly = preset.cloudOnly;
        workingCopy.cloudEntry = preset.cloudEntry;

        selectedId = preset.id;
        selectedDriveId = preset.driveId;
        saveTargetFolderId = (preset.isServerDrive() && preset.serverFolderId != null) ? preset.serverFolderId : "";
        dirty = false;
        preflightDirty = true;
        syncWorkingCopyToBuffers();
    }

    private void syncWorkingCopyToBuffers() {
        if (workingCopy == null) return;
        workingCopy.ensureInitialized();
        nameBuf.set(nonNull(workingCopy.name));
        descBuf.set(nonNull(workingCopy.description));

        payItemBuf.set(nonNull(workingCopy.villager.payItem));
        payItemBBuf.set(nonNull(workingCopy.villager.payItemB));
        receiveItemBuf.set(nonNull(workingCopy.villager.receiveItem));
        enchantBuf.set(nonNull(workingCopy.villager.requiredEnchant));
        lowPayInt.set(workingCopy.villager.lowPayThreshold);
        minPayInt.set(workingCopy.villager.minPayPerTrade);
        stopAfterReceivedInt.set(Math.max(0, workingCopy.villager.stopAfterReceived));

        layersPerPassInt.set(workingCopy.areaMine.layersPerPass);
        insetHorizInt.set(workingCopy.areaMine.insetHorizontal);

        fillBlockBuf.set(nonNull(workingCopy.fillWater.fillBlock));
        expandHorizInt.set(workingCopy.fillWater.expandHorizontal);

        scaffoldBlockBuf.set(nonNull(workingCopy.clearTrees.scaffoldBlock));

        craftTargetBuf.set(nonNull(workingCopy.craft.target));
        craftGoalInt.set(workingCopy.craft.goalCount);
        craftBatchInt.set(workingCopy.craft.batchCap);
        craftWaitInt.set(workingCopy.craft.waitMinutes);
        craftNodeMenu = null;

        eatBelowInt.set(workingCopy.safety.eatBelow);
        foodItemBuf.set(nonNull(workingCopy.safety.foodItem));
        foodTakeInt.set(workingCopy.safety.foodTakeCount);
        defendMinHealthInt.set(workingCopy.safety.defendMinHealth);
        defendRadiusInt.set(workingCopy.safety.defendRadius);
        bedLeadInt.set(workingCopy.safety.bedLead);
    }

    private void syncBuffersToWorkingCopy() {
        if (workingCopy == null) return;
        workingCopy.ensureInitialized();
        workingCopy.name = nameBuf.get().trim();
        workingCopy.description = descBuf.get();

        workingCopy.villager.payItem = payItemBuf.get().trim();
        workingCopy.villager.payItemB = payItemBBuf.get().trim();
        workingCopy.villager.receiveItem = receiveItemBuf.get().trim();
        workingCopy.villager.requiredEnchant = enchantBuf.get().trim();
        workingCopy.villager.lowPayThreshold = lowPayInt.get();
        workingCopy.villager.minPayPerTrade = minPayInt.get();
        workingCopy.villager.stopAfterReceived = Math.max(0, stopAfterReceivedInt.get());

        workingCopy.areaMine.layersPerPass = layersPerPassInt.get();
        workingCopy.areaMine.insetHorizontal = insetHorizInt.get();

        workingCopy.fillWater.fillBlock = fillBlockBuf.get().trim();
        workingCopy.fillWater.expandHorizontal = expandHorizInt.get();

        workingCopy.clearTrees.scaffoldBlock = scaffoldBlockBuf.get().trim();

        workingCopy.craft.goalCount = Math.max(1, craftGoalInt.get());
        workingCopy.craft.batchCap = Math.max(0, craftBatchInt.get());
        workingCopy.craft.waitMinutes = Math.max(1, craftWaitInt.get());

        workingCopy.safety.eatBelow = eatBelowInt.get();
        workingCopy.safety.foodItem = foodItemBuf.get().trim();
        workingCopy.safety.foodTakeCount = foodTakeInt.get();
        workingCopy.safety.defendMinHealth = defendMinHealthInt.get();
        workingCopy.safety.defendRadius = defendRadiusInt.get();
        workingCopy.safety.bedLead = bedLeadInt.get();
    }

    private void markDirty() {
        dirty = true;
        preflightDirty = true;
    }

    private List<JobPreset> filteredPresets() {
        List<JobPreset> source = switch (driveFilter) {
            case ALL -> JobPresetStore.listAll();
            case LOCAL -> JobPresetStore.listLocal();
            case SERVER -> JobPresetStore.listServer();
        };
        String q = searchBuf.get().trim().toLowerCase(Locale.ROOT);
        List<JobPreset> out = new ArrayList<>();
        for (JobPreset p : source) {
            if (p == null) continue;
            if (templateFilter != null && p.template != templateFilter) continue;
            if (!q.isEmpty()) {
                String hay = (nonNull(p.name) + " " + nonNull(p.id) + " " + nonNull(p.description)
                        + " " + presetSubtitle(p)).toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) continue;
            }
            out.add(p);
        }
        return out;
    }

    private String saveTargetLabel(List<JobPresetStore.ServerFolderInfo> folders) {
        if (saveTargetFolderId == null || saveTargetFolderId.isEmpty() || !JobPresetStore.isServerConnected()) {
            return "Local";
        }
        for (JobPresetStore.ServerFolderInfo f : folders) {
            if (f.id().equals(saveTargetFolderId)) return "Server: " + f.name();
        }
        return "Local";
    }

    private static boolean isSamePreset(JobPreset a, JobPreset b) {
        if (a == null || b == null) return false;
        if (a.id == null || !a.id.equals(b.id)) return false;
        if (a.driveId == null && b.driveId == null) return true;
        return a.driveId != null && a.driveId.equals(b.driveId);
    }

    private static String presetSubtitle(JobPreset p) {
        if (p == null || p.template == null) return "";
        if (p.template == JobPreset.Template.VILLAGER_TRADE && p.villager != null) {
            return prettyItem(p.villager.payItem) + " -> " + prettyItem(p.villager.receiveItem);
        }
        if (p.template == JobPreset.Template.CRAFT && p.craft != null) {
            return prettyItem(p.craft.target) + " x" + p.craft.goalCount;
        }
        return templateDisplayName(p.template);
    }

    private static String templateDisplayName(JobPreset.Template t) {
        if (t == null) return "Preset";
        return switch (t) {
            case VILLAGER_TRADE -> "Villager Trading";
            case AREA_MINE -> "Area Mining";
            case FILL_WATER -> "Fill Water";
            case CLEAR_TREES -> "Clear Trees";
            case CRAFT -> "Crafting";
        };
    }

    private static String templateShortTag(JobPreset.Template t) {
        if (t == null) return "JOB";
        return switch (t) {
            case VILLAGER_TRADE -> "TRADE";
            case AREA_MINE -> "MINE";
            case FILL_WATER -> "FILL";
            case CLEAR_TREES -> "TREES";
            case CRAFT -> "CRAFT";
        };
    }

    private static SemanticColor templateTone(JobPreset.Template t) {
        if (t == null) return SemanticColor.FOCUS;
        return switch (t) {
            case VILLAGER_TRADE -> SemanticColor.MR;
            case AREA_MINE -> SemanticColor.CF;
            case FILL_WATER -> SemanticColor.PLAYER;
            case CLEAR_TREES -> SemanticColor.META;
            case CRAFT -> SemanticColor.FOCUS;
        };
    }

    private static String prettyItem(String id) {
        if (id == null || id.isBlank()) return "?";
        String clean = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        return clean.replace('_', ' ');
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}

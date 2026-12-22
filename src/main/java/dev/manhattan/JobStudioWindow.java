package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.host.InputMap;
import dev.liskov.ui.host.LiskovUiHost;
import dev.liskov.ui.host.UiLayer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.project.CampProfile;
import dev.manhattan.project.CampProfileStore;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectStore;
import dev.manhattan.project.ProjectTask;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.ImVec2;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiDragDropFlags;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Standalone floating/resizable Fleet Job Studio ({@link UiLayer}, {@code id="manhattan.job_studio"}, {@code order=34}).
 *
 * <p>Provides a studio-style authoring workflow (matching {@link JobPresetsWindow}) for native Fleet-submittable
 * {@link Project}s, with lazy Vitruvius scene graph browsing, cross-window {@code "LA_NODES"} drag-and-drop,
 * smart Heavymatic/Schematic pipeline auto-mapping, out-of-sync refresh, reusable {@link CampProfile}s,
 * in-world aiming via {@link PresetWorldBridge}, and one-click Fleet Queue submission.
 */
public final class JobStudioWindow implements UiLayer {
    private static final JobStudioWindow INSTANCE = new JobStudioWindow();
    private static final String DRAG_TASK_INDEX = "MANHATTAN_STUDIO_TASK_IDX";

    private enum DetailTab { TASKS, BASE, SAFETY, FLEET }
    private enum VitruviusFilter { ALL, SCHEM, HEAVY, ASM }

    private static boolean registered = false;
    private boolean open = false;
    private boolean show3dPreview = true;
    private boolean showVitruviusDrawer = false;

    private DetailTab activeTab = DetailTab.TASKS;
    private VitruviusFilter vitruviusFilter = VitruviusFilter.ALL;

    private String loadedWorld = "";
    private List<String> projectIds = new ArrayList<>();
    private String selectedProjectId = null;
    private Project workingCopy = null;
    private boolean dirty = false;
    private int selectedTaskIdx = -1;

    private CampProfileStore campStore = null;
    private String selectedCampId = null;

    // Cached lightweight Vitruvius scene tree & sync status
    private List<VitruviusBridge.NodeSummary> vitruviusNodes = List.of();
    private final Set<UUID> vitruviusChecked = new LinkedHashSet<>();
    private Map<String, VitruviusJobImporter.SyncStatus> syncStatusByTask = Map.of();
    private long lastVitruviusRefreshMs = 0L;

    // Cached Fleet preflight
    private List<FleetProtocol.ChunkSpec> cachedChunks = List.of();
    private List<String> cachedChunkDiags = List.of();
    private boolean preflightDirty = true;

    // Input buffers
    private final ImString projectSearchBuf = new ImString(128);
    private final ImString vitruviusSearchBuf = new ImString(128);
    private final ImString projectNameBuf = new ImString(128);
    private final ImString campNameBuf = new ImString(96);
    private final ImString taskLabelBuf = new ImString(128);
    private final ImString taskAreaBuf = new ImString(128);
    private final ImString taskBlockBuf = new ImString(128);
    private final ImString taskPlacementBuf = new ImString(128);
    private final ImString taskMineBlocksBuf = new ImString(256);
    private final ImString taskScriptBuf = new ImString(512);
    private final ImInt taskLayersInt = new ImInt(3);
    private final ImInt taskExpandInt = new ImInt(0);
    private final ImInt taskTreeDiamInt = new ImInt(9);
    private final ImInt chunkSizeInt = new ImInt(0);
    private final ImInt chunkSizeYInt = new ImInt(0);
    private final ImInt eatBelowInt = new ImInt(18);
    private final ImInt bedLeadInt = new ImInt(5);
    private final ImInt maxDeathsInt = new ImInt(3);
    private final ImInt treeDiamDefaultInt = new ImInt(9);

    private String notice = "";
    private boolean noticeError = false;

    private JobStudioWindow() {}

    public static JobStudioWindow get() {
        return INSTANCE;
    }

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        LiskovUiHost.register(INSTANCE);
    }

    public static boolean isOpen() {
        return INSTANCE.open;
    }

    public static void toggle() {
        INSTANCE.setOpen(!INSTANCE.open);
    }

    public static void openProject(String projectId) {
        INSTANCE.setOpen(true);
        if (projectId != null && !projectId.isBlank()) {
            INSTANCE.selectProject(projectId);
        }
    }

    public static void openNewJob() {
        INSTANCE.setOpen(true);
        INSTANCE.createTemplateProject("New Fleet Job", null, false);
    }

    public static Project selectedProject() {
        return INSTANCE.workingCopy;
    }

    public static boolean showPreview() {
        return INSTANCE.open && INSTANCE.show3dPreview;
    }

    public void setOpen(boolean value) {
        if (this.open == value) return;
        this.open = value;
        if (value) {
            reloadWorldData();
            ensureSelection();
            refreshVitruviusData(true);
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

    @Override public String id() { return "manhattan.job_studio"; }
    @Override public int order() { return 34; }
    @Override public boolean visible() { return open; }
    @Override public boolean blocksMouseGrab() { return open; }
    @Override public float[] dockedGameViewport() { return null; }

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
        if (key == 290 || key == 291 || key == 292 || key == 300) return false; // F1/F2/F3/F11
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) {
            return LiskovUiHost.imguiWantsTextInput();
        }
        return true;
    }

    @Override
    public void onKey(int key, int scancode, int action, int mods) {
        if (!open || action != InputMap.GLFW_PRESS) return;
        if (!LiskovUiHost.imguiWantsTextInput() && key == 256 /* Esc */) {
            setOpen(false);
        }
    }

    @Override
    public void draw() {
        if (!open) return;
        UiTheme.syncFromMubTheme();
        String world = GameProjectRuntime.world();
        if (!world.equals(loadedWorld)) {
            reloadWorldData();
            ensureSelection();
        }

        long now = System.currentTimeMillis();
        if (now - lastVitruviusRefreshMs > 2500L) {
            refreshVitruviusData(false);
        }

        float s = Math.max(0.75f, LiskovUiHost.scale());
        var vp = ImGui.getMainViewport();
        float vpW = Math.max(840f, vp.getSizeX());
        float vpH = Math.max(540f, vp.getSizeY());
        float initW = Math.min(1220f * s, vpW - 44f * s);
        float initH = Math.min(760f * s, vpH - 44f * s);

        ImGui.setNextWindowPos(vp.getPosX() + (vpW - initW) * 0.5f, vp.getPosY() + (vpH - initH) * 0.5f, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSize(initW, initH, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSizeConstraints(780f * s, 460f * s, vpW, vpH);

        ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 1f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 10f * s, 8f * s);
        ImGui.pushStyleColor(ImGuiCol.WindowBg, UiTheme.r(UiTheme.PANEL), UiTheme.g(UiTheme.PANEL), UiTheme.b(UiTheme.PANEL), 0.98f);
        ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.BORDER_HI), UiTheme.g(UiTheme.BORDER_HI), UiTheme.b(UiTheme.BORDER_HI), 1f);

        int flags = ImGuiWindowFlags.NoTitleBar | ImGuiWindowFlags.NoCollapse;
        if (ImGui.begin("##ManhattanJobStudio", flags)) {
            ensureSelection();
            drawTopBar(s);
            ImGui.separator();

            float footerH = ImGui.getFrameHeightWithSpacing() + 2f * s;
            float availW = ImGui.getContentRegionAvailX();
            float availH = Math.max(120f * s, ImGui.getContentRegionAvailY() - footerH);
            float railW = Math.min(235f * s, Math.max(185f * s, availW * 0.20f));
            float vitW = showVitruviusDrawer ? Math.min(295f * s, Math.max(220f * s, availW * 0.25f)) : 0f;

            child("##studio_rail", railW, availH, UiTheme.BG, () -> drawLeftRail(s));
            ImGui.sameLine(0f, 6f * s);

            if (showVitruviusDrawer) {
                child("##studio_vitruvius", vitW, availH, UiTheme.BG, () -> drawVitruviusPane(s));
                ImGui.sameLine(0f, 6f * s);
            }

            child("##studio_detail", 0f, availH, UiTheme.PANEL2, () -> drawDetailWorkspace(s));
            drawFooter(s);
        }
        ImGui.end();

        ImGui.popStyleColor(2);
        ImGui.popStyleVar(3);
    }

    private static void child(String id, float w, float h, int bg, Runnable body) {
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(bg), UiTheme.g(bg), UiTheme.b(bg), 1f);
        if (ImGui.beginChild(id, w, h, true)) body.run();
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    // ------------------------------------------------------------------ Top Bar & Footer

    private void drawTopBar(float s) {
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "MANHATTAN");
        ImGui.sameLine(0f, 4f * s);
        UiTheme.textColored(UiTheme.DIM, "// JOB STUDIO");
        ImGui.popFont();

        ImGui.sameLine(0f, 10f * s);
        UiTheme.textColored(UiTheme.GUTTER, loadedWorld);

        ImGui.sameLine(0f, 12f * s);
        boolean vitReady = VitruviusBridge.isAvailable();
        if (MubWidgets.termToggle("studio_vit_toggle", "VITRUVIUS SCENE", showVitruviusDrawer,
                vitReady ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            showVitruviusDrawer = !showVitruviusDrawer;
            if (showVitruviusDrawer) refreshVitruviusData(true);
        }
        if (ImGui.isItemHovered()) {
            ImGui.setTooltip(VitruviusBridge.statusText()
                    + "\nToggle to browse/drag Vitruvius Schematics & Heavymatics even outside F6.");
        }

        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termToggle("studio_3d_toggle", "3D PREVIEW", show3dPreview, SemanticColor.FOCUS)) {
            show3dPreview = !show3dPreview;
        }

        // Right-aligned actions: SAVE, QUEUE ON FLEET, CLOSE
        float closeW = 60f * s;
        float queueW = 136f * s;
        float saveW = 70f * s;
        float rightTotal = saveW + queueW + closeW + 16f * s;
        float cursorX = ImGui.getContentRegionMaxX() - rightTotal;
        if (cursorX > ImGui.getCursorPosX() + 8f * s) {
            ImGui.sameLine(cursorX);
        } else {
            ImGui.sameLine();
        }

        if (MubWidgets.termButton((dirty ? "SAVE*##st_save" : "SAVE##st_save"),
                dirty ? SemanticColor.WARN : SemanticColor.INK_MUTED, saveW, 0f)) {
            saveWorkingCopy();
        }
        ImGui.sameLine(0f, 5f * s);
        boolean canFleet = FleetClient.instance().isConnected() && FleetClient.instance().isEditorAllowed();
        if (MubWidgets.termButton("QUEUE ON FLEET##st_queue",
                canFleet ? SemanticColor.CTA : SemanticColor.INK_MUTED, queueW, 0f)) {
            queueWorkingCopyOnFleet();
        }
        if (ImGui.isItemHovered()) {
            ImGui.setTooltip(canFleet
                    ? "Saves the project, lazily packs referenced .litematic files, and queues it on the Fleet."
                    : "Connect to a Fleet Server in Editor mode to queue jobs.");
        }
        ImGui.sameLine(0f, 5f * s);
        if (MubWidgets.termButton("CLOSE##st_close", SemanticColor.INK_MUTED, closeW, 0f)) {
            setOpen(false);
        }
    }

    private void drawFooter(float s) {
        if (!notice.isBlank()) {
            UiTheme.textColored(noticeError ? UiTheme.ERR : UiTheme.ACCENT, notice);
            ImGui.sameLine(0f, 16f * s);
        }
        FleetClient fc = FleetClient.instance();
        String fleet = fc.isConnected() && fc.isEditorAllowed()
                ? "Fleet: " + ProjectPanel.fleetSubmitSummary()
                : fc.isConnected() ? "Fleet: read-only (Editor mode needed)" : "Fleet: offline (local drafts still save)";
        UiTheme.textColored(UiTheme.DIM, Widgets.fit(fleet, ImGui.getContentRegionAvailX()));
    }

    // ------------------------------------------------------------------ Left Rail (Projects & Templates)

    private void drawLeftRail(float s) {
        ImGui.setNextItemWidth(-1f);
        ImGui.inputTextWithHint("##studio_proj_search", "Search jobs...", projectSearchBuf);

        if (MubWidgets.termButton("+ NEW JOB##st_new_menu", SemanticColor.CTA, -1f, 0f)) {
            ImGui.openPopup("##studio_new_popup");
        }
        if (ImGui.beginPopup("##studio_new_popup")) {
            UiTheme.textColored(UiTheme.DIM, "Create Fleet Project from Template");
            ImGui.separator();
            if (ImGui.menuItem("Vitruvius Import Job (Schematics + Heavymatics)")) {
                createTemplateProject("Vitruvius Job", null, true);
            }
            if (ImGui.menuItem("Blank Fleet Job")) {
                createTemplateProject("New Fleet Job", null, false);
            }
            ImGui.separator();
            if (ImGui.menuItem("Area Excavation (CLEAR_AREA)")) {
                createTemplateProject("Area Excavation", ProjectTask.Kind.CLEAR_AREA, false);
            }
            if (ImGui.menuItem("Schematic Build (SCHEM_BUILD)")) {
                createTemplateProject("Schematic Build", ProjectTask.Kind.SCHEM_BUILD, false);
            }
            if (ImGui.menuItem("Water Fill (FILL_WATER)")) {
                createTemplateProject("Water Fill", ProjectTask.Kind.FILL_WATER, false);
            }
            if (ImGui.menuItem("Clear Trees (CLEAR_TREES)")) {
                createTemplateProject("Clear Trees", ProjectTask.Kind.CLEAR_TREES, false);
            }
            ImGui.endPopup();
        }

        ImGui.separator();
        String q = projectSearchBuf.get().trim().toLowerCase(Locale.ROOT);
        GameProjectRuntime rt = GameProjectRuntime.instance();
        for (String id : projectIds) {
            Project p = rt.loadProjectCached(id);
            String label = (p != null && p.name != null && !p.name.isBlank()) ? p.name : id;
            if (!q.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(q) && !id.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            boolean sel = id.equals(selectedProjectId);
            int taskCount = (p != null && p.tasks != null) ? p.tasks.size() : 0;
            String row = label + "  [" + taskCount + "]##st_proj_" + id;
            if (ImGui.selectable(row, sel)) {
                selectProject(id);
            }
        }
    }

    // ------------------------------------------------------------------ Collapsible Vitruvius Scene Pane

    private void drawVitruviusPane(float s) {
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "VITRUVIUS SCENE");
        ImGui.popFont();
        ImGui.sameLine(Math.max(ImGui.getCursorPosX() + 6f * s, ImGui.getContentRegionMaxX() - 62f * s));
        if (MubWidgets.termButton("SYNC##vit_sync", SemanticColor.INK_MUTED, 58f * s, 0f)) {
            refreshVitruviusData(true);
        }

        if (!VitruviusBridge.isAvailable()) {
            ImGui.spacing();
            ImGui.textWrapped(VitruviusBridge.statusText());
            return;
        }

        ImGui.setNextItemWidth(-1f);
        ImGui.inputTextWithHint("##vit_search", "Filter scene nodes...", vitruviusSearchBuf);

        drawVitFilterChip("ALL", VitruviusFilter.ALL, s);
        ImGui.sameLine(0f, 3f * s);
        drawVitFilterChip("SCHEM", VitruviusFilter.SCHEM, s);
        ImGui.sameLine(0f, 3f * s);
        drawVitFilterChip("HEAVY", VitruviusFilter.HEAVY, s);
        ImGui.sameLine(0f, 3f * s);
        drawVitFilterChip("ASM", VitruviusFilter.ASM, s);
        ImGui.separator();

        // Compute depth per node for clean indentation
        Map<UUID, Integer> depthMap = new HashMap<>();
        for (VitruviusBridge.NodeSummary n : vitruviusNodes) {
            int d = (n.parentId() == null) ? 0 : depthMap.getOrDefault(n.parentId(), 0) + 1;
            depthMap.put(n.id(), d);
        }

        String q = vitruviusSearchBuf.get().trim().toLowerCase(Locale.ROOT);
        float bottomButtonsH = 54f * s;
        if (ImGui.beginChild("##vit_tree_scroll", 0f, Math.max(80f * s, ImGui.getContentRegionAvailY() - bottomButtonsH), false)) {
            for (VitruviusBridge.NodeSummary n : vitruviusNodes) {
                if (!matchesVitFilter(n, q)) continue;
                int depth = depthMap.getOrDefault(n.id(), 0);
                boolean checked = vitruviusChecked.contains(n.id());

                ImGui.pushID(n.id().toString());
                if (depth > 0) ImGui.indent(depth * 10f * s);

                String tag = tagForVitNode(n);
                String arr = n.hasArray() ? " [ARR]" : "";
                String label = tag + " " + n.name() + arr;
                if (n.hidden()) {
                    ImGui.pushStyleColor(ImGuiCol.Text, UiTheme.u32(UiTheme.DIM));
                }
                if (ImGui.selectable(label + "##vit_row", checked)) {
                    if (ImGui.getIO().getKeyCtrl()) {
                        if (checked) vitruviusChecked.remove(n.id());
                        else vitruviusChecked.add(n.id());
                    } else {
                        vitruviusChecked.clear();
                        vitruviusChecked.add(n.id());
                    }
                }
                if (n.hidden()) {
                    ImGui.popStyleColor();
                }

                // Emit the exact same "LA_NODES" drag-and-drop payload as Vitruvius's 01 SCENE window!
                if (ImGui.beginDragDropSource(ImGuiDragDropFlags.SourceNoHoldToOpenOthers)) {
                    List<UUID> payload = vitruviusChecked.contains(n.id())
                            ? new ArrayList<>(vitruviusChecked)
                            : List.of(n.id());
                    ImGui.setDragDropPayload(VitruviusBridge.DRAG_PAYLOAD_TYPE, payload);
                    ImGui.text(payload.size() == 1 ? "Import " + n.name() : "Import " + payload.size() + " Vitruvius nodes");
                    ImGui.endDragDropSource();
                }
                if (ImGui.isItemHovered()) {
                    ImGui.setTooltip("Drag onto the Tasks drop zone, or select and click Import Selected.\nNo .litematic files are loaded until Queue on Fleet.");
                }

                if (depth > 0) ImGui.unindent(depth * 10f * s);
                ImGui.popID();
            }
        }
        ImGui.endChild();

        ImGui.separator();
        boolean hasChecked = !vitruviusChecked.isEmpty();
        if (MubWidgets.termButton("IMPORT SELECTED (" + vitruviusChecked.size() + ")##vit_imp_sel",
                hasChecked ? SemanticColor.CTA : SemanticColor.INK_MUTED, -1f, 0f) && hasChecked) {
            importFromVitruviusNodes(new ArrayList<>(vitruviusChecked));
        }
        List<UUID> f6Sel = VitruviusBridge.selectedNodeIds();
        if (MubWidgets.termButton("IMPORT F6 SELECTION (" + f6Sel.size() + ")##vit_imp_f6",
                !f6Sel.isEmpty() ? SemanticColor.FOCUS : SemanticColor.INK_MUTED, -1f, 0f) && !f6Sel.isEmpty()) {
            importFromVitruviusNodes(f6Sel);
        }
    }

    private void drawVitFilterChip(String label, VitruviusFilter f, float s) {
        if (MubWidgets.termButton(label + "##vf_" + f.name(),
                vitruviusFilter == f ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            vitruviusFilter = f;
        }
    }

    private boolean matchesVitFilter(VitruviusBridge.NodeSummary n, String q) {
        if (!q.isEmpty() && !n.name().toLowerCase(Locale.ROOT).contains(q)) return false;
        return switch (vitruviusFilter) {
            case ALL -> true;
            case SCHEM -> n.isSchematic();
            case HEAVY -> n.isHeavymatic();
            case ASM -> "ASSEMBLY".equals(n.kind()) || "FOLDER".equals(n.kind());
        };
    }

    private static String tagForVitNode(VitruviusBridge.NodeSummary n) {
        if (n.isHeavymatic()) return "[HEAVY]";
        return switch (n.kind()) {
            case "PROJECT" -> "[PROJ]";
            case "LOOSE" -> "[LOOSE]";
            case "FOLDER" -> "[DIR]";
            case "ASSEMBLY" -> "[ASM]";
            case "OBJECT" -> "[SCHEM]";
            case "INSTANCE" -> "[INST]";
            default -> "[NODE]";
        };
    }

    // ------------------------------------------------------------------ Detail Workspace

    private void drawDetailWorkspace(float s) {
        if (workingCopy == null) {
            UiTheme.textColored(UiTheme.DIM, "Select a project on the left or click + NEW JOB.");
            return;
        }
        workingCopy.ensureInitialized();

        // Project name header
        ImGui.setNextItemWidth(260f * s);
        if (ImGui.inputTextWithHint("##st_proj_name", "Project name...", projectNameBuf)) {
            workingCopy.name = projectNameBuf.get().trim();
            markDirty();
        }
        ImGui.sameLine(0f, 10f * s);
        UiTheme.textColored(UiTheme.GUTTER, "id: " + workingCopy.id);

        ImGui.spacing();
        drawTabButton("1. TASKS (" + workingCopy.tasks.size() + ")", DetailTab.TASKS, s);
        ImGui.sameLine(0f, 4f * s);
        drawTabButton("2. BASE / CAMP", DetailTab.BASE, s);
        ImGui.sameLine(0f, 4f * s);
        drawTabButton("3. SAFETY", DetailTab.SAFETY, s);
        ImGui.sameLine(0f, 4f * s);
        drawTabButton("4. FLEET & PREFLIGHT", DetailTab.FLEET, s);
        ImGui.separator();

        switch (activeTab) {
            case TASKS -> drawTasksTab(s);
            case BASE -> drawBaseTab(s);
            case SAFETY -> drawSafetyTab(s);
            case FLEET -> drawFleetTab(s);
        }
    }

    private void drawTabButton(String label, DetailTab tab, float s) {
        if (MubWidgets.termButton(label + "##st_tab_" + tab.name(),
                activeTab == tab ? SemanticColor.FOCUS : SemanticColor.INK_MUTED)) {
            activeTab = tab;
            if (tab == DetailTab.FLEET) preflightDirty = true;
        }
    }

    // ------------------------------------------------------------------ Tab 1: TASKS & Vitruvius Drop Zone

    private void drawTasksTab(float s) {
        // Prominent Vitruvius Drop Zone (works from F6 01 SCENE window OR embedded Vitruvius pane!)
        drawVitruviusDropZone(s);
        ImGui.spacing();

        float availW = ImGui.getContentRegionAvailX();
        float availH = ImGui.getContentRegionAvailY();
        float listW = Math.min(340f * s, Math.max(240f * s, availW * 0.44f));

        child("##studio_task_list", listW, availH, UiTheme.BG, () -> drawTaskList(s));
        ImGui.sameLine(0f, 8f * s);
        child("##studio_task_editor", 0f, availH, UiTheme.BG, () -> drawTaskEditor(s));
    }

    private void drawVitruviusDropZone(float s) {
        float w = ImGui.getContentRegionAvailX();
        float h = 46f * s;
        ImVec2 p = ImGui.getCursorScreenPos();
        ImDrawList dl = ImGui.getWindowDrawList();

        ImGui.invisibleButton("##vit_drop_zone", w, h);
        boolean hovered = ImGui.isItemHovered();

        boolean dropAccepted = false;
        boolean draggingValid = false;
        if (ImGui.beginDragDropTarget()) {
            Object peek = ImGui.acceptDragDropPayload(VitruviusBridge.DRAG_PAYLOAD_TYPE,
                    ImGuiDragDropFlags.AcceptBeforeDelivery | ImGuiDragDropFlags.AcceptNoDrawDefaultRect);
            if (peek != null) draggingValid = true;
            Object delivered = ImGui.acceptDragDropPayload(VitruviusBridge.DRAG_PAYLOAD_TYPE);
            if (delivered != null) {
                List<UUID> ids = VitruviusBridge.extractDraggedNodeIds(delivered);
                if (!ids.isEmpty()) {
                    importFromVitruviusNodes(ids);
                    dropAccepted = true;
                }
            }
            ImGui.endDragDropTarget();
        }

        int borderCol = draggingValid ? UiTheme.u32(UiTheme.ACCENT) : UiTheme.u32(hovered ? UiTheme.BORDER_HI : UiTheme.GUTTER);
        int bgCol = draggingValid ? UiTheme.u32(UiTheme.ACCENT, 0.14f) : UiTheme.u32(UiTheme.BG, 0.85f);
        dl.addRectFilled(p.x, p.y, p.x + w, p.y + h, bgCol);
        dl.addRect(p.x, p.y, p.x + w, p.y + h, borderCol, 0f, 0, draggingValid ? 2f : 1f);

        String title = draggingValid
                ? "DROP TO IMPORT INTO PIPELINE (AUTO-ORDERED)"
                : "DROP VITRUVIUS SCHEMATICS, HEAVYMATICS, ASSEMBLIES OR FOLDERS HERE";
        String sub = VitruviusBridge.isAvailable()
                ? "Works from Vitruvius 01 SCENE (F6) or the VITRUVIUS SCENE pane. Lazy: .litematic bytes load only on Fleet Submit."
                : "Vitruvius not active — use + ADD TASK below or toggle VITRUVIUS SCENE once loaded.";
        dl.addText(p.x + 12f * s, p.y + 8f * s, UiTheme.u32(draggingValid ? UiTheme.ACCENT : UiTheme.FG), title);
        dl.addText(p.x + 12f * s, p.y + 25f * s, UiTheme.u32(UiTheme.DIM), sub);
        if (dropAccepted) {
            preflightDirty = true;
        }
    }

    private void drawTaskList(float s) {
        if (MubWidgets.termButton("+ ADD TASK##st_add_task", SemanticColor.CTA)) {
            ImGui.openPopup("##st_add_task_popup");
        }
        if (ImGui.beginPopup("##st_add_task_popup")) {
            for (ProjectTask.Kind kind : ProjectTask.Kind.values()) {
                if (ImGui.menuItem(kind.name())) {
                    addManualTask(kind);
                }
            }
            ImGui.endPopup();
        }
        ImGui.sameLine(0f, 6f * s);
        List<UUID> f6Sel = VitruviusBridge.selectedNodeIds();
        if (MubWidgets.termButton("IMPORT F6 (" + f6Sel.size() + ")##st_imp_f6_inline",
                !f6Sel.isEmpty() ? SemanticColor.FOCUS : SemanticColor.INK_MUTED) && !f6Sel.isEmpty()) {
            importFromVitruviusNodes(f6Sel);
        }
        List<UUID> stale = VitruviusJobImporter.outOfSyncNodes(workingCopy, syncStatusByTask);
        if (!stale.isEmpty()) {
            ImGui.sameLine(0f, 6f * s);
            if (MubWidgets.termButton("REFRESH CHANGED (" + stale.size() + ")##st_ref_all", SemanticColor.WARN)) {
                refreshFromVitruvius(stale, stale.size() + " changed node(s)");
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Updates every enabled task whose Vitruvius object changed since the import.");
        }

        ImGui.separator();
        if (workingCopy.tasks.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, "No tasks yet. Drag from Vitruvius or click + ADD TASK.");
            return;
        }

        int moveFrom = -1, moveTo = -1;
        for (int i = 0; i < workingCopy.tasks.size(); i++) {
            ProjectTask t = workingCopy.tasks.get(i);
            if (t == null) continue;
            ImGui.pushID(t.id != null ? t.id : ("idx_" + i));

            ImBoolean en = new ImBoolean(t.enabled);
            if (ImGui.checkbox("##en", en)) {
                t.enabled = en.get();
                markDirty();
            }
            ImGui.sameLine(0f, 4f * s);

            VitruviusJobImporter.SyncStatus sync = syncStatusByTask.getOrDefault(t.id, VitruviusJobImporter.SyncStatus.UNLINKED);
            String syncBadge = switch (sync) {
                case IN_SYNC -> " [V]";
                case OUT_OF_SYNC -> " [SYNC!]";
                case MISSING_IN_VITRUVIUS -> " [MISSING]";
                case UNLINKED -> "";
            };
            String label = "#" + (i + 1) + " [" + t.kind.name() + "] " + t.displayLabel() + syncBadge;
            boolean sel = (i == selectedTaskIdx);
            if (sync == VitruviusJobImporter.SyncStatus.OUT_OF_SYNC) {
                ImGui.pushStyleColor(ImGuiCol.Text, UiTheme.u32(UiTheme.WARN));
            } else if (!t.enabled) {
                ImGui.pushStyleColor(ImGuiCol.Text, UiTheme.u32(UiTheme.DIM));
            }
            if (ImGui.selectable(label + "##trow", sel)) {
                selectTask(i);
            }
            if (sync == VitruviusJobImporter.SyncStatus.OUT_OF_SYNC || !t.enabled) {
                ImGui.popStyleColor();
            }

            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(DRAG_TASK_INDEX, i);
                ImGui.text("Reorder: " + t.displayLabel());
                ImGui.endDragDropSource();
            }
            if (ImGui.beginDragDropTarget()) {
                Object payload = ImGui.acceptDragDropPayload(DRAG_TASK_INDEX);
                if (payload instanceof Integer fromIdx && fromIdx != i) {
                    moveFrom = fromIdx;
                    moveTo = i;
                }
                ImGui.endDragDropTarget();
            }
            ImGui.popID();
        }

        if (moveFrom >= 0 && moveTo >= 0 && moveFrom < workingCopy.tasks.size() && moveTo < workingCopy.tasks.size()) {
            ProjectTask moved = workingCopy.tasks.remove(moveFrom);
            workingCopy.tasks.add(moveTo, moved);
            selectTask(moveTo);
            markDirty();
        }
    }

    private void drawTaskEditor(float s) {
        if (selectedTaskIdx < 0 || selectedTaskIdx >= workingCopy.tasks.size()) {
            UiTheme.textColored(UiTheme.DIM, "Select a task on the left to configure its details.");
            return;
        }
        ProjectTask t = workingCopy.tasks.get(selectedTaskIdx);
        t.ensureInitialized();

        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, t.kind.name());
        ImGui.popFont();

        // Sync status + Refresh button for Vitruvius-linked tasks
        VitruviusJobImporter.SyncStatus sync = syncStatusByTask.getOrDefault(t.id, VitruviusJobImporter.SyncStatus.UNLINKED);
        if (sync != VitruviusJobImporter.SyncStatus.UNLINKED) {
            ImGui.sameLine(0f, 10f * s);
            SemanticColor sc = switch (sync) {
                case IN_SYNC -> SemanticColor.MR;
                case OUT_OF_SYNC -> SemanticColor.WARN;
                case MISSING_IN_VITRUVIUS -> SemanticColor.DANGER;
                default -> SemanticColor.INK_MUTED;
            };
            MubWidgets.termBadge(sync.name(), sc);
            if (sync == VitruviusJobImporter.SyncStatus.OUT_OF_SYNC && VitruviusBridge.isAvailable()) {
                ImGui.sameLine(0f, 6f * s);
                if (MubWidgets.termButton("REFRESH FROM VITRUVIUS##st_ref_task", SemanticColor.WARN)) {
                    refreshSingleTaskFromVitruvius(t);
                }
            }
        }

        ImGui.sameLine(Math.max(ImGui.getCursorPosX() + 8f * s, ImGui.getContentRegionMaxX() - 72f * s));
        if (MubWidgets.termButton("DELETE##st_del_task", SemanticColor.DANGER, 68f * s, 0f)) {
            workingCopy.tasks.remove(selectedTaskIdx);
            selectedTaskIdx = Math.min(selectedTaskIdx, workingCopy.tasks.size() - 1);
            syncTaskBuffers();
            markDirty();
            return;
        }
        ImGui.separator();

        ImGui.setNextItemWidth(260f * s);
        if (ImGui.inputText("Label##t_label", taskLabelBuf)) {
            t.label = taskLabelBuf.get();
            markDirty();
        }

        // Barrier selector
        String barrierLabel = t.waitForPrevious == null ? "AUTO (barrier on stage change)"
                : t.waitForPrevious ? "STRICT BARRIER (wait for previous)" : "PARALLEL SPILLOVER";
        if (ImGui.beginCombo("Fleet Barrier##t_bar", barrierLabel)) {
            if (ImGui.selectable("AUTO (barrier on stage change)", t.waitForPrevious == null)) { t.waitForPrevious = null; markDirty(); }
            if (ImGui.selectable("STRICT BARRIER (wait for previous)", Boolean.TRUE.equals(t.waitForPrevious))) { t.waitForPrevious = true; markDirty(); }
            if (ImGui.selectable("PARALLEL SPILLOVER", Boolean.FALSE.equals(t.waitForPrevious))) { t.waitForPrevious = false; markDirty(); }
            ImGui.endCombo();
        }

        ImGui.spacing();
        // Kind-specific fields
        switch (t.kind) {
            case CLEAR_AREA, FILL_WATER, CLEAR_TREES, FLOOD, DRAIN, MINE -> {
                drawAreaFieldForTask(t, s);
                if (t.kind == ProjectTask.Kind.CLEAR_AREA) {
                    if (ImGui.inputInt("Layers / pass##t_layers", taskLayersInt)) {
                        t.layers = Math.max(1, Math.min(32, taskLayersInt.get()));
                        taskLayersInt.set(t.layers);
                        markDirty();
                    }
                    if (ImGui.inputInt("Expand / inset##t_exp", taskExpandInt)) {
                        t.expand = Math.max(-16, Math.min(16, taskExpandInt.get()));
                        taskExpandInt.set(t.expand);
                        markDirty();
                    }
                } else if (t.kind == ProjectTask.Kind.FILL_WATER) {
                    ImGui.setNextItemWidth(200f * s);
                    if (ImGui.inputText("Fill block##t_block", taskBlockBuf)) {
                        t.block = taskBlockBuf.get().trim();
                        markDirty();
                    }
                    if (ImGui.inputInt("Expand##t_exp_f", taskExpandInt)) {
                        t.expand = Math.max(-16, Math.min(16, taskExpandInt.get()));
                        taskExpandInt.set(t.expand);
                        markDirty();
                    }
                } else if (t.kind == ProjectTask.Kind.CLEAR_TREES) {
                    if (ImGui.inputInt("Tree zone diameter##t_td", taskTreeDiamInt)) {
                        int v = Math.max(3, Math.min(64, taskTreeDiamInt.get()));
                        t.treeZoneDiameter = v;
                        taskTreeDiamInt.set(v);
                        markDirty();
                    }
                } else if (t.kind == ProjectTask.Kind.MINE) {
                    ImGui.setNextItemWidth(260f * s);
                    if (ImGui.inputTextWithHint("Mine blocks (comma-separated)##t_mine", "iron_ore, diamond_ore", taskMineBlocksBuf)) {
                        t.mineBlocks.clear();
                        for (String part : taskMineBlocksBuf.get().split(",")) {
                            String clean = part.trim();
                            if (!clean.isEmpty()) t.mineBlocks.add(clean);
                        }
                        markDirty();
                    }
                }
            }
            case SCHEM_BUILD -> {
                ImGui.setNextItemWidth(240f * s);
                if (ImGui.inputText("Placement name / group##t_pl", taskPlacementBuf)) {
                    t.placement = taskPlacementBuf.get().trim();
                    markDirty();
                }
                if (ImGui.beginCombo("Mode##t_smode", t.schemMode)) {
                    for (String m : new String[]{"add", "fix", "exact"}) {
                        if (ImGui.selectable(m, m.equals(t.schemMode))) { t.schemMode = m; markDirty(); }
                    }
                    ImGui.endCombo();
                }
                if (ImGui.beginCombo("On missing material##t_smiss", t.schemMissing)) {
                    for (String m : new String[]{"skip", "strict"}) {
                        if (ImGui.selectable(m, m.equals(t.schemMissing))) { t.schemMissing = m; markDirty(); }
                    }
                    ImGui.endCombo();
                }
                long attached = workingCopy.embeddedSchematics.stream()
                        .filter(es -> es != null && t.placement != null && t.placement.equals(es.name)).count();
                if (attached > 0) {
                    UiTheme.textColored(UiTheme.DIM, attached + " lazy placement reference(s) attached (bytes packed on Fleet Submit).");
                }
            }
            case SCRIPT -> {
                UiTheme.textColored(UiTheme.DIM, "Inline Manhattan script (runs as a task):");
                if (ImGui.inputTextMultiline("##t_script", taskScriptBuf, -1f, 140f * s)) {
                    t.inlineScript = taskScriptBuf.get();
                    markDirty();
                }
            }
            case DUMP, RESTOCK -> {
                UiTheme.textColored(UiTheme.DIM, "Uses the project's configured Base / Camp chests and areas.");
            }
        }
    }

    private void drawAreaFieldForTask(ProjectTask t, float s) {
        ImGui.setNextItemWidth(200f * s);
        if (ImGui.inputText("Area name##t_area", taskAreaBuf)) {
            t.areaName = taskAreaBuf.get().trim();
            markDirty();
        }
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("PICK IN WORLD##t_aim_area", SemanticColor.FOCUS)) {
            PresetWorldBridge.startAimArea(
                    "Aim corner 1 for '" + t.displayLabel() + "' and press J (Esc cancels)",
                    () -> setOpen(false),
                    () -> setOpen(true),
                    area -> {
                        if (area != null && area.isSet() && workingCopy != null) {
                            String key = (t.areaName != null && !t.areaName.isBlank())
                                    ? t.areaName
                                    : ProjectStore.sanitizeId(t.displayLabel());
                            t.areaName = key;
                            taskAreaBuf.set(key);
                            workingCopy.places.areas.put(key, new ArrayList<>(area.boxes));
                            markDirty();
                            say("Picked area '" + key + "' (" + area.totalBlocks() + " blocks).", false);
                        }
                    }
            );
        }
        List<int[]> boxes = (t.areaName != null && !t.areaName.isBlank()) ? workingCopy.places.areas.get(t.areaName) : null;
        if (boxes != null && !boxes.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, "Embedded: " + boxes.size() + " box(es)");
        } else if (t.areaName != null && !t.areaName.isBlank() && Config.cfg.areas.containsKey(t.areaName)) {
            UiTheme.textColored(UiTheme.DIM, "Saved world area: " + Config.cfg.areas.get(t.areaName).size() + " box(es)");
        }
    }

    // ------------------------------------------------------------------ Tab 2: BASE / CAMP PROFILES

    private void drawBaseTab(float s) {
        Project.BasePlaces pl = workingCopy.places;

        // Camp Profile Bar
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "CAMP / BASE PROFILES");
        ImGui.popFont();

        List<CampProfile> camps = campStore != null ? campStore.all() : List.of();
        CampProfile selCamp = (campStore != null && selectedCampId != null) ? campStore.byId(selectedCampId) : null;
        String comboLabel = selCamp != null ? selCamp.name + " (" + selCamp.summary() + ")" : "(Choose a saved Camp Profile)";
        ImGui.setNextItemWidth(280f * s);
        if (ImGui.beginCombo("##camp_combo", comboLabel)) {
            for (CampProfile cp : camps) {
                boolean isSel = cp.id.equals(selectedCampId);
                if (ImGui.selectable(cp.name + "  —  " + cp.summary() + "##cp_" + cp.id, isSel)) {
                    selectedCampId = cp.id;
                    campNameBuf.set(cp.name);
                }
            }
            ImGui.endCombo();
        }
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("APPLY CAMP##cp_apply", selCamp != null ? SemanticColor.CTA : SemanticColor.INK_MUTED) && selCamp != null) {
            selCamp.applyTo(workingCopy, false);
            syncProjectBuffers();
            markDirty();
            say("Applied Camp Profile '" + selCamp.name + "' (task areas preserved).", false);
        }
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("SAVE AS CAMP##cp_save_new", SemanticColor.FOCUS)) {
            ImGui.openPopup("##cp_save_popup");
            if (campNameBuf.get().isBlank()) campNameBuf.set(workingCopy.name + " Camp");
        }
        if (selCamp != null) {
            ImGui.sameLine(0f, 6f * s);
            if (MubWidgets.termButton("UPDATE##cp_update", SemanticColor.WARN)) {
                CampProfile updated = CampProfile.captureFrom(workingCopy, selCamp.id, selCamp.name);
                campStore.upsert(updated);
                saveCampStore("Updated Camp Profile '" + selCamp.name + "'.");
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("DELETE##cp_del", SemanticColor.DANGER)) {
                campStore.delete(selCamp.id);
                selectedCampId = null;
                saveCampStore("Deleted Camp Profile.");
            }
        }
        if (ImGui.beginPopup("##cp_save_popup")) {
            ImGui.setNextItemWidth(200f * s);
            ImGui.inputTextWithHint("##cp_new_name", "Camp name...", campNameBuf);
            if (MubWidgets.termButton("SAVE PROFILE##cp_confirm", SemanticColor.CTA)) {
                String cname = campNameBuf.get().trim();
                if (cname.isEmpty()) cname = "Camp";
                String cid = campStore.uniqueId(cname);
                CampProfile cp = CampProfile.captureFrom(workingCopy, cid, cname);
                campStore.upsert(cp);
                selectedCampId = cp.id;
                workingCopy.campProfileId = cp.id;
                saveCampStore("Saved Camp Profile '" + cp.name + "'.");
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }

        ImGui.separator();
        drawPosSlot("Primary Bed", pl.bed, pos -> { pl.bed = pos; markDirty(); }, s);
        drawPosSlot("Tool / Food Chest", pl.toolChest, pos -> { pl.toolChest = pos; markDirty(); }, s);
        drawPosSlot("Return Chest", pl.returnChest, pos -> { pl.returnChest = pos; markDirty(); }, s);
        drawPosSlot("Dump Chest", pl.dumpChest, pos -> { pl.dumpChest = pos; markDirty(); }, s);
        drawPosSlot("Scaffold Chest", pl.scaffoldChest, pos -> { pl.scaffoldChest = pos; markDirty(); }, s);

        ImGui.spacing();
        drawAreaListSlot("Supply Chest Areas", pl.supplyAreas, s);
        drawAreaListSlot("Dump Chest Areas", pl.dumpAreas, s);
        drawAreaListSlot("Return Chest Areas", pl.returnAreas, s);
        drawAreaListSlot("Material Chest Areas (Build / Fill)", pl.materialAreas, s);

        ImGui.spacing();
        UiTheme.textColored(UiTheme.ACCENT, "Protected Areas (" + pl.protectedAreas.size() + ")");
        if (pl.protectedAreas.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, "None yet — Heavymatics with role PROTECT are added here automatically.");
        } else {
            String toRemove = null;
            for (var e : pl.protectedAreas.entrySet()) {
                UiTheme.textColored(UiTheme.FG, "  • " + e.getKey() + " (" + e.getValue().size() + " box(es))");
                ImGui.sameLine(0f, 10f * s);
                if (MubWidgets.termButton("X##rm_prot_" + e.getKey(), SemanticColor.DANGER)) {
                    toRemove = e.getKey();
                }
            }
            if (toRemove != null) {
                pl.protectedAreas.remove(toRemove);
                markDirty();
            }
        }
    }

    private void drawPosSlot(String label, int[] current, java.util.function.Consumer<int[]> setter, float s) {
        String text = (current != null && current.length >= 3)
                ? "(" + current[0] + ", " + current[1] + ", " + current[2] + ")"
                : "Not set";
        UiTheme.textColored(UiTheme.DIM, String.format(Locale.ROOT, "%-20s", label));
        ImGui.sameLine(0f, 8f * s);
        UiTheme.textColored(current != null ? UiTheme.FG : UiTheme.GUTTER, text);
        ImGui.sameLine(Math.max(ImGui.getCursorPosX() + 10f * s, 320f * s));
        if (MubWidgets.termButton("PICK##pick_" + label, SemanticColor.FOCUS)) {
            PresetWorldBridge.startAimBlock(
                    "Look at " + label + " and press J (Esc cancels)",
                    () -> setOpen(false),
                    () -> setOpen(true),
                    ref -> {
                        if (ref != null && ref.set) {
                            setter.accept(new int[]{ref.x, ref.y, ref.z});
                            say("Set " + label + " to " + ref.summary(), false);
                        }
                    }
            );
        }
        if (current != null) {
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("CLR##clr_" + label, SemanticColor.INK_MUTED)) {
                setter.accept(null);
            }
        }
    }

    private void drawAreaListSlot(String label, List<int[]> list, float s) {
        UiTheme.textColored(UiTheme.DIM, label + ": ");
        ImGui.sameLine();
        UiTheme.textColored(list.isEmpty() ? UiTheme.GUTTER : UiTheme.FG, list.size() + " box(es)");
        ImGui.sameLine(Math.max(ImGui.getCursorPosX() + 10f * s, 320f * s));
        if (MubWidgets.termButton("+ PICK AREA##add_area_" + label, SemanticColor.FOCUS)) {
            PresetWorldBridge.startAimArea(
                    "Aim corner 1 for " + label + " and press J (Esc cancels)",
                    () -> setOpen(false),
                    () -> setOpen(true),
                    area -> {
                        if (area != null && area.isSet()) {
                            list.addAll(area.boxes);
                            markDirty();
                            say("Added box to " + label + ".", false);
                        }
                    }
            );
        }
        if (!list.isEmpty()) {
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("CLR##clr_area_" + label, SemanticColor.INK_MUTED)) {
                list.clear();
                markDirty();
            }
        }
    }

    // ------------------------------------------------------------------ Tab 3: SAFETY & POLICY

    private void drawSafetyTab(float s) {
        Project.SurvivalPolicy sp = workingCopy.survival;
        drawBool("Auto-eat", sp.eatEnabled, v -> { sp.eatEnabled = v; markDirty(); });
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("Eat food below##sp_eat", eatBelowInt)) {
            sp.eatFoodBelow = Math.max(1, Math.min(20, eatBelowInt.get()));
            eatBelowInt.set(sp.eatFoodBelow);
            markDirty();
        }
        drawBool("Defend against mobs", sp.defendEnabled, v -> { sp.defendEnabled = v; markDirty(); });
        drawBool("Auto-sleep at night", sp.sleepEnabled, v -> { sp.sleepEnabled = v; markDirty(); });
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("Bed lead (sec)##sp_bedlead", bedLeadInt)) {
            sp.bedLeadSeconds = Math.max(0, bedLeadInt.get());
            bedLeadInt.set(sp.bedLeadSeconds);
            markDirty();
        }
        drawBool("Logoff if bed missing", sp.logoffOnMissingBed, v -> { sp.logoffOnMissingBed = v; markDirty(); });
        ImGui.separator();
        drawBool("Auto-restock tools/food", sp.restockEnabled, v -> { sp.restockEnabled = v; markDirty(); });
        drawBool("Auto-dump when inventory full", sp.dumpEnabled, v -> { sp.dumpEnabled = v; markDirty(); });
        drawBool("Item saver (keep tools alive)", sp.itemSaver, v -> { sp.itemSaver = v; markDirty(); });
        drawBool("Respawn & resume after death", sp.resumeAfterDeath, v -> { sp.resumeAfterDeath = v; markDirty(); });
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("Max deaths in 10 min##sp_deaths", maxDeathsInt)) {
            sp.maxDeaths = Math.max(0, maxDeathsInt.get());   // 0: never stop (fine with keepInventory)
            maxDeathsInt.set(sp.maxDeaths);
            markDirty();
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("More deaths than this within 10 minutes stop the job. 0: never stop.");
        drawBool("Logoff on done", sp.logoffOnDone, v -> { sp.logoffOnDone = v; markDirty(); });
        drawBool("Logoff on error", sp.logoffOnError, v -> { sp.logoffOnError = v; markDirty(); });
        ImGui.separator();
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("Chunk size override (0=default)##st_cs", chunkSizeInt)) {
            workingCopy.chunkSize = Math.max(0, chunkSizeInt.get());
            chunkSizeInt.set(workingCopy.chunkSize);
            markDirty();
        }
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("Default tree zone diameter##sp_td", treeDiamDefaultInt)) {
            sp.treeZoneDiameter = Math.max(3, treeDiamDefaultInt.get());
            treeDiamDefaultInt.set(sp.treeZoneDiameter);
            markDirty();
        }
    }

    private static void drawBool(String label, boolean value, java.util.function.Consumer<Boolean> setter) {
        ImBoolean b = new ImBoolean(value);
        if (ImGui.checkbox(label + "##cb_" + label, b)) {
            setter.accept(b.get());
        }
    }

    // ------------------------------------------------------------------ Tab 4: FLEET & PREFLIGHT

    private void drawFleetTab(float s) {
        if (preflightDirty) {
            refreshPreflight();
        }
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "FLEET PREFLIGHT");
        ImGui.popFont();
        ImGui.sameLine(0f, 10f * s);
        if (MubWidgets.termButton("RE-CHECK##st_recheck", SemanticColor.INK_MUTED)) {
            refreshPreflight();
        }
        ImGui.separator();

        int enabledTasks = (int) workingCopy.tasks.stream().filter(t -> t != null && t.enabled).count();
        long uniqueFiles = workingCopy.embeddedSchematics.stream()
                .filter(es -> es != null && es.filePath != null && !es.filePath.isBlank())
                .map(es -> es.filePath).distinct().count();

        UiTheme.textColored(cachedChunks.isEmpty() ? UiTheme.WARN : UiTheme.ACCENT,
                "Ready chunks: " + cachedChunks.size() + "   |   Enabled tasks: " + enabledTasks
                        + "   |   Lazy schematics: " + workingCopy.embeddedSchematics.size()
                        + " (" + uniqueFiles + " unique file(s))");

        if (!cachedChunkDiags.isEmpty()) {
            ImGui.spacing();
            for (String diag : cachedChunkDiags) {
                UiTheme.textColored(UiTheme.ERR, "  ! " + diag);
            }
        }

        ImGui.spacing();
        UiTheme.textColored(UiTheme.DIM, "Fleet Assignment: " + ProjectPanel.fleetSubmitSummary());
        UiTheme.textColored(UiTheme.GUTTER, "(Configure pool tag, explicit bots, max bots, range & replay in Workspace -> Projects -> Fleet Submit.)");

        ImGui.spacing();
        boolean canFleet = FleetClient.instance().isConnected() && FleetClient.instance().isEditorAllowed();
        if (MubWidgets.termButton("SAVE & QUEUE ON FLEET##st_tab_queue",
                canFleet && !cachedChunks.isEmpty() ? SemanticColor.CTA : SemanticColor.INK_MUTED)) {
            queueWorkingCopyOnFleet();
        }
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termButton("RUN LOCALLY (SOLO)##st_run_solo", SemanticColor.FOCUS)) {
            saveWorkingCopy();
            String err = GameProjectRuntime.instance().startQueue(workingCopy);
            if (err != null) say(err, true);
            else say("Started '" + workingCopy.name + "' locally.", false);
        }
    }

    // ------------------------------------------------------------------ Actions & State Helpers

    private void reloadWorldData() {
        loadedWorld = GameProjectRuntime.world();
        projectIds = new ArrayList<>(GameProjectRuntime.instance().projectIds());
        campStore = CampProfileStore.load(GameProjectRuntime.projectsRoot(), loadedWorld);
        if (selectedCampId != null && campStore.byId(selectedCampId) == null) selectedCampId = null;
    }

    private void ensureSelection() {
        if (workingCopy != null && selectedProjectId != null && projectIds.contains(selectedProjectId)) return;
        Project active = GameProjectRuntime.instance().activeProject();
        if (active != null && active.id != null) {
            selectProject(active.id);
        } else if (!projectIds.isEmpty()) {
            selectProject(projectIds.get(0));
        }
    }

    private void selectProject(String id) {
        if (id == null) return;
        Project loaded = GameProjectRuntime.instance().loadProjectCached(id);
        if (loaded == null) return;
        // Clone via Gson so unsaved edits don't mutate the cached instance until Save
        String json = FleetProtocol.GSON.toJson(loaded);
        Project copy = FleetProtocol.GSON.fromJson(json, Project.class);
        if (copy == null) return;
        copy.ensureInitialized();
        selectedProjectId = copy.id;
        workingCopy = copy;
        selectedCampId = copy.campProfileId;
        dirty = false;
        selectedTaskIdx = copy.tasks.isEmpty() ? -1 : 0;
        syncProjectBuffers();
        syncTaskBuffers();
        refreshSyncStatus();
        preflightDirty = true;
    }

    private void createTemplateProject(String baseName, ProjectTask.Kind starterKind, boolean openVitDrawer) {
        String id = ProjectStore.sanitizeId(baseName);
        int suffix = 2;
        while (projectIds.contains(id)) {
            id = ProjectStore.sanitizeId(baseName) + "_" + (suffix++);
        }
        Project created = GameProjectRuntime.instance().createProject(id, baseName);
        if (created == null) {
            say("Failed to create project.", true);
            return;
        }
        if (starterKind != null) {
            ProjectTask t = new ProjectTask("t_001", baseName, starterKind);
            if (starterKind == ProjectTask.Kind.FILL_WATER) t.block = "dirt";
            created.tasks.add(t);
            ProjectStore.save(GameProjectRuntime.projectsRoot(), created);
        }
        reloadWorldData();
        selectProject(created.id);
        if (openVitDrawer) {
            showVitruviusDrawer = true;
            refreshVitruviusData(true);
        }
        activeTab = DetailTab.TASKS;
        say("Created '" + created.name + "'.", false);
    }

    private void addManualTask(ProjectTask.Kind kind) {
        if (workingCopy == null) return;
        ProjectTask t = new ProjectTask(VitruviusJobImporter.nextTaskId(workingCopy, List.of()), kind.name(), kind);
        if (kind == ProjectTask.Kind.FILL_WATER) t.block = "dirt";
        workingCopy.tasks.add(t);
        selectTask(workingCopy.tasks.size() - 1);
        markDirty();
    }

    private void importFromVitruviusNodes(List<UUID> nodeIds) {
        if (workingCopy == null || nodeIds == null || nodeIds.isEmpty()) return;
        VitruviusBridge.ResolvedBundle bundle = VitruviusBridge.resolveNodes(nodeIds);
        VitruviusJobImporter.ImportSummary summary = VitruviusJobImporter.importBundle(workingCopy, bundle);
        if (VitruviusJobImporter.changed(summary)) {
            markDirty();
            if (selectedTaskIdx < 0 && !workingCopy.tasks.isEmpty()) selectTask(0);
            syncTaskBuffers();
            refreshSyncStatus();
            say(summary.message(), false);
            MubWidgets.ToastHost.push(summary.message(), summary.warnings().isEmpty() ? SemanticColor.MR : SemanticColor.WARN);
        } else {
            String msg = summary.warnings().isEmpty()
                    ? "No schematics or Heavymatics found in the dropped Vitruvius nodes."
                    : summary.warnings().get(0);
            say(msg, true);
        }
    }

    private void refreshSingleTaskFromVitruvius(ProjectTask task) {
        if (workingCopy == null || task == null || task.vitruviusNodeId == null) return;
        try {
            refreshFromVitruvius(List.of(UUID.fromString(task.vitruviusNodeId)), "'" + task.displayLabel() + "'");
        } catch (IllegalArgumentException e) {
            say("Refresh failed: the task's Vitruvius link is damaged.", true);
        }
    }

    private void refreshFromVitruvius(List<UUID> nodes, String what) {
        VitruviusJobImporter.ImportSummary sum = VitruviusJobImporter.refresh(workingCopy, VitruviusBridge.resolveNodes(nodes));
        String warn = String.join(" ", sum.warnings());
        if (!VitruviusJobImporter.changed(sum)) {
            say("Could not refresh " + what + (warn.isEmpty() ? " (node missing or empty)." : ": " + warn), true);
            return;
        }
        markDirty();
        refreshSyncStatus();
        syncTaskBuffers();
        say("Refreshed " + what + " from Vitruvius." + (warn.isEmpty() ? "" : " " + warn), !warn.isEmpty());
    }

    private void saveWorkingCopy() {
        if (workingCopy == null) return;
        workingCopy.ensureInitialized();
        if (workingCopy.name == null || workingCopy.name.isBlank()) workingCopy.name = workingCopy.id;
        ProjectStore.save(GameProjectRuntime.projectsRoot(), workingCopy);
        GameProjectRuntime.instance().selectProject(workingCopy.id);
        reloadWorldData();
        dirty = false;
        preflightDirty = true;
        say("Saved '" + workingCopy.name + "'.", false);
    }

    private void queueWorkingCopyOnFleet() {
        if (workingCopy == null) return;
        saveWorkingCopy();
        String err = ProjectPanel.submitToFleet(workingCopy);
        if (err != null) {
            say(err, true);
            MubWidgets.ToastHost.push("Fleet submit failed: " + err, SemanticColor.DANGER);
        } else {
            refreshPreflight();
            String msg = "Queued '" + workingCopy.name + "' on the fleet (" + cachedChunks.size() + " chunks).";
            refreshSyncStatus();
            int stale = VitruviusJobImporter.outOfSyncNodes(workingCopy, syncStatusByTask).size();
            if (stale > 0) msg += " " + stale + " object(s) changed in Vitruvius since the import; the job has the old state.";
            say(msg, stale > 0);
            MubWidgets.ToastHost.push(msg, stale > 0 ? SemanticColor.WARN : SemanticColor.MR);
        }
    }

    private void saveCampStore(String okMsg) {
        try {
            campStore.save();
            say(okMsg, false);
        } catch (Exception e) {
            say("Could not save Camp Profiles: " + e.getMessage(), true);
        }
    }

    private void refreshVitruviusData(boolean forceTree) {
        lastVitruviusRefreshMs = System.currentTimeMillis();
        if (!VitruviusBridge.isAvailable()) {
            vitruviusNodes = List.of();
            return;
        }
        if (forceTree || showVitruviusDrawer) {
            vitruviusNodes = VitruviusBridge.listSceneTree();
        }
        refreshSyncStatus();
    }

    private void refreshSyncStatus() {
        if (workingCopy == null || !VitruviusBridge.isAvailable()) {
            syncStatusByTask = Map.of();
            return;
        }
        syncStatusByTask = VitruviusJobImporter.checkSyncStatus(workingCopy, VitruviusBridge::nodeFingerprint);
    }

    private void refreshPreflight() {
        preflightDirty = false;
        if (workingCopy == null) {
            cachedChunks = List.of();
            cachedChunkDiags = List.of();
            return;
        }
        List<String> diags = new ArrayList<>();
        cachedChunks = QueueMod.collectProjectChunkSpecs(workingCopy, diags);
        cachedChunkDiags = diags;
    }

    private void selectTask(int idx) {
        selectedTaskIdx = idx;
        syncTaskBuffers();
    }

    private void syncProjectBuffers() {
        if (workingCopy == null) return;
        projectNameBuf.set(workingCopy.name != null ? workingCopy.name : "");
        chunkSizeInt.set(workingCopy.chunkSize);
        chunkSizeYInt.set(workingCopy.chunkSizeY);
        eatBelowInt.set(workingCopy.survival.eatFoodBelow);
        bedLeadInt.set(workingCopy.survival.bedLeadSeconds);
        maxDeathsInt.set(workingCopy.survival.maxDeaths);
        treeDiamDefaultInt.set(workingCopy.survival.treeZoneDiameter);
    }

    private void syncTaskBuffers() {
        if (workingCopy == null || selectedTaskIdx < 0 || selectedTaskIdx >= workingCopy.tasks.size()) return;
        ProjectTask t = workingCopy.tasks.get(selectedTaskIdx);
        taskLabelBuf.set(t.label != null ? t.label : "");
        taskAreaBuf.set(t.areaName != null ? t.areaName : "");
        taskBlockBuf.set(t.block != null ? t.block : "");
        taskPlacementBuf.set(t.placement != null ? t.placement : "");
        taskMineBlocksBuf.set(t.mineBlocks != null ? String.join(", ", t.mineBlocks) : "");
        taskScriptBuf.set(t.inlineScript != null ? t.inlineScript : "");
        taskLayersInt.set(t.layers);
        taskExpandInt.set(t.expand);
        taskTreeDiamInt.set(t.treeZoneDiameter != null ? t.treeZoneDiameter : workingCopy.survival.treeZoneDiameter);
    }

    private void markDirty() {
        dirty = true;
        preflightDirty = true;
    }

    private void say(String msg, boolean err) {
        notice = msg == null ? "" : msg;
        noticeError = err;
    }
}

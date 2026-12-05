package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.host.InputMap;
import dev.liskov.ui.host.LiskovUiHost;
import dev.liskov.ui.host.UiLayer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectLibrary;
import dev.manhattan.project.ProjectTask;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiTableColumnFlags;
import imgui.flag.ImGuiTableFlags;
import imgui.flag.ImGuiTreeNodeFlags;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImString;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The Job Library ({@link UiLayer} {@code manhattan.job_library}): a file manager for the world's projects.
 * Folders (nested, coloured) on the left, the projects of the chosen folder in the middle, the chosen project on the
 * right. Projects can be dragged onto folders, archived (they leave every list but the Archive), duplicated, sent to
 * the trash (restorable in Liskov, F8), opened in the workspace, and queued on the fleet one by one or several at once.
 * The organisation lives in {@link ProjectLibrary}; the project files stay where they are.
 */
public final class JobLibraryWindow implements UiLayer {
    private static final JobLibraryWindow INSTANCE = new JobLibraryWindow();
    private static final String DRAG_PROJECT = "MANHATTAN_LIB_PROJECT";
    private static final String DRAG_FOLDER = "MANHATTAN_LIB_FOLDER";
    /** Pseudo folder: every archived project. */
    private static final String ARCHIVE = "\u0000archive";
    /** Pseudo folder: every project not archived, wherever it is. */
    private static final String EVERYTHING = "\u0000all";
    private static final String[] COLORS = {"focus", "cta", "mr", "player", "bot", "warn", "meta", "danger"};

    private static boolean registered;
    private boolean open;

    private ProjectLibrary lib;
    private String libWorld;
    private List<String> ids = new ArrayList<>();
    private String folder = EVERYTHING;
    private String selected;
    private final Set<String> checked = new LinkedHashSet<>();
    private final ImString search = new ImString(128);
    private final ImString renameBuf = new ImString(128);
    private final ImString noteBuf = new ImString(1024);
    private final ImString folderNameBuf = new ImString(96);
    private String noteFor;
    private String renameFolderId;
    private String notice = "";
    private boolean noticeError;

    private JobLibraryWindow() {}

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        LiskovUiHost.register(INSTANCE);
    }

    public static void open() {
        INSTANCE.setOpen(true);
    }

    public static void toggle() {
        INSTANCE.setOpen(!INSTANCE.open);
    }

    public static boolean isOpen() {
        return INSTANCE.open;
    }

    private void setOpen(boolean value) {
        if (open == value) return;
        open = value;
        if (value) {
            reload();
            Project active = GameProjectRuntime.instance().activeProject();
            if (selected == null && active != null) selected = active.id;
            KeyMapping.releaseAll();
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()) mc.mouseHandler.releaseMouse();
        } else {
            LiskovUiHost.regrabMouseIfFree();
        }
    }

    private void reload() {
        libWorld = GameProjectRuntime.world();
        lib = ProjectLibrary.load(GameProjectRuntime.projectsRoot(), libWorld);
        ids = new ArrayList<>(GameProjectRuntime.instance().projectIds());
        if (lib.prune(ids) > 0) save();
        checked.retainAll(ids);
        if (selected != null && !ids.contains(selected)) selected = null;
        if (!folder.startsWith("\u0000") && !folder.isEmpty() && lib.folder(folder) == null) folder = EVERYTHING;
    }

    private void save() {
        try {
            lib.save();
        } catch (Exception e) {
            say("Could not save the library: " + e.getMessage(), true);
        }
    }

    private void say(String msg, boolean err) {
        notice = msg == null ? "" : msg;
        noticeError = err;
    }

    // ------------------------------------------------------------------ UiLayer

    @Override public String id() { return "manhattan.job_library"; }
    @Override public int order() { return 36; }
    @Override public boolean visible() { return open; }
    @Override public boolean blocksMouseGrab() { return open; }
    @Override public float[] dockedGameViewport() { return null; }

    @Override
    public boolean wantsKeyboard() {
        if (!open) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) return LiskovUiHost.imguiWantsTextInput();
        return true;
    }

    @Override
    public boolean wantsMouse() {
        if (!open) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) return LiskovUiHost.imguiWantsMouse();
        return true;
    }

    @Override
    public boolean wantsKey(int key, int scancode, int action, int mods) {
        if (!open) return false;
        if (key == 290 || key == 291 || key == 292 || key == 300) return false; // F1 F2 F3 F11
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() != null) return LiskovUiHost.imguiWantsTextInput();
        return true;
    }

    @Override
    public void onKey(int key, int scancode, int action, int mods) {
        if (!open || action != InputMap.GLFW_PRESS) return;
        if (!LiskovUiHost.imguiWantsTextInput() && key == 256 /* Esc */) setOpen(false);
    }

    @Override
    public void draw() {
        if (!open) return;
        UiTheme.syncFromMubTheme();
        if (lib == null || !GameProjectRuntime.world().equals(libWorld)) reload();

        float s = Math.max(0.75f, LiskovUiHost.scale());
        var vp = ImGui.getMainViewport();
        float vpW = Math.max(800f, vp.getSizeX());
        float vpH = Math.max(540f, vp.getSizeY());
        float initW = Math.min(1080f * s, vpW - 48f * s);
        float initH = Math.min(680f * s, vpH - 48f * s);
        ImGui.setNextWindowPos(vp.getPosX() + (vpW - initW) * 0.5f, vp.getPosY() + (vpH - initH) * 0.5f, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSize(initW, initH, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSizeConstraints(720f * s, 420f * s, vpW, vpH);

        ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowBorderSize, 1f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 10f * s, 8f * s);
        ImGui.pushStyleColor(ImGuiCol.WindowBg, UiTheme.r(UiTheme.PANEL), UiTheme.g(UiTheme.PANEL), UiTheme.b(UiTheme.PANEL), 0.98f);
        ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.BORDER_HI), UiTheme.g(UiTheme.BORDER_HI), UiTheme.b(UiTheme.BORDER_HI), 1f);
        if (ImGui.begin("##ManhattanJobLibrary", ImGuiWindowFlags.NoTitleBar | ImGuiWindowFlags.NoCollapse)) {
            drawTopBar(s);
            ImGui.separator();
            float availH = ImGui.getContentRegionAvailY() - ImGui.getFrameHeightWithSpacing();
            float availW = ImGui.getContentRegionAvailX();
            float railW = Math.min(250f * s, Math.max(190f * s, availW * 0.22f));
            float detailW = Math.min(330f * s, Math.max(250f * s, availW * 0.30f));

            child("##lib_tree", railW, availH, UiTheme.BG, () -> drawTree(s));
            ImGui.sameLine(0f, 6f * s);
            child("##lib_list", availW - railW - detailW - 12f * s, availH, UiTheme.PANEL2, () -> drawList(s));
            ImGui.sameLine(0f, 6f * s);
            child("##lib_detail", 0f, availH, UiTheme.PANEL2, () -> drawDetail(s));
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

    // ------------------------------------------------------------------ top bar & footer

    private void drawTopBar(float s) {
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, "MANHATTAN");
        ImGui.sameLine(0f, 4f * s);
        UiTheme.textColored(UiTheme.DIM, "// JOB LIBRARY");
        ImGui.popFont();
        ImGui.sameLine(0f, 10f * s);
        UiTheme.textColored(UiTheme.GUTTER, libWorld);
        ImGui.sameLine(0f, 14f * s);
        ImGui.setNextItemWidth(220f * s);
        ImGui.inputTextWithHint("##lib_search", "Search all projects...", search);

        float closeW = 62f * s;
        float right = closeW + 275f * s;
        ImGui.sameLine(Math.max(ImGui.getCursorPosX() + 8f * s, ImGui.getContentRegionMaxX() - right));
        if (MubWidgets.termButton("+ JOB STUDIO##lib_studio_new", SemanticColor.CTA)) {
            setOpen(false);
            JobStudioWindow.openNewJob();
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Open Job Studio to build a new Fleet job (supports Vitruvius drag & drop).");
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("RELOAD##lib_reload", SemanticColor.INK_MUTED)) {
            reload();
            say("Reloaded " + ids.size() + " projects.", false);
        }
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("FOLDER (F8)##lib_liskov", SemanticColor.FOCUS)) {
            try {
                Path dir = lib.file().getParent();
                if (dev.liskov.core.LiskovFs.isInitialized()) {
                    dev.liskov.ui.explorer.LiskovExplorer.get().setOpen(true);
                    dev.liskov.core.LiskovFs.get().copyPathToClipboard(dir);
                    say("Opened Liskov; the folder path is on the clipboard.", false);
                }
            } catch (Throwable t) {
                say("Liskov is not available: " + t.getMessage(), true);
            }
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Opens the Liskov explorer (the trash is there too).");
        ImGui.sameLine(0f, 6f * s);
        if (MubWidgets.termButton("CLOSE##lib_close", SemanticColor.INK_MUTED, closeW, 0f)) setOpen(false);
    }

    private void drawFooter(float s) {
        FleetClient fc = FleetClient.instance();
        String fleet = fc.isConnected() && fc.isEditorAllowed()
                ? "Queued with: " + ProjectPanel.fleetSubmitSummary() + "  (change in Projects -> Fleet Submit)"
                : fc.isConnected() ? "Fleet: this client may not edit the queue." : "Fleet: not connected.";
        if (!notice.isBlank()) {
            UiTheme.textColored(noticeError ? UiTheme.ERR : UiTheme.ACCENT, notice);
            ImGui.sameLine(0f, 16f * s);
        }
        UiTheme.textColored(UiTheme.DIM, Widgets.fit(fleet, ImGui.getContentRegionAvailX()));
    }

    // ------------------------------------------------------------------ folder tree

    private void drawTree(float s) {
        int active = 0;
        int archived = 0;
        for (String id : ids) {
            if (lib.isArchived(id)) archived++;
            else active++;
        }
        treeLeaf(EVERYTHING, "All projects", active, UiTheme.FG, s);
        treeFolder(ProjectLibrary.ROOT, "Unfiled", s);
        for (ProjectLibrary.Folder f : lib.children(ProjectLibrary.ROOT)) drawFolderNode(f, s);
        ImGui.spacing();
        treeLeaf(ARCHIVE, "Archive", archived, UiTheme.DIM, s);
        ImGui.spacing();

        if (renameFolderId == null) {
            if (MubWidgets.termButton("+ FOLDER##lib_newFolder", SemanticColor.CTA)) {
                String parent = folder.startsWith("\u0000") ? ProjectLibrary.ROOT : folder;
                ProjectLibrary.Folder f = lib.createFolder("New folder", parent);
                save();
                folder = f.id;
                renameFolderId = f.id;
                folderNameBuf.set(f.name);
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("New folder inside the chosen one. Drag projects or folders onto a folder to move them.");
        } else {
            ImGui.setNextItemWidth(-1f);
            if (ImGui.isWindowAppearing() || !ImGui.isAnyItemActive()) ImGui.setKeyboardFocusHere();
            boolean done = ImGui.inputText("##lib_folderName", folderNameBuf, imgui.flag.ImGuiInputTextFlags.EnterReturnsTrue);
            if (done || MubWidgets.termButton("OK##lib_folderOk", SemanticColor.CTA)) {
                lib.renameFolder(renameFolderId, folderNameBuf.get());
                save();
                renameFolderId = null;
            }
        }
    }

    private void treeLeaf(String key, String label, int count, int color, float s) {
        int flags = ImGuiTreeNodeFlags.Leaf | ImGuiTreeNodeFlags.NoTreePushOnOpen | ImGuiTreeNodeFlags.SpanAvailWidth
                | (folder.equals(key) ? ImGuiTreeNodeFlags.Selected : 0);
        ImGui.pushStyleColor(ImGuiCol.Text, UiTheme.u32(color));
        ImGui.treeNodeEx("##leaf" + label, flags, label + "  (" + count + ")");
        ImGui.popStyleColor();
        if (ImGui.isItemClicked()) folder = key;
        if (ARCHIVE.equals(key) && ImGui.beginDragDropTarget()) {
            String p = ImGui.acceptDragDropPayload(DRAG_PROJECT);
            if (p != null) archive(dragged(p), true);
            ImGui.endDragDropTarget();
        }
    }

    /** "Unfiled": the root itself, a drop target that takes projects and folders out of every folder. */
    private void treeFolder(String key, String label, float s) {
        int flags = ImGuiTreeNodeFlags.Leaf | ImGuiTreeNodeFlags.NoTreePushOnOpen | ImGuiTreeNodeFlags.SpanAvailWidth
                | (folder.equals(key) ? ImGuiTreeNodeFlags.Selected : 0);
        int n = 0;
        for (String id : ids) if (!lib.isArchived(id) && lib.folderOf(id).isEmpty()) n++;
        ImGui.treeNodeEx("##unfiled", flags, label + "  (" + n + ")");
        if (ImGui.isItemClicked()) folder = key;
        folderDropTarget(key);
    }

    private void drawFolderNode(ProjectLibrary.Folder f, float s) {
        List<ProjectLibrary.Folder> kids = lib.children(f.id);
        int flags = ImGuiTreeNodeFlags.OpenOnArrow | ImGuiTreeNodeFlags.SpanAvailWidth | ImGuiTreeNodeFlags.DefaultOpen
                | (kids.isEmpty() ? ImGuiTreeNodeFlags.Leaf : 0) | (folder.equals(f.id) ? ImGuiTreeNodeFlags.Selected : 0);
        int count = lib.countDeep(f.id, ids, false);
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        boolean openNode = ImGui.treeNodeEx("##f_" + f.id, flags, "      " + f.name + "  (" + count + ")");
        float h = ImGui.getTextLineHeight();
        float ix = x + ImGui.getTreeNodeToLabelSpacing();
        MubWidgets.drawFolderIconAt(ImGui.getWindowDrawList(), ix, y + h * 0.15f, h * 1.1f, h * 0.8f,
                UiTheme.u32(colorOf(f.color)), UiTheme.u32(UiTheme.BORDER_HI));
        if (ImGui.isItemClicked() && !ImGui.isItemToggledOpen()) folder = f.id;
        if (ImGui.beginDragDropSource()) {
            ImGui.setDragDropPayload(DRAG_FOLDER, f.id);
            ImGui.text("Move folder " + f.name);
            ImGui.endDragDropSource();
        }
        folderDropTarget(f.id);
        if (ImGui.beginPopupContextItem("##fctx_" + f.id)) {
            UiTheme.textColored(UiTheme.DIM, f.name);
            ImGui.separator();
            if (ImGui.menuItem("New folder inside")) {
                ProjectLibrary.Folder c = lib.createFolder("New folder", f.id);
                save();
                folder = c.id;
                renameFolderId = c.id;
                folderNameBuf.set(c.name);
            }
            if (ImGui.menuItem("Rename")) {
                renameFolderId = f.id;
                folderNameBuf.set(f.name);
            }
            if (ImGui.beginMenu("Colour")) {
                for (String c : COLORS) {
                    if (ImGui.menuItem(c, "", c.equals(f.color))) {
                        lib.setColor(f.id, c);
                        save();
                    }
                }
                ImGui.endMenu();
            }
            if (ImGui.menuItem("Archive everything inside")) {
                List<String> inside = new ArrayList<>();
                for (String id : ids) {
                    String fo = lib.folderOf(id);
                    if (!lib.isArchived(id) && !fo.isEmpty() && lib.isInside(fo, f.id)) inside.add(id);
                }
                archive(inside, true);
            }
            ImGui.separator();
            if (ImGui.menuItem("Delete folder (keeps its projects)")) {
                lib.deleteFolder(f.id);
                save();
                if (folder.equals(f.id)) folder = f.parent;
                say("Deleted folder '" + f.name + "'; its projects moved up.", false);
            }
            ImGui.endPopup();
        }
        if (openNode) {
            for (ProjectLibrary.Folder k : kids) drawFolderNode(k, s);
            ImGui.treePop();
        }
    }

    private void folderDropTarget(String folderId) {
        if (!ImGui.beginDragDropTarget()) return;
        String p = ImGui.acceptDragDropPayload(DRAG_PROJECT);
        if (p != null) {
            List<String> moving = dragged(p);
            for (String id : moving) {
                lib.moveProject(id, folderId);
                if (lib.isArchived(id)) lib.setArchived(id, false);
            }
            save();
            say("Moved " + moving.size() + " project(s) to " + folderLabel(folderId) + ".", false);
        }
        String fo = ImGui.acceptDragDropPayload(DRAG_FOLDER);
        if (fo != null && !fo.equals(folderId)) {
            if (lib.moveFolder(fo, folderId)) {
                save();
            } else {
                say("A folder cannot go into itself.", true);
            }
        }
        ImGui.endDragDropTarget();
    }

    /** The projects a drag carries: all checked ones when the dragged one is checked, else just that one. */
    private List<String> dragged(String id) {
        if (checked.contains(id)) return new ArrayList<>(checked);
        return List.of(id);
    }

    private String folderLabel(String id) {
        if (id == null || id.isEmpty()) return "Unfiled";
        if (EVERYTHING.equals(id)) return "All projects";
        if (ARCHIVE.equals(id)) return "Archive";
        ProjectLibrary.Folder f = lib.folder(id);
        if (f == null) return "?";
        StringBuilder sb = new StringBuilder();
        for (ProjectLibrary.Folder p : lib.path(id)) {
            if (!sb.isEmpty()) sb.append(" / ");
            sb.append(p.name);
        }
        return sb.toString();
    }

    private static int colorOf(String role) {
        try {
            return MubTheme.colorFor(SemanticColor.fromId(role));
        } catch (Throwable t) {
            return UiTheme.ACCENT;
        }
    }

    // ------------------------------------------------------------------ project list

    private List<String> visibleProjects() {
        String q = search.get().trim().toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            boolean arch = lib.isArchived(id);
            if (!q.isEmpty()) {
                Project p = GameProjectRuntime.instance().loadProjectCached(id);
                String hay = (id + " " + (p != null ? p.name : "") + " " + lib.item(id).note).toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) continue;
                if (ARCHIVE.equals(folder) != arch) continue;
                out.add(id);
                continue;
            }
            if (ARCHIVE.equals(folder)) {
                if (arch) out.add(id);
            } else if (!arch && (EVERYTHING.equals(folder) || folder.equals(lib.folderOf(id)))) {
                out.add(id);
            }
        }
        out.sort((a, b) -> {
            boolean sa = lib.peek(a) != null && lib.peek(a).starred;
            boolean sb = lib.peek(b) != null && lib.peek(b).starred;
            if (sa != sb) return sa ? -1 : 1;
            return nameOf(a).compareToIgnoreCase(nameOf(b));
        });
        return out;
    }

    private static String nameOf(String id) {
        Project p = GameProjectRuntime.instance().loadProjectCached(id);
        return p != null && p.name != null && !p.name.isBlank() ? p.name : id;
    }

    private void drawList(float s) {
        List<String> rows = visibleProjects();
        boolean searching = !search.get().isBlank();
        MubWidgets.sectionHeader((searching ? "SEARCH IN " : "") + folderLabel(folder).toUpperCase(Locale.ROOT)
                + "  ·  " + rows.size());
        if (!ARCHIVE.equals(folder) && !EVERYTHING.equals(folder) && !folder.isEmpty() && !searching) {
            List<ProjectLibrary.Folder> kids = lib.children(folder);
            for (int i = 0; i < kids.size(); i++) {
                ProjectLibrary.Folder k = kids.get(i);
                if (i > 0) ImGui.sameLine(0f, 4f * s);
                if (MubWidgets.termButton(k.name + " >##sub_" + k.id, SemanticColor.INK_MUTED)) folder = k.id;
            }
        }

        // bulk actions on checked projects
        if (!checked.isEmpty()) {
            UiTheme.textColored(UiTheme.ACCENT, checked.size() + " checked:");
            ImGui.sameLine(0f, 6f * s);
            if (MubWidgets.termButton("QUEUE ON FLEET##bulkQueue", SemanticColor.CTA)) queue(new ArrayList<>(checked));
            ImGui.sameLine(0f, 4f * s);
            boolean archView = ARCHIVE.equals(folder);
            if (MubWidgets.termButton((archView ? "RESTORE" : "ARCHIVE") + "##bulkArch", SemanticColor.INK_MUTED)) {
                archive(new ArrayList<>(checked), !archView);
            }
            ImGui.sameLine(0f, 4f * s);
            if (MubWidgets.termButton("CLEAR##bulkClear", SemanticColor.INK_MUTED)) checked.clear();
        }

        if (rows.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, searching ? "No project matches." : ARCHIVE.equals(folder)
                    ? "Nothing archived. Drag projects onto Archive, or use ARCHIVE on a project."
                    : ids.isEmpty() ? "No projects in this world yet. Create one in the Projects drawer."
                    : "This folder is empty. Drag projects here from All projects.");
            return;
        }
        int flags = ImGuiTableFlags.RowBg | ImGuiTableFlags.BordersInnerV | ImGuiTableFlags.ScrollY
                | ImGuiTableFlags.SizingStretchProp;
        if (!ImGui.beginTable("##lib_table", 4, flags, 0f, ImGui.getContentRegionAvailY())) return;
        ImGui.tableSetupScrollFreeze(0, 1);
        ImGui.tableSetupColumn("", ImGuiTableColumnFlags.WidthFixed, 22f * s);
        ImGui.tableSetupColumn("Project", ImGuiTableColumnFlags.WidthStretch, 0.50f);
        ImGui.tableSetupColumn("Tasks", ImGuiTableColumnFlags.WidthStretch, 0.14f);
        ImGui.tableSetupColumn("Fleet", ImGuiTableColumnFlags.WidthStretch, 0.36f);
        ImGui.tableHeadersRow();
        String activeId = GameProjectRuntime.instance().activeProject() != null
                ? GameProjectRuntime.instance().activeProject().id : null;
        for (String id : rows) {
            ImGui.pushID("row_" + id);
            ImGui.tableNextRow();
            ImGui.tableSetColumnIndex(0);
            boolean isChecked = checked.contains(id);
            if (ImGui.checkbox("##chk", isChecked)) {
                if (isChecked) checked.remove(id);
                else checked.add(id);
            }
            ImGui.tableSetColumnIndex(1);
            ProjectLibrary.Item it = lib.peek(id);
            String label = (it != null && it.starred ? "* " : "") + nameOf(id)
                    + (id.equals(activeId) ? "   (open)" : "");
            if (ImGui.selectable(label + "##sel", id.equals(selected),
                    imgui.flag.ImGuiSelectableFlags.SpanAllColumns | imgui.flag.ImGuiSelectableFlags.AllowDoubleClick)) {
                selected = id;
                if (ImGui.isMouseDoubleClicked(0)) openInWorkspace(id);
            }
            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(DRAG_PROJECT, id);
                int n = dragged(id).size();
                ImGui.text(n > 1 ? "Move " + n + " projects" : "Move " + nameOf(id));
                ImGui.endDragDropSource();
            }
            if (ImGui.beginPopupContextItem("##rowctx")) {
                selected = id;
                rowMenu(id);
                ImGui.endPopup();
            }
            if (EVERYTHING.equals(folder) || searching) {
                ImGui.sameLine();
                UiTheme.textColored(UiTheme.GUTTER, "  " + folderLabel(lib.folderOf(id)));
            }
            ImGui.tableSetColumnIndex(2);
            Project p = GameProjectRuntime.instance().loadProjectCached(id);
            UiTheme.textColored(UiTheme.DIM, p == null ? "?" : String.valueOf(enabledTasks(p)));
            ImGui.tableSetColumnIndex(3);
            String fleet = fleetStatus(id);
            UiTheme.textColored(fleet.startsWith("#") ? UiTheme.OK : UiTheme.DIM, fleet);
            ImGui.popID();
        }
        ImGui.endTable();
    }

    private void rowMenu(String id) {
        if (ImGui.menuItem("Edit in Job Studio")) {
            setOpen(false);
            JobStudioWindow.openProject(id);
        }
        if (ImGui.menuItem("Open in workspace")) openInWorkspace(id);
        if (ImGui.menuItem("Queue on fleet")) queue(List.of(id));
        if (ImGui.menuItem("Duplicate")) duplicate(id);
        ProjectLibrary.Item it = lib.item(id);
        if (ImGui.menuItem(it.starred ? "Unstar" : "Star (keeps it on top)")) {
            it.starred = !it.starred;
            save();
        }
        if (ImGui.beginMenu("Move to")) {
            moveMenu(List.of(id));
            ImGui.endMenu();
        }
        if (ImGui.menuItem(lib.isArchived(id) ? "Restore from archive" : "Archive")) archive(List.of(id), !lib.isArchived(id));
    }

    private void moveMenu(List<String> projects) {
        if (ImGui.menuItem("Unfiled")) moveAll(projects, ProjectLibrary.ROOT);
        for (ProjectLibrary.Folder f : lib.allFolders()) {
            if (ImGui.menuItem(folderLabel(f.id) + "##mv_" + f.id)) moveAll(projects, f.id);
        }
    }

    private void moveAll(List<String> projects, String folderId) {
        for (String id : projects) lib.moveProject(id, folderId);
        save();
        say("Moved " + projects.size() + " project(s) to " + folderLabel(folderId) + ".", false);
    }

    private static int enabledTasks(Project p) {
        int n = 0;
        if (p.tasks != null) for (ProjectTask t : p.tasks) if (t != null && t.enabled) n++;
        return n;
    }

    /** "#2 in queue · 4/11" while the fleet runs it, "done 12/12", "INCOMPLETE 9/12 (3 failed)", or when it was last queued. */
    private String fleetStatus(String id) {
        FleetClient fc = FleetClient.instance();
        FleetProtocol.FleetSnapshot snap = fc.isConnected() ? fc.snapshot() : null;
        if (snap != null && snap.jobs != null) {
            String best = null;
            for (int i = 0; i < snap.jobs.size(); i++) {
                FleetProtocol.JobSummary j = snap.jobs.get(i);
                if (!id.equalsIgnoreCase(j.projectId)) continue;
                int place = j.queueIndex > 0 ? j.queueIndex : i + 1;
                if ("ACTIVE".equals(j.status) || "PAUSED".equals(j.status)) {
                    return "#" + place + " " + ("PAUSED".equals(j.status) ? "paused" : "in queue") + " · "
                            + j.doneChunks + "/" + j.totalChunks;
                }
                if (best == null) {
                    String how = "CANCELLED".equals(j.status) ? "cancelled " : FleetPanel.incomplete(j) ? "INCOMPLETE " : "done ";
                    best = how + j.doneChunks + "/" + j.totalChunks + (j.failedChunks > 0 ? " (" + j.failedChunks + " failed)" : "");
                }
            }
            if (best != null) return best;
        }
        ProjectLibrary.Item it = lib.peek(id);
        if (it != null && it.lastQueuedAtMs > 0) {
            return "queued " + new SimpleDateFormat("dd.MM. HH:mm", Locale.ROOT).format(new Date(it.lastQueuedAtMs));
        }
        return "-";
    }

    // ------------------------------------------------------------------ detail

    private void drawDetail(float s) {
        if (selected == null || !ids.contains(selected)) {
            UiTheme.textColored(UiTheme.DIM, "Pick a project.");
            UiTheme.textColored(UiTheme.GUTTER, "Double-click opens it in the workspace.");
            UiTheme.textColored(UiTheme.GUTTER, "Right-click a project or folder for more.");
            return;
        }
        String id = selected;
        Project p = GameProjectRuntime.instance().loadProjectCached(id);
        ProjectLibrary.Item it = lib.item(id);
        MubTheme.push(MubTheme.uiBold());
        Widgets.wrapped(UiTheme.FG, nameOf(id));
        ImGui.popFont();
        UiTheme.textColored(UiTheme.GUTTER, id + (it.archived ? "  ·  archived" : ""));
        UiTheme.textColored(UiTheme.DIM, "Folder: " + folderLabel(it.folder));
        if (p != null) {
            UiTheme.textColored(UiTheme.DIM, enabledTasks(p) + " of " + (p.tasks == null ? 0 : p.tasks.size())
                    + " tasks enabled");
        }
        UiTheme.textColored(UiTheme.DIM, "Fleet: " + fleetStatus(id));
        ImGui.separator();

        if (MubWidgets.termButton("OPEN##det_open", SemanticColor.MR)) openInWorkspace(id);
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("QUEUE ON FLEET##det_queue", SemanticColor.CTA)) queue(List.of(id));
        if (ImGui.isItemHovered()) ImGui.setTooltip("Adds it to the end of the fleet queue.");
        if (MubWidgets.termButton("DUPLICATE##det_dup", SemanticColor.INK_MUTED)) duplicate(id);
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton((it.archived ? "RESTORE" : "ARCHIVE") + "##det_arch", SemanticColor.INK_MUTED)) {
            archive(List.of(id), !it.archived);
        }
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton((it.starred ? "UNSTAR" : "STAR") + "##det_star", SemanticColor.INK_MUTED)) {
            it.starred = !it.starred;
            save();
        }
        ImGui.setNextItemWidth(-1f);
        if (ImGui.beginCombo("##det_move", "Move to: " + folderLabel(it.folder))) {
            moveMenuSelectables(id);
            ImGui.endCombo();
        }

        ImGui.spacing();
        UiTheme.textColored(UiTheme.DIM, "Name");
        if (!id.equals(noteFor)) {
            noteFor = id;
            renameBuf.set(nameOf(id));
            noteBuf.set(it.note == null ? "" : it.note);
        }
        ImGui.setNextItemWidth(-60f * s);
        ImGui.inputText("##det_name", renameBuf);
        ImGui.sameLine(0f, 4f * s);
        if (MubWidgets.termButton("SET##det_rename", SemanticColor.INK_MUTED)) {
            if (GameProjectRuntime.instance().renameProject(id, renameBuf.get())) say("Renamed.", false);
        }
        UiTheme.textColored(UiTheme.DIM, "Note");
        if (ImGui.inputTextMultiline("##det_note", noteBuf, -1f, 90f * s)) {
            it.note = noteBuf.get();
        }
        if (ImGui.isItemDeactivatedAfterEdit()) save();

        ImGui.spacing();
        ImGui.separator();
        if (MubWidgets.termButton("DELETE...##det_del", SemanticColor.DANGER)) ImGui.openPopup("##det_delConfirm");
        if (ImGui.beginPopup("##det_delConfirm")) {
            UiTheme.textColored(UiTheme.FG, "Delete '" + nameOf(id) + "'?");
            UiTheme.textColored(UiTheme.DIM, dev.liskov.core.LiskovFs.isInitialized()
                    ? "It goes to the Liskov trash (F8) and can be restored there."
                    : "Liskov is not running: the file is deleted for good.");
            if (MubWidgets.termButton("DELETE##det_delYes", SemanticColor.DANGER)) {
                String err = GameProjectRuntime.instance().trashProject(id);
                if (err != null) {
                    say(err, true);
                } else {
                    say("Deleted '" + id + "'.", false);
                    checked.remove(id);
                    selected = null;
                    reload();
                }
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (MubWidgets.termButton("KEEP##det_delNo", SemanticColor.INK_MUTED)) ImGui.closeCurrentPopup();
            ImGui.endPopup();
        }
    }

    private void moveMenuSelectables(String id) {
        if (ImGui.selectable("Unfiled", lib.folderOf(id).isEmpty())) moveAll(List.of(id), ProjectLibrary.ROOT);
        for (ProjectLibrary.Folder f : lib.allFolders()) {
            if (ImGui.selectable(folderLabel(f.id) + "##mvs_" + f.id, f.id.equals(lib.folderOf(id)))) {
                moveAll(List.of(id), f.id);
            }
        }
    }

    // ------------------------------------------------------------------ actions

    private void openInWorkspace(String id) {
        GameProjectRuntime.instance().selectProject(id);
        ImGuiManager.openShell(Shell.Mode.EDIT);
        Shell.drawer = Shell.Drawer.PROJECTS;
        setOpen(false);
    }

    private void queue(List<String> projects) {
        int ok = 0;
        List<String> errors = new ArrayList<>();
        for (String id : projects) {
            Project p = GameProjectRuntime.instance().loadProjectCached(id);
            String err = ProjectPanel.submitToFleet(p);
            if (err == null) {
                ok++;
                lib.noteQueued(id, "");
            } else {
                errors.add(nameOf(id) + ": " + err);
            }
        }
        save();
        if (errors.isEmpty()) {
            say("Added " + ok + " project(s) to the end of the fleet queue.", false);
            checked.clear();
            FleetPanel.showQueue();
        } else {
            say((ok > 0 ? "Queued " + ok + "; " : "") + String.join(" | ", errors), true);
        }
    }

    private void archive(List<String> projects, boolean archived) {
        for (String id : projects) lib.setArchived(id, archived);
        save();
        checked.removeAll(projects);
        say((archived ? "Archived " : "Restored ") + projects.size() + " project(s).", false);
    }

    private void duplicate(String id) {
        Project copy = GameProjectRuntime.instance().duplicateProject(id, nameOf(id) + " copy");
        if (copy == null) {
            say("Could not duplicate '" + id + "'.", true);
            return;
        }
        reload();
        lib.moveProject(copy.id, lib.folderOf(id));
        save();
        selected = copy.id;
        say("Duplicated as '" + copy.name + "'.", false);
    }
}

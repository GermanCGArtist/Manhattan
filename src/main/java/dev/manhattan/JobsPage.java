package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectLibrary;
import dev.manhattan.project.ProjectTask;
import dev.manhattan.project.TaskQueue;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiTreeNodeFlags;
import imgui.type.ImString;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * The Jobs page: folders on the left, the jobs of the chosen folder in the middle, the chosen job on the right with its
 * sections, steps, base and fleet settings. The folders live in {@link ProjectLibrary}; the job files stay where they are.
 * While a job runs, looking at another one does not open it, because opening a job stops the running one.
 */
final class JobsPage {
    private JobsPage() {}

    private static final String DRAG_JOB = "MANHATTAN_LIB_PROJECT", DRAG_FOLDER = "MANHATTAN_LIB_FOLDER", DRAG_STEP = "MANHATTAN_STEP";
    /** Entries of the folder column that are not folders. */
    private static final String ARCHIVE = "\u0000archive", ALL = "\u0000all", ORDER = "\u0000order";
    private static final String[] COLORS = {"focus", "cta", "mr", "player", "bot", "warn", "meta", "danger"};

    enum View { OVERVIEW, STEP, BASE, FLEET, VITRUVIUS }

    private static ProjectLibrary lib;
    private static String libWorld;
    private static List<String> ids = new ArrayList<>();
    private static String folder = ALL, selected, renameFolder, noteFor, stepId;
    private static View view = View.OVERVIEW;
    private static final Set<String> checked = new LinkedHashSet<>();
    private static final ImString search = new ImString(128), nameBuf = new ImString(128), noteBuf = new ImString(1024), folderBuf = new ImString(96);

    /** Shows one part of the chosen job; for STEP its first step. */
    static void show(View v) {
        Project p = GameProjectRuntime.instance().activeProject();
        if (v == View.STEP && p != null && !p.tasks.isEmpty()) stepId = p.tasks.getFirst().id;
        view = v;
    }

    /** Called when the page opens: job files may have changed on disk. */
    static void shown() {
        try {
            reload();
            Project active = GameProjectRuntime.instance().activeProject();
            if (selected == null && active != null) selected = active.id;
        } catch (Throwable t) {
            Util.warn("jobs-page", "Could not read the jobs: " + t.getMessage());
        }
    }

    /** Opens the page on one job. */
    static void openJob(String id) {
        ImGuiManager.openShell(Shell.Page.JOBS);
        if (ORDER.equals(folder)) folder = ALL;
        select(id);
        view = View.OVERVIEW;
    }

    static void openFleetSettings() {
        ImGuiManager.openShell(Shell.Page.JOBS);
        Project active = GameProjectRuntime.instance().activeProject();
        if (active != null) selected = active.id;
        view = View.FLEET;
    }

    private static void reload() {
        libWorld = GameProjectRuntime.world();
        lib = ProjectLibrary.load(GameProjectRuntime.projectsRoot(), libWorld);
        ids = new ArrayList<>(GameProjectRuntime.instance().projectIds());
        if (lib.prune(ids) > 0) save();
        checked.retainAll(ids);
        if (selected != null && !ids.contains(selected)) selected = null;
        if (!folder.startsWith("\u0000") && !folder.isEmpty() && lib.folder(folder) == null) folder = ALL;
    }

    private static void save() {
        try {
            lib.save();
        } catch (Exception e) {
            say("Could not save the folders: " + e.getMessage(), true);
        }
    }

    private static void say(String msg, boolean error) {
        if (msg != null && !msg.isBlank()) MubWidgets.ToastHost.push(msg, error ? SemanticColor.DANGER : SemanticColor.MR);
    }

    private static void select(String id) {
        if (!id.equals(selected)) {
            view = View.OVERVIEW;
            stepId = null;
        }
        selected = id;
        GameProjectRuntime rt = GameProjectRuntime.instance();
        Project active = rt.activeProject();
        if (!rt.running() && (active == null || !id.equals(active.id))) rt.selectProject(id);
    }

    // ------------------------------------------------------------------ page

    static void render(float x, float w, float h) {
        if (lib == null || !GameProjectRuntime.world().equals(libWorld)) shown();
        Ui.page("jobs", x, w, h, "Jobs", null, JobsPage::actions, () -> {
            if (lib == null) {
                Ui.empty("Jobs are not available", "Join a world first.");
                return;
            }
            float s = Ui.s(), gap = 14f * s, aw = ImGui.getContentRegionAvailX(), ah = ImGui.getContentRegionAvailY();
            float fw = Math.max(150f * s, Math.min(210f * s, aw * 0.15f)), lw = Math.max(240f * s, Math.min(400f * s, aw * 0.28f));
            Ui.tile("##jobFolders", "Folders", fw, ah, () -> Ui.scroll("##jobFoldersS", 0f, () -> folders(s)));
            ImGui.sameLine(0f, gap);
            if (ORDER.equals(folder)) {
                Ui.tile("##jobOrder", "Run order", 0f, ah, () -> Ui.scroll("##jobOrderS", 0f, () -> order(s)));
                return;
            }
            Ui.tile("##jobList", null, lw, ah, () -> list(s));
            ImGui.sameLine(0f, gap);
            Ui.tile("##jobDetail", null, 0f, ah, () -> detail(s));
        });
    }

    private static void actions() {
        ImGui.setNextItemWidth(220f * Ui.s());
        ImGui.inputTextWithHint("##jobSearch", "Search jobs", search);
        Ui.sameLine();
        if (Ui.button("Import##jobImport", Ui.NORMAL)) ImGui.openPopup("##jobImportPop");
        if (ImGui.beginPopup("##jobImportPop")) {
            if (ImGui.menuItem("Capture sheet into the open job")) {
                String res = GameProjectRuntime.instance().importCaptureIntoActive();
                say(res == null || res.isBlank() ? "Took over the capture sheet" : res, false);
            }
            Ui.tooltip("Beds, chests and protected areas captured under Places.");
            if (ImGui.menuItem("From Vitruvius (F6)...") && selected != null) view = View.VITRUVIUS;
            if (ImGui.menuItem("Read the job files again")) reload();
            ImGui.endPopup();
        }
        Ui.sameLine();
        if (Ui.button("New job##jobNew", Ui.PRIMARY)) PhaseEditor.open(null);
    }

    private static void order(float s) {
        GameProjectRuntime rt = GameProjectRuntime.instance();
        if (rt.running()) {
            if (Ui.button("Stop##orderStop", Ui.DANGER)) rt.stopQueue("Stopped on the Jobs page.");
        } else if (Ui.button("Run all##orderRun", Ui.PRIMARY)) {
            say(rt.startLayerQueue(), true);
        }
        Ui.gap(4f);
        ProjectPanel.renderLayersTab(rt, rt.activeProject(), s);
    }

    // ------------------------------------------------------------------ folders

    private static void folders(float s) {
        int archived = 0;
        for (String id : ids) if (lib.isArchived(id)) archived++;
        leaf(ALL, "All jobs", ids.size() - archived);
        for (ProjectLibrary.Folder f : lib.children(ProjectLibrary.ROOT)) folderNode(f);
        int loose = 0;
        for (String id : ids) if (!lib.isArchived(id) && lib.folderOf(id).isEmpty()) loose++;
        if (!lib.allFolders().isEmpty()) {
            leaf(ProjectLibrary.ROOT, "Not in a folder", loose);
            folderDrop(ProjectLibrary.ROOT);
        }
        leaf(ARCHIVE, "Archive", archived);
        if (ImGui.beginDragDropTarget()) {
            String p = ImGui.acceptDragDropPayload(DRAG_JOB);
            if (p != null) archive(dragged(p), true);
            ImGui.endDragDropTarget();
        }
        Ui.gap(8f);
        var queue = GameProjectRuntime.instance().projectQueue();
        leaf(ORDER, "Run order", queue == null ? 0 : queue.snapshot().size());
        Ui.tooltip("Jobs this computer runs one after another.");
        Ui.gap(8f);
        if (renameFolder == null) {
            if (Ui.button("New folder##jobNewFolder", Ui.NORMAL)) newFolder(folder.startsWith("\u0000") ? ProjectLibrary.ROOT : folder);
            return;
        }
        ImGui.setNextItemWidth(-1f);
        boolean done = ImGui.inputText("##folderName", folderBuf, imgui.flag.ImGuiInputTextFlags.EnterReturnsTrue);
        if (done | Ui.button("Rename##folderOk", Ui.PRIMARY)) {
            lib.renameFolder(renameFolder, folderBuf.get());
            save();
            renameFolder = null;
        }
    }

    private static void newFolder(String parent) {
        ProjectLibrary.Folder f = lib.createFolder("New folder", parent);
        save();
        folder = f.id;
        renameFolder = f.id;
        folderBuf.set(f.name);
    }

    private static void leaf(String key, String label, int count) {
        int flags = ImGuiTreeNodeFlags.Leaf | ImGuiTreeNodeFlags.NoTreePushOnOpen | ImGuiTreeNodeFlags.SpanAvailWidth
                | (folder.equals(key) ? ImGuiTreeNodeFlags.Selected : 0);
        ImGui.treeNodeEx("##leaf" + label, flags, label + "  " + count);
        if (ImGui.isItemClicked()) folder = key;
    }

    private static void folderNode(ProjectLibrary.Folder f) {
        List<ProjectLibrary.Folder> kids = lib.children(f.id);
        int flags = ImGuiTreeNodeFlags.OpenOnArrow | ImGuiTreeNodeFlags.SpanAvailWidth | ImGuiTreeNodeFlags.DefaultOpen
                | (kids.isEmpty() ? ImGuiTreeNodeFlags.Leaf : 0) | (folder.equals(f.id) ? ImGuiTreeNodeFlags.Selected : 0);
        float x = ImGui.getCursorScreenPosX(), y = ImGui.getCursorScreenPosY(), h = ImGui.getTextLineHeight();
        boolean open = ImGui.treeNodeEx("##f_" + f.id, flags, "      " + f.name + "  " + lib.countDeep(f.id, ids, false));
        MubWidgets.drawFolderIconAt(ImGui.getWindowDrawList(), x + ImGui.getTreeNodeToLabelSpacing(), y + h * 0.15f, h * 1.1f, h * 0.8f,
                UiTheme.u32(colorOf(f.color)), UiTheme.u32(UiTheme.BORDER_HI));
        if (ImGui.isItemClicked() && !ImGui.isItemToggledOpen()) folder = f.id;
        if (ImGui.beginDragDropSource()) {
            ImGui.setDragDropPayload(DRAG_FOLDER, f.id);
            ImGui.text("Move folder " + f.name);
            ImGui.endDragDropSource();
        }
        folderDrop(f.id);
        if (ImGui.beginPopupContextItem("##fctx_" + f.id)) {
            folderMenu(f);
            ImGui.endPopup();
        }
        if (open) {
            for (ProjectLibrary.Folder k : kids) folderNode(k);
            ImGui.treePop();
        }
    }

    private static void folderMenu(ProjectLibrary.Folder f) {
        if (ImGui.menuItem("New folder inside")) newFolder(f.id);
        if (ImGui.menuItem("Rename")) {
            renameFolder = f.id;
            folderBuf.set(f.name);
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
        if (ImGui.menuItem("Archive all jobs inside")) {
            List<String> inside = new ArrayList<>();
            for (String id : ids) {
                String fo = lib.folderOf(id);
                if (!lib.isArchived(id) && !fo.isEmpty() && lib.isInside(fo, f.id)) inside.add(id);
            }
            archive(inside, true);
        }
        ImGui.separator();
        if (ImGui.menuItem("Delete folder (its jobs stay)")) {
            lib.deleteFolder(f.id);
            save();
            if (folder.equals(f.id)) folder = f.parent;
        }
    }

    private static void folderDrop(String folderId) {
        if (!ImGui.beginDragDropTarget()) return;
        String p = ImGui.acceptDragDropPayload(DRAG_JOB);
        if (p != null) {
            List<String> moving = dragged(p);
            for (String id : moving) if (lib.isArchived(id)) lib.setArchived(id, false);
            move(moving, folderId);
        }
        String fo = ImGui.acceptDragDropPayload(DRAG_FOLDER);
        if (fo != null && !fo.equals(folderId)) {
            if (lib.moveFolder(fo, folderId)) save();
            else say("A folder cannot go into itself", true);
        }
        ImGui.endDragDropTarget();
    }

    /** What a drag carries: every ticked job when the dragged one is ticked, else just that one. */
    private static List<String> dragged(String id) {
        return checked.contains(id) ? new ArrayList<>(checked) : List.of(id);
    }

    private static String folderLabel(String id) {
        if (id == null || id.isEmpty()) return "Not in a folder";
        if (ALL.equals(id)) return "All jobs";
        if (ARCHIVE.equals(id)) return "Archive";
        StringBuilder sb = new StringBuilder();
        for (ProjectLibrary.Folder p : lib.path(id)) sb.append(sb.isEmpty() ? "" : " / ").append(p.name);
        return sb.toString();
    }

    private static int colorOf(String role) {
        try {
            return MubTheme.colorFor(SemanticColor.fromId(role));
        } catch (Throwable t) {
            return UiTheme.ACCENT;
        }
    }

    // ------------------------------------------------------------------ list

    private static String nameOf(String id) {
        Project p = GameProjectRuntime.instance().loadProjectCached(id);
        return p != null && p.name != null && !p.name.isBlank() ? p.name : id;
    }

    private static List<String> visible() {
        String q = search.get().trim().toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            if (ARCHIVE.equals(folder) != lib.isArchived(id)) continue;
            if (q.isEmpty() ? ARCHIVE.equals(folder) || ALL.equals(folder) || folder.equals(lib.folderOf(id))
                    : (id + " " + nameOf(id) + " " + lib.item(id).note).toLowerCase(Locale.ROOT).contains(q)) out.add(id);
        }
        out.sort((a, b) -> starred(a) != starred(b) ? (starred(a) ? -1 : 1) : nameOf(a).compareToIgnoreCase(nameOf(b)));
        return out;
    }

    private static boolean starred(String id) {
        ProjectLibrary.Item it = lib.peek(id);
        return it != null && it.starred;
    }

    private static void list(float s) {
        List<String> rows = visible();
        String title = search.get().isBlank() ? folderLabel(folder) : "Found in all jobs";
        Ui.heading(title + ", " + rows.size());
        if (!checked.isEmpty()) {
            boolean arch = ARCHIVE.equals(folder);
            UiTheme.textColored(UiTheme.ACCENT, checked.size() + " chosen");
            if (Ui.button("Add to fleet queue##bulkQ", Ui.PRIMARY)) queue(new ArrayList<>(checked));
            Ui.flow(arch ? "Restore" : "Archive");
            if (Ui.button((arch ? "Restore" : "Archive") + "##bulkA", Ui.NORMAL)) archive(new ArrayList<>(checked), !arch);
            Ui.flow("Clear");
            if (Ui.button("Clear##bulkC", Ui.GHOST)) checked.clear();
            Ui.gap(4f);
        }
        Ui.scroll("##jobCards", 0f, () -> {
            if (rows.isEmpty()) {
                Ui.empty(search.get().isBlank() ? "No jobs here" : "Nothing found",
                        ARCHIVE.equals(folder) ? "Archived jobs leave every other list. Drag a job onto Archive to put it here."
                                : "Press \"New job\" at the top right, or drag jobs onto this folder.");
                return;
            }
            for (String id : rows) card(id, s);
        });
    }

    private static void card(String id, float s) {
        ImGui.pushID("job_" + id);
        GameProjectRuntime rt = GameProjectRuntime.instance();
        float h = 72f * s, x0 = ImGui.getCursorScreenPosX(), y0 = ImGui.getCursorScreenPosY();
        Ui.Card c = Ui.card("##card", ImGui.getContentRegionAvailX(), h, id.equals(selected), 34f * s);
        if (c.clicked()) select(id);
        if (ImGui.beginDragDropSource()) {
            ImGui.setDragDropPayload(DRAG_JOB, id);
            int n = dragged(id).size();
            ImGui.text(n > 1 ? "Move " + n + " jobs" : "Move " + nameOf(id));
            ImGui.endDragDropSource();
        }
        if (ImGui.beginPopupContextItem("##cardctx")) {
            menu(id);
            ImGui.endPopup();
        }
        String[] st = status(id);
        int col = Integer.parseInt(st[1]);
        float bw = Ui.badgeW(st[0]), tw = c.w() - bw - 60f * s;
        MubTheme.push(MubTheme.uiBold());
        c.dl().addText(x0 + 14f * s, y0 + 9f * s, UiTheme.u32(UiTheme.FG), Widgets.fit((starred(id) ? "* " : "") + nameOf(id), tw));
        ImGui.popFont();
        Ui.badgeAt(c.dl(), x0 + c.w() - bw - 38f * s, y0 + 8f * s, st[0], col);
        int[] pr = rt.projectProgress(id);
        UiTheme.push(UiTheme.small);
        c.dl().addText(x0 + 14f * s, y0 + 32f * s, UiTheme.u32(UiTheme.DIM), Widgets.fit(st[2], c.w() - 56f * s));
        ImGui.popFont();
        double frac = st.length > 3 ? Double.parseDouble(st[3]) : pr[1] == 0 ? 0 : (double) pr[0] / pr[1];
        Ui.barAt(c.dl(), x0 + 14f * s, y0 + 56f * s, c.w() - 28f * s, 5f * s, frac, col == UiTheme.DIM ? UiTheme.OK : col);
        ImGui.setCursorScreenPos(x0 + c.w() - 30f * s, y0 + 24f * s);
        if (ImGui.checkbox("##tick", checked.contains(id)) && !checked.remove(id)) checked.add(id);
        Ui.tooltip("Tick several jobs to queue, move or archive them together.");
        c.done(6f);
        ImGui.popID();
    }

    /** {badge, colour, line below the name[, progress 0..1 of the fleet]} */
    private static String[] status(String id) {
        GameProjectRuntime rt = GameProjectRuntime.instance();
        Project run = rt.runningProject();
        int[] pr = rt.projectProgress(id);
        String steps = pr[0] + " of " + pr[1] + (pr[1] == 1 ? " step done" : " steps done");
        if (rt.running() && run != null && id.equals(run.id)) {
            return new String[]{rt.scheduler().isPaused() ? "Paused" : "Running", "" + (rt.scheduler().isPaused() ? UiTheme.WARN : UiTheme.ACCENT), "On this computer, " + steps};
        }
        FleetProtocol.JobSummary j = fleetJob(id);
        if (j != null) {
            String part = j.doneChunks + " of " + j.totalChunks + " sections" + (j.failedChunks > 0 ? ", " + j.failedChunks + " failed" : "");
            String frac = "" + (j.totalChunks == 0 ? 1.0 : (double) j.doneChunks / j.totalChunks);
            if ("PAUSED".equals(j.status)) return new String[]{"Paused", "" + UiTheme.WARN, "Fleet, " + part, frac};
            if ("ACTIVE".equals(j.status)) return j.claimedChunks > 0 ? new String[]{"Running", "" + UiTheme.ACCENT, "Fleet, " + part, frac}
                    : new String[]{"Waiting", "" + UiTheme.WARN, "Fleet queue, " + part, frac};
            if (!"CANCELLED".equals(j.status)) return FleetPanel.incomplete(j) ? new String[]{"Failed", "" + UiTheme.ERR, "Fleet, " + part, frac}
                    : new String[]{"Done", "" + UiTheme.OK, "Fleet, " + part, frac};
        }
        ProjectLibrary.Item it = lib.peek(id);
        String queued = it == null || it.lastQueuedAtMs <= 0 ? "" : ", last queued " + new SimpleDateFormat("dd.MM. HH:mm", Locale.ROOT).format(new Date(it.lastQueuedAtMs));
        if (pr[1] > 0 && pr[0] >= pr[1]) return new String[]{"Done", "" + UiTheme.OK, steps + queued};
        return new String[]{pr[0] > 0 ? "Stopped" : "Ready", "" + UiTheme.DIM, steps + queued};
    }

    /** The job's entry in the fleet queue: the live one, else the latest finished one. */
    private static FleetProtocol.JobSummary fleetJob(String id) {
        FleetClient fc = FleetClient.instance();
        FleetProtocol.FleetSnapshot snap = fc.isConnected() ? fc.snapshot() : null;
        FleetProtocol.JobSummary best = null;
        if (snap != null && snap.jobs != null) for (FleetProtocol.JobSummary j : snap.jobs) {
            if (!id.equalsIgnoreCase(j.projectId)) continue;
            if ("ACTIVE".equals(j.status) || "PAUSED".equals(j.status)) return j;
            if (best == null) best = j;
        }
        return best;
    }

    private static void menu(String id) {
        if (ImGui.menuItem("Add to the fleet queue")) queue(List.of(id));
        if (ImGui.menuItem("Duplicate")) duplicate(id);
        if (ImGui.menuItem(starred(id) ? "No longer keep at the top" : "Keep at the top")) {
            lib.item(id).starred = !starred(id);
            save();
        }
        if (ImGui.beginMenu("Move to folder")) {
            if (ImGui.menuItem("Not in a folder")) move(List.of(id), ProjectLibrary.ROOT);
            for (ProjectLibrary.Folder f : lib.allFolders()) if (ImGui.menuItem(folderLabel(f.id) + "##mv_" + f.id)) move(List.of(id), f.id);
            ImGui.endMenu();
        }
        if (ImGui.menuItem(lib.isArchived(id) ? "Take out of the archive" : "Archive")) archive(List.of(id), !lib.isArchived(id));
    }

    // ------------------------------------------------------------------ the chosen job

    private static void detail(float s) {
        if (selected == null) {
            Ui.empty("No job chosen", "A job is a piece of work with steps, a base and bots that do it.");
            if (Ui.button("New job##detNew", Ui.PRIMARY)) PhaseEditor.open(null);
            return;
        }
        GameProjectRuntime rt = GameProjectRuntime.instance();
        Project p = rt.loadProjectCached(selected);
        if (p == null) {
            Ui.note("This job's file cannot be read.");
            return;
        }
        p.ensureInitialized();
        Project active = rt.activeProject();
        boolean isOpen = active != null && p.id.equals(active.id);
        if (isOpen) p = active;
        head(rt, p, isOpen, s);
        if (!isOpen) {
            Ui.gap(8f);
            Ui.note("Another job is running on this computer. You can look at this one; opening it to change it stops the running job.");
            if (Ui.button("Stop the running job and open this one##detOpen", Ui.DANGER)) rt.selectProject(p.id);
            Ui.gap(6f);
            Project shown = p;
            Ui.scroll("##detRead", 0f, () -> {
                for (ProjectTask t : shown.tasks) if (t != null) UiTheme.textColored(t.enabled ? UiTheme.FG : UiTheme.DIM, StepEditor.kindName(t.kind) + ": " + t.displayLabel());
            });
            return;
        }
        Project job = p;
        if (view != View.OVERVIEW) {
            if (Ui.button("Back##detBack", Ui.NORMAL)) view = View.OVERVIEW;
            Ui.sameLine();
            MubTheme.push(MubTheme.uiBold());
            ImGui.alignTextToFramePadding();
            ImGui.textUnformatted(switch (view) {
                case BASE -> "Base and survival";
                case FLEET -> "Bots for this job";
                case VITRUVIUS -> "Add from Vitruvius";
                default -> "Step";
            });
            ImGui.popFont();
            Ui.gap(4f);
        }
        Ui.scroll("##detBody_" + view, 0f, () -> {
            switch (view) {
                case OVERVIEW -> overview(rt, job, s);
                case BASE -> ProjectPanel.renderBaseAndSurvivalTab(rt, job, s);
                case FLEET -> ProjectPanel.renderFleetSubmitTab(job, s);
                case VITRUVIUS -> VitruviusImport.draw(ImGui.getContentRegionAvailY() - ImGui.getFrameHeightWithSpacing() * 1.5f, ids -> {
                    if (VitruviusImport.into(job, ids)) {
                        rt.saveActive();
                        view = View.OVERVIEW;
                    }
                });
                case STEP -> step(rt, job);
            }
        });
    }

    private static void head(GameProjectRuntime rt, Project p, boolean isOpen, float s) {
        FleetProtocol.JobSummary j = fleetJob(p.id);
        boolean onFleet = j != null && ("ACTIVE".equals(j.status) || "PAUSED".equals(j.status));
        Project run = rt.runningProject();
        boolean here = rt.running() && run != null && p.id.equals(run.id);
        FleetClient fc = FleetClient.instance();
        boolean canFleet = fc.isConnected() && fc.isEditorAllowed();
        String[] st = status(p.id);
        Ui.heading(p.name == null || p.name.isBlank() ? p.id : p.name, () -> {
            if (here) {
                if (Ui.button("Watch##jw", Ui.NORMAL)) ImGuiManager.openShell(Shell.Page.MONITOR);
                Ui.sameLine();
                if (Ui.button((rt.scheduler().isPaused() ? "Resume" : "Pause") + "##jp", Ui.NORMAL)) {
                    if (rt.scheduler().isPaused()) rt.scheduler().resume();
                    else rt.scheduler().pause();
                }
                Ui.sameLine();
                if (Ui.button("Stop##js", Ui.DANGER)) rt.stopQueue("Stopped on the Jobs page.");
            } else if (onFleet) {
                if (Ui.button("Watch##jw", Ui.NORMAL)) ImGuiManager.openShell(Shell.Page.FLEET);
                if (canFleet) {
                    boolean paused = "PAUSED".equals(j.status);
                    Ui.sameLine();
                    if (Ui.button((paused ? "Resume" : "Pause") + "##jp", Ui.NORMAL)) fc.controlJob(j.jobId, paused ? "resume" : "pause");
                    Ui.sameLine();
                    if (Ui.button("Stop##js", Ui.DANGER)) fc.controlJob(j.jobId, "cancel");
                }
            } else if (isOpen) {
                if (Ui.button("Run here##jr", canFleet ? Ui.NORMAL : Ui.PRIMARY)) say(rt.startQueue(), true);
                Ui.tooltip("This computer's player does the job.");
                if (canFleet) {
                    Ui.sameLine();
                    if (Ui.button("Run on the fleet##jf", Ui.PRIMARY)) queue(List.of(p.id));
                    Ui.tooltip("Adds it to the end of the fleet queue: " + ProjectPanel.fleetSubmitSummary());
                }
            }
            Ui.sameLine();
            if (Ui.button("More##jm", Ui.NORMAL)) {
                nameBuf.set(p.name == null ? "" : p.name);
                ImGui.openPopup("##jobMore");
            }
            more(p.id, s);
        }, "jobhead");
        Ui.badge(st[0], Integer.parseInt(st[1]));
        Ui.sameLine();
        UiTheme.textColored(UiTheme.DIM, st[2]);
        if (canFleet && isOpen && !here) {
            UiTheme.textColored(UiTheme.DIM, "Fleet: " + ProjectPanel.fleetSubmitSummary());
            Ui.sameLine();
            if (ImGui.smallButton("Change##jobFleet")) view = View.FLEET;
        }
        var t = rt.telemetry();
        if (isOpen && t != null && t.lastError() != null && !t.lastError().isBlank()) Widgets.wrapped(UiTheme.ERR, "Last problem: " + Alerts.shorten(t.lastError(), 200));
        int[] pr = rt.projectProgress(p.id);
        double frac = st.length > 3 ? Double.parseDouble(st[3]) : pr[1] == 0 ? 0 : (double) pr[0] / pr[1];
        Widgets.bar(ImGui.getContentRegionAvailX(), 5f * s, frac, UiTheme.ACCENT);
    }

    private static void more(String id, float s) {
        boolean ask = false;
        if (ImGui.beginPopup("##jobMore")) {
            ImGui.setNextItemWidth(220f * s);
            ImGui.inputText("##jobName", nameBuf);
            Ui.sameLine();
            if (Ui.button("Rename##jobRen", Ui.NORMAL) && !nameBuf.get().isBlank()) GameProjectRuntime.instance().renameProject(id, nameBuf.get().trim());
            menu(id);
            var queue = GameProjectRuntime.instance().projectQueue();
            if (queue != null && !queue.contains(id) && ImGui.menuItem("Add to the run order")) GameProjectRuntime.instance().addProjectLayer(id);
            ImGui.separator();
            if (ImGui.menuItem("Delete...")) ask = true;
            ImGui.endPopup();
        }
        if (ask) ImGui.openPopup("##jobDelete");
        if (!ImGui.beginPopup("##jobDelete")) return;
        ImGui.textUnformatted("Delete the job \"" + nameOf(id) + "\"?");
        Ui.note(dev.liskov.core.LiskovFs.isInitialized() ? "It goes to the trash; Files (F8) can restore it." : "The trash is not available: the file is deleted for good.");
        if (Ui.button("Delete##jobDelYes", Ui.DANGER)) {
            String err = GameProjectRuntime.instance().trashProject(id);
            if (err != null) say(err, true);
            selected = null;
            reload();
            ImGui.closeCurrentPopup();
        }
        Ui.sameLine();
        if (Ui.button("Keep it##jobDelNo", Ui.NORMAL)) ImGui.closeCurrentPopup();
        ImGui.endPopup();
    }

    // ------------------------------------------------------------------ overview

    private static void overview(GameProjectRuntime rt, Project p, float s) {
        if (PhaseMonitor.hasSections(p)) {
            Ui.heading("Sections");
            PhaseMonitor.draw(p, rt, Math.max(160f * s, Math.min(420f * s, ImGui.getContentRegionAvailY() * 0.5f)));
            PhaseLocks.controls(p);
            Ui.gap(8f);
        }
        Ui.heading("Steps", () -> {
            int failed = MonitorActions.failedSteps().size();
            if (failed > 0) {
                if (Ui.button("Retry failed (" + failed + ")##stepsRetry", Ui.NORMAL)) MonitorActions.retryFailed();
                Ui.sameLine();
            }
            if (Ui.button("Add step##stepAdd", Ui.NORMAL)) ImGui.openPopup("##stepAddPop");
            if (ImGui.beginPopup("##stepAddPop")) {
                if (ImGui.menuItem("With an area and sections...")) PhaseEditor.open(p.id);
                if (ImGui.menuItem("From Vitruvius (F6)...")) view = View.VITRUVIUS;
                ImGui.separator();
                for (ProjectTask.Kind k : ProjectTask.Kind.values()) {
                    if (ImGui.menuItem(StepEditor.kindName(k) + "##add" + k)) {
                        stepId = StepEditor.add(p, k);
                        view = View.STEP;
                    }
                }
                ImGui.endPopup();
            }
        }, "jobsteps");
        VitruviusImport.dropTarget(ids -> {
            if (VitruviusImport.into(p, ids)) rt.saveActive();
        });
        if (p.tasks.isEmpty()) Ui.note("No steps yet. Add one, or drag schematics here from the Vitruvius scene (F6).");
        steps(rt, p, s);
        Ui.gap(10f);
        Ui.heading("Base and survival", () -> {
            if (Ui.button("Edit##baseEdit", Ui.NORMAL)) view = View.BASE;
        }, "jobbase");
        CampSummary.draw(p);
        Ui.gap(10f);
        Ui.heading("Note");
        ProjectLibrary.Item it = lib.item(p.id);
        if (!p.id.equals(noteFor)) {
            noteFor = p.id;
            noteBuf.set(it.note == null ? "" : it.note);
        }
        if (ImGui.inputTextMultiline("##jobNote", noteBuf, -1f, 70f * s)) it.note = noteBuf.get();
        if (ImGui.isItemDeactivatedAfterEdit()) save();
    }

    private static final class CampSummary {
        static void draw(Project p) {
            var camp = p.campProfileId == null ? null : ProjectPanel.camps().byId(p.campProfileId);
            var pl = p.places;
            int supplies = pl.materialChests.size() + pl.materialAreas.size() + pl.supplyAreas.size();
            Ui.note((camp == null ? "Own settings" : "Base camp " + camp.name) + ": " + (pl.bed == null ? "no bed" : "bed at " + pl.bed[0] + " " + pl.bed[1] + " " + pl.bed[2])
                    + ", " + (pl.hasAnyDumpStorage() ? "a place to unload" : "nowhere to unload") + ", " + (pl.toolChest == null ? "no tool chest" : "a tool chest")
                    + ", " + supplies + " supply places.");
            var sv = p.survival;
            Ui.note("Eats: " + yes(sv.eatEnabled) + ". Sleeps: " + yes(sv.sleepEnabled) + ". Fights mobs: " + yes(sv.defendEnabled)
                    + ". Restocks: " + yes(sv.restockEnabled) + ". Unloads when full: " + yes(sv.dumpEnabled) + ".");
        }

        private static String yes(boolean b) { return b ? "yes" : "no"; }
    }

    private static void steps(GameProjectRuntime rt, Project p, float s) {
        List<UUID> stale = VitruviusImport.changedNodes(p);
        if (!stale.isEmpty()) {
            if (Ui.button("Update changed (" + stale.size() + ")##vitUpdAll", Ui.NORMAL)
                    && VitruviusImport.refresh(p, stale, "what changed in Vitruvius")) rt.saveActive();
            if (ImGui.isItemHovered()) ImGui.setTooltip("Updates every step whose Vitruvius object changed since it was added.");
        }
        int from = -1, to = -1;
        String remove = null;
        for (int i = 0; i < p.tasks.size(); i++) {
            ProjectTask t = p.tasks.get(i);
            if (t == null || t.id == null) continue;
            t.ensureInitialized();
            ImGui.pushID("step_" + t.id);
            float h = 40f * s, moreW = Ui.buttonW("More");
            float x0 = ImGui.getCursorScreenPosX(), y0 = ImGui.getCursorScreenPosY();
            // the card's own click area starts right of the checkbox
            if (ImGui.checkbox("##en", t.enabled)) {
                t.enabled = !t.enabled;
                rt.saveActive();
            }
            Ui.tooltip("Part of the job");
            float off = ImGui.getItemRectSizeX() + 8f * s;
            ImGui.setCursorScreenPos(x0 + off, y0);
            Ui.Card c = Ui.card("##step", ImGui.getContentRegionAvailX(), h, t.id.equals(stepId) && view == View.STEP, moreW + 12f * s);
            if (c.clicked()) {
                stepId = t.id;
                view = View.STEP;
            }
            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(DRAG_STEP, Integer.valueOf(i));
                ImGui.text("Move step " + (i + 1));
                ImGui.endDragDropSource();
            }
            if (ImGui.beginDragDropTarget()) {
                Integer d = ImGui.acceptDragDropPayload(DRAG_STEP);
                if (d != null && d != i) {
                    from = d;
                    to = i;
                }
                ImGui.endDragDropTarget();
            }
            TaskQueue.TaskLedger.State st = rt.taskState(t.id);
            if (st == null) st = TaskQueue.TaskLedger.State.PENDING;
            if (c.hovered()) ImGui.setTooltip(ProjectPanel.taskTooltip(t, st));
            boolean changed = VitruviusImport.link(p, t) == VitruviusJobImporter.SyncStatus.OUT_OF_SYNC;
            String badge = changed ? "Changed in Vitruvius" : StepEditor.words(st.name());
            int col = changed ? UiTheme.WARN : switch (st) {
                case DONE -> UiTheme.OK;
                case FAILED -> UiTheme.ERR;
                case RUNNING -> UiTheme.ACCENT;
                case DEFERRED -> UiTheme.WARN;
                default -> UiTheme.DIM;
            };
            float bw = Ui.badgeW(badge), ty = c.y() + (h - ImGui.getFontSize()) / 2f, tw = c.w() - bw - moreW - 42f * s;
            String label = (i + 1) + ". " + StepEditor.kindName(t.kind) + ": " + t.displayLabel();
            c.dl().addText(c.x() + 12f * s, ty, UiTheme.u32(t.enabled ? UiTheme.FG : UiTheme.DIM), Widgets.fit(label, tw));
            Ui.badgeAt(c.dl(), c.x() + c.w() - moreW - bw - 16f * s, c.y() + 10f * s, badge, col);
            ImGui.setCursorScreenPos(c.x() + c.w() - moreW - 6f * s, c.y() + (h - ImGui.getFrameHeight()) / 2f - 2f * s);
            if (Ui.button("More", Ui.GHOST)) ImGui.openPopup("##stepMore");
            if (ImGui.beginPopup("##stepMore")) {
                if (ImGui.menuItem("Move up", "", false, i > 0)) { from = i; to = i - 1; }
                if (ImGui.menuItem("Move down", "", false, i < p.tasks.size() - 1)) { from = i; to = i + 1; }
                if (ImGui.menuItem("Retry")) rt.retryTask(t.id);
                if (ImGui.menuItem("Skip")) rt.skipTask(t.id);
                if (ImGui.menuItem("Forget its progress")) rt.resetQueue(t.id);
                if (ImGui.menuItem("Forget the progress of all steps")) rt.resetQueue(null);
                ImGui.separator();
                if (ImGui.menuItem("Remove step")) remove = t.id;
                ImGui.endPopup();
            }
            ImGui.setCursorScreenPos(x0, y0 + h + 4f * s);
            ImGui.dummy(1f, 0f);
            ImGui.popID();
        }
        if (from >= 0) rt.moveTask(from, to);
        if (remove != null) rt.removeTask(remove);
    }

    private static void step(GameProjectRuntime rt, Project p) {
        for (ProjectTask t : p.tasks) {
            if (t == null || !t.id.equals(stepId)) continue;
            Ui.heading(StepEditor.kindName(t.kind));
            StepEditor.draw(p, t);
            return;
        }
        view = View.OVERVIEW;
    }

    // ------------------------------------------------------------------ actions

    private static void queue(List<String> jobs) {
        int ok = 0;
        List<String> errors = new ArrayList<>(), stale = new ArrayList<>();
        for (String id : jobs) {
            Project p = GameProjectRuntime.instance().loadProjectCached(id);
            String err = ProjectPanel.submitToFleet(p);
            if (err == null) {
                ok++;
                if (!VitruviusImport.changedNodes(p).isEmpty()) stale.add(nameOf(id));
                lib.noteQueued(id, "");
            } else {
                errors.add(nameOf(id) + ": " + err);
            }
        }
        save();
        if (ok > 0) say("Added " + ok + (ok == 1 ? " job" : " jobs") + " to the fleet queue", false);
        if (!stale.isEmpty()) say("Changed in Vitruvius since it was added, so the queued job has the old state: " + String.join(", ", stale), true);
        if (errors.isEmpty()) checked.clear();
        else say(String.join(" | ", errors), true);
    }

    private static void archive(List<String> jobs, boolean archived) {
        for (String id : jobs) lib.setArchived(id, archived);
        save();
        checked.removeAll(jobs);
    }

    private static void move(List<String> jobs, String folderId) {
        for (String id : jobs) lib.moveProject(id, folderId);
        save();
    }

    private static void duplicate(String id) {
        if (GameProjectRuntime.instance().running()) {
            say("Stop the running job first", true);
            return;
        }
        Project copy = GameProjectRuntime.instance().duplicateProject(id, nameOf(id) + " copy");
        if (copy == null) {
            say("Could not duplicate the job", true);
            return;
        }
        reload();
        lib.moveProject(copy.id, lib.folderOf(id));
        save();
        select(copy.id);
    }
}

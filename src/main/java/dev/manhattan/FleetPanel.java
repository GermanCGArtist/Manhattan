package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetMode;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.fleet.FleetProtocol.BotInfo;
import dev.manhattan.fleet.FleetProtocol.JobSummary;
import dev.manhattan.fleet.FleetWorker;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiTabItemFlags;
import imgui.flag.ImGuiTreeNodeFlags;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.manhattan.Config.cfg;
import static dev.manhattan.UiTheme.*;

/**
 * The Fleet drawer inside {@link Shell} ({@link Shell.Drawer#FLEET}).
 *
 * <p>Since 2.23.0 it shows the server's job list as a real queue: bots take work from the top job first, and a job
 * further down only gets the bots the jobs above it cannot use. Jobs can be dragged (or moved with the arrows) to
 * change the order. "Assign" pins a bot to one job until that job ends; "Queue" sends it back. Every idle bot and
 * every job without a bot says why (from fleet server 0.3.0).
 */
final class FleetPanel {
    private FleetPanel() {}

    private static final String JOB_DRAG_TYPE = "MANHATTAN_FLEET_JOB";

    private enum Tab { QUEUE, WORKERS, SETTINGS }

    private static final ImString tagsInput = new ImString("", 128);
    private static boolean tagsLoaded = false;
    private static Tab tab = Tab.QUEUE;
    private static Tab requestedTab = null;
    private static final ImInt rangeInput = new ImInt(0);
    /** {draggedJobId, targetJobId} of a drop this frame. */
    private static String[] pendingDrop;

    // ------------------------------------------------------------------ entry

    static void render() {
        float s = ImGuiManager.getUiScale();
        FleetClient fc = FleetClient.instance();
        if (!tagsLoaded) {
            tagsLoaded = true;
            tagsInput.set(String.join(", ", cfg.fleetTags));
        }

        drawHeader(fc, s);

        FleetProtocol.FleetSnapshot snap = fc.isConnected() ? fc.snapshot() : null;
        if (snap == null) {
            ImGui.separator();
            drawSettings(fc, s);
            return;
        }

        List<JobSummary> queue = new ArrayList<>();
        List<JobSummary> finished = new ArrayList<>();
        for (JobSummary j : snap.jobs) {
            if ("ACTIVE".equals(j.status) || "PAUSED".equals(j.status)) queue.add(j);
            else finished.add(j);
        }
        int workers = 0;
        for (BotInfo b : snap.bots) if (isWorker(b)) workers++;

        if (ImGui.beginTabBar("##fleetTabs")) {
            if (tabItem("Queue (" + queue.size() + ")###fleetTabQueue", Tab.QUEUE)) {
                drawQueue(fc, snap, queue, finished, s);
                ImGui.endTabItem();
            }
            if (tabItem("Workers (" + workers + ")###fleetTabWorkers", Tab.WORKERS)) {
                drawWorkers(fc, snap, queue, s);
                ImGui.endTabItem();
            }
            if (tabItem("Settings###fleetTabSettings", Tab.SETTINGS)) {
                drawSettings(fc, s);
                ImGui.endTabItem();
            }
            ImGui.endTabBar();
        }
        requestedTab = null;
    }

    private static boolean tabItem(String label, Tab t) {
        int flags = requestedTab == t ? ImGuiTabItemFlags.SetSelected : 0;
        boolean open = ImGui.beginTabItem(label, flags);
        if (open) tab = t;
        return open;
    }

    // ------------------------------------------------------------------ header

    private static void drawHeader(FleetClient fc, float s) {
        boolean connected = fc.isConnected();
        dot(connected ? OK : GUTTER, s);
        ImGui.sameLine(0f, 6f * s);
        if (connected) {
            UiTheme.textColored(FG, "Fleet server" + (fc.worldId().isBlank() ? "" : " · " + fc.worldId()));
        } else {
            UiTheme.textColored(DIM, "No fleet server here (solo world, or the server has no manhattan-fleet-server).");
        }
        ImGui.sameLine(0f, 8f * s);
        MubWidgets.termBadge(fc.mode().label.toUpperCase(Locale.ROOT),
                fc.mode() == FleetMode.LOCAL ? SemanticColor.INK_MUTED : SemanticColor.FOCUS);
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termButton("JOB STUDIO##fleetStudio", SemanticColor.CTA)) JobStudioWindow.toggle();
        if (ImGui.isItemHovered()) ImGui.setTooltip("Create and edit Fleet jobs with Vitruvius drag & drop and Camp Profiles.");
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termButton("JOB LIBRARY##fleetLib", SemanticColor.MR)) JobLibraryWindow.open();
        if (ImGui.isItemHovered()) ImGui.setTooltip("Browse, organise and archive projects, and queue them on the fleet.");
        ImGui.sameLine(0f, 8f * s);
        if (MubWidgets.termButton("ROADS##fleetRoads", SemanticColor.MR)) HarlemWindow.open();
        if (ImGui.isItemHovered()) ImGui.setTooltip("Harlem: create, record and inspect the roads bots travel on.");

        if (connected && fc.mode().canEdit() && !fc.isEditorAllowed()) {
            Widgets.wrapped(WARN, "This server does not let you edit the fleet (needs op level 2 or an 'editors' entry).");
        }
        if (connected && fc.mode().canWork()) {
            FleetWorker w = FleetWorker.instance();
            int pending = fc.pendingReports();
            UiTheme.textColored(pending > 0 ? WARN : DIM, "This bot: " + w.describe()
                    + (pending > 0 ? " · " + pending + " report(s) waiting for the server" : "")
                    + (fc.refusedReports() > 0 ? " · " + fc.refusedReports() + " refused (stale lease)" : "")
                    + (w.stalls() > 0 ? " · " + w.stalls() + " chunk(s) handed back for no progress" : ""));
        }
        if (fc.isSafetyHalted()) {
            Widgets.wrapped(ERR, "SAFETY HALT: " + fc.safetyHaltReason());
            if (Widgets.button("Clear Safety Halt & Resume##fleetClearHalt", 0)) {
                fc.clearSafetyHalt();
                dev.manhattan.project.GameProjectRuntime.instance().clearSafetyHalt();
            }
        } else if (!fc.lastNotice().isBlank()) {
            Widgets.wrapped(fc.lastNoticeError() ? ERR : ACCENT, fc.lastNotice());
        }
    }

    // ------------------------------------------------------------------ queue

    private static void drawQueue(FleetClient fc, FleetProtocol.FleetSnapshot snap, List<JobSummary> queue,
                                  List<JobSummary> finished, float s) {
        boolean editor = fc.isEditorAllowed();
        boolean oldServer = !snap.jobs.isEmpty() && snap.jobs.get(0).queueIndex == 0;
        if (oldServer) {
            Widgets.wrapped(WARN, "This fleet server is older than 0.3.0: it does not run the jobs in this order, keep"
                    + " assigned bots on their job, or say why a bot is idle. Update manhattan-fleet-server.");
        }

        if (editor) {
            if (MubWidgets.termButton("+ ADD JOBS##fleetAddJobs", SemanticColor.CTA)) JobLibraryWindow.open();
            if (ImGui.isItemHovered()) ImGui.setTooltip("Opens the Job Library: pick projects and send them to the end of the queue.");
            if (!queue.isEmpty()) {
                ImGui.sameLine(0f, 6f * s);
                if (Widgets.button("Cancel all##fleetCancelAll", 2)) ImGui.openPopup("##fleetCancelAllConfirm");
                if (ImGui.beginPopup("##fleetCancelAllConfirm")) {
                    UiTheme.textColored(FG, "Cancel all " + queue.size() + " running or paused jobs?");
                    if (Widgets.button("Yes, cancel all##fleetCancelAllYes", 2)) {
                        fc.controlQueue("cancel_all");
                        ImGui.closeCurrentPopup();
                    }
                    ImGui.sameLine();
                    if (Widgets.button("No##fleetCancelAllNo", 0)) ImGui.closeCurrentPopup();
                    ImGui.endPopup();
                }
            }
        }
        UiTheme.textColored(DIM, "Bots take work from the top. A job lower down only gets the bots the jobs above it"
                + " cannot use." + (editor ? " Drag a job by its number to reorder." : ""));
        ImGui.spacing();

        if (queue.isEmpty()) {
            UiTheme.textColored(DIM, "The queue is empty. Add projects with + ADD JOBS (or Projects -> Fleet Submit).");
        }
        pendingDrop = null;
        for (int i = 0; i < queue.size(); i++) drawJobCard(fc, snap, queue, i, editor, s);
        String dragFrom = pendingDrop != null ? pendingDrop[0] : null;
        String dragTo = pendingDrop != null ? pendingDrop[1] : null;
        pendingDrop = null;
        if (dragFrom != null && dragTo != null && !dragFrom.equals(dragTo)) {
            List<String> ids = new ArrayList<>();
            for (JobSummary j : queue) ids.add(j.jobId);
            int to = ids.indexOf(dragTo);
            ids.remove(dragFrom);
            ids.add(Math.max(0, Math.min(ids.size(), to)), dragFrom);
            fc.reorderJobs(ids);
        }

        if (!finished.isEmpty()) {
            ImGui.spacing();
            if (ImGui.collapsingHeader("Finished (" + finished.size() + ")###fleetFinished")) {
                if (editor && Widgets.button("Clear finished##fleetClearDone", 0)) fc.controlQueue("clear_finished");
                if (editor && ImGui.isItemHovered()) ImGui.setTooltip("Removes done and cancelled jobs. INCOMPLETE jobs stay"
                        + " until their failed chunks are retried, or you cancel them.");
                for (JobSummary j : finished) drawFinishedRow(fc, j, editor, s);
            }
        }
    }

    /** One job of the queue; the number, title and progress bar take a dragged job (see {@link #pendingDrop}). */
    private static void drawJobCard(FleetClient fc, FleetProtocol.FleetSnapshot snap, List<JobSummary> queue,
                                    int index, boolean editor, float s) {
        JobSummary job = queue.get(index);
        boolean paused = "PAUSED".equals(job.status);
        boolean working = job.claimedChunks > 0;
        int accent = paused ? WARN : working ? OK : (job.waitingReason != null && !job.waitingReason.isBlank() ? WARN : DIM);

        ImGui.pushID("job_" + job.jobId);
        ImDrawList dl = ImGui.getWindowDrawList();
        float x0 = ImGui.getCursorScreenPosX();
        float y0 = ImGui.getCursorScreenPosY();
        float w = ImGui.getContentRegionAvailX();
        dl.addRectFilled(x0, y0, x0 + 3f * s, y0 + ImGui.getTextLineHeightWithSpacing(), u32(accent));
        ImGui.setCursorScreenPos(x0 + 8f * s, y0);

        // number = drag handle
        int place = job.queueIndex > 0 ? job.queueIndex : index + 1;
        if (editor) {
            // A drag source must be an item with an ID: plain text has none and makes ImGui assert (crash).
            ImGui.pushStyleColor(ImGuiCol.Button, 0);
            ImGui.pushStyleColor(ImGuiCol.Text, u32(index == 0 ? ACCENT : GUTTER));
            ImGui.smallButton("#" + place + "##dragHandle");
            ImGui.popStyleColor(2);
            if (ImGui.isItemHovered()) ImGui.setTooltip("Drag onto another job to move it there.");
            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(JOB_DRAG_TYPE, job.jobId);
                ImGui.text("Move " + job.jobId + " · " + job.projectName);
                ImGui.endDragDropSource();
            }
            dropTarget(job);
        } else {
            UiTheme.textColored(index == 0 ? ACCENT : GUTTER, "#" + place);
        }
        ImGui.sameLine(0f, 6f * s);
        String title = (job.projectName == null || job.projectName.isBlank() ? job.projectId : job.projectName);
        float rightW = editor ? 84f * s : 0f;
        float titleMax = Math.max(60f * s, w - rightW - ImGui.calcTextSizeX("#" + place + "  PAUSED  ") - 50f * s);
        UiTheme.textColored(FG, Widgets.fit(title, titleMax));
        if (editor) dropTarget(job);
        if (ImGui.isItemHovered()) ImGui.setTooltip(job.jobId + " · " + title
                + (job.createdBy != null && !job.createdBy.isBlank() ? "\nsubmitted by " + job.createdBy : ""));
        ImGui.sameLine(0f, 6f * s);
        MubWidgets.termBadge(paused ? "PAUSED" : working ? "WORKING" : "WAITING",
                paused ? SemanticColor.WARN : working ? SemanticColor.CTA : SemanticColor.INK_MUTED);
        if (job.waitForPrevious) {
            ImGui.sameLine(0f, 4f * s);
            MubWidgets.termBadge("AFTER ABOVE", SemanticColor.FOCUS);
            if (ImGui.isItemHovered()) ImGui.setTooltip("Starts only once every job above it is finished.");
        }
        if (editor) {
            ImGui.sameLine(Math.max(ImGui.getCursorPosX(), ImGui.getContentRegionMaxX() - rightW));
            if (ImGui.smallButton("^##up") && index > 0) fc.moveJob(job.jobId, "up");
            if (ImGui.isItemHovered()) ImGui.setTooltip("Move up");
            ImGui.sameLine(0f, 2f * s);
            if (ImGui.smallButton("v##down") && index < queue.size() - 1) fc.moveJob(job.jobId, "down");
            if (ImGui.isItemHovered()) ImGui.setTooltip("Move down");
            ImGui.sameLine(0f, 2f * s);
            if (ImGui.smallButton("...##more")) ImGui.openPopup("##jobMore");
            drawJobMenu(fc, snap, job, s);
        }

        // progress
        ImGui.setCursorScreenPos(x0 + 8f * s, ImGui.getCursorScreenPosY());
        float frac = job.totalChunks > 0 ? (float) job.doneChunks / job.totalChunks : 1f;
        ImGui.pushStyleColor(ImGuiCol.PlotHistogram, u32(paused ? WARN : ACCENT));
        ImGui.progressBar(frac, w - 8f * s, 14f * s, job.doneChunks + "/" + job.totalChunks + " chunks · "
                + job.claimedChunks + " in work" + (job.failedChunks > 0 ? " · " + job.failedChunks + " failed" : ""));
        ImGui.popStyleColor();
        if (editor) dropTarget(job);

        // who works on it, and why nobody does
        ImGui.indent(8f * s);
        List<String> names = new ArrayList<>(job.activeWorkers == null ? List.of() : job.activeWorkers);
        if (job.pinnedWorkers != null) for (String p : job.pinnedWorkers) if (!names.contains(p)) names.add(p);
        if (!names.isEmpty()) {
            UiTheme.textColored(DIM, "Bots:");
            for (String n : names) {
                ImGui.sameLine(0f, 6f * s);
                boolean pinned = job.pinnedWorkers != null && job.pinnedWorkers.contains(n);
                boolean active = job.activeWorkers != null && job.activeWorkers.contains(n);
                UiTheme.textColored(active ? OK : WARN, n + (pinned ? " (assigned)" : ""));
                if (ImGui.isItemHovered()) ImGui.setTooltip(pinned
                        ? "Assigned to this job: works only here until it ends." + (active ? "" : "\nNot holding a chunk right now.")
                        : "Took this job from the queue.");
            }
        }
        if (job.waitingReason != null && !job.waitingReason.isBlank() && !paused) {
            Widgets.wrapped(WARN, "No bot: " + job.waitingReason);
        }
        if (job.failedChunks > 0 && job.failReasons != null && !job.failReasons.isEmpty()) {
            if (ImGui.treeNodeEx("##failed", ImGuiTreeNodeFlags.None, job.failedChunks + " chunk(s) failed - why")) {
                for (String r : job.failReasons) Widgets.wrapped(WARN, r);
                if (editor && Widgets.button("Retry failed chunks##retryFailed", 0)) fc.controlJob(job.jobId, "retry_failed");
                if (editor) {
                    ImGui.sameLine(0f, 6f * s);
                    if (Widgets.button("Failure record##failRecord", 0)) fc.requestFailures(job.jobId);
                    if (ImGui.isItemHovered()) ImGui.setTooltip("Every failed or handed-back chunk with its attempts:\n"
                            + "bot, time, outcome, where it was, its step and its last messages.");
                }
                drawFailureLog(fc, job.jobId, s);
                ImGui.treePop();
            }
        }
        drawRecordingLine(job);

        if (editor) {
            if (paused) {
                if (Widgets.button("Resume##resume", 1)) fc.controlJob(job.jobId, "resume");
            } else if (Widgets.button("Pause##pause", 0)) {
                fc.controlJob(job.jobId, "pause");
            }
            ImGui.sameLine(0f, 6f * s);
            drawAssignCombo(fc, snap, job, s);
            FleetProtocol.AssignmentPolicy a = job.assignment;
            if (a != null && a.mode != FleetProtocol.AssignmentMode.EXPLICIT) {
                ImGui.sameLine(0f, 8f * s);
                ImGui.alignTextToFramePadding();
                UiTheme.textColored(DIM, "max " + a.maxBots);
                if (ImGui.isItemHovered()) ImGui.setTooltip("How many bots from the queue may work on this job at once."
                        + "\nAssigned bots do not count against it. Lowering it lets bots finish their chunk first.");
                ImGui.sameLine(0f, 4f * s);
                if (ImGui.smallButton("-##scaleDown") && a.maxBots > 1) fc.scaleJob(job.jobId, a.maxBots - 1);
                ImGui.sameLine(0f, 2f * s);
                if (ImGui.smallButton("+##scaleUp")) fc.scaleJob(job.jobId, a.maxBots + 1);
                if (a.maxDistance > 0) {
                    ImGui.sameLine(0f, 8f * s);
                    UiTheme.textColored(WARN, "range " + a.maxDistance);
                    if (ImGui.isItemHovered()) ImGui.setTooltip("Only bots within " + a.maxDistance
                            + " blocks of a chunk get it. Set the range to 0 in '...' to let bots come from anywhere.");
                }
            }
        }
        ImGui.unindent(8f * s);

        float y1 = ImGui.getCursorScreenPosY();
        dl.addLine(x0, y1 + 3f * s, x0 + w, y1 + 3f * s, u32(LINE));
        ImGui.dummy(1f, 8f * s);
        ImGui.popID();
    }

    private static void dropTarget(JobSummary job) {
        if (ImGui.beginDragDropTarget()) {
            String payload = ImGui.acceptDragDropPayload(JOB_DRAG_TYPE);
            if (payload != null) pendingDrop = new String[]{payload, job.jobId};
            ImGui.endDragDropTarget();
        }
    }

    private static void drawJobMenu(FleetClient fc, FleetProtocol.FleetSnapshot snap, JobSummary job, float s) {
        if (!ImGui.beginPopup("##jobMore")) return;
        UiTheme.textColored(DIM, job.jobId + " · " + job.projectName);
        ImGui.separator();
        if (ImGui.menuItem("Move to top")) fc.moveJob(job.jobId, "top");
        if (ImGui.menuItem("Move to bottom")) fc.moveJob(job.jobId, "bottom");
        if (ImGui.menuItem("Start only after the jobs above", "", job.waitForPrevious)) {
            fc.setJobWaitForPrevious(job.jobId, !job.waitForPrevious);
        }
        FleetProtocol.AssignmentPolicy a = job.assignment;
        if (a != null && a.mode != FleetProtocol.AssignmentMode.EXPLICIT) {
            ImGui.separator();
            UiTheme.textColored(DIM, "Range (blocks, 0 = any distance)");
            if (ImGui.isWindowAppearing()) rangeInput.set(a.maxDistance);
            ImGui.setNextItemWidth(90f * s);
            ImGui.inputInt("##range", rangeInput, 50, 500);
            ImGui.sameLine();
            if (Widgets.button("Set##setRange", 0)) {
                fc.setJobRange(job.jobId, Math.max(0, rangeInput.get()));
                ImGui.closeCurrentPopup();
            }
        }
        List<String> removable = new ArrayList<>();
        if (job.activeWorkers != null) removable.addAll(job.activeWorkers);
        if (job.pinnedWorkers != null) for (String p : job.pinnedWorkers) if (!removable.contains(p)) removable.add(p);
        if (a != null && a.mode == FleetProtocol.AssignmentMode.EXPLICIT && a.explicitBots != null) {
            for (String b : a.explicitBots) if (b != null && !removable.contains(b)) removable.add(b);
        }
        if (!removable.isEmpty() && ImGui.beginMenu("Take a bot off this job")) {
            for (String name : removable) {
                if (ImGui.menuItem(name)) fc.removeWorkerFromJob(job.jobId, name);
            }
            ImGui.endMenu();
        }
        ImGui.separator();
        int segSec = job.segmentSeconds > 0 ? job.segmentSeconds : 600;
        if (ImGui.menuItem("Record with Flashback", "", job.recordingEnabled)) {
            fc.setJobRecording(job.jobId, !job.recordingEnabled, segSec);
        }
        if (job.recordingEnabled) {
            if (ImGui.menuItem("Start a new recording segment")) fc.rotateJobRecording(job.jobId);
            if (ImGui.menuItem("Hand recording to another bot")) fc.handoffJobRecording(job.jobId, null);
        }
        ImGui.separator();
        ImGui.pushStyleColor(ImGuiCol.Text, u32(ERR));
        boolean cancel = ImGui.menuItem("Cancel job");
        ImGui.popStyleColor();
        if (cancel) fc.controlJob(job.jobId, "cancel");
        ImGui.endPopup();
    }

    /** "Assign bot..." on a job: pins the picked worker to this job. */
    private static void drawAssignCombo(FleetClient fc, FleetProtocol.FleetSnapshot snap, JobSummary job, float s) {
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.beginCombo("##assignBot", "Assign bot...")) {
            boolean any = false;
            for (BotInfo bot : snap.bots) {
                if (!isWorker(bot) || bot.name == null || bot.name.isBlank()) continue;
                if (job.jobId.equals(bot.pinnedJobId)) continue;
                any = true;
                String where = bot.pinnedJobId != null ? " (assigned to " + bot.pinnedJobId + ")"
                        : bot.activeChunkKey != null && bot.activeJobId != null ? " (on " + bot.activeJobId + ")" : "";
                String lbl = bot.name + where + (bot.online ? "" : " (offline)") + (bot.held ? " (held)" : "");
                if (ImGui.selectable(lbl + "##asg_" + bot.name)) {
                    if (bot.uuid != null && !bot.uuid.isBlank()) fc.pinWorker(bot.uuid, job.jobId);
                    else fc.addWorkerToJob(job.jobId, bot.name);
                }
            }
            if (!any) UiTheme.textColored(DIM, "Every worker is already assigned here.");
            ImGui.endCombo();
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("The bot drops what it does now and works only on this job"
                + " until the job ends (or you send it back to the queue in Workers).");
    }

    private static void drawRecordingLine(JobSummary job) {
        if (!job.recordingEnabled && (job.activeRecorders == null || job.activeRecorders.isEmpty())) return;
        int segSec = job.segmentSeconds > 0 ? job.segmentSeconds : 600;
        if (job.activeRecorders != null && !job.activeRecorders.isEmpty()) {
            StringBuilder t = new StringBuilder("Recording: ");
            for (int i = 0; i < job.activeRecorders.size(); i++) {
                FleetProtocol.ActiveRecorderSummary ar = job.activeRecorders.get(i);
                if (i > 0) t.append(", ");
                t.append(ar.botName != null ? ar.botName : "?").append(" #").append(ar.segmentSeq)
                        .append(String.format(Locale.ROOT, " (%02d:%02d/%02d:00)", ar.elapsedSec / 60, ar.elapsedSec % 60, segSec / 60));
            }
            UiTheme.textColored(ERR, t.toString());
        } else if ("ACTIVE".equals(job.status)) {
            UiTheme.textColored(DIM, "Recording on: waits for a worker with Flashback.");
        }
    }

    /**
     * A job that ended with FAILED chunks: the server says INCOMPLETE (fleet server 0.8.0+); an older server still says
     * DONE, so its failed count decides. Such a job is not finished - work is left standing until its chunks are retried.
     */
    static boolean incomplete(JobSummary job) {
        return "INCOMPLETE".equals(job.status) || ("DONE".equals(job.status) && job.failedChunks > 0);
    }

    private static void drawFinishedRow(FleetClient fc, JobSummary job, boolean editor, float s) {
        ImGui.pushID("fin_" + job.jobId);
        boolean failed = job.failedChunks > 0;
        boolean cancelled = "CANCELLED".equals(job.status);
        boolean incomplete = !cancelled && incomplete(job);
        dot(cancelled ? GUTTER : failed ? WARN : OK, s);
        ImGui.sameLine(0f, 6f * s);
        UiTheme.textColored(cancelled ? DIM : FG, job.projectName + "  ");
        ImGui.sameLine(0f, 0f);
        if (incomplete) {
            UiTheme.textColored(WARN, "INCOMPLETE · " + job.doneChunks + "/" + job.totalChunks + " done, "
                    + job.failedChunks + " failed");
        } else {
            UiTheme.textColored(DIM, cancelled ? "cancelled · " + job.doneChunks + "/" + job.totalChunks
                    : "done · " + job.totalChunks + " chunks");
        }
        if (failed && job.failReasons != null && !job.failReasons.isEmpty() && ImGui.isItemHovered()) {
            ImGui.setTooltip(String.join("\n", job.failReasons));
        }
        if (editor && failed && !cancelled) {
            ImGui.sameLine(0f, 8f * s);
            if (ImGui.smallButton("Retry failed##retry")) fc.controlJob(job.jobId, "retry_failed");
        }
        if (editor && failed) {
            ImGui.sameLine(0f, 6f * s);
            boolean open = job.jobId.equals(openFailureJob);
            if (ImGui.smallButton((open ? "Hide why" : "Why?") + "##why")) {
                if (open) {
                    openFailureJob = null;
                } else {
                    openFailureJob = job.jobId;
                    fc.requestFailures(job.jobId);
                }
            }
            if (job.jobId.equals(openFailureJob)) {
                ImGui.indent(14f * s);
                drawFailureLog(fc, job.jobId, s);
                ImGui.unindent(14f * s);
            }
        }
        ImGui.popID();
    }

    /** The finished job whose failure record is open below its row. */
    private static String openFailureJob;
    private static String failureSaveNote = "";

    /** A job's failure record from the server, grouped by category; each chunk opens to its attempts. */
    private static void drawFailureLog(dev.manhattan.fleet.FleetClient fc, String jobId, float s) {
        dev.manhattan.fleet.FleetProtocol.FailureLog log = fc.failureLog(jobId);
        if (log == null) return;
        ImGui.pushID("flog_" + jobId);
        UiTheme.textColored(DIM, "Record: " + log.failedChunks + " failed, " + log.retryingChunks
                + " handed back at least once (" + dev.manhattan.fleet.FailureReport.duration(
                        Math.max(0L, System.currentTimeMillis() - log.generatedAtMs)) + " old)");
        if (Widgets.button("Refresh##flRefresh", 3)) fc.requestFailures(jobId);
        ImGui.sameLine(0f, 6f * s);
        if (Widgets.button("Copy report##flCopy", 0)) {
            String text = dev.manhattan.fleet.FailureReport.format(log);
            boolean copied = Clipboard.set(text);
            try {
                java.nio.file.Path file = dev.manhattan.fleet.FailureReport.save(log,
                        net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("manhattan-failures"));
                failureSaveNote = (copied ? "Copied, and saved to " : "Could not copy; saved to ") + file.getFileName() + " (manhattan-failures folder).";
            } catch (Exception e) {
                failureSaveNote = (copied ? "Copied" : "Could not copy") + " (could not save: " + e.getMessage() + ").";
            }
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Copies the whole record as text and saves it under\n"
                + "<game dir>/manhattan-failures/ - paste it into a bug report or a chat with Claude.");
        if (!failureSaveNote.isBlank()) UiTheme.textColored(DIM, failureSaveNote);
        if (log.chunks == null || log.chunks.isEmpty()) {
            UiTheme.textColored(DIM, "Nothing recorded yet (chunks that failed before this server version have no attempts).");
        }
        for (var group : dev.manhattan.fleet.FailureReport.byCategory(log).entrySet()) {
            long failedHere = group.getValue().stream().filter(c -> "FAILED".equals(c.state)).count();
            String head = group.getKey() + " · " + group.getValue().size() + " chunk(s)"
                    + (failedHere > 0 ? ", " + failedHere + " failed" : "");
            if (!ImGui.treeNodeEx("##cat_" + group.getKey(), ImGuiTreeNodeFlags.None, head)) continue;
            for (dev.manhattan.fleet.FleetProtocol.ChunkFailure c : group.getValue()) {
                String line = c.chunkKey + " · " + c.state + " · " + c.tries + (c.tries == 1 ? " try" : " tries")
                        + (c.reason == null || c.reason.isBlank() ? "" : " · " + c.reason);
                if (!ImGui.treeNodeEx("##ch_" + c.chunkKey, ImGuiTreeNodeFlags.None, line)) continue;
                if (c.attempts == null || c.attempts.isEmpty()) {
                    UiTheme.textColored(DIM, "No attempts recorded (failed before the server kept them).");
                }
                int i = 0;
                for (dev.manhattan.fleet.FleetProtocol.Attempt a : c.attempts) {
                    i++;
                    boolean bad = !"DONE".equals(a.outcome);
                    Widgets.wrapped(bad ? WARN : OK, dev.manhattan.fleet.FailureReport.attemptLine(a));
                    if (a.events != null && !a.events.isEmpty()
                            && ImGui.treeNodeEx("##ev_" + i, ImGuiTreeNodeFlags.None, "last messages (" + a.events.size() + ")")) {
                        for (String e : a.events) Widgets.wrapped(DIM, e);
                        ImGui.treePop();
                    }
                }
                ImGui.treePop();
            }
            ImGui.treePop();
        }
        ImGui.popID();
    }

    // ------------------------------------------------------------------ workers

    private static void drawWorkers(FleetClient fc, FleetProtocol.FleetSnapshot snap, List<JobSummary> queue, float s) {
        boolean editor = fc.isEditorAllowed();
        if (snap.designatedSleeperName != null && !snap.designatedSleeperName.isBlank()) {
            UiTheme.textColored(DIM, "Sleeps for the fleet tonight: " + snap.designatedSleeperName);
        }
        List<String> editors = new ArrayList<>();
        boolean anyWorker = false;
        for (BotInfo bot : snap.bots) {
            if (!isWorker(bot)) {
                if (bot.online) editors.add(bot.name);
                continue;
            }
            anyWorker = true;
            drawWorkerRow(fc, bot, queue, editor, s);
        }
        if (!anyWorker) UiTheme.textColored(DIM, "No worker has connected yet. Switch a bot to Worker in Settings.");
        if (!editors.isEmpty()) {
            ImGui.spacing();
            UiTheme.textColored(DIM, "Editors online: " + String.join(", ", editors));
        }
    }

    private static void drawWorkerRow(FleetClient fc, BotInfo bot, List<JobSummary> queue, boolean editor, float s) {
        ImGui.pushID("bot_" + (bot.uuid != null ? bot.uuid : bot.name));
        boolean working = bot.activeChunkKey != null && !bot.activeChunkKey.isBlank();
        boolean pinned = bot.pinnedJobId != null && !bot.pinnedJobId.isBlank();
        String idle = bot.idleReason == null ? "" : bot.idleReason;
        int col = !bot.online ? GUTTER : bot.inDanger ? ERR : bot.held ? WARN : working ? OK : (idle.isBlank() ? DIM : WARN);

        dot(col, s);
        ImGui.sameLine(0f, 6f * s);
        UiTheme.textColored(bot.online ? FG : DIM, bot.name);
        ImGui.sameLine(0f, 6f * s);
        String state = !bot.online ? "OFFLINE" : bot.held ? "HELD" : "DEAD".equals(bot.phase) ? "DEAD"
                : working ? "WORKING" : "IDLE";
        MubWidgets.termBadge(state, switch (state) {
            case "WORKING" -> SemanticColor.CTA;
            case "HELD", "IDLE" -> SemanticColor.WARN;
            case "DEAD" -> SemanticColor.DANGER;
            default -> SemanticColor.INK_MUTED;
        });
        if (pinned) {
            ImGui.sameLine(0f, 4f * s);
            MubWidgets.termBadge("ASSIGNED " + bot.pinnedJobId, SemanticColor.FOCUS);
            if (ImGui.isItemHovered()) ImGui.setTooltip("Works only on " + bot.pinnedJobId + " until it ends.");
        }
        if (bot.hasFlashback) {
            ImGui.sameLine(0f, 4f * s);
            boolean rec = bot.recordingJobId != null && !bot.recordingJobId.isBlank();
            MubWidgets.termBadge(rec ? "REC" : "FB", rec ? SemanticColor.DANGER : SemanticColor.INK_MUTED);
        }
        if (bot.online) {
            ImGui.sameLine(0f, 8f * s);
            UiTheme.textColored(bot.health < 10 ? ERR : DIM, String.format(Locale.ROOT, "HP %.0f  food %d  free %d",
                    bot.health, bot.food, bot.freeSlots));
        }

        ImGui.indent(14f * s);
        if (working) {
            JobSummary j = find(queue, bot.activeJobId);
            UiTheme.textColored(DIM, "On " + bot.activeJobId + (j != null ? " · " + j.projectName : "")
                    + " · chunk " + bot.activeChunkKey);
        }
        String doing = bot.step == null ? "" : bot.step;
        if (bot.online && !doing.isBlank()) Widgets.wrapped(FG, "Doing: " + doing);
        if (bot.online && !working && !bot.held && !idle.isBlank()) Widgets.wrapped(WARN, "Why idle: " + idle);
        if (bot.alertSummary != null && !bot.alertSummary.isBlank()) Widgets.wrapped(WARN, bot.alertSummary);

        if (editor && bot.uuid != null && !bot.uuid.isBlank()) {
            ImGui.setNextItemWidth(170f * s);
            String preview = pinned ? "Assigned: " + bot.pinnedJobId : "Takes from the queue";
            if (ImGui.beginCombo("##assign", preview)) {
                if (ImGui.selectable("Queue (top job first)##asgQueue", !pinned)) fc.unpinWorker(bot.uuid);
                for (JobSummary j : queue) {
                    String lbl = "#" + (j.queueIndex > 0 ? j.queueIndex : queue.indexOf(j) + 1) + " " + j.jobId + " · " + j.projectName;
                    if (ImGui.selectable(lbl + "##asg_" + j.jobId, j.jobId.equals(bot.pinnedJobId))) {
                        fc.pinWorker(bot.uuid, j.jobId);
                    }
                }
                ImGui.endCombo();
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Assign: the bot drops its chunk and works only on that job until"
                    + " it ends; it survives deaths and reconnects. Queue: it takes work from the top of the queue.");
            ImGui.sameLine(0f, 6f * s);
            if (bot.held) {
                if (Widgets.button("Resume##resume", 1)) fc.controlWorker(bot.uuid, "resume", null);
            } else {
                if (Widgets.button("Hold##hold", 0)) fc.controlWorker(bot.uuid, "stop", null);
                if (ImGui.isItemHovered()) ImGui.setTooltip("Stops the bot and gives it no work until Resume.");
                if (working) {
                    ImGui.sameLine(0f, 4f * s);
                    if (Widgets.button("Release chunk##release", 3)) fc.controlWorker(bot.uuid, "release", null);
                    if (ImGui.isItemHovered()) ImGui.setTooltip("Gives the chunk back to the queue; the bot claims again.");
                }
            }
            boolean hasError = "HALTED".equals(bot.phase) || (bot.alertSummary != null && !bot.alertSummary.isBlank())
                    || doing.startsWith("cooling down");
            if (bot.online && hasError && fc.canClearErrorsRemotely()) {
                ImGui.sameLine(0f, 4f * s);
                if (Widgets.button("Clear errors##clearErrors", 0)) fc.controlWorker(bot.uuid, "clear_errors", null);
                if (ImGui.isItemHovered()) ImGui.setTooltip("Clears the bot's safety halt, last error and cooldown so"
                        + " it takes work again. A held bot stays held. A halt comes back if its cause is still there.");
            }
        }
        ImGui.unindent(14f * s);
        ImGui.spacing();
        ImGui.popID();
    }

    // ------------------------------------------------------------------ settings

    private static void drawSettings(FleetClient fc, float s) {
        Widgets.label("This client");
        FleetMode current = fc.mode();
        for (FleetMode m : FleetMode.values()) {
            if (ImGui.radioButton(m.label + "##fleetMode_" + m.name(), m == current)) {
                fc.setMode(m);
                cfg.fleetMode = m.name();
                Config.save();
            }
            if (m != FleetMode.BOTH) ImGui.sameLine();
        }
        UiTheme.textColored(DIM, switch (current) {
            case LOCAL -> "Solo: runs local scripts and projects only.";
            case EDITOR -> "Editor: submits and steers jobs; the bots keep working after you log off.";
            case WORKER -> "Worker: takes chunks from the fleet queue by itself.";
            case BOTH -> "Editor + Worker: steers jobs and takes chunks.";
        });

        if (current.canWork()) {
            ImGui.spacing();
            UiTheme.textColored(DIM, "Pool tags (comma-separated)");
            ImGui.setNextItemWidth(220f * s);
            ImGui.inputText("##fleetTags", tagsInput);
            ImGui.sameLine();
            if (Widgets.button("Apply##fleetTagsApply", 0)) {
                List<String> parsed = new ArrayList<>();
                for (String part : tagsInput.get().split(",")) {
                    String t = part.trim();
                    if (!t.isBlank()) parsed.add(t);
                }
                fc.setTags(parsed);
                cfg.fleetTags = parsed;
                Config.save();
            }
            ImInt stall = new ImInt(cfg.fleetStallMinutes);
            ImGui.setNextItemWidth(90f * s);
            if (ImGui.inputInt("Hand a chunk back after N min without progress (0 = never)##fleetStall", stall)) {
                cfg.fleetStallMinutes = Math.max(0, Math.min(240, stall.get()));
                Config.save();
            }
        }

        ImGui.spacing();
        Widgets.label("3D overlay");
        ImBoolean overlayOn = new ImBoolean(cfg.showWorldOverlay);
        if (ImGui.checkbox("3D Overlay##fleetOverlay", overlayOn)) {
            cfg.showWorldOverlay = overlayOn.get();
            Config.save();
        }
        ImGui.sameLine(0f, 8f * s);
        ImBoolean probOnly = new ImBoolean(cfg.showOverlayProblemsOnly);
        if (ImGui.checkbox("Problems only##fleetProbOnly", probOnly)) {
            cfg.showOverlayProblemsOnly = probOnly.get();
            Config.save();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Widgets.button("Check base##fleetCheckBase", 0)) WorldOverlay.checkReport().forEach(Util::msg);
        ProjectPanel.renderOverlayElementsSection("fleet", s);
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isWorker(BotInfo b) {
        return "WORKER".equalsIgnoreCase(b.mode) || "BOTH".equalsIgnoreCase(b.mode);
    }

    private static JobSummary find(List<JobSummary> jobs, String id) {
        if (id == null) return null;
        for (JobSummary j : jobs) if (id.equals(j.jobId)) return j;
        return null;
    }

    private static void dot(int rgb, float s) {
        float r = 4f * s;
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        float h = ImGui.getTextLineHeight();
        ImGui.getWindowDrawList().addCircleFilled(x + r, y + h * 0.5f, r, u32(rgb));
        ImGui.dummy(r * 2f, h);
    }

    /** Opens the Queue tab (used by the Job Library after queueing projects). */
    static void showQueue() {
        requestedTab = Tab.QUEUE;
    }
}

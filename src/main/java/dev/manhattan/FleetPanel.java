package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetMode;
import dev.manhattan.fleet.FleetProtocol;
import imgui.ImGui;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;

import static dev.manhattan.Config.cfg;
import static dev.manhattan.UiTheme.*;

/**
 * Multi-Bot Fleet drawer rendered inside {@link Shell} when {@link Shell.Drawer#FLEET} is open.
 * Allows switching client mode ({@code LOCAL}/{@code EDITOR}/{@code WORKER}/{@code BOTH}),
 * configuring worker pool tags, inspecting connected bots, and controlling server-side fleet jobs.
 */
final class FleetPanel {
    private FleetPanel() {}

    private static final ImString tagsInput = new ImString("", 128);
    private static boolean tagsLoaded = false;

    static void render() {
        float s = ImGuiManager.getUiScale();
        FleetClient fc = FleetClient.instance();

        if (!tagsLoaded) {
            tagsLoaded = true;
            tagsInput.set(String.join(", ", cfg.fleetTags));
        }

        // 1. Connection Status
        if (fc.isConnected()) {
            UiTheme.textColored(OK, "Connected to Fleet Server"
                    + (fc.worldId().isBlank() ? "" : " (" + fc.worldId() + ")"));
            if (fc.mode().canEdit() && !fc.isEditorAllowed()) {
                UiTheme.textColored(WARN, "Not authorized as Editor on this server (need op >= 2 or whitelist).");
            }
            if (fc.mode().canWork()) {
                int pending = fc.pendingReports();
                UiTheme.textColored(pending > 0 ? WARN : DIM, "Worker: "
                        + dev.manhattan.fleet.FleetWorker.instance().describe()
                        + (pending > 0 ? " · " + pending + " report(s) waiting for the server" : "")
                        + (fc.refusedReports() > 0 ? " · " + fc.refusedReports() + " refused (stale lease)" : ""));
            }
        } else {
            UiTheme.textColored(DIM, "Not connected to a Fleet Server (solo/local server or mod not installed).");
        }

        if (fc.isSafetyHalted()) {
            UiTheme.textColored(ERR, "SAFETY HALT: " + fc.safetyHaltReason());
            if (Widgets.button("Clear Safety Halt & Resume##fleetClearHalt", 0)) {
                fc.clearSafetyHalt();
                dev.manhattan.project.GameProjectRuntime.instance().clearSafetyHalt();
            }
        } else if (!fc.lastNotice().isBlank()) {
            UiTheme.textColored(fc.lastNoticeError() ? ERR : ACCENT, fc.lastNotice());
        }

        // World Overlay quick controls (for both Editors and Worker bots)
        imgui.type.ImBoolean overlayOn = new imgui.type.ImBoolean(cfg.showWorldOverlay);
        if (ImGui.checkbox("3D Overlay##fleetOverlay", overlayOn)) {
            cfg.showWorldOverlay = overlayOn.get();
            Config.save();
        }
        ImGui.sameLine(0f, 8f * s);
        imgui.type.ImBoolean probOnly = new imgui.type.ImBoolean(cfg.showOverlayProblemsOnly);
        if (ImGui.checkbox("Problems Only##fleetProbOnly", probOnly)) {
            cfg.showOverlayProblemsOnly = probOnly.get();
            Config.save();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Widgets.button("Check Base##fleetCheckBase", 0)) {
            WorldOverlay.checkReport().forEach(Util::msg);
        }
        ProjectPanel.renderOverlayElementsSection("fleet", s);

        ImGui.separator();

        // 2. Client Mode Selector
        Widgets.label("Client Mode");
        FleetMode current = fc.mode();
        for (FleetMode m : FleetMode.values()) {
            boolean selected = (m == current);
            if (ImGui.radioButton(m.label + "##fleetMode_" + m.name(), selected)) {
                fc.setMode(m);
                cfg.fleetMode = m.name();
                Config.save();
            }
            if (m != FleetMode.BOTH) {
                ImGui.sameLine();
            }
        }
        UiTheme.textColored(DIM, switch (current) {
            case LOCAL -> "Solo mode: runs local scripts/projects only.";
            case EDITOR -> "Editor only: submits/monitors jobs; bots keep working even after you log off.";
            case WORKER -> "Worker: claims chunks from the Fleet Server automatically.";
            case BOTH -> "Editor + Worker: can submit jobs and also claim chunks.";
        });

        // 3. Worker Tags / Pool
        if (current.canWork()) {
            ImGui.spacing();
            Widgets.label("Worker Pool Tags (comma-separated)");
            ImGui.setNextItemWidth(220f * s);
            ImGui.inputText("##fleetTags", tagsInput);
            ImGui.sameLine();
            if (Widgets.button("Apply##fleetTagsApply", 0)) {
                List<String> parsed = new ArrayList<>();
                for (String part : tagsInput.get().split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isBlank()) parsed.add(trimmed);
                }
                fc.setTags(parsed);
                cfg.fleetTags = parsed;
                Config.save();
            }
        }

        if (!fc.isConnected()) {
            return;
        }

        FleetProtocol.FleetSnapshot snap = fc.snapshot();
        if (snap == null) return;

        // 4. Connected Bots Roster
        ImGui.separator();
        String sleepInfo = snap.designatedSleeperName != null && !snap.designatedSleeperName.isBlank()
                ? "   |   Sleeper: " + snap.designatedSleeperName
                : "";
        Widgets.label("Fleet Roster (" + snap.bots.size() + ")" + sleepInfo);

        if (snap.bots.isEmpty()) {
            UiTheme.textColored(DIM, "No fleet clients registered yet.");
        } else {
            List<FleetProtocol.JobSummary> activeJobs = new ArrayList<>();
            for (FleetProtocol.JobSummary j : snap.jobs) {
                if ("ACTIVE".equals(j.status)) activeJobs.add(j);
            }
            for (FleetProtocol.BotInfo bot : snap.bots) {
                ImGui.pushID("bot_" + (bot.uuid != null ? bot.uuid : bot.name));
                int col = !bot.online ? DIM : (bot.inDanger ? ERR : (bot.held ? WARN : OK));
                String tagStr = (bot.tags != null && !bot.tags.isEmpty()) ? " [" + String.join(",", bot.tags) + "]" : "";
                String workStr = bot.held ? " (HELD)"
                        : (bot.activeJobId != null ? " -> " + bot.activeJobId + " (" + bot.activeChunkKey + ")" : " (" + bot.phase + ")");
                String fbStr = bot.hasFlashback
                        ? (bot.recordingJobId != null && !bot.recordingJobId.isBlank()
                                ? " [FB REC " + bot.recordingJobId + "]"
                                : " [FB]")
                        : "";
                UiTheme.textColored(col, (bot.online ? "[ON] " : "[OFF] ") + bot.name + " [" + bot.mode + "]" + tagStr + fbStr + workStr);
                if (bot.alertSummary != null && !bot.alertSummary.isBlank()) {
                    UiTheme.textColored(WARN, "   Alert: " + bot.alertSummary);
                }
                boolean isWorker = "WORKER".equalsIgnoreCase(bot.mode) || "BOTH".equalsIgnoreCase(bot.mode);
                if (fc.isEditorAllowed() && isWorker && bot.uuid != null && !bot.uuid.isBlank()) {
                    ImGui.indent(14f * s);
                    if (bot.held) {
                        if (ImGui.smallButton("Resume##botResume")) {
                            fc.controlWorker(bot.uuid, "resume", null);
                        }
                    } else {
                        if (ImGui.smallButton("Stop / Hold##botStop")) {
                            fc.controlWorker(bot.uuid, "stop", null);
                        }
                        if (bot.activeJobId != null) {
                            ImGui.sameLine(0f, 4f * s);
                            if (ImGui.smallButton("Release Chunk##botRel")) {
                                fc.controlWorker(bot.uuid, "release", null);
                            }
                        }
                    }
                    if (!activeJobs.isEmpty()) {
                        ImGui.sameLine(0f, 6f * s);
                        ImGui.setNextItemWidth(150f * s);
                        if (ImGui.beginCombo("##botAssign", "Assign to job...")) {
                            for (FleetProtocol.JobSummary aj : activeJobs) {
                                String lbl = aj.jobId + " · " + aj.projectName;
                                if (ImGui.selectable(lbl + "##asgn_" + aj.jobId, aj.jobId.equals(bot.activeJobId))) {
                                    fc.controlWorker(bot.uuid, "reassign", aj.jobId);
                                }
                            }
                            ImGui.endCombo();
                        }
                    }
                    ImGui.unindent(14f * s);
                }
                ImGui.popID();
            }
        }

        // 5. Server Job Queue
        ImGui.separator();
        Widgets.label("Server Job Queue (" + snap.jobs.size() + ")");
        if (fc.isEditorAllowed() && !snap.jobs.isEmpty()) {
            boolean anyActive = false;
            boolean anyFinished = false;
            for (FleetProtocol.JobSummary j : snap.jobs) {
                if ("ACTIVE".equals(j.status) || "PAUSED".equals(j.status)) anyActive = true;
                if ("DONE".equals(j.status) || "CANCELLED".equals(j.status)) anyFinished = true;
            }
            if (anyActive) {
                if (Widgets.button("Cancel All Active##fleetCancelAll", 2)) {
                    fc.controlQueue("cancel_all");
                }
                if (anyFinished) ImGui.sameLine(0f, 6f * s);
            }
            if (anyFinished) {
                if (Widgets.button("Clear Finished##fleetClearDone", 0)) {
                    fc.controlQueue("clear_finished");
                }
            }
            ImGui.spacing();
        }
        if (snap.jobs.isEmpty()) {
            UiTheme.textColored(DIM, "No jobs queued on the server. Open Projects -> Submit to Fleet.");
        } else {
            for (FleetProtocol.JobSummary job : snap.jobs) {
                ImGui.pushID(job.jobId);
                boolean someFailed = job.failedChunks > 0;
                int statusCol = "ACTIVE".equals(job.status) ? OK
                        : "PAUSED".equals(job.status) ? WARN
                        : "DONE".equals(job.status) ? (someFailed ? WARN : ACCENT) : DIM;
                // a job is "DONE" once every chunk is done or failed: say so when some failed
                String status = "DONE".equals(job.status) && someFailed ? "DONE, " + job.failedChunks + " failed" : job.status;
                UiTheme.textColored(statusCol, job.jobId + " · " + job.projectName + " [" + status + "]");
                float frac = job.totalChunks > 0 ? (float) job.doneChunks / job.totalChunks : 1.0f;
                ImGui.progressBar(frac, -1f, 14f * s,
                        job.doneChunks + "/" + job.totalChunks + " chunks (" + job.claimedChunks + " active"
                                + (someFailed ? ", " + job.failedChunks + " failed" : "") + ")");
                if (someFailed) {
                    if (job.failReasons != null && !job.failReasons.isEmpty()) {
                        for (String r : job.failReasons) UiTheme.textColored(WARN, "  failed: " + r);
                    } else {
                        UiTheme.textColored(DIM, "  (the fleet server is older than 0.2.3 and does not send why)");
                    }
                }
                if (job.activeWorkers != null && !job.activeWorkers.isEmpty()) {
                    UiTheme.textColored(DIM, "Workers: " + String.join(", ", job.activeWorkers));
                }
                if (job.recordingEnabled || (job.activeRecorders != null && !job.activeRecorders.isEmpty())) {
                    int segSec = job.segmentSeconds > 0 ? job.segmentSeconds : 600;
                    if (job.activeRecorders != null && !job.activeRecorders.isEmpty()) {
                        StringBuilder recText = new StringBuilder("REC: ");
                        for (int i = 0; i < job.activeRecorders.size(); i++) {
                            FleetProtocol.ActiveRecorderSummary ar = job.activeRecorders.get(i);
                            if (i > 0) recText.append(", ");
                            int em = ar.elapsedSec / 60;
                            int es = ar.elapsedSec % 60;
                            int sm = segSec / 60;
                            recText.append(ar.botName != null ? ar.botName : "?")
                                    .append(" #").append(ar.segmentSeq)
                                    .append(String.format(" (%02d:%02d/%02d:00)", em, es, sm));
                        }
                        UiTheme.textColored(ERR, recText.toString());
                    } else if ("ACTIVE".equals(job.status)) {
                        UiTheme.textColored(WARN, "REC: enabled (waiting for Flashback worker)");
                    } else {
                        UiTheme.textColored(DIM, "REC: enabled (" + (segSec / 60) + "m segments)");
                    }
                }
                if (fc.isEditorAllowed() && ("ACTIVE".equals(job.status) || "PAUSED".equals(job.status))) {
                    drawJobScaling(fc, snap, job, s);
                }
                if (fc.isEditorAllowed()) {
                    if ("ACTIVE".equals(job.status)) {
                        if (Widgets.button("Pause", 0)) fc.controlJob(job.jobId, "pause");
                        ImGui.sameLine();
                    } else if ("PAUSED".equals(job.status)) {
                        if (Widgets.button("Resume", 0)) fc.controlJob(job.jobId, "resume");
                        ImGui.sameLine();
                    }
                    if (someFailed && !"CANCELLED".equals(job.status)) {
                        if (Widgets.button("Retry failed chunks", 0)) fc.controlJob(job.jobId, "retry_failed");
                        if (ImGui.isItemHovered()) ImGui.setTooltip("Puts the failed chunks back in the queue with fresh retries"
                                + " (fleet server 0.2.3+). Fix what the reasons above say first.");
                        ImGui.sameLine();
                    }
                    if (!"CANCELLED".equals(job.status) && !"DONE".equals(job.status)) {
                        if (Widgets.button("Cancel", 2)) fc.controlJob(job.jobId, "cancel");
                        ImGui.sameLine();
                        int segSec = job.segmentSeconds > 0 ? job.segmentSeconds : 600;
                        if (Widgets.button(job.recordingEnabled ? "REC OFF" : "REC ON", job.recordingEnabled ? 2 : 0)) {
                            fc.setJobRecording(job.jobId, !job.recordingEnabled, segSec);
                        }
                        if (job.recordingEnabled) {
                            ImGui.sameLine();
                            if (Widgets.button("Rotate", 0)) fc.rotateJobRecording(job.jobId);
                            ImGui.sameLine();
                            if (Widgets.button("Handoff", 0)) fc.handoffJobRecording(job.jobId, null);
                        }
                    }
                }
                ImGui.spacing();
                ImGui.popID();
            }
        }
    }

    /** Scale a running job: change its bot limit, add or remove single workers. */
    private static void drawJobScaling(FleetClient fc, FleetProtocol.FleetSnapshot snap,
                                       FleetProtocol.JobSummary job, float s) {
        FleetProtocol.AssignmentPolicy a = job.assignment;
        boolean explicit = a != null && a.mode == FleetProtocol.AssignmentMode.EXPLICIT;
        if (a != null && !explicit) {
            ImGui.alignTextToFramePadding();
            UiTheme.textColored(DIM, "Max bots: " + a.maxBots);
            ImGui.sameLine(0f, 6f * s);
            if (ImGui.smallButton("-##scaleDown") && a.maxBots > 1) fc.scaleJob(job.jobId, a.maxBots - 1);
            ImGui.sameLine(0f, 4f * s);
            if (ImGui.smallButton("+##scaleUp")) fc.scaleJob(job.jobId, a.maxBots + 1);
            if (ImGui.isItemHovered()) {
                ImGui.setTooltip("Lowering the limit lets the extra bots finish their current chunk first.");
            }
            ImGui.sameLine(0f, 10f * s);
        }

        // Bots that can be added: workers not already working on this job.
        List<FleetProtocol.BotInfo> addable = new ArrayList<>();
        List<String> removable = new ArrayList<>();
        if (job.activeWorkers != null) removable.addAll(job.activeWorkers);
        if (explicit && a.explicitBots != null) {
            for (String b : a.explicitBots) if (b != null && !containsIgnoreCase(removable, b)) removable.add(b);
        }
        for (FleetProtocol.BotInfo bot : snap.bots) {
            boolean isWorker = "WORKER".equalsIgnoreCase(bot.mode) || "BOTH".equalsIgnoreCase(bot.mode);
            if (!isWorker || bot.name == null || bot.name.isBlank()) continue;
            if (containsIgnoreCase(removable, bot.name)) continue;
            addable.add(bot);
        }

        ImGui.setNextItemWidth(130f * s);
        if (ImGui.beginCombo("##jobAddWorker", "Add worker...")) {
            if (addable.isEmpty()) UiTheme.textColored(DIM, "No free workers");
            for (FleetProtocol.BotInfo bot : addable) {
                String lbl = bot.name + (bot.online ? "" : " (offline)") + (bot.held ? " (held)" : "");
                if (ImGui.selectable(lbl + "##add_" + bot.name)) fc.addWorkerToJob(job.jobId, bot.name);
            }
            ImGui.endCombo();
        }
        if (!removable.isEmpty()) {
            ImGui.sameLine(0f, 6f * s);
            ImGui.setNextItemWidth(140f * s);
            if (ImGui.beginCombo("##jobRemoveWorker", "Remove worker...")) {
                for (String name : removable) {
                    if (ImGui.selectable(name + "##rem_" + name)) fc.removeWorkerFromJob(job.jobId, name);
                }
                ImGui.endCombo();
            }
        }
    }

    private static boolean containsIgnoreCase(List<String> list, String v) {
        for (String x : list) if (x != null && x.equalsIgnoreCase(v)) return true;
        return false;
    }
}

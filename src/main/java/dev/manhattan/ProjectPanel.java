package dev.manhattan;

import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.PriorityScheduler;
import dev.manhattan.project.CampProfile;
import dev.manhattan.project.CampProfileStore;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectLayerScheduler;
import dev.manhattan.project.ProjectQueue;
import dev.manhattan.project.ProjectStore;
import dev.manhattan.project.ProjectTask;
import dev.manhattan.project.TaskQueue;
import imgui.ImGui;
import imgui.flag.ImGuiTabItemFlags;
import imgui.type.ImBoolean;
import imgui.type.ImDouble;
import imgui.type.ImInt;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.manhattan.UiTheme.*;

/** The forms of the Jobs page: run order, base and survival, and how a job goes to the fleet. */
final class ProjectPanel {
    private ProjectPanel() {}

    private static final Pattern TASK_ID_NUM = Pattern.compile("^t_(\\d+)$");

    private static final String LAYER_DRAG_TYPE = "MANHATTAN_PROJ_LAYER_IDX";
    private static String addLayerSelection = "";
    static void fleetSetup(int workers,String tag) {
        fleetMaxBots.set(workers);
        fleetPoolTag.set(tag);
        fleetAssignMode=dev.manhattan.fleet.FleetProtocol.AssignmentMode.AUTO_POOL;
    }
    // Base & Survival map entry inputs
    private static final ImString wantItemInput = new ImString("", 64);
    private static final ImInt wantCountInput = new ImInt(1);
    private static final ImString keepItemInput = new ImString("", 64);
    private static final ImInt keepCountInput = new ImInt(1);

    // Reusable buffers for numeric survival inputs
    private static final ImDouble numDoubleBuf = new ImDouble();
    private static final ImInt numIntBuf = new ImInt();

    // Fleet submission form state
    private static dev.manhattan.fleet.FleetProtocol.AssignmentMode fleetAssignMode =
            dev.manhattan.fleet.FleetProtocol.AssignmentMode.AUTO_POOL;
    private static final java.util.Set<String> fleetSelectedBots = new java.util.LinkedHashSet<>();
    private static final ImString fleetPoolTag = new ImString("", 64);
    private static final ImInt fleetMaxBots = new ImInt(2);
    private static final ImInt fleetMaxDist = new ImInt(0);
    private static final ImInt fleetPriority = new ImInt(0);
    private static final ImBoolean fleetRecordReplay = new ImBoolean(false);
    private static final ImInt fleetRecordSegmentMin = new ImInt(10);

    // ------------------------------------------------------------------ Layers Tab

    static void renderLayersTab(GameProjectRuntime rt, Project active, float s) {
        ProjectQueue pq = rt.projectQueue();
        if (pq == null) return;

        UiTheme.push(UiTheme.small);
        UiTheme.textColored(DIM, "\"Run all\" runs the jobs of this list from the top. Drag rows to change the order.");
        ImGui.popFont();
        ImGui.spacing();

        // Add project to layer queue controls
        List<String> allIds = rt.projectIds();
        List<String> available = new ArrayList<>();
        for (String id : allIds) {
            if (!pq.contains(id)) available.add(id);
        }
        if (addLayerSelection.isEmpty() || !available.contains(addLayerSelection)) {
            addLayerSelection = available.isEmpty() ? "" : available.get(0);
        }

        ImGui.setNextItemWidth(175f * s);
        String comboPreview = addLayerSelection.isEmpty() ? "(all jobs are in the list)" : addLayerSelection;
        if (ImGui.beginCombo("##AddLayerProj", comboPreview)) {
            if (available.isEmpty()) {
                ImGui.textDisabled("All jobs are in the list already.");
            } else {
                for (String id : available) {
                    if (ImGui.selectable(id + "##addlayer_" + id, id.equals(addLayerSelection))) {
                        addLayerSelection = id;
                    }
                }
            }
            ImGui.endCombo();
        }
        ImGui.sameLine(0f, 6f * s);
        boolean canAdd = !addLayerSelection.isEmpty();
        if (!canAdd) ImGui.beginDisabled();
        if (Widgets.button("Add##ProjAddLayer", 0)) {
            if (rt.addProjectLayer(addLayerSelection)) {
                setNotice("Queued project '" + addLayerSelection + "' as layer #" + pq.snapshot().size() + ".", false);
                addLayerSelection = "";
            }
        }
        if (!canAdd) ImGui.endDisabled();

        if (active != null && active.id != null && !pq.contains(active.id)) {
            ImGui.sameLine(0f, 6f * s);
            if (Widgets.button("Add the open job##ProjAddActiveLayer", 0)) {
                if (rt.addProjectLayer(active.id)) {
                    setNotice("Queued active project '" + active.id + "'.", false);
                }
            }
        }

        // Queue-level policies
        ImBoolean stopOnErr = new ImBoolean(pq.stopOnProjectError);
        if (ImGui.checkbox("Stop when a job fails##LayerStopOnErr", stopOnErr)) {
            rt.setStopOnProjectError(stopOnErr.get());
        }
        ImGui.sameLine(0f, 12f * s);
        ImBoolean logoffAll = new ImBoolean(pq.logoffWhenAllDone);
        if (ImGui.checkbox("Log off when all done##LayerLogoffAll", logoffAll)) {
            rt.setLogoffWhenAllDone(logoffAll.get());
        }

        ImGui.separator();

        List<ProjectQueue.Layer> layers = pq.snapshot();
        if (layers.isEmpty()) {
            UiTheme.textColored(DIM, "No jobs here yet. Add some above to run them one after another.");
            return;
        }

        int dragFrom = -1;
        int dragTo = -1;

        for (int i = 0; i < layers.size(); i++) {
            ProjectQueue.Layer layer = layers.get(i);
            if (layer == null || layer.projectId == null) continue;
            Project proj = rt.loadProjectCached(layer.projectId);
            String title = (proj != null && proj.name != null && !proj.name.isBlank()) ? proj.name : layer.projectId;
            ProjectLayerScheduler.LayerStatus status = rt.layerStatus(layer);
            int[] progress = rt.projectProgress(layer.projectId);
            int done = progress[0];
            int total = progress[1];
            boolean isRunningLayer = status == ProjectLayerScheduler.LayerStatus.RUNNING;
            boolean isTopLayer = (i == 0);

            ImGui.pushID("layerRow_" + i + "_" + layer.projectId);

            // Drag handle + priority index
            int rankColor = isRunningLayer ? ACCENT : (isTopLayer ? OK : GUTTER);
            ImGui.beginGroup();
            UiTheme.textColored(rankColor, String.format("L%d", i + 1));
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(DIM, "::");
            ImGui.endGroup();
            if (ImGui.isItemHovered()) {
                ImGui.setTooltip("Drag to reorder priority layer (L1 = highest priority)");
            }
            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(LAYER_DRAG_TYPE, Integer.valueOf(i));
                ImGui.text("Move L" + (i + 1) + ": " + title);
                ImGui.endDragDropSource();
            }
            if (ImGui.beginDragDropTarget()) {
                Integer payload = ImGui.acceptDragDropPayload(LAYER_DRAG_TYPE);
                if (payload != null && payload != i) {
                    dragFrom = payload;
                    dragTo = i;
                }
                ImGui.endDragDropTarget();
            }

            ImGui.sameLine(0f, 6f * s);
            ImBoolean en = new ImBoolean(layer.enabled);
            if (ImGui.checkbox("##en", en)) {
                rt.setProjectLayerEnabled(layer.projectId, en.get());
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Enable/disable this project layer");

            ImGui.sameLine(0f, 6f * s);
            drawLayerStatusBadge(status);

            ImGui.sameLine(0f, 6f * s);
            int nameColor = !layer.enabled ? DIM : (isRunningLayer ? ACCENT : FG);
            ImGui.beginGroup();
            UiTheme.textColored(nameColor, title);
            if (!title.equals(layer.projectId)) {
                ImGui.sameLine(0f, 4f * s);
                UiTheme.textColored(DIM, "(" + layer.projectId + ")");
            }
            ImGui.sameLine(0f, 8f * s);
            UiTheme.textColored(DIM, done + "/" + total + " tasks");
            ImGui.endGroup();

            // Allow dropping anywhere on the title row too
            if (ImGui.beginDragDropSource()) {
                ImGui.setDragDropPayload(LAYER_DRAG_TYPE, Integer.valueOf(i));
                ImGui.text("Move L" + (i + 1) + ": " + title);
                ImGui.endDragDropSource();
            }
            if (ImGui.beginDragDropTarget()) {
                Integer payload = ImGui.acceptDragDropPayload(LAYER_DRAG_TYPE);
                if (payload != null && payload != i) {
                    dragFrom = payload;
                    dragTo = i;
                }
                ImGui.endDragDropTarget();
            }

            // Compact inline controls row
            ImGui.indent(28f * s);
            boolean first = (i == 0);
            boolean last = (i == layers.size() - 1);

            if (first) ImGui.beginDisabled();
            if (ImGui.smallButton("Top##top")) {
                rt.moveProjectLayerToTop(layer.projectId);
                setNotice(title + " runs first now.", false);
            }
            ImGui.sameLine(0f, 3f * s);
            if (ImGui.smallButton("^##up")) rt.moveProjectLayer(i, i - 1);
            if (first) ImGui.endDisabled();
            ImGui.sameLine(0f, 3f * s);

            if (last) ImGui.beginDisabled();
            if (ImGui.smallButton("v##dn")) rt.moveProjectLayer(i, i + 1);
            if (last) ImGui.endDisabled();
            ImGui.sameLine(0f, 8f * s);

            if (ImGui.smallButton("Edit##edit")) {
                JobsPage.openJob(layer.projectId);
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Shows the job and its steps");
            ImGui.sameLine(0f, 3f * s);

            if (ImGui.smallButton("Retry##retry")) {
                rt.retryProjectLedger(layer.projectId);
                setNotice("Trying the failed steps of " + title + " again.", false);
            }
            ImGui.sameLine(0f, 3f * s);

            if (ImGui.smallButton("Reset##reset")) {
                rt.resetProjectLedger(layer.projectId);
                setNotice("Reset progress for '" + title + "'.", false);
            }
            ImGui.sameLine(0f, 8f * s);

            ImGui.pushStyleColor(imgui.flag.ImGuiCol.Text, r(ERR), g(ERR), b(ERR), 1f);
            boolean removed = ImGui.smallButton("x##rem");
            ImGui.popStyleColor();
            if (ImGui.isItemHovered()) ImGui.setTooltip("Remove from layer queue (keeps project saved)");
            ImGui.unindent(28f * s);

            ImGui.popID();
            if (removed) {
                rt.removeProjectLayer(layer.projectId);
                setNotice("Removed '" + title + "' from layer queue.", false);
                break;
            }
        }

        if (dragFrom >= 0 && dragTo >= 0 && dragFrom != dragTo) {
            rt.moveProjectLayer(dragFrom, dragTo);
            setNotice("Moved layer L" + (dragFrom + 1) + " to L" + (dragTo + 1) + ".", false);
        }
    }

    private static void drawLayerStatusBadge(ProjectLayerScheduler.LayerStatus st) {
        int col = switch (st) {
            case RUNNING -> ACCENT;
            case DONE -> OK;
            case FAILED, MISSING -> ERR;
            case QUEUED -> FG;
            case DISABLED, EMPTY -> DIM;
        };
        UiTheme.push(UiTheme.small);
        UiTheme.textColored(col, "[" + st.name() + "]");
        ImGui.popFont();
    }

    // ------------------------------------------------------------------ Queue Tab

    static String taskSummary(ProjectTask t) {
        List<String> parts = new ArrayList<>();
        parts.add(t.kind.name());
        if (t.areaName != null && !t.areaName.isBlank()) parts.add("area=" + t.areaName);
        if (t.placement != null && !t.placement.isBlank()) parts.add("schem=" + t.placement);
        if (t.scriptPath != null && !t.scriptPath.isBlank()) parts.add("script=" + t.scriptPath);
        if (t.block != null && !t.block.isBlank()) parts.add("block=" + t.block);
        if (t.expand != 0) parts.add("expand=" + (t.expand > 0 ? "+" : "") + t.expand);
        if (t.kind == ProjectTask.Kind.CLEAR_AREA || t.kind == ProjectTask.Kind.MINE || t.kind == ProjectTask.Kind.DRAIN) {
            parts.add("layers=" + t.layers);
        }
        if (t.tunnel != null) parts.add("tunnel=" + t.tunnel);
        if (t.kind == ProjectTask.Kind.CLEAR_TREES) {
            if (t.treeZoneDiameter != null) parts.add("zone=" + t.treeZoneDiameter);
            if (t.dumpAfter) parts.add("dumpAfter");
        }
        return "(" + String.join(", ", parts) + ")";
    }

    static String taskTooltip(ProjectTask t, TaskQueue.TaskLedger.State st) {
        return "ID: " + t.id
                + "\nKind: " + t.kind
                + "\nState: " + st
                + (t.areaName != null && !t.areaName.isBlank() ? "\nArea: " + t.areaName : "")
                + (t.placement != null && !t.placement.isBlank() ? "\nPlacement: " + t.placement : "")
                + (t.scriptPath != null && !t.scriptPath.isBlank() ? "\nScript: " + t.scriptPath : "")
                + (t.block != null && !t.block.isBlank() ? "\nBlock: " + t.block : "")
                + "\nExpand: " + t.expand + "   Layers: " + t.layers
                + (t.treeZoneDiameter != null ? "\nZone diameter: " + t.treeZoneDiameter : "")
                + (t.dumpAfter ? "\nDump after: true" : "")
                + "\nPartial policy: " + t.partialPolicy + "   Error policy: " + t.errorPolicy
                + "\nFleet order: " + (t.waitForPrevious == null ? "Auto (phase)"
                        : (Boolean.TRUE.equals(t.waitForPrevious) ? "Barrier" : "Parallel"));
    }

    static String nextTaskId(Project active) {
        int max = 0;
        if (active != null && active.tasks != null) {
            for (ProjectTask t : active.tasks) {
                if (t == null || t.id == null) continue;
                Matcher m = TASK_ID_NUM.matcher(t.id);
                if (m.matches()) {
                    try {
                        max = Math.max(max, Integer.parseInt(m.group(1)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return String.format(Locale.ROOT, "t_%03d", max + 1);
    }

    // ------------------------------------------------------------------ Base & Survival Tab

    static void renderBaseAndSurvivalTab(GameProjectRuntime rt, Project active, float s) {
        Project.BasePlaces places = active.places;
        Project.SurvivalPolicy surv = active.survival;

        campBar(rt, active, s);
        Ui.heading("Beds and chests");
        renderPlaceRow(rt, "Bed", "bed", places.bed, p -> places.bed = p, WorldOverlay.Category.BED, s);
        renderPosListEditor(rt, "Backup beds", "extraBeds", places.extraBeds, WorldOverlay.Category.BED, s);
        renderBedPoolEditor(rt, places, s);
        renderPlaceRow(rt, "Tool chest", "toolChest", places.toolChest, p -> places.toolChest = p, WorldOverlay.Category.CHEST, s);
        renderPlaceRow(rt, "Return chest", "returnChest", places.returnChest, p -> places.returnChest = p, WorldOverlay.Category.CHEST, s);
        renderPosListEditor(rt, "More return chests", "extraReturnChests", places.extraReturnChests, WorldOverlay.Category.CHEST, s);
        renderPlaceRow(rt, "Dump chest", "dumpChest", places.dumpChest, p -> places.dumpChest = p, WorldOverlay.Category.CHEST, s);
        renderPosListEditor(rt, "More dump chests", "extraDumpChests", places.extraDumpChests, WorldOverlay.Category.CHEST, s);
        renderPlaceRow(rt, "Scaffold chest", "scaffoldChest", places.scaffoldChest, p -> places.scaffoldChest = p, WorldOverlay.Category.CHEST, s);

        ImGui.spacing();
        Ui.heading("Storage areas: every chest and barrel inside is used");
        renderStorageAreaEditor(rt, "Supply chest areas", "supplyAreas", places.supplyAreas, s);
        renderStorageAreaEditor(rt, "Return chest areas", "returnAreas", places.returnAreas, s);
        renderStorageAreaEditor(rt, "Dump chest areas", "dumpAreas", places.dumpAreas, s);
        renderStorageAreaEditor(rt, "Building material areas", "materialAreas", places.materialAreas, s);
        renderStorageAreaEditor(rt, "Scaffolding chest areas", "scaffoldAreas", places.scaffoldAreas, s);

        UiTheme.textColored(DIM, "Material chests: " + places.materialChests.size()
                + "   |   Protected areas: " + places.protectedAreas.size());

        if (Widgets.button("Save##ProjSavePlaces", 0)) {
            rt.saveActive();
            setNotice("Saved base places.", false);
        }
        ImGui.sameLine(0f, 8f * s);
        if (Widgets.button("Check all##ProjCheckPlaces", 0)) {
            WorldOverlay.checkReport().forEach(Util::msg);
            setNotice("Checked base places (see chat).", false);
        }

        if (!places.protectedAreas.isEmpty()) {
            Ui.heading("Protected areas");
            String remove = null;
            for (var e : places.protectedAreas.entrySet()) {
                UiTheme.textColored(DIM, e.getKey() + ", " + e.getValue().size() + (e.getValue().size() == 1 ? " box" : " boxes"));
                Ui.sameLine();
                if (ImGui.smallButton("Remove##prot_" + e.getKey())) remove = e.getKey();
            }
            if (remove != null) {
                places.protectedAreas.remove(remove);
                rt.saveActive();
            }
        }

        ImGui.separator();
        Ui.heading("Survival");

        ImBoolean b = new ImBoolean();
        if (checkbox("Fight mobs", "defendEnabled", surv.defendEnabled, b)) surv.defendEnabled = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Eat when hungry", "eatEnabled", surv.eatEnabled, b)) surv.eatEnabled = b.get();

        if (checkbox("Sleep at night", "sleepEnabled", surv.sleepEnabled, b)) surv.sleepEnabled = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Stop starting work before dusk", "preDuskGate", surv.preDuskGate, b)) surv.preDuskGate = b.get();

        if (checkbox("Restock at the base", "restockEnabled", surv.restockEnabled, b)) surv.restockEnabled = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Unload when full", "dumpEnabled", surv.dumpEnabled, b)) surv.dumpEnabled = b.get();

        if (checkbox("Combine trips to the base", "batchBaseTrips", surv.batchBaseTrips, b)) surv.batchBaseTrips = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Save tools before they break", "itemSaver", surv.itemSaver, b)) surv.itemSaver = b.get();

        if (checkbox("Respawn", "respawn", surv.respawn, b)) surv.respawn = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Carry on after a death", "resumeAfterDeath", surv.resumeAfterDeath, b)) surv.resumeAfterDeath = b.get();

        if (checkbox("Reconnect", "reconnect", surv.reconnect, b)) surv.reconnect = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Log off when done", "logoffOnDone", surv.logoffOnDone, b)) surv.logoffOnDone = b.get();

        if (checkbox("Log off on an error", "logoffOnError", surv.logoffOnError, b)) surv.logoffOnError = b.get();
        ImGui.sameLine(190f * s);
        if (checkbox("Show tree zones", "showTreeZones", surv.showTreeZones, b)) surv.showTreeZones = b.get();

        if (checkbox("Use roads and paths", "useHarlemRoads", surv.useHarlemRoads, b)) surv.useHarlemRoads = b.get();

        if (checkbox("Log off when the bed is missing", "logoffNoBed", surv.logoffOnMissingBed, b)) surv.logoffOnMissingBed = b.get();
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.bedLeadSeconds);
        if (ImGui.inputInt("Seconds before dusk to go to bed##bedLead", numIntBuf)) surv.bedLeadSeconds = Math.max(0, numIntBuf.get());
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.maxDeaths);
        if (ImGui.inputInt("Deaths in 10 minutes that stop the job (0: never)##maxDeaths", numIntBuf)) surv.maxDeaths = Math.max(0, numIntBuf.get());

        ImGui.spacing();
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.itemSaverThreshold);
        if (ImGui.inputInt("Uses left when a tool is saved##itemSaverThresh", numIntBuf)) {
            surv.itemSaverThreshold = Math.max(0, numIntBuf.get());
        }
        ImGui.setNextItemWidth(90f * s);
        numDoubleBuf.set(surv.defendMinHealth);
        if (ImGui.inputDouble("Defend min health##defendMinHealth", numDoubleBuf, 1.0, 2.0, "%.1f")) {
            surv.defendMinHealth = Math.max(0.0, numDoubleBuf.get());
        }
        ImGui.setNextItemWidth(90f * s);
        numDoubleBuf.set(surv.defendRange);
        if (ImGui.inputDouble("Defend range##defendRange", numDoubleBuf, 1.0, 2.0, "%.1f")) {
            surv.defendRange = Math.max(1.0, numDoubleBuf.get());
        }
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.eatFoodBelow);
        if (ImGui.inputInt("Eat food below##eatFoodBelow", numIntBuf)) {
            surv.eatFoodBelow = Math.max(1, Math.min(20, numIntBuf.get()));
        }
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.preDuskMarginTicks);
        if (ImGui.inputInt("Ticks before dusk to stop starting work##preDuskTicks", numIntBuf)) {
            surv.preDuskMarginTicks = Math.max(0, numIntBuf.get());
        }
        ImGui.setNextItemWidth(90f * s);
        numIntBuf.set(surv.treeZoneDiameter);
        if (ImGui.inputInt("Tree Zone Diameter##treeZoneDiameter", numIntBuf)) {
            surv.treeZoneDiameter = Math.max(3, Math.min(32, numIntBuf.get()));
        }

        ImGui.separator();
        renderItemCountMap(rt, "want", "Want (Restock Targets)", surv.want, wantItemInput, wantCountInput, s);

        ImGui.separator();
        renderItemCountMap(rt, "keep", "Keep (Do Not Dump)", surv.keep, keepItemInput, keepCountInput, s);

        ImGui.separator();
        if (Widgets.button("Save##ProjSaveAll", 1)) {
            rt.saveActive();
            setNotice("Saved project '" + active.id + "'.", false);
        }
    }

    private static CampProfileStore camps;
    private static String campsWorld = "";
    private static final ImString campName = new ImString(80);

    static CampProfileStore camps() {
        String world = GameProjectRuntime.world();
        if (camps == null || !world.equals(campsWorld)) {
            camps = CampProfileStore.load(GameProjectRuntime.projectsRoot(), world);
            campsWorld = world;
        }
        return camps;
    }

    private static void saveCamps(String done) {
        try {
            camps().save();
            setNotice(done, false);
        } catch (java.io.IOException e) {
            setNotice("Could not save the base camps: " + e.getMessage(), true);
        }
    }

    /** Base camps: one set of beds, chests and survival settings shared by several jobs. */
    private static void campBar(GameProjectRuntime rt, Project active, float s) {
        Ui.heading("Base camp");
        CampProfile cur = active.campProfileId == null ? null : camps().byId(active.campProfileId);
        ImGui.setNextItemWidth(260f * s);
        if (ImGui.beginCombo("##campPick", cur == null ? "This job's own settings" : cur.name)) {
            for (CampProfile c : camps().all()) {
                if (ImGui.selectable(c.name + ", " + c.summary() + "##camp_" + c.id, c == cur)) {
                    c.applyTo(active, false);
                    active.campProfileId = c.id;
                    rt.saveActive();
                    setNotice("Took over the base camp " + c.name + ".", false);
                }
            }
            if (camps().all().isEmpty()) ImGui.textDisabled("No base camp saved yet.");
            ImGui.endCombo();
        }
        Ui.sameLine();
        if (Ui.button("Save as new camp##campNew", Ui.NORMAL)) {
            campName.set(active.name + " camp");
            ImGui.openPopup("##campNewPop");
        }
        Ui.tooltip("Keeps these beds, chests and survival settings so that other jobs can use them.");
        if (ImGui.beginPopup("##campNewPop")) {
            ImGui.setNextItemWidth(220f * s);
            ImGui.inputText("##campName", campName);
            if (Ui.button("Save##campSave", Ui.PRIMARY) && !campName.get().isBlank()) {
                String label = campName.get().trim();
                CampProfile made = CampProfile.captureFrom(active, camps().uniqueId(label), label);
                camps().upsert(made);
                active.campProfileId = made.id;
                rt.saveActive();
                saveCamps("Saved the base camp " + label + ".");
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
        if (cur != null) {
            Ui.sameLine();
            if (Ui.button("Update##campUpd", Ui.NORMAL)) {
                camps().upsert(CampProfile.captureFrom(active, cur.id, cur.name));
                saveCamps("Updated the base camp " + cur.name + ".");
            }
            Ui.tooltip("Writes this job's settings into the camp. Other jobs keep what they have until you choose the camp there again.");
            Ui.sameLine();
            if (Ui.button("Delete camp##campDel", Ui.DANGER)) ImGui.openPopup("##campDelPop");
            if (ImGui.beginPopup("##campDelPop")) {
                ImGui.textUnformatted("Delete the base camp \"" + cur.name + "\"? Jobs keep their settings.");
                if (Ui.button("Delete##campDelYes", Ui.DANGER)) {
                    camps().delete(cur.id);
                    active.campProfileId = null;
                    rt.saveActive();
                    saveCamps("Deleted the base camp " + cur.name + ".");
                    ImGui.closeCurrentPopup();
                }
                Ui.sameLine();
                if (Ui.button("Keep it##campDelNo", Ui.NORMAL)) ImGui.closeCurrentPopup();
                ImGui.endPopup();
            }
        }
        Ui.gap(6f);
    }

    private static boolean checkbox(String label, String id, boolean current, ImBoolean buf) {
        buf.set(current);
        return ImGui.checkbox(label + "##surv_" + id, buf);
    }

    private static void renderPlaceRow(GameProjectRuntime rt, String label, String key,
                                       int[] current, Consumer<int[]> setter, WorldOverlay.Category category, float s) {
        ImGui.pushID("place_" + key);
        ImGui.alignTextToFramePadding();
        ImGui.textUnformatted(label);
        ImGui.sameLine(115f * s);
        if (current != null && current.length >= 3) {
            ImGui.setNextItemWidth(175f * s);
            ImGui.inputInt3("##coords", current);
            ImGui.sameLine(0f, 4f * s);
            if (ImGui.smallButton("Clear##clr")) {
                setter.accept(null);
                rt.saveActive();
            }
        } else {
            UiTheme.textColored(DIM, "(unset)");
            ImGui.sameLine(0f, 6f * s);
            if (ImGui.smallButton("Set##set")) {
                setter.accept(new int[]{0, 64, 0});
            }
        }
        ImGui.sameLine(0f, 6f * s);
        if (ImGui.smallButton("Pick##pick")) {
            PresetWorldBridge.startAimBlock(label, ref -> {
                if (ref == null || !ref.set) return;
                setter.accept(new int[]{ref.x, ref.y, ref.z});
                rt.saveActive();
            });
        }
        ImGui.sameLine(0f, 4f * s);
        if (ImGui.smallButton("In front##look")) {
            Places.Target t = Places.target();
            if (t == null) {
                setNotice("Look at a block in-game first.", true);
            } else {
                setter.accept(new int[]{t.pos().x(), t.pos().y(), t.pos().z()});
                rt.saveActive();
                setNotice("Set " + label + " to " + t.pos() + ".", false);
            }
        }
        if (current != null && current.length >= 3) {
            ImGui.sameLine(0f, 6f * s);
            ImBoolean vis = new ImBoolean(WorldOverlay.isPointVisible(category, current));
            if (ImGui.checkbox("##vis", vis)) {
                WorldOverlay.setPointVisible(category, current[0], current[1], current[2], vis.get());
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Show/hide in 3D World Overlay");
            renderPlaceStatusBadge(current, category, s);
        }
        ImGui.popID();
    }

    /** Shared collapsible list of individual areas, beds, and chests with per-element show/hide checkboxes. */
    static void renderOverlayElementsSection(String idPrefix, float s) {
        int hidden = WorldOverlay.hiddenCount();
        String title = "Show or hide single places" + (hidden > 0 ? " (" + hidden + " hidden)" : "") + "###ovElems_" + idPrefix;
        if (!ImGui.collapsingHeader(title)) return;

        ImGui.indent(6f * s);
        if (Widgets.button("Show All##ovShowAll_" + idPrefix, 0)) {
            WorldOverlay.resetHidden();
        }
        ImGui.sameLine(0f, 6f * s);
        if (Widgets.button("Hide All Areas##ovHideAreas_" + idPrefix, 0)) {
            for (WorldOverlay.AreaMarker a : WorldOverlay.currentAreas()) {
                WorldOverlay.setAreaVisible(a.label(), false);
            }
        }
        ImGui.sameLine(0f, 6f * s);
        if (Widgets.button("Hide All Chests##ovHideChests_" + idPrefix, 0)) {
            for (WorldOverlay.PointMarker p : WorldOverlay.currentPoints()) {
                if (p.category() == WorldOverlay.Category.CHEST) {
                    WorldOverlay.setPointVisible(p.category(), p.x(), p.y(), p.z(), false);
                }
            }
        }

        List<WorldOverlay.AreaMarker> areas = WorldOverlay.currentAreas();
        if (!areas.isEmpty()) {
            UiTheme.textColored(DIM, "Areas:");
            java.util.Set<String> shownNames = new java.util.LinkedHashSet<>();
            int idx = 0;
            for (WorldOverlay.AreaMarker a : areas) {
                if (!shownNames.add(a.key())) continue;
                ImBoolean vis = new ImBoolean(WorldOverlay.isAreaVisible(a.label()));
                String tag = a.safe() ? " [SAFE]" : (a.role() == null || a.role().isBlank() || "custom".equalsIgnoreCase(a.role()) ? "" : " [" + a.role() + "]");
                if (ImGui.checkbox(a.label() + tag + "##ovArea_" + idPrefix + "_" + (idx++), vis)) {
                    WorldOverlay.setAreaVisible(a.label(), vis.get());
                }
            }
        }

        List<WorldOverlay.PointMarker> points = WorldOverlay.currentPoints();
        if (!points.isEmpty()) {
            UiTheme.textColored(DIM, "Beds & Chests:");
            int idx = 0;
            for (WorldOverlay.PointMarker p : points) {
                ImBoolean vis = new ImBoolean(WorldOverlay.isPointVisible(p));
                String lbl = p.label() + " (" + p.x() + " " + p.y() + " " + p.z() + ")";
                if (ImGui.checkbox(lbl + "##ovPt_" + idPrefix + "_" + (idx++), vis)) {
                    WorldOverlay.setPointVisible(p.category(), p.x(), p.y(), p.z(), vis.get());
                }
                renderPlaceStatusBadge(new int[]{p.x(), p.y(), p.z()}, p.category(), s);
            }
        }
        ImGui.unindent(6f * s);
    }

    private static void renderPlaceStatusBadge(int[] coords, WorldOverlay.Category category, float s) {
        WorldOverlay.CheckResult res = WorldOverlay.checkPlace(coords, category);
        if (res == null) return;
        ImGui.sameLine(0f, 6f * s);
        int col = switch (res.status()) {
            case OK -> OK;
            case MISSING, WRONG -> ERR;
            case BLOCKED -> WARN;
            case UNLOADED, INFO -> DIM;
        };
        String txt = switch (res.status()) {
            case OK -> "[OK]";
            case MISSING -> "[MISSING!]";
            case WRONG -> "[WRONG: " + res.detail() + "]";
            case BLOCKED -> "[BLOCKED]";
            case UNLOADED -> "[unloaded]";
            case INFO -> "";
        };
        if (!txt.isEmpty()) {
            UiTheme.textColored(col, txt);
        }
    }

    private static void renderItemCountMap(GameProjectRuntime rt, String idPrefix, String title,
                                           Map<String, Integer> map, ImString itemBuf, ImInt countBuf, float s) {
        Ui.heading(title);
        if (map.isEmpty()) {
            UiTheme.textColored(DIM, "No entries.");
        } else {
            String toRemove = null;
            int idx = 0;
            for (Map.Entry<String, Integer> e : map.entrySet()) {
                ImGui.pushID(idPrefix + "_" + idx++);
                if (ImGui.smallButton("x##rm")) {
                    toRemove = e.getKey();
                }
                ImGui.sameLine(0f, 6f * s);
                ImGui.textUnformatted(e.getKey() + " : " + e.getValue());
                ImGui.popID();
            }
            if (toRemove != null) {
                map.remove(toRemove);
                rt.saveActive();
            }
        }
        ImGui.setNextItemWidth(160f * s);
        ImGui.inputTextWithHint("##item_" + idPrefix, "item (e.g. bread)", itemBuf);
        ImGui.sameLine(0f, 4f * s);
        ImGui.setNextItemWidth(80f * s);
        ImGui.inputInt("##cnt_" + idPrefix, countBuf);
        if (countBuf.get() < 1) countBuf.set(1);
        ImGui.sameLine(0f, 4f * s);
        if (Widgets.button("Add##add_" + idPrefix, 0)) {
            String item = itemBuf.get().trim();
            if (!item.isEmpty()) {
                map.put(item, Math.max(1, countBuf.get()));
                itemBuf.set("");
                rt.saveActive();
                setNotice("Added " + item + " to " + idPrefix + ".", false);
            }
        }
    }

    private static void renderPosListEditor(GameProjectRuntime rt, String label, String id,
                                            List<int[]> list, WorldOverlay.Category category, float s) {
        if (list == null) return;
        ImGui.pushID("poslist_" + id);
        UiTheme.textColored(DIM, label + " (" + list.size() + "):");
        ImGui.sameLine(0f, 6f * s);
        if (Widgets.button("Add the one in front##addAim", 0)) {
            Places.Target t = Places.target();
            if (t == null) {
                setNotice("Look at a block first.", true);
            } else {
                int[] pos = new int[]{t.pos().x(), t.pos().y(), t.pos().z()};
                boolean dup = list.stream().anyMatch(e -> e != null && e.length >= 3 && e[0] == pos[0] && e[1] == pos[1] && e[2] == pos[2]);
                if (!dup) {
                    list.add(pos);
                    rt.saveActive();
                    setNotice("Added " + label + " spot at " + t.pos() + ".", false);
                } else {
                    setNotice("That block is already in " + label + ".", false);
                }
            }
        }
        int removeIdx = -1;
        for (int i = 0; i < list.size(); i++) {
            int[] p = list.get(i);
            if (p == null || p.length < 3) continue;
            ImGui.indent(10f * s);
            ImBoolean vis = new ImBoolean(WorldOverlay.isPointVisible(category, p));
            if (ImGui.checkbox("##vis_" + i, vis)) {
                WorldOverlay.setPointVisible(category, p[0], p[1], p[2], vis.get());
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Show/hide in 3D World Overlay");
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(FG, "#" + (i + 1) + ": " + p[0] + ", " + p[1] + ", " + p[2]);
            renderPlaceStatusBadge(p, category, s);
            ImGui.sameLine(0f, 6f * s);
            if (Widgets.button("x##rm_" + i, 2)) {
                removeIdx = i;
            }
            ImGui.unindent(10f * s);
        }
        if (removeIdx >= 0) {
            list.remove(removeIdx);
            rt.saveActive();
        }
        ImGui.popID();
    }

    private static void renderStorageAreaEditor(GameProjectRuntime rt, String label, String id,
                                                List<int[]> areas, float s) {
        if (areas == null) return;
        ImGui.pushID("sarea_" + id);
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        int detectedChests = (mc != null && mc.level != null && !areas.isEmpty())
                ? dev.survivalkit.Api.scanStorageAreas(mc.level, List.of(), areas).size()
                : 0;
        UiTheme.textColored(DIM, label + " (" + areas.size() + " box" + (areas.size() == 1 ? "" : "es")
                + (areas.isEmpty() ? "" : ", " + detectedChests + " chest" + (detectedChests == 1 ? "" : "s")) + "):");
        ImGui.sameLine(0f, 6f * s);
        if (Widgets.button("Add selection##addSel", 0)) {
            List<int[]> sel = Areas.read();
            if (sel == null || sel.isEmpty()) {
                setNotice("No current area selection. Select a box with Litematica or /queue area first.", true);
            } else {
                int added = 0;
                for (int[] b : sel) {
                    if (b == null || b.length < 6) continue;
                    int[] norm = new int[]{
                            Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                            Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
                    };
                    boolean dup = areas.stream().anyMatch(e -> java.util.Arrays.equals(e, norm));
                    if (!dup) {
                        areas.add(norm);
                        added++;
                    }
                }
                if (added > 0) {
                    rt.saveActive();
                    setNotice("Added " + added + " box(es) to " + label + ".", false);
                } else {
                    setNotice("Selection box already in " + label + ".", false);
                }
            }
        }
        ImGui.sameLine(0f, 4f * s);
        ImGui.setNextItemWidth(115f * s);
        if (ImGui.beginCombo("##pickArea", "Add saved area")) {
            List<String> names = (Config.cfg != null && Config.cfg.areas != null)
                    ? new ArrayList<>(Config.cfg.areas.keySet())
                    : List.of();
            if (names.isEmpty()) {
                ImGui.textDisabled("No saved areas.");
            } else {
                for (String areaName : names) {
                    if (ImGui.selectable(areaName + "##sa_" + areaName, false)) {
                        List<int[]> boxes = Areas.getBoxes(areaName);
                        int added = 0;
                        if (boxes != null) {
                            for (int[] b : boxes) {
                                if (b == null || b.length < 6) continue;
                                int[] norm = new int[]{
                                        Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                                        Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
                                };
                                boolean dup = areas.stream().anyMatch(e -> java.util.Arrays.equals(e, norm));
                                if (!dup) {
                                    areas.add(norm);
                                    added++;
                                }
                            }
                        }
                        if (added > 0) {
                            rt.saveActive();
                            setNotice("Added '" + areaName + "' (" + added + " box(es)) to " + label + ".", false);
                        }
                    }
                }
            }
            ImGui.endCombo();
        }
        int removeIdx = -1;
        for (int i = 0; i < areas.size(); i++) {
            int[] b = areas.get(i);
            if (b == null || b.length < 6) continue;
            ImGui.indent(10f * s);
            UiTheme.textColored(FG, "#" + (i + 1) + ": [" + b[0] + "," + b[1] + "," + b[2] + "] -> [" + b[3] + "," + b[4] + "," + b[5] + "]");
            ImGui.sameLine(0f, 6f * s);
            if (Widgets.button("x##rmBox_" + i, 2)) {
                removeIdx = i;
            }
            ImGui.unindent(10f * s);
        }
        if (removeIdx >= 0) {
            areas.remove(removeIdx);
            rt.saveActive();
        }
        ImGui.popID();
    }

    private static void renderBedPoolEditor(GameProjectRuntime rt, Project.BasePlaces places, float s) {
        if (places.bedPool == null) places.bedPool = new ArrayList<>();
        UiTheme.textColored(DIM, "Beds for several bots (" + places.bedPool.size() + "):");
        ImGui.sameLine();
        if (Widgets.button("Add here##bedPoolAdd", 0)) {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                net.minecraft.core.BlockPos pos = mc.player.blockPosition();
                places.bedPool.add(new int[]{pos.getX(), pos.getY(), pos.getZ()});
                rt.saveActive();
                setNotice("Added bed pool spot at " + pos.toShortString() + ".", false);
            }
        }
        int removeIdx = -1;
        for (int i = 0; i < places.bedPool.size(); i++) {
            int[] b = places.bedPool.get(i);
            if (b == null || b.length != 3) continue;
            ImBoolean bvis = new ImBoolean(WorldOverlay.isPointVisible(WorldOverlay.Category.BED, b));
            if (ImGui.checkbox("##visBedPool_" + i, bvis)) {
                WorldOverlay.setPointVisible(WorldOverlay.Category.BED, b[0], b[1], b[2], bvis.get());
            }
            if (ImGui.isItemHovered()) ImGui.setTooltip("Show/hide in 3D World Overlay");
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(FG, "#" + (i + 1) + ": " + b[0] + ", " + b[1] + ", " + b[2]);
            renderPlaceStatusBadge(b, WorldOverlay.Category.BED, s);
            ImGui.sameLine();
            if (Widgets.button("x##rmBed_" + i, 2)) {
                removeIdx = i;
            }
        }
        if (removeIdx >= 0) {
            places.bedPool.remove(removeIdx);
            rt.saveActive();
        }
    }

    static void renderFleetSubmitTab(Project active, float s) {
        dev.manhattan.fleet.FleetClient fc = dev.manhattan.fleet.FleetClient.instance();
        if (!fc.isConnected()) {
            UiTheme.textColored(DIM, "No fleet server here: the job can only run on this computer.");
            return;
        }
        if (!fc.isEditorAllowed()) {
            UiTheme.textColored(WARN, "Set this client's role to Editor on the Fleet page (the server must allow it).");
            return;
        }

        Ui.heading("Which bots");
        if (ImGui.radioButton("Any free bot##fleetModeAuto",
                fleetAssignMode == dev.manhattan.fleet.FleetProtocol.AssignmentMode.AUTO_POOL)) {
            fleetAssignMode = dev.manhattan.fleet.FleetProtocol.AssignmentMode.AUTO_POOL;
        }
        ImGui.sameLine();
        if (ImGui.radioButton("These bots##fleetModeExplicit",
                fleetAssignMode == dev.manhattan.fleet.FleetProtocol.AssignmentMode.EXPLICIT)) {
            fleetAssignMode = dev.manhattan.fleet.FleetProtocol.AssignmentMode.EXPLICIT;
        }

        if (fleetAssignMode == dev.manhattan.fleet.FleetProtocol.AssignmentMode.EXPLICIT) {
            dev.manhattan.fleet.FleetProtocol.FleetSnapshot snap = fc.snapshot();
            if (snap == null || snap.bots.isEmpty()) {
                UiTheme.textColored(DIM, "No fleet bots seen yet.");
            } else {
                ImBoolean cb = new ImBoolean();
                for (dev.manhattan.fleet.FleetProtocol.BotInfo bot : snap.bots) {
                    if ("EDITOR".equals(bot.mode) || "LOCAL".equals(bot.mode)) continue;
                    cb.set(fleetSelectedBots.contains(bot.name));
                    String label = bot.name + (bot.online ? "" : " (offline)") + "##pickBot_" + bot.name;
                    if (ImGui.checkbox(label, cb)) {
                        if (cb.get()) fleetSelectedBots.add(bot.name);
                        else fleetSelectedBots.remove(bot.name);
                    }
                }
            }
        } else {
            ImGui.setNextItemWidth(160f * s);
            ImGui.inputText("Only bots with this tag##fleetPoolTag", fleetPoolTag);
            ImGui.setNextItemWidth(90f * s);
            ImGui.inputInt("Bots at most##fleetMaxBots", fleetMaxBots);
            if (fleetMaxBots.get() < 1) fleetMaxBots.set(1);
            ImGui.setNextItemWidth(110f * s);
            ImGui.inputInt("Farthest bot in blocks (0: any)##fleetMaxDist", fleetMaxDist);
            if (fleetMaxDist.get() < 0) fleetMaxDist.set(0);
        }

        ImInt chunkSizeBox = new ImInt(active.chunkSize > 0 ? active.chunkSize : Config.cfg.chunkSize);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("Blocks per chunk side##fleetChunkSize", chunkSizeBox)) {
            active.chunkSize = Math.max(8, Math.min(128, chunkSizeBox.get()));
            GameProjectRuntime.instance().saveActive();
        }
        if (ImGui.isItemHovered()) {
            ImGui.setTooltip("Horizontal chunk size (default 16 = 1 Minecraft chunk). Embedded on submit so all workers match.");
        }

        ImGui.spacing();
        ImGui.checkbox("Record replays (Flashback)##fleetRecEnabled", fleetRecordReplay);
        if (fleetRecordReplay.get()) {
            ImGui.sameLine(0f, 12f * s);
            ImGui.setNextItemWidth(76f * s);
            if (ImGui.inputInt("Minutes per recording##fleetRecSegMin", fleetRecordSegmentMin)) {
                if (fleetRecordSegmentMin.get() < 1) fleetRecordSegmentMin.set(1);
                if (fleetRecordSegmentMin.get() > 60) fleetRecordSegmentMin.set(60);
            }
            dev.manhattan.fleet.FleetProtocol.FleetSnapshot recSnap = fc.snapshot();
            int fbOnline = 0;
            int workersOnline = 0;
            if (recSnap != null && recSnap.bots != null) {
                for (dev.manhattan.fleet.FleetProtocol.BotInfo b : recSnap.bots) {
                    if (b != null && b.online && ("WORKER".equalsIgnoreCase(b.mode) || "BOTH".equalsIgnoreCase(b.mode))) {
                        workersOnline++;
                        if (b.hasFlashback) fbOnline++;
                    }
                }
            }
            UiTheme.textColored(fbOnline > 0 ? OK : WARN,
                    fbOnline > 0
                            ? "Flashback ready on " + fbOnline + "/" + workersOnline + " online worker(s)."
                            : "No online workers report Flashback installed yet.");
        }

        ImGui.spacing();
        List<String> chunkDiags = new ArrayList<>();
        List<dev.manhattan.fleet.FleetProtocol.ChunkSpec> chunks = QueueMod.collectProjectChunkSpecs(active, chunkDiags);
        UiTheme.textColored(chunks.isEmpty() ? WARN : DIM,
                "Project '" + active.name + "' -> " + chunks.size() + " chunk(s) ready to distribute.");
        for (String diag : chunkDiags) {
            ImGui.pushStyleColor(imgui.flag.ImGuiCol.Text, ERR);
            ImGui.textWrapped("! " + diag);
            ImGui.popStyleColor();
        }

        if (Widgets.button("Add to the end of the fleet queue##fleetSubmitBtn", 1)) {
            String err = submitToFleet(active);
            setNotice(err != null ? err : "Queued '" + active.name + "' on the fleet (" + chunks.size() + " chunks).", err != null);
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Bots work the queue from the top; change the order on the Fleet page.");
    }

    /**
     * Sends a project to the end of the fleet queue with the assignment set in the Fleet Submit tab (pool, max bots,
     * range, recording). Used by that tab and by the Jobs page. Returns an error, or null.
     */
    static String submitToFleet(Project project) {
        dev.manhattan.fleet.FleetClient fc = dev.manhattan.fleet.FleetClient.instance();
        if (project == null) return "No project.";
        if (!fc.isConnected()) return "Not connected to a fleet server.";
        if (!fc.isEditorAllowed()) return "This client may not edit the fleet (Editor mode and op level 2 needed).";
        project.ensureInitialized();
        List<String> chunkDiags = new ArrayList<>();
        List<dev.manhattan.fleet.FleetProtocol.ChunkSpec> chunks = QueueMod.collectProjectChunkSpecs(project, chunkDiags);
        if (chunks.isEmpty()) {
            return "'" + project.name + "' has 0 chunks: " + (chunkDiags.isEmpty()
                    ? "enable a task with a valid area or schematic placement first."
                    : String.join(" | ", chunkDiags));
        }
        dev.manhattan.fleet.FleetProtocol.AssignmentPolicy pol = new dev.manhattan.fleet.FleetProtocol.AssignmentPolicy();
        pol.mode = fleetAssignMode;
        pol.explicitBots = new ArrayList<>(fleetSelectedBots);
        pol.poolTag = fleetPoolTag.get().trim();
        pol.maxBots = Math.max(1, fleetMaxBots.get());
        pol.maxDistance = Math.max(0, fleetMaxDist.get());
        pol.priority = fleetPriority.get();

        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        String dim = (mc != null && mc.level != null)
                ? mc.level.dimension().identifier().toString()
                : "minecraft:overworld";
        Project prepared = QueueMod.prepareProjectForFleetSubmit(project);
        List<String> missing = QueueMod.missingSchematics(prepared);
        if (!missing.isEmpty()) return "Not submitted, the bots would lack a schematic. " + String.join(" | ", missing);
        dev.manhattan.fleet.FleetProtocol.RecordingPolicy recPol = new dev.manhattan.fleet.FleetProtocol.RecordingPolicy();
        recPol.enabled = fleetRecordReplay.get();
        recPol.segmentSeconds = Math.max(1, Math.min(60, fleetRecordSegmentMin.get())) * 60;
        if (!fc.submitProject(prepared, dim, pol, chunks, recPol)) return fc.lastNotice();
        return null;
    }

    /** One line on what {@link #submitToFleet} will use, for the Jobs page. */
    static String fleetSubmitSummary() {
        boolean explicit = fleetAssignMode == dev.manhattan.fleet.FleetProtocol.AssignmentMode.EXPLICIT;
        if (explicit) return "bots: " + (fleetSelectedBots.isEmpty() ? "(none picked)" : String.join(", ", fleetSelectedBots));
        String tag = fleetPoolTag.get().trim();
        return "up to " + Math.max(1, fleetMaxBots.get()) + " bots" + (tag.isEmpty() ? "" : " tagged '" + tag + "'")
                + (fleetMaxDist.get() > 0 ? ", within " + fleetMaxDist.get() + " blocks" : ", any distance")
                + (fleetRecordReplay.get() ? ", Flashback recording" : "");
    }

    private static void setNotice(String msg, boolean error) {
        if (msg != null && !msg.isBlank()) {
            dev.liskov.ui.theme.MubWidgets.ToastHost.push(msg, error ? dev.liskov.core.SemanticColor.DANGER : dev.liskov.core.SemanticColor.MR);
        }
    }
}

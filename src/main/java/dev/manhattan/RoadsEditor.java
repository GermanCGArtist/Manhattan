package dev.manhattan;

import com.google.gson.JsonObject;
import dev.harlem.Harlem;
import dev.harlem.draw.CrossSection;
import dev.harlem.draw.DraftCheck;
import dev.harlem.draw.RoadDraft;
import dev.harlem.draw.Surface;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.SectionType;
import dev.harlem.model.RoadDb.Segment;
import dev.harlem.model.RoadDb.Status;
import dev.harlem.record.RoadRecorder;
import dev.harlem.route.HarlemRouter;
import dev.harlem.route.RoutePlan;
import dev.liskov.ui.theme.MubTheme;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The road editor (the Roads tab of {@link PlacesPage}): the road network with the drawing in it ({@link RoadDrafts}).
 * Roads on the left, the chosen road in the middle, and the map, the check, destinations, reports and a route test on the
 * right. Roads are drawn in the world ({@link RoadPen}) or recorded; here they are named, set up, checked and published.
 * Changes go into the draft and bots see them once it is published; only opening and closing a road works at once.
 */
public final class RoadsEditor {
    private static final RoadsEditor INSTANCE = new RoadsEditor();

    private enum Side { CHECK("Check"), DESTINATIONS("Destinations"), REPORTS("Reports"), ROUTE("Route test"), BLOCKS("Seen blocks");
        final String label;
        Side(String label) { this.label = label; }
    }

    private String selectedRoad;
    private String line;
    private int vertex = -1;
    private final ImString nameBuf = new ImString(32), destBuf = new ImString(48);
    private String nameFor, destFor;
    private final ImInt number = new ImInt();
    private final ImString routeTo = new ImString(48);
    private String notice = "";
    private boolean noticeError;
    private RoutePlan testPlan;
    private Side side = Side.CHECK;

    // checking and publishing
    private List<DraftCheck.Issue> issues = List.of();
    private long checkedVersion = -1;
    /** Roads about to be published despite warnings or a conflict: the next press does it. Null: nothing pending. */
    private String pendingPublish;
    private boolean force;
    private boolean publishing;
    private int publishTicks;

    private long seenSize = -1;

    // recording (keeps going with the window closed)
    private final RoadRecorder recorder = new RoadRecorder();
    private String recordRoad;
    private RoadClass recordClass = RoadClass.STRASSE;
    private int recordWidth = 3;
    private boolean recordPaused;

    // map view
    private float mapZoom = 1f;
    private float mapPanX, mapPanZ;

    private RoadsEditor() {}

    public static RoadsEditor get() {
        return INSTANCE;
    }

    public static void open() {
        PlacesPage.openTab(PlacesPage.Tab.ROADS);
    }

    private static RoadDraft draft() {
        return RoadDrafts.draft();
    }

    /** The road the editor has selected (highlighted in the world), or null. */
    public String selectedRoadId() {
        return PlacesPage.roadsUsed() ? selectedRoad : null;
    }

    public RoutePlan testPlan() {
        return testPlan;
    }

    public RoadRecorder recorder() {
        return recorder;
    }

    /** What the last check found, while it still fits the draft. */
    List<DraftCheck.Issue> issues() {
        return checkedVersion == draft().version() ? issues : List.of();
    }

    // ------------------------------------------------------------------ the pen

    /** Closes the window and takes the pen up. */
    static void pen(RoadPen.Tool tool, String roadId) {
        RoadPen.get().start(tool, roadId);
        ImGuiManager.closeShell();
    }

    // ------------------------------------------------------------------ recording (client tick, commands)

    /** A longer step within one tick is a teleport; gliding and riding stay well below it. */
    private static final double RIDE_JUMP = 24;

    /** Every client tick: feeds the recorder while it records, and keeps the drawing saved. */
    public void tick(Minecraft mc) {
        RoadDrafts.tick(mc, RoadPen.get().on() || recorder.active());
        RoadTestRide.get().tick(mc);
        if (publishing && ++publishTicks > 20 * 30) {
            publishing = false;
            say("The fleet server did not answer. Nothing was lost: publish again.", true);
        }
        if (!recorder.active() || mc.player == null || mc.level == null) return;
        BlockPos b = mc.player.blockPosition();
        P at = roadBelow(b);
        if (at != null) {
            List<P> pts = recorder.samples();
            // standing still or a tick's few steps say nothing new
            if (pts.isEmpty() || pts.get(pts.size() - 1).dist(at) >= 2) recorder.feed(at);
        }
        if (recorder.paused() && !recordPaused) {
            List<P> pts = recorder.samples();
            Util.msg("Teleported: recording paused. Go back to " + (pts.isEmpty() ? "the last point" : pts.get(pts.size() - 1).text())
                    + " to go on, or /roads stop to save what you have.");
        }
        recordPaused = recorder.paused();
    }

    /** The middle of the road below the player, also when riding or flying over it; null over nothing known. */
    private P roadBelow(BlockPos b) {
        Surface seen = RoadDrafts.seen();
        Surface.Spot[] col = seen.column(b.getX(), b.getZ());
        if (col == null) return null;
        Surface.Spot best = null;
        for (Surface.Spot s : col) if (s.y() <= b.getY() + 1 && b.getY() - s.y() <= 64) best = s;
        if (best == null) return null;
        P p = new P(b.getX(), best.y(), b.getZ());
        CrossSection.Measured m = CrossSection.measure(seen, p);
        if (m == null || m.width() == 0) return p;
        recordWidth = Math.min(15, m.width());
        boolean middle = RoadPen.get().snap && (recordClass != RoadClass.AUTOBAHN || m.width() >= 7);
        return middle ? m.middle() : p;
    }

    /** Starts recording {@code roadId}, or a new road of class {@code c}. */
    public String startRecording(String roadId, RoadClass c) {
        if (Minecraft.getInstance().player == null) return "Not in a world.";
        RoadPen.get().stop();
        Road r = roadId == null ? null : draft().view().road(roadId);
        recordRoad = r == null ? null : r.id;
        recordClass = r == null ? c : r.roadClass;
        recorder.start(RIDE_JUMP);
        recordPaused = false;
        return "Recording " + (r == null ? "a new " + recordClass.label : r.name)
                + ": walk, ride or fly along the road. /roads mark on|off|both drops access points, /roads stop ends it.";
    }

    public String mark(AccessKind kind) {
        if (!recorder.active()) return "Not recording a road.";
        recorder.mark(kind);
        return "Access point (" + RoadPen.lower(kind) + ") marked.";
    }

    public String stopRecording() {
        if (!recorder.active()) return "Not recording a road.";
        RoadRecorder.Line rec = recorder.take(1.2);
        if (rec == null) return "Too short: go along the road before stopping.";
        RoadDraft d = draft();
        Road r = recordRoad == null ? null : d.view().road(recordRoad);
        List<P> pts = new ArrayList<>(rec.points());
        boolean start = false;
        if (r != null) {
            // goes on where the road ends; anywhere else it is another road
            List<P> have = RoadDraft.points(r, RoadDraft.mainLine(r));
            if (!have.isEmpty()) {
                P a = have.get(0), z = have.get(have.size() - 1), p = pts.get(0);
                if (z.dist(p) <= 12) start = false;
                else if (a.dist(p) <= 12) start = true;
                else r = null;
            }
        }
        boolean fresh = r == null;
        boolean atStart = start;
        Road[] road = {r};
        String[] err = {null};
        d.group(() -> {
            if (road[0] == null) road[0] = d.addRoad(recordClass, RoadDrafts.dimension());
            String l = RoadDraft.mainLine(road[0]);
            err[0] = d.extend(road[0].id, l, pts, atStart, recordWidth, 3);
            for (RoadRecorder.Mark m : rec.marks()) {
                Road now = d.view().road(road[0].id);
                RoadDraft.Place best = null;
                for (Carriageway c : now.carriageways) {
                    RoadDraft.Place p = RoadDraft.nearest(now, c.id, m.at(), 32);
                    if (p != null && (best == null || p.pos().dist(m.at()) < best.pos().dist(m.at()))) best = p;
                }
                if (best != null && err[0] == null) err[0] = d.addAccess(best, m.kind());
            }
        });
        Road now = d.view().road(road[0].id);
        if (now == null) return "The road being recorded is gone.";
        select(now.id);
        return now.name + (fresh ? " (new)" : "") + ": " + Math.round(now.length()) + " blocks recorded into the draft."
                + (err[0] == null ? "" : " " + err[0]);
    }

    /** For the help on screen; null when not recording. */
    String recordingLine() {
        if (!recorder.active()) return null;
        Road r = recordRoad == null ? null : draft().view().road(recordRoad);
        return "Recording " + (r == null ? "a new " + recordClass.label : r.name) + ": " + recorder.sampleCount() + " points, " + recorder.markCount() + " access"
                + (recorder.paused() ? "  (paused: go back to the last point)" : "") + "   /roads stop";
    }

    // ------------------------------------------------------------------ page

    private void select(String roadId) {
        selectedRoad = roadId;
        line = null;
        vertex = -1;
    }

    /** The editor, inside the Roads tab of {@link PlacesPage}. */
    void renderPage() {
        float s = Ui.s();
        drawTopBar(s);
        float availH = ImGui.getContentRegionAvailY() - ImGui.getFrameHeightWithSpacing();
        float availW = ImGui.getContentRegionAvailX();
        float listW = Math.min(250f * s, Math.max(200f * s, availW * 0.22f));
        float mapW = Math.min(400f * s, Math.max(280f * s, availW * 0.34f));
        child("##harlem_list", listW, availH, UiTheme.PANEL, () -> drawList(s));
        ImGui.sameLine(0f, 14f * s);
        child("##harlem_detail", availW - listW - mapW - 28f * s, availH, UiTheme.PANEL, () -> drawDetail(s));
        ImGui.sameLine(0f, 14f * s);
        child("##harlem_map", 0f, availH, UiTheme.PANEL, () -> drawRight(s));
        if (!notice.isEmpty()) UiTheme.textColored(noticeError ? UiTheme.ERR : UiTheme.DIM, notice);
        else UiTheme.textColored(UiTheme.GUTTER, "Changes stay in the draft until you publish it. Opening and closing a road works at once.");
    }

    private static void child(String id, float w, float h, int bg, Runnable body) {
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(bg), UiTheme.g(bg), UiTheme.b(bg), 1f);
        if (ImGui.beginChild(id, w, h, true)) body.run();
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    private void say(String msg, boolean err) {
        notice = msg == null ? "" : msg;
        noticeError = err;
    }

    /** Null is fine: then {@code good} is said. */
    private void said(String problem, String good) {
        say(problem == null ? good : problem, problem != null);
    }

    private void drawTopBar(float s) {
        RoadDraft d = draft();
        int changed = d.changedRoads().size() + d.removedRoads().size();
        if (d.isEmpty()) UiTheme.textColored(UiTheme.GUTTER, "Nothing unpublished");
        else UiTheme.textColored(UiTheme.WARN, "Draft: " + changed + (changed == 1 ? " road" : " roads") + " changed");
        ImGui.sameLine(0f, 10f * s);
        if (Ui.button("Undo##road_undo", Ui.NORMAL)) say(d.undo() ? "Undone." : "Nothing to undo.", false);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Redo##road_redo", Ui.NORMAL)) say(d.redo() ? "Done again." : "Nothing to do again.", false);
        if (!d.isEmpty()) {
            ImGui.sameLine(0f, 10f * s);
            if (Ui.button("Check##road_check", Ui.NORMAL)) {
                check(null);
                say(issues.isEmpty() ? "The check found nothing." : issues.size() + " things to look at, on the right.", false);
            }
            ImGui.sameLine(0f, 4f * s);
            publishButton("Publish all", "*");
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Discard all##road_discard", Ui.DANGER)) {
                d.discard();
                say("The draft is thrown away. Undo brings it back.", false);
            }
        }
        ImGui.sameLine(0f, 14f * s);
        boolean connected = dev.manhattan.fleet.FleetClient.instance().isConnected();
        String sync = connected ? (Harlem.hasUnsynced() ? "fleet: sending changes" : "fleet: in sync (rev " + Harlem.db().revision + ")")
                : (Harlem.hasUnsynced() ? "local: changes wait for the fleet server" : "local");
        UiTheme.textColored(connected ? UiTheme.OK : UiTheme.GUTTER, sync + "   roads.mode = " + Harlem.config().mode);
    }

    // ------------------------------------------------------------------ checking and publishing

    private void check(Set<String> only) {
        RoadDraft d = draft();
        issues = DraftCheck.check(d.view(), only == null ? d.changedRoads() : only, RoadDrafts.seen(), RoadDrafts::opensDoor);
        checkedVersion = d.version();
        side = Side.CHECK;
    }

    /** {@code what}: a road's id, or "*" for everything. The first press checks; with warnings a second one publishes. */
    private void publishButton(String label, String what) {
        boolean again = what.equals(pendingPublish) && checkedVersion == draft().version();
        if (publishing) {
            UiTheme.textColored(UiTheme.DIM, "publishing ...");
            return;
        }
        if (!Ui.button((again ? force ? "Overwrite theirs" : "Publish anyway" : label) + "##road_pub_" + what, again ? Ui.DANGER : Ui.PRIMARY)) return;
        Set<String> only = what.equals("*") ? null : Set.of(what);
        if (!again) {
            force = false;
            check(only);
            long real = issues.stream().filter(i -> !i.unchecked()).count();
            if (real > 0) {
                pendingPublish = what;
                say(real + " things to look at first, on the right. Press again to publish anyway.", true);
                return;
            }
        }
        send(what, only);
    }

    private void send(String what, Set<String> only) {
        RoadDraft d = draft();
        JsonObject body = d.publishBody(only, force);
        publishing = true;
        publishTicks = 0;
        pendingPublish = null;
        Harlem.publish(body, answer -> {
            publishing = false;
            boolean ok = answer.has("ok") && answer.get("ok").getAsBoolean();
            String text = answer.has("message") ? answer.get("message").getAsString() : "";
            if (ok) {
                d.published(body);
                force = false;
                say("Published. " + text, false);
                return;
            }
            var conflicts = answer.has("conflicts") ? answer.getAsJsonArray("conflicts") : new com.google.gson.JsonArray();
            if (!conflicts.isEmpty()) {
                List<String> names = new ArrayList<>();
                for (var c : conflicts) names.add(c.getAsString());
                pendingPublish = what;
                checkedVersion = d.version();
                force = true;
                say("Not published. " + String.join(", ", names) + ": changed by somebody else since you began. Overwrite theirs, or discard your change to it.", true);
            } else {
                say("Not published. " + text, true);
            }
        });
    }

    // ------------------------------------------------------------------ the list

    private void drawList(float s) {
        UiTheme.textColored(UiTheme.DIM, "Draw a new road");
        for (RoadClass c : RoadClass.values()) {
            if (Ui.button("+ " + c.prefix + "##harlem_new_" + c.prefix, Ui.PRIMARY)) {
                RoadPen.get().newClass = c;
                pen(RoadPen.Tool.DRAW, null);
            }
            Ui.tooltip(c.label + ": closes this window; click along the road in the world.");
            ImGui.sameLine(0f, 4f * s);
        }
        ImGui.newLine();
        if (Ui.button("Pen##road_pen", Ui.NORMAL)) pen(RoadPen.Tool.SECTION, null);
        Ui.tooltip("Change roads in the world: sections, entries, junctions, points, doors and destinations.");
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("Snap to the middle##road_snap", RoadPen.get().snap)) RoadPen.get().snap = !RoadPen.get().snap;
        Ui.tooltip("Puts points in the middle of the road surface you click, and takes its width over.");
        ImGui.separator();
        List<Road> roads = new ArrayList<>(draft().view().roads);
        roads.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        if (roads.isEmpty()) UiTheme.textColored(UiTheme.GUTTER, "No roads yet.");
        for (Road r : roads) {
            Road pub = Harlem.db().road(r.id);
            Status st = pub == null ? r.status : pub.status;
            String label = r.name + "  " + r.roadClass.label + "  " + Math.round(r.length()) + " b"
                    + (st != Status.OPEN ? "  [" + st + "]" : "") + (pub == null ? "  (new)" : draft().changed(r.id) ? "  (changed)" : "");
            if (ImGui.selectable(label + "##road_" + r.id, r.id.equals(selectedRoad))) select(r.id);
        }
        for (String id : draft().removedRoads()) {
            Road pub = Harlem.db().road(id);
            UiTheme.textColored(UiTheme.GUTTER, (pub == null ? "?" : pub.name) + "  (deleted in the draft)");
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Keep##road_keep_" + id, Ui.NORMAL)) draft().discardRoad(id);
        }
        ImGui.separator();
        UiTheme.textColored(UiTheme.DIM, recorder.active() ? "Recording" : "Record a new road");
        if (recorder.active()) {
            UiTheme.textColored(UiTheme.WARN, recordingLine());
            for (AccessKind k : AccessKind.values()) {
                if (Ui.button(RoadPen.label(k) + "##rec_" + k, Ui.NORMAL)) say(mark(k), false);
                ImGui.sameLine(0f, 4f * s);
            }
            ImGui.newLine();
            if (Ui.button("Stop and save##rec_stop", Ui.PRIMARY)) say(stopRecording(), false);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Cancel##rec_cancel", Ui.DANGER)) {
                recorder.cancel();
                say("Recording cancelled.", false);
            }
        } else {
            for (RoadClass c : RoadClass.values()) {
                if (Ui.button("o " + c.prefix + "##rec_new_" + c.prefix, Ui.NORMAL)) {
                    Util.msg(startRecording(null, c));
                    ImGuiManager.closeShell();
                }
                Ui.tooltip("Records a new " + c.label + " while you walk, ride or fly along it.");
                ImGui.sameLine(0f, 4f * s);
            }
            ImGui.newLine();
        }
    }

    // ------------------------------------------------------------------ the chosen road

    private void drawDetail(float s) {
        RoadDraft d = draft();
        Road road = selectedRoad == null ? null : d.view().road(selectedRoad);
        if (road == null) {
            UiTheme.textColored(UiTheme.GUTTER, "Choose a road on the left, or draw one.");
            return;
        }
        Road pub = Harlem.db().road(road.id);
        if (!road.id.equals(nameFor)) {
            nameBuf.set(road.name);
            nameFor = road.id;
        }
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, road.name + "  " + road.roadClass.label.toUpperCase(Locale.ROOT));
        ImGui.popFont();
        UiTheme.textColored(UiTheme.DIM, Math.round(road.length()) + " blocks, " + road.access.size() + " access points, " + road.doors.size() + " doors");
        if (d.changed(road.id)) {
            publishButton("Publish this road", road.id);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Discard changes##road_disc", Ui.DANGER)) {
                d.discardRoad(road.id);
                say("Changes to " + road.name + " thrown away. Undo brings them back.", false);
                return;
            }
        }
        if (road.access.isEmpty() && road.roadClass != RoadClass.STRASSE && road.roadClass != RoadClass.PATH) {
            UiTheme.textColored(UiTheme.WARN, "Only its two ends lead on and off. Set entries and exits with the pen (3) for more.");
        }

        ImGui.setNextItemWidth(90f * s);
        ImGui.inputText("##harlem_name", nameBuf);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Rename##harlem_rename", Ui.NORMAL)) {
            String n = nameBuf.get().trim();
            Road other = d.view().roadByName(n);
            if (n.isEmpty()) say("A road needs a name.", true);
            else if (other != null && !other.id.equals(road.id)) say(n + " exists already.", true);
            else d.edit(road.id, r -> r.name = n);
        }
        ImGui.sameLine(0f, 10f * s);
        if (Ui.button("Delete road##harlem_delete", Ui.DANGER)) {
            d.deleteRoad(road.id);
            select(null);
            say(road.name + " deleted in the draft. Undo brings it back.", false);
            return;
        }

        if (Ui.button("Go on drawing##road_draw", Ui.PRIMARY)) pen(RoadPen.Tool.DRAW, road.id);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Record##harlem_rec", Ui.NORMAL)) {
            Util.msg(startRecording(road.id, road.roadClass));
            ImGuiManager.closeShell();
        }
        Ui.tooltip("Adds to the road's end (or its start) while you walk, ride or fly along it.");

        // status and flags
        ImGui.separator();
        Status now = pub == null ? road.status : pub.status;
        UiTheme.textColored(UiTheme.DIM, "STATUS (works at once)");
        for (Status st : new Status[]{Status.OPEN, Status.MAINTENANCE, Status.CLOSED}) {
            ImGui.sameLine(0f, 6f * s);
            if (Ui.chip(RoadPen.lower(st) + "##harlem_st_" + st, now == st)) {
                if (pub != null) Harlem.setStatus(road.id, null, -1, st);
                else d.edit(road.id, r -> r.status = st);
            }
        }
        UiTheme.textColored(UiTheme.DIM, "ON THIS ROAD (the road decides)");
        if (Ui.check("May break blocks" + "##harlem_fl_break", road.flags.allowBreak)) d.edit(road.id, r -> r.flags.allowBreak = !r.flags.allowBreak);
        if (Ui.check("May place blocks" + "##harlem_fl_place", road.flags.allowPlace)) d.edit(road.id, r -> r.flags.allowPlace = !r.flags.allowPlace);
        if (Ui.check("May fight mobs" + "##harlem_fl_fight", road.flags.allowFighting)) d.edit(road.id, r -> r.flags.allowFighting = !r.flags.allowFighting);
        if (!road.flags.allowFighting) {
            number("Leave below health", "##harlem_leave_hp", road.flags.leaveBelowHealth, 1, 20, v -> d.edit(road.id, r -> r.flags.leaveBelowHealth = v), s);
        }

        // lines
        ImGui.separator();
        List<String> lines = new ArrayList<>();
        if (road.centre != null) lines.add(RoadDraft.centreId(road.id));
        for (Carriageway c : road.carriageways) lines.add(c.id);
        if (!lines.contains(line)) {
            line = lines.get(0);
            vertex = -1;
        }
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            boolean middle = road.centre != null && i == 0;
            int n = i + (road.centre != null ? 0 : 1);
            String label = (middle ? "Middle line" : road.roadClass == RoadClass.AUTOBAHN ? "Direction " + n : "Line " + n) + " (" + RoadDraft.points(road, l).size() + ")";
            if (Ui.chip(label + "##harlem_cw_" + i, l.equals(line))) {
                line = l;
                vertex = -1;
            }
            if (i + 1 < lines.size()) ImGui.sameLine(0f, 6f * s);
        }
        if (road.centre != null) {
            RoadDb.Centre c = road.centre;
            number("Width of a direction", "##road_lane", c.laneWidth, 1, 15, v -> d.editCentre(road.id, x -> x.laneWidth = v), s);
            number("Blocks between them", "##road_gap", c.gap, 0, 32, v -> d.editCentre(road.id, x -> x.gap = v), s);
            if (Ui.check("Bots keep left##road_left", c.leftHand)) d.editCentre(road.id, x -> x.leftHand = !x.leftHand);
        }
        List<P> pts = RoadDraft.points(road, line);
        List<Segment> segs = RoadDraft.segments(road, line);
        if (pts.size() >= 3) {
            if (Ui.button("Straighten##harlem_straight", Ui.NORMAL)) {
                int before = pts.size();
                String err = d.straighten(road.id, line, STRAIGHTEN_TOLERANCE);
                int after = RoadDraft.points(d.view().road(road.id), line).size();
                said(err, "Straightened: " + before + " to " + after + " points.");
                vertex = -1;
                return;
            }
            Ui.tooltip("Puts points that are a block or two off to the side back on the line. Corners, steps, access points and junctions stay.");
            ImGui.sameLine(0f, 4f * s);
        }
        if (RoadTestRide.get().active()) {
            if (Ui.button("Stop the test ride##road_ride", Ui.DANGER)) say(RoadTestRide.get().stop(), false);
        } else if (pts.size() >= 2 && Ui.button("Test ride##road_ride", Ui.NORMAL)) {
            Carriageway c = road.carriageway(line);
            String msg = RoadTestRide.get().start(road, line, c != null && c.oneWay);
            say(msg, false);
            if (RoadTestRide.get().active()) {
                Util.msg(msg);
                ImGuiManager.closeShell();
            }
        }
        if (pts.size() >= 2 && !RoadTestRide.get().active()) Ui.tooltip("Your own player walks the line, without breaking or placing anything, and marks where it got stuck or was slow.");
        if (RoadTestRide.get().roadId().equals(road.id) && !RoadTestRide.get().trouble().isEmpty()) {
            UiTheme.textColored(UiTheme.WARN, "Test ride: " + RoadTestRide.get().trouble().size() + " problems");
            for (RoadTestRide.Trouble t : RoadTestRide.get().trouble()) UiTheme.textColored(UiTheme.DIM, "  " + t.at().text() + "  " + t.text());
            if (Ui.button("Clear##road_ride_clear", Ui.NORMAL)) RoadTestRide.get().clear();
        }

        float listH = Math.max(120f * s, ImGui.getContentRegionAvailY() * (vertex < 0 ? 0.95f : 0.45f));
        if (ImGui.beginChild("##harlem_vertices", 0f, listH, true)) {
            // only the rows on screen: a long road has thousands
            float row = ImGui.getTextLineHeightWithSpacing();
            int from = Math.max(0, (int) (ImGui.getScrollY() / row) - 2), to = Math.min(pts.size(), from + (int) (listH / row) + 5);
            if (from > 0) ImGui.dummy(1f, from * row - ImGui.getStyle().getItemSpacingY());
            for (int i = from; i < to; i++) {
                String seg = "";
                if (i < segs.size()) {
                    Segment sg = segs.get(i);
                    seg = "  w" + sg.width + " h" + sg.headroom + (sg.type == SectionType.NORMAL ? "" : " " + RoadPen.lower(sg.type))
                            + (sg.status != Status.OPEN ? " " + sg.status : "") + (sg.damage != null && !sg.damage.isEmpty() ? " DAMAGED" : "");
                }
                String acc = "";
                for (AccessPoint a : road.access) if (a.carriageway.equals(line) && a.vertex == i) acc += "  [" + RoadPen.label(a.kind) + "]";
                if (ImGui.selectable("#" + i + "  " + pts.get(i).text() + seg + acc + "##v" + i, vertex == i)) vertex = i;
            }
            if (to < pts.size()) ImGui.dummy(1f, (pts.size() - to) * row);
        }
        ImGui.endChild();
        if (vertex >= 0 && vertex < pts.size()) drawVertexTools(road, pts, segs, s);
    }

    /** A labelled number field that reports a change. */
    private void number(String label, String id, int value, int min, int max, Consumer<Integer> set, float s) {
        number.set(value);
        ImGui.alignTextToFramePadding();
        ImGui.textUnformatted(label);
        ImGui.sameLine(170f * s);
        ImGui.setNextItemWidth(90f * s);
        if (!ImGui.inputInt(id, number)) return;
        int v = Math.max(min, Math.min(max, number.get()));
        if (v != value) set.accept(v);
    }

    /** Changes the piece after a point. */
    private void piece(Road road, int i, Consumer<Segment> change) {
        List<P> v = RoadDraft.points(road, line);
        said(draft().editStretch(new RoadDraft.Place(road.id, line, i, 0, v.get(i)), new RoadDraft.Place(road.id, line, i, 1, v.get(i + 1)), change), "");
    }

    private void drawVertexTools(Road road, List<P> pts, List<Segment> segs, float s) {
        RoadDraft d = draft();
        int vi = vertex;
        boolean middle = line.equals(RoadDraft.centreId(road.id));
        UiTheme.textColored(UiTheme.DIM, "POINT #" + vi);
        ImGui.sameLine(0f, 8f * s);
        if (Ui.button("Move to my feet##harlem_mv", Ui.NORMAL)) {
            P me = me();
            if (me != null) said(d.movePoint(road.id, line, vi, me), "Point moved.");
            return;
        }
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Delete##harlem_delv", Ui.DANGER)) {
            said(d.removePoint(road.id, line, vi), "Point removed.");
            vertex = -1;
            return;
        }
        if (vi < segs.size() && vi + 1 < pts.size()) {
            Segment sg = segs.get(vi);
            UiTheme.textColored(UiTheme.DIM, "THE PIECE AFTER IT");
            number("Width", "##harlem_sw", sg.width, 1, 15, v -> piece(road, vi, x -> x.width = v), s);
            number("Headroom", "##harlem_sh", sg.headroom, 2, 10, v -> piece(road, vi, x -> x.headroom = v), s);
            for (SectionType t : SectionType.values()) {
                if (t != SectionType.NORMAL) Ui.flow(RoadPen.label(t));
                if (Ui.chip(RoadPen.label(t) + "##road_type_" + t, sg.type == t)) piece(road, vi, x -> x.paint(t));
            }
            Road pub = Harlem.db().road(road.id);
            Carriageway pc = pub == null ? null : pub.carriageway(line);
            int pi = -1;
            if (pc != null) {
                for (int i = 0; i + 1 < pc.vertices.size(); i++) if (pc.vertices.get(i).equals(pts.get(vi)) && pc.vertices.get(i + 1).equals(pts.get(vi + 1))) pi = i;
            }
            if (pi >= 0) {
                Segment real = pc.segments.get(pi);
                int at = pi;
                UiTheme.textColored(UiTheme.DIM, "Status (works at once)");
                for (Status st : Status.values()) {
                    ImGui.sameLine(0f, 4f * s);
                    if (Ui.chip(RoadPen.lower(st) + "##harlem_ss_" + st, real.status == st)) Harlem.setStatus(road.id, line, at, st);
                }
                if (real.damage != null && !real.damage.isEmpty()) {
                    UiTheme.textColored(UiTheme.WARN, "Damage reported: " + real.damage);
                    ImGui.sameLine(0f, 6f * s);
                    if (Ui.button("Repaired##harlem_fix", Ui.NORMAL)) Harlem.setStatus(road.id, line, at, Status.OPEN);
                }
                double tpb = dev.harlem.HarlemTimings.ticksPerBlock(line, pi);
                if (tpb > 0) UiTheme.textColored(UiTheme.GUTTER, String.format(Locale.ROOT, "Measured: %.1f ticks per block (cost x%.2f)", tpb, dev.harlem.HarlemTimings.factor(line, pi)));
            }
        }
        if (middle) return;
        AccessPoint here = null;
        for (AccessPoint a : road.access) if (a.carriageway.equals(line) && a.vertex == vi) here = a;
        UiTheme.textColored(UiTheme.DIM, "GETTING ON AND OFF HERE");
        for (AccessKind k : AccessKind.values()) {
            ImGui.sameLine(0f, 4f * s);
            boolean on = here != null && here.kind == k;
            if (!Ui.chip(RoadPen.label(k) + "##harlem_ak_" + k, on)) continue;
            if (on) d.edit(road.id, r -> r.access.removeIf(a -> a.carriageway.equals(line) && a.vertex == vi));
            else said(d.addAccess(new RoadDraft.Place(road.id, line, Math.min(vi, pts.size() - 2), vi == pts.size() - 1 ? 1 : 0, pts.get(vi)), k), "");
        }
        if (here != null) {
            String id = here.id;
            if (Ui.button("Walk to it from my feet##harlem_ho", Ui.NORMAL)) {
                P me = me();
                d.edit(road.id, r -> {
                    for (AccessPoint a : r.access) if (a.id.equals(id)) a.pos = me;
                });
            }
            Ui.tooltip("Bots walk to this place first, then onto the road.");
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(UiTheme.GUTTER, here.pos == null ? "(straight onto the point)" : "from " + here.pos.text());
        }
    }

    /** Points up to this far off the line are put back on it. */
    private static final double STRAIGHTEN_TOLERANCE = 2.5;

    // ------------------------------------------------------------------ the right side

    private void drawRight(float s) {
        UiTheme.textColored(UiTheme.DIM, "Map");
        drawMap(s, Math.max(180f * s, ImGui.getContentRegionAvailY() * 0.45f));
        ImGui.separator();
        for (Side x : Side.values()) {
            String n = x == Side.CHECK && !issues().isEmpty() ? " (" + issues().size() + ")" : x == Side.REPORTS && !Harlem.db().reports.isEmpty() ? " (" + Harlem.db().reports.size() + ")" : "";
            if (x != Side.CHECK) Ui.flow(x.label + n);
            if (Ui.chip(x.label + n + "##road_side_" + x, side == x)) {
                side = x;
                seenSize = -1;
            }
        }
        if (ImGui.beginChild("##harlem_side", 0f, 0f, false)) {
            switch (side) {
                case CHECK -> drawCheck();
                case DESTINATIONS -> drawDestinations(s);
                case REPORTS -> drawReports(s);
                case ROUTE -> drawRouteTest(s);
                case BLOCKS -> drawSeen();
            }
        }
        ImGui.endChild();
    }

    private void drawCheck() {
        if (draft().isEmpty()) {
            Ui.note("Nothing is waiting to be published.");
            return;
        }
        if (checkedVersion != draft().version()) {
            Ui.note("Press Check to look the draft over before you publish it.");
            return;
        }
        if (issues.isEmpty()) UiTheme.textColored(UiTheme.OK, "The check found nothing.");
        for (DraftCheck.Issue i : issues) {
            UiTheme.textColored(i.unchecked() ? UiTheme.GUTTER : UiTheme.WARN, i.road() + (i.at() == null ? "" : "  " + i.at().text()));
            Ui.note("  " + i.text());
        }
    }

    private void drawDestinations(float s) {
        RoadDraft d = draft();
        Ui.note("Chests, beds and areas that paths lead to. Bots take the path for every trip there and back.");
        if (Ui.button("Add in the world##dest_add", Ui.PRIMARY)) pen(RoadPen.Tool.PLACE, null);
        List<RoadDb.Destination> all = new ArrayList<>(d.view().destinations);
        all.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        for (RoadDb.Destination x : all) {
            boolean open = x.id.equals(destFor);
            if (ImGui.selectable(x.name + "  " + RoadPen.lower(x.kind) + "  " + (x.pos == null ? "" : x.pos.text())
                    + (x.ends.isEmpty() ? "  (no path)" : "") + "##dest_" + x.id, open)) {
                destFor = open ? null : x.id;
                destBuf.set(x.name);
            }
            if (!open) continue;
            ImGui.setNextItemWidth(140f * s);
            ImGui.inputText("##dest_name", destBuf);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Rename##dest_ren", Ui.NORMAL) && !destBuf.get().isBlank()) {
                RoadDb.Destination n = RoadDraft.copy(x);
                n.name = destBuf.get().trim();
                d.putDestination(n);
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Delete##dest_del", Ui.DANGER)) d.removeDestination(x.id);
            for (RoadDb.Ref e : x.ends) {
                Road r = d.view().roadOf(e.carriageway());
                P p = d.view().posOf(e);
                UiTheme.textColored(UiTheme.DIM, "  path " + (r == null ? "?" : r.name) + " at " + (p == null ? "?" : p.text()));
            }
        }
        if (all.isEmpty()) UiTheme.textColored(UiTheme.GUTTER, "None yet.");
    }

    private void drawReports(float s) {
        List<RoadDb.Report> reports = Harlem.db().reports;
        if (reports.isEmpty()) Ui.note("No bot has reported a blocked or damaged road.");
        for (int i = reports.size() - 1; i >= 0; i--) {
            RoadDb.Report rep = reports.get(i);
            Road r = Harlem.db().road(rep.road);
            UiTheme.textColored(UiTheme.WARN, (r == null ? "?" : r.name) + " piece " + rep.segment + ": " + rep.reason);
            UiTheme.textColored(UiTheme.GUTTER, "  " + (rep.pos == null ? "" : rep.pos.text()) + "  " + rep.bot);
            ImGui.sameLine(0f, 6f * s);
            if (Ui.button("Open again##rep_" + rep.id, Ui.NORMAL)) {
                reopen(rep);
                return;
            }
        }
    }

    private void drawRouteTest(float s) {
        Ui.note("Shows which roads a bot would take from where you are. It uses the draft.");
        ImGui.setNextItemWidth(150f * s);
        ImGui.inputTextWithHint("##harlem_route", "x y z", routeTo);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Test##harlem_test", Ui.PRIMARY)) {
            P me = me(), to = parse(routeTo.get());
            if (me == null || to == null) say("Give the goal as three numbers: x y z.", true);
            else {
                testPlan = new HarlemRouter(draft().view()).route(me, to, Harlem.config().settings(RoadDrafts.dimension()));
                say("Route: " + testPlan.summary() + "  (road " + fmt(testPlan.roadCost()) + ", straight " + fmt(testPlan.directCost()) + ")", false);
            }
        }
        if (testPlan != null) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Clear##harlem_test_clear", Ui.NORMAL)) testPlan = null;
            Ui.note(testPlan.summary());
        }
    }

    private void drawSeen() {
        if (seenSize < 0) seenSize = RoadDrafts.seen().size();
        Ui.note("The way finder knows only blocks you have seen while the pen was on. They are kept on this computer, up to 256 MB for each dimension of a world.");
        UiTheme.textColored(UiTheme.DIM, String.format(Locale.ROOT, "This dimension: %.1f MB", seenSize / 1048576.0));
        if (Ui.button("Delete them##road_seen_del", Ui.DANGER)) {
            RoadDrafts.forgetSeen();
            seenSize = 0;
            say("Seen blocks deleted. Fly along the road again before you use the way finder.", false);
        }
    }

    /** Clears a report and opens its piece again, at once. */
    private void reopen(RoadDb.Report rep) {
        Harlem.setStatus(rep.road, rep.carriageway, rep.segment, Status.OPEN);
        JsonObject body = new JsonObject();
        body.addProperty("id", rep.id);
        Harlem.edit(db -> db.reports.removeIf(x -> x.id.equals(rep.id)), Harlem.OP_CLEAR_REPORT, body);
        say("Report cleared, piece open again.", false);
    }

    private void drawMap(float s, float h) {
        float w = ImGui.getContentRegionAvailX();
        float x0 = ImGui.getCursorScreenPosX(), y0 = ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##harlem_map_canvas", w, h);
        boolean hovered = ImGui.isItemHovered();
        if (hovered) {
            float wheel = ImGui.getIO().getMouseWheel();
            if (wheel != 0) mapZoom = Math.max(0.05f, Math.min(20f, mapZoom * (wheel > 0 ? 1.25f : 0.8f)));
            if (ImGui.isMouseDragging(0)) {
                mapPanX -= ImGui.getIO().getMouseDeltaX() / mapZoom;
                mapPanZ -= ImGui.getIO().getMouseDeltaY() / mapZoom;
            }
        }
        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addRectFilled(x0, y0, x0 + w, y0 + h, UiTheme.u32(UiTheme.BG));
        P me = me();
        double cx = (me == null ? 0 : me.x()) + mapPanX, cz = (me == null ? 0 : me.z()) + mapPanZ;
        float scale = 0.25f * mapZoom;
        dl.pushClipRect(x0, y0, x0 + w, y0 + h, true);
        String hoverRoad = null;
        double hoverD = 8;
        float mx = ImGui.getMousePosX(), my = ImGui.getMousePosY();
        for (Road r : draft().view().roads) {
            int col = UiTheme.u32(roadColor(r));
            boolean sel = r.id.equals(selectedRoad);
            for (Carriageway c : r.carriageways) {
                for (int i = 0; i + 1 < c.vertices.size(); i++) {
                    P a = c.vertices.get(i), b = c.vertices.get(i + 1);
                    float ax = (float) (x0 + w / 2 + (a.x() - cx) * scale), ay = (float) (y0 + h / 2 + (a.z() - cz) * scale);
                    float bx = (float) (x0 + w / 2 + (b.x() - cx) * scale), by = (float) (y0 + h / 2 + (b.z() - cz) * scale);
                    int segCol = i < c.segments.size() && c.segments.get(i).status != Status.OPEN ? UiTheme.u32(UiTheme.ERR) : col;
                    dl.addLine(ax, ay, bx, by, segCol, sel ? 3f * s : 1.6f * s);
                    if (hovered) {
                        double d = distToSeg(mx, my, ax, ay, bx, by);
                        if (d < hoverD) {
                            hoverD = d;
                            hoverRoad = r.id;
                        }
                    }
                }
            }
            for (AccessPoint ap : r.access) {
                Carriageway c = r.carriageway(ap.carriageway);
                if (c == null || ap.vertex >= c.vertices.size()) continue;
                P v = c.vertices.get(ap.vertex);
                float px = (float) (x0 + w / 2 + (v.x() - cx) * scale), py = (float) (y0 + h / 2 + (v.z() - cz) * scale);
                dl.addCircleFilled(px, py, 2.5f * s, UiTheme.u32(UiTheme.OK));
            }
            if (!r.carriageways.isEmpty() && !r.carriageways.get(0).vertices.isEmpty()) {
                P v = r.carriageways.get(0).vertices.get(r.carriageways.get(0).vertices.size() / 2);
                dl.addText((float) (x0 + w / 2 + (v.x() - cx) * scale) + 3, (float) (y0 + h / 2 + (v.z() - cz) * scale) - 14, col, r.name);
            }
        }
        if (me != null) dl.addCircleFilled(x0 + w / 2 - mapPanX * scale, y0 + h / 2 - mapPanZ * scale, 3.5f * s, UiTheme.u32(UiTheme.PLAYER));
        dl.popClipRect();
        if (hovered && hoverRoad != null && ImGui.isMouseClicked(0)) {
            select(hoverRoad);
        }
        UiTheme.textColored(UiTheme.GUTTER, "wheel: zoom, drag: pan, click a road to choose it");
        ImGui.sameLine(0f, 6f * s);
        if (Ui.button("Centre##harlem_map_c", Ui.NORMAL)) {
            mapPanX = mapPanZ = 0;
        }
    }

    static int roadColor(Road r) {
        if (r.status != Status.OPEN) return r.status == Status.MAINTENANCE ? 0xFF9A26 : 0xFF3B3B;
        return switch (r.roadClass) {
            case AUTOBAHN -> 0x3B8BFF;
            case BUNDESSTRASSE -> 0xFFD23B;
            case STRASSE -> 0xE8E8E8;
            case PATH -> 0xC08BFF;
        };
    }

    private static double distToSeg(float px, float py, float ax, float ay, float bx, float by) {
        float dx = bx - ax, dy = by - ay;
        float l2 = dx * dx + dy * dy;
        float t = l2 < 1e-6f ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / l2));
        return Math.hypot(px - (ax + dx * t), py - (ay + dy * t));
    }

    // ------------------------------------------------------------------ helpers

    private static P me() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return null;
        BlockPos b = mc.player.blockPosition();
        return new P(b.getX(), b.getY(), b.getZ());
    }

    private static P parse(String s) {
        String[] parts = s.trim().split("[\\s,]+");
        try {
            if (parts.length == 3) return new P(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            if (parts.length == 2) {
                P me = me();
                return new P(Integer.parseInt(parts[0]), me == null ? 64 : me.y(), Integer.parseInt(parts[1]));
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static String fmt(double d) {
        return Double.isInfinite(d) ? "-" : String.valueOf(Math.round(d));
    }
}

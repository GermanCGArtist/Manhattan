package dev.manhattan;

import com.google.gson.JsonObject;
import dev.harlem.Harlem;
import dev.harlem.model.RoadDb;
import dev.harlem.model.RoadDb.AccessKind;
import dev.harlem.model.RoadDb.AccessPoint;
import dev.harlem.model.RoadDb.Carriageway;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.harlem.model.RoadDb.RoadClass;
import dev.harlem.model.RoadDb.Segment;
import dev.harlem.model.RoadDb.Status;
import dev.harlem.record.RoadRecorder;
import dev.harlem.route.RoutePlan;
import dev.liskov.core.SemanticColor;
import dev.liskov.ui.host.InputMap;
import dev.liskov.ui.host.LiskovUiHost;
import dev.liskov.ui.host.UiLayer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The road editor (the Roads tab of {@link PlacesPage}): create, name, record, edit and inspect Harlem roads.
 * Roads on the left, the chosen road in the middle (flags, status, its carriageways, vertices, access points), and
 * a top-down map with reports and a route tester on the right. Every change is saved at once (and sent to the fleet
 * server when connected). Recording keeps running while you play: {@code /roads mark on|off|both},
 * {@code /roads stop}.
 */
public final class RoadsEditor {
    private static final RoadsEditor INSTANCE = new RoadsEditor();


    private String selectedRoad;
    private int carriageway;
    private int vertex = -1;
    private final ImString nameBuf = new ImString(32);
    private String nameFor;
    private final ImInt widthInt = new ImInt(3);
    private final ImInt headroomInt = new ImInt(3);
    private final ImInt leaveHealthInt = new ImInt(8);
    private final ImInt recordWidth = new ImInt(3);
    private final ImString routeTo = new ImString(48);
    private String notice = "";
    private boolean noticeError;
    /** The editor's route test (drawn in the world too). */
    private RoutePlan testPlan;
    /** A link being made: its start. */
    private RoadDb.Ref linkFrom;

    // recording (keeps going with the window closed)
    private final RoadRecorder recorder = new RoadRecorder();
    private String recordRoad;
    private int recordCw;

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

    // ------------------------------------------------------------------ recording (client tick, commands)

    /** Every client tick: feeds the recorder while it records. */
    public void tick(Minecraft mc) {
        if (!recorder.active() || mc.player == null) return;
        BlockPos b = mc.player.blockPosition();
        if (mc.player.onGround()) recorder.feed(new P(b.getX(), b.getY(), b.getZ()));
        if (recorder.paused() && !recordPaused) {
            List<P> pts = recorder.samples();
            Util.msg("Jump: recording paused. Walk back to " + (pts.isEmpty() ? "the last point" : pts.get(pts.size() - 1).text())
                    + " to go on, or /roads stop to save what you have.");
        }
        recordPaused = recorder.paused();
    }

    private boolean recordPaused;

    public String mark(AccessKind kind) {
        if (!recorder.active()) return "Not recording a road.";
        recorder.mark(kind);
        return "Access point (" + kind.name().toLowerCase(Locale.ROOT) + ") marked.";
    }

    public String stopRecording() {
        if (!recorder.active()) return "Not recording a road.";
        Road r = copy(Harlem.db().road(recordRoad));
        if (r == null || recordCw >= r.carriageways.size()) {
            recorder.cancel();
            return "The road being recorded is gone.";
        }
        Carriageway c = r.carriageways.get(recordCw);
        if (!recorder.finish(r, c, recordWidth.get(), 3)) return "Too short: walk the road before stopping.";
        Harlem.putRoad(r);
        selectedRoad = r.id;
        carriageway = recordCw;
        return r.name + ": recorded " + c.vertices.size() + " vertices, " + Math.round(c.length()) + " blocks.";
    }

    // ------------------------------------------------------------------ page

    /** The editor, inside the Roads tab of {@link PlacesPage}. */
    void renderPage() {
        float s = Ui.s();
        drawTopBar(s);
        float availH = ImGui.getContentRegionAvailY() - ImGui.getFrameHeightWithSpacing();
        float availW = ImGui.getContentRegionAvailX();
        float listW = Math.min(250f * s, Math.max(200f * s, availW * 0.22f));
        float mapW = Math.min(380f * s, Math.max(260f * s, availW * 0.33f));
        child("##harlem_list", listW, availH, UiTheme.PANEL, () -> drawList(s));
        ImGui.sameLine(0f, 14f * s);
        child("##harlem_detail", availW - listW - mapW - 28f * s, availH, UiTheme.PANEL, () -> drawDetail(s));
        ImGui.sameLine(0f, 14f * s);
        child("##harlem_map", 0f, availH, UiTheme.PANEL, () -> drawRight(s));
        if (!notice.isEmpty()) UiTheme.textColored(noticeError ? UiTheme.ERR : UiTheme.DIM, notice);
        else UiTheme.textColored(UiTheme.GUTTER, "Changes save at once. Recording goes on while you play: /roads mark on|off|both, /roads stop.");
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

    private void drawTopBar(float s) {
        boolean connected = dev.manhattan.fleet.FleetClient.instance().isConnected();
        String sync = connected ? (Harlem.hasUnsynced() ? "fleet: sending changes" : "fleet: in sync (rev " + Harlem.db().revision + ")")
                : (Harlem.hasUnsynced() ? "local: changes wait for the fleet server" : "local");
        UiTheme.textColored(connected ? UiTheme.OK : UiTheme.GUTTER, sync);
        ImGui.sameLine(0f, 14f * s);
        String mode = Harlem.config().mode;
        UiTheme.textColored(UiTheme.DIM, "roads.mode = " + mode);
    }

    // ------------------------------------------------------------------ the list

    private void drawList(float s) {
        UiTheme.textColored(UiTheme.DIM, "New road");
        for (RoadClass c : RoadClass.values()) {
            if (Ui.button("+ " + c.prefix + "##harlem_new_" + c.prefix, Ui.PRIMARY)) {
                Road r = RoadDb.newRoad(Harlem.db().nextName(c), c);
                Harlem.putRoad(r);
                selectedRoad = r.id;
                carriageway = 0;
                vertex = -1;
                say(r.name + " (" + c.label + ") created. Record it by walking, or add vertices where you stand.", false);
            }
            ImGui.sameLine(0f, 4f * s);
        }
        ImGui.newLine();
        ImGui.separator();
        List<Road> roads = new ArrayList<>(Harlem.db().roads);
        roads.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        if (roads.isEmpty()) UiTheme.textColored(UiTheme.GUTTER, "No roads yet.");
        for (Road r : roads) {
            String label = r.name + "  " + r.roadClass.label + "  " + Math.round(r.length()) + " b"
                    + (r.status != Status.OPEN ? "  [" + r.status + "]" : "") + (r.unsynced ? "  *" : "");
            if (ImGui.selectable(label + "##road_" + r.id, r.id.equals(selectedRoad))) {
                selectedRoad = r.id;
                carriageway = 0;
                vertex = -1;
            }
        }
        ImGui.separator();
        UiTheme.textColored(UiTheme.DIM, "Recording");
        if (recorder.active()) {
            Road rr = Harlem.db().road(recordRoad);
            UiTheme.textColored(UiTheme.WARN, "Recording " + (rr == null ? "?" : rr.name) + " direction " + (recordCw + 1)
                    + ": " + recorder.sampleCount() + " steps, " + recorder.markCount() + " access"
                    + (recorder.paused() ? "  (PAUSED: walk back to the last point)" : ""));
            if (Ui.button("ON##rec_on", Ui.NORMAL)) say(mark(AccessKind.ON), false);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Off##rec_off", Ui.NORMAL)) say(mark(AccessKind.OFF), false);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Both##rec_both", Ui.NORMAL)) say(mark(AccessKind.BOTH), false);
            if (Ui.button("Stop & save##rec_stop", Ui.PRIMARY)) say(stopRecording(), false);
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Cancel##rec_cancel", Ui.DANGER)) {
                recorder.cancel();
                say("Recording cancelled.", false);
            }
        } else {
            Ui.note("Choose a road, then press Record on its direction.");
        }
    }

    // ------------------------------------------------------------------ the chosen road

    private void drawDetail(float s) {
        Road road = selectedRoad == null ? null : Harlem.db().road(selectedRoad);
        if (road == null) {
            UiTheme.textColored(UiTheme.GUTTER, "Choose a road on the left, or create one.");
            return;
        }
        if (!road.id.equals(nameFor)) {
            nameBuf.set(road.name);
            leaveHealthInt.set(road.flags.leaveBelowHealth);
            nameFor = road.id;
        }
        MubTheme.push(MubTheme.uiBold());
        UiTheme.textColored(UiTheme.ACCENT, road.name + "  " + road.roadClass.label.toUpperCase(Locale.ROOT));
        ImGui.popFont();
        UiTheme.textColored(UiTheme.DIM, Math.round(road.length()) + " blocks, " + road.carriageways.size()
                + (road.carriageways.size() == 1 ? " carriageway" : " carriageways") + ", " + road.access.size() + " access points");
        if (road.access.isEmpty() && road.roadClass != RoadDb.RoadClass.STRASSE) {
            UiTheme.textColored(UiTheme.WARN, "Only its two ends lead on and off. Add access points (select a vertex, ACCESS HERE) for more.");
        }

        ImGui.setNextItemWidth(90f * s);
        ImGui.inputText("##harlem_name", nameBuf);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Rename##harlem_rename", Ui.NORMAL)) {
            String n = nameBuf.get().trim();
            Road other = Harlem.db().roadByName(n);
            if (n.isEmpty()) say("A road needs a name.", true);
            else if (other != null && !other.id.equals(road.id)) say(n + " exists already.", true);
            else change(road, r -> r.name = n);
        }
        ImGui.sameLine(0f, 10f * s);
        if (Ui.button("Delete road##harlem_delete", Ui.DANGER)) {
            Harlem.deleteRoad(road.id);
            selectedRoad = null;
            say(road.name + " deleted.", false);
            return;
        }

        // status and flags
        ImGui.separator();
        UiTheme.textColored(UiTheme.DIM, "STATUS");
        for (Status st : new Status[]{Status.OPEN, Status.MAINTENANCE, Status.CLOSED}) {
            ImGui.sameLine(0f, 6f * s);
            if (Ui.chip(st.name().toLowerCase(Locale.ROOT) + "##harlem_st_" + st, road.status == st)) {
                change(road, r -> r.status = st);
            }
        }
        UiTheme.textColored(UiTheme.DIM, "ON THIS ROAD (the road decides)");
        if (Ui.check("May break blocks" + "##harlem_fl_break", road.flags.allowBreak)) change(road, r -> r.flags.allowBreak = !r.flags.allowBreak);
        if (Ui.check("May place blocks" + "##harlem_fl_place", road.flags.allowPlace)) change(road, r -> r.flags.allowPlace = !r.flags.allowPlace);
        if (Ui.check("May fight mobs" + "##harlem_fl_fight", road.flags.allowFighting)) change(road, r -> r.flags.allowFighting = !r.flags.allowFighting);
        if (!road.flags.allowFighting) {
            ImGui.textUnformatted("Leave below health");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##harlem_leave_hp", leaveHealthInt)) {
                int v = Math.max(1, Math.min(20, leaveHealthInt.get()));
                change(road, r -> r.flags.leaveBelowHealth = v);
            }
        }

        // carriageways
        ImGui.separator();
        for (int i = 0; i < road.carriageways.size(); i++) {
            Carriageway c = road.carriageways.get(i);
            String label = (road.roadClass == RoadClass.AUTOBAHN ? "Direction " + (i + 1) : "Carriageway " + (i + 1))
                    + " (" + c.vertices.size() + ")" + (c.oneWay ? " one-way" : "");
            if (Ui.chip(label + "##harlem_cw_" + i, carriageway == i)) {
                carriageway = i;
                vertex = -1;
            }
            if (i + 1 < road.carriageways.size()) ImGui.sameLine(0f, 6f * s);
        }
        if (carriageway >= road.carriageways.size()) carriageway = 0;
        Carriageway cw = road.carriageways.get(carriageway);

        if (!recorder.active()) {
            ImGui.textUnformatted("Width");
            ImGui.sameLine(0f, 4f * s);
            ImGui.setNextItemWidth(70f * s);
            ImGui.inputInt("##harlem_rec_w", recordWidth);
            recordWidth.set(Math.max(1, Math.min(15, recordWidth.get())));
            ImGui.sameLine(0f, 6f * s);
            if (Ui.button("Record by walking##harlem_rec", Ui.PRIMARY)) {
                recordRoad = road.id;
                recordCw = carriageway;
                recorder.start();
                ImGuiManager.closeShell();
                Util.msg("Recording " + road.name + ": walk the road (in its direction of travel). /roads mark on|off|both drops access points, /roads stop saves.");
            }
        }

        P me = me();
        if (Ui.button("+ Vertex at my feet##harlem_addv", Ui.NORMAL) && me != null) addVertex(road, cw, me);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("+ At looked-at##harlem_addl", Ui.NORMAL)) {
            P look = lookedAt();
            if (look == null) say("Look at a block of the road surface.", true);
            else addVertex(road, cw, look);
        }
        if (cw.vertices.size() >= 3) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Straighten##harlem_straight", Ui.NORMAL)) straighten(road, cw);
            if (ImGui.isItemHovered()) ImGui.setTooltip("Puts points that are a block or two off to the side back on the line. Corners, steps, access points and junctions stay.");
        }

        // vertices
        float listH = Math.max(120f * s, ImGui.getContentRegionAvailY() * 0.42f);
        if (ImGui.beginChild("##harlem_vertices", 0f, listH, true)) {
            for (int i = 0; i < cw.vertices.size(); i++) {
                P v = cw.vertices.get(i);
                String seg = "";
                if (i < cw.segments.size()) {
                    Segment sg = cw.segments.get(i);
                    seg = "  → w" + sg.width + " h" + sg.headroom + (sg.status != Status.OPEN ? " " + sg.status : "")
                            + (sg.noAccess ? " no-access" : "") + (sg.damage != null && !sg.damage.isEmpty() ? " DAMAGED" : "");
                }
                String acc = "";
                for (AccessPoint a : road.access) if (a.carriageway.equals(cw.id) && a.vertex == i) acc += "  [" + a.kind + "]";
                if (ImGui.selectable("#" + i + "  " + v.text() + seg + acc + "##v" + i, vertex == i)) vertex = i;
            }
        }
        ImGui.endChild();
        if (vertex >= 0 && vertex < cw.vertices.size()) drawVertexTools(road, cw, s);
    }

    private void drawVertexTools(Road road, Carriageway cw, float s) {
        int vi = vertex;
        UiTheme.textColored(UiTheme.DIM, "VERTEX #" + vi);
        if (Ui.button("Move to my feet##harlem_mv", Ui.NORMAL)) {
            P me = me();
            if (me != null) change(road, r -> r.carriageways.get(carriageway).vertices.set(vi, me));
        }
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Delete##harlem_delv", Ui.DANGER)) {
            change(road, r -> RoadDb.removeVertex(r, r.carriageways.get(carriageway), vi));
            vertex = -1;
            return;
        }
        if (vi < cw.segments.size()) {
            Segment sg = cw.segments.get(vi);
            widthInt.set(sg.width);
            headroomInt.set(sg.headroom);
            ImGui.textUnformatted("Next piece: width");
            ImGui.sameLine(0f, 4f * s);
            ImGui.setNextItemWidth(70f * s);
            if (ImGui.inputInt("##harlem_sw", widthInt)) {
                int w = Math.max(1, Math.min(15, widthInt.get()));
                change(road, r -> r.carriageways.get(carriageway).segments.get(vi).width = w);
            }
            ImGui.sameLine(0f, 6f * s);
            ImGui.textUnformatted("headroom");
            ImGui.sameLine(0f, 4f * s);
            ImGui.setNextItemWidth(70f * s);
            if (ImGui.inputInt("##harlem_sh", headroomInt)) {
                int h = Math.max(2, Math.min(10, headroomInt.get()));
                change(road, r -> r.carriageways.get(carriageway).segments.get(vi).headroom = h);
            }
            if (road.roadClass == RoadClass.STRASSE) {
                if (Ui.check("No getting on or off here (walls, bridge, tunnel)" + "##harlem_noacc", sg.noAccess)) {
                    change(road, r -> r.carriageways.get(carriageway).segments.get(vi).noAccess = !sg.noAccess);
                }
            }
            if (sg.damage != null && !sg.damage.isEmpty()) {
                UiTheme.textColored(UiTheme.WARN, "Damage reported: " + sg.damage);
                ImGui.sameLine(0f, 6f * s);
                if (Ui.button("Repaired##harlem_fix", Ui.NORMAL)) change(road, r -> r.carriageways.get(carriageway).segments.get(vi).damage = "");
            }
            double tpb = dev.harlem.HarlemTimings.ticksPerBlock(cw.id, vi);
            if (tpb > 0) UiTheme.textColored(UiTheme.GUTTER, String.format(Locale.ROOT, "Measured: %.1f ticks per block (cost x%.2f)", tpb, dev.harlem.HarlemTimings.factor(cw.id, vi)));
            for (Status st : Status.values()) {
                if (Ui.chip(st.name().toLowerCase(Locale.ROOT) + "##harlem_ss_" + st, sg.status == st)) {
                    change(road, r -> r.carriageways.get(carriageway).segments.get(vi).status = st);
                }
                ImGui.sameLine(0f, 4f * s);
            }
            ImGui.newLine();
        }
        UiTheme.textColored(UiTheme.DIM, "ACCESS HERE");
        AccessPoint here = null;
        for (AccessPoint a : road.access) if (a.carriageway.equals(cw.id) && a.vertex == vi) here = a;
        for (AccessKind k : AccessKind.values()) {
            ImGui.sameLine(0f, 4f * s);
            boolean on = here != null && here.kind == k;
            if (Ui.check(k.name().toLowerCase(Locale.ROOT) + "##harlem_ak_" + k, on)) {
                change(road, r -> {
                    r.access.removeIf(a -> a.carriageway.equals(cw.id) && a.vertex == vi);
                    if (!on) {
                        AccessPoint a = new AccessPoint();
                        a.id = RoadDb.newId("ap");
                        a.carriageway = cw.id;
                        a.vertex = vi;
                        a.kind = k;
                        a.name = r.name + " " + k.name().toLowerCase(Locale.ROOT) + " " + (r.access.size() + 1);
                        r.access.add(a);
                    }
                });
            }
        }
        if (here != null) {
            AccessPoint ap = here;
            if (Ui.button("Hand-over point = my feet##harlem_ho", Ui.NORMAL)) {
                P me = me();
                change(road, r -> {
                    for (AccessPoint a : r.access) if (a.id.equals(ap.id)) a.pos = me;
                });
            }
            ImGui.sameLine(0f, 4f * s);
            UiTheme.textColored(UiTheme.GUTTER, ap.pos == null ? "(at the vertex)" : "at " + ap.pos.text());
        }
        UiTheme.textColored(UiTheme.DIM, "CONNECT");
        if (Ui.button("Junction with nearest road##harlem_junc", Ui.NORMAL)) makeJunction(road, cw, vi);
        ImGui.sameLine(0f, 4f * s);
        if (linkFrom == null) {
            if (Ui.button("Start link here##harlem_lnk", Ui.NORMAL)) {
                linkFrom = new RoadDb.Ref(cw.id, vi);
                say("Link started at " + road.name + " #" + vi + ". Choose the other end and press 'End link here'.", false);
            }
        } else if (Ui.button("End link here##harlem_lnk2", Ui.PRIMARY)) {
            RoadDb.Link l = new RoadDb.Link();
            l.id = RoadDb.newId("l");
            l.from = linkFrom;
            l.to = new RoadDb.Ref(cw.id, vi);
            l.name = road.name + " link";
            linkFrom = null;
            Harlem.edit(db -> db.links.add(l), Harlem.OP_UPSERT_LINK, RoadDb.toJsonObject(l));
            say("One-way link added.", false);
        }
    }

    /** A new vertex goes where it belongs on the line (between its neighbours, or before / after an end). */
    private void addVertex(Road road, Carriageway cw, P p) {
        int at = RoadDb.insertIndex(cw, p);
        change(road, r -> RoadDb.insertVertex(r, r.carriageways.get(carriageway), at, p));
        vertex = at;
        say("Vertex added as #" + at + ".", false);
    }

    private void straighten(Road road, Carriageway cw) {
        java.util.Set<Integer> keep = new java.util.HashSet<>();
        for (AccessPoint a : road.access) if (a.carriageway.equals(cw.id)) keep.add(a.vertex);
        for (RoadDb.Junction j : Harlem.db().junctions) for (RoadDb.Ref m : j.members) if (m.carriageway().equals(cw.id)) keep.add(m.vertex());
        for (RoadDb.Link l : Harlem.db().links) {
            if (l.from.carriageway().equals(cw.id)) keep.add(l.from.vertex());
            if (l.to.carriageway().equals(cw.id)) keep.add(l.to.vertex());
        }
        int before = cw.vertices.size();
        int[] after = new int[1];
        change(road, r -> {
            Carriageway c = r.carriageways.get(carriageway);
            int[] map = RoadDb.straighten(c, STRAIGHTEN_TOLERANCE, keep);
            for (AccessPoint a : r.access) if (a.carriageway.equals(c.id) && a.vertex < map.length && map[a.vertex] >= 0) a.vertex = map[a.vertex];
            after[0] = c.vertices.size();
        });
        vertex = -1;
        say("Straightened: " + before + " → " + after[0] + " vertices.", false);
    }

    /** Points up to this far off the line are put back on it. */
    private static final double STRAIGHTEN_TOLERANCE = 2.5;

    private void makeJunction(Road road, Carriageway cw, int vi) {
        P at = cw.vertices.get(vi);
        RoadDb.Ref best = null;
        double bestD = 4.01;
        for (Road r : Harlem.db().roads) {
            for (Carriageway c : r.carriageways) {
                if (c.id.equals(cw.id)) continue;
                for (int i = 0; i < c.vertices.size(); i++) {
                    double d = c.vertices.get(i).dist(at);
                    if (d < bestD) {
                        bestD = d;
                        best = new RoadDb.Ref(c.id, i);
                    }
                }
            }
        }
        if (best == null) {
            say("No vertex of another road within 4 blocks: put one at the crossing first.", true);
            return;
        }
        RoadDb.Ref mine = new RoadDb.Ref(cw.id, vi);
        for (RoadDb.Junction old : Harlem.db().junctions) {
            if (old.members.contains(mine) && old.members.contains(best)) {
                say("These two roads are already joined here.", true);
                return;
            }
        }
        RoadDb.Junction j = new RoadDb.Junction();
        j.id = RoadDb.newId("j");
        j.name = road.name + " junction";
        j.members.add(new RoadDb.Ref(cw.id, vi));
        j.members.add(best);
        Harlem.edit(db -> db.junctions.add(j), Harlem.OP_UPSERT_JUNCTION, RoadDb.toJsonObject(j));
        say("Junction added: turns between both roads are allowed here.", false);
    }

    // ------------------------------------------------------------------ map, reports, route test

    private void drawRight(float s) {
        UiTheme.textColored(UiTheme.DIM, "Map");
        drawMap(s, Math.max(180f * s, ImGui.getContentRegionAvailY() * 0.5f));
        ImGui.separator();
        UiTheme.textColored(UiTheme.DIM, "Test a route from here to");
        ImGui.setNextItemWidth(150f * s);
        ImGui.inputTextWithHint("##harlem_route", "x y z", routeTo);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Test##harlem_test", Ui.PRIMARY)) {
            P me = me();
            P to = parse(routeTo.get());
            if (me == null || to == null) say("Give the goal as three numbers: x y z.", true);
            else {
                Minecraft mc = Minecraft.getInstance();
                String dim = mc.level == null ? RoadDb.OVERWORLD : mc.level.dimension().identifier().toString();
                testPlan = Harlem.router().route(me, to, Harlem.config().settings(dim));
                say("Route: " + testPlan.summary() + "  (road " + fmt(testPlan.roadCost()) + " vs straight " + fmt(testPlan.directCost()) + ")", false);
            }
        }
        if (testPlan != null) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Clear##harlem_test_clear", Ui.NORMAL)) testPlan = null;
        }
        ImGui.separator();
        List<RoadDb.Report> reports = Harlem.db().reports;
        UiTheme.textColored(UiTheme.DIM, "Reports (" + reports.size() + ")");
        if (ImGui.beginChild("##harlem_reports", 0f, 0f, false)) {
            for (int i = reports.size() - 1; i >= 0; i--) {
                RoadDb.Report rep = reports.get(i);
                Road r = Harlem.db().road(rep.road);
                UiTheme.textColored(UiTheme.WARN, (r == null ? "?" : r.name) + " piece " + rep.segment + ": " + rep.reason);
                UiTheme.textColored(UiTheme.GUTTER, "  " + (rep.pos == null ? "" : rep.pos.text()) + "  " + rep.bot);
                ImGui.sameLine(0f, 6f * s);
                if (Ui.button("Reopen##rep_" + rep.id, Ui.NORMAL)) reopen(rep);
            }
        }
        ImGui.endChild();
    }

    /** Clears a report and opens its segment again. */
    private void reopen(RoadDb.Report rep) {
        Road r = copy(Harlem.db().road(rep.road));
        if (r != null) {
            Carriageway c = r.carriageway(rep.carriageway);
            if (c != null && rep.segment >= 0 && rep.segment < c.segments.size()) {
                c.segments.get(rep.segment).status = Status.OPEN;
                c.segments.get(rep.segment).note = "";
                c.segments.get(rep.segment).damage = "";
                Harlem.putRoad(r);
            }
        }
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
        for (Road r : Harlem.db().roads) {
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
            selectedRoad = hoverRoad;
            carriageway = 0;
            vertex = -1;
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

    private interface RoadChange {
        void apply(Road r);
    }

    private void change(Road road, RoadChange ch) {
        Road r = copy(road);
        if (r == null) return;
        ch.apply(r);
        for (Carriageway c : r.carriageways) c.normalize();
        Harlem.putRoad(r);
    }

    private static Road copy(Road r) {
        return r == null ? null : RoadDb.roadFromJson(RoadDb.roadToJson(r));
    }

    private static P me() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return null;
        BlockPos b = mc.player.blockPosition();
        return new P(b.getX(), b.getY(), b.getZ());
    }

    /** The feet position on top of the block the player looks at. */
    private static P lookedAt() {
        Minecraft mc = Minecraft.getInstance();
        HitResult hr = mc.hitResult;
        if (!(hr instanceof BlockHitResult bhr) || hr.getType() != HitResult.Type.BLOCK) return null;
        BlockPos b = bhr.getBlockPos().above();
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

package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.ProjectTask;
import dev.survivalkit.Api;
import imgui.ImGui;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static dev.manhattan.Config.cfg;

/** The Places page (key K): chests, beds, areas, schematics and roads the bots know, on a map; finding an item; the capture sheet. */
final class PlacesPage {
    private PlacesPage() {}

    enum Tab { ALL("All"), CHESTS("Chests"), BEDS("Beds"), AREAS("Areas"), SCHEMATICS("Schematics"), ROADS("Roads"),
        FIND("Find an item"), SHEET("Capture sheet");
        final String label;
        Tab(String label) { this.label = label; }
    }

    /** One row; {@code boxes} for areas, {@code pos} for everything that is one block. */
    private record Row(String key, Tab kind, String name, String use, int[] pos, List<int[]> boxes, String info, AreasView.AreaEntry area) {}

    private static Tab tab = Tab.ALL;
    private static String selected = "";
    private static final ImString search = new ImString(96), areaName = new ImString(64);
    private static final PhaseMap map = new PhaseMap();

    static void openTab(Tab t) {
        tab = t;
        ImGuiManager.openShell(Shell.Page.PLACES);
    }

    static void openSheet() { openTab(Tab.SHEET); }

    static Tab tab() { return tab; }

    static void setTab(Tab t) { tab = t; }

    /** True while the road editor is on screen or the page is closed for a pick in the world. */
    static boolean roadsUsed() {
        return tab == Tab.ROADS && (Shell.isOn(Shell.Page.PLACES) || Shell.suspended() && Shell.page() == Shell.Page.PLACES);
    }

    static void render(float x, float w, float h) {
        Ui.page("places", x, w, h, "Places", "Chests, beds and areas the bots know", PlacesPage::actions, () -> {
            float s = Ui.s();
            for (Tab t : Tab.values()) {
                if (t != Tab.ALL) Ui.flow(t.label);
                if (Ui.chip(t.label + "##ptab", tab == t)) tab = t;
            }
            Ui.gap(4f);
            switch (tab) {
                case ROADS -> RoadsEditor.get().renderPage();
                case FIND -> Ui.tile("##placesFind", null, 0f, 0f, DockedPanels::renderChestsPanel);
                case SHEET -> Ui.tile("##placesSheet", null, 0f, 0f, DockedPanels::renderCapturePanel);
                default -> list(s);
            }
        });
    }

    private static void actions() {
        if (Ui.button("Copy for an AI##plCtx", Ui.NORMAL)) {
            Clipboard.set(Capture.fullContext());
            toast("Copied all places and the capture sheet as text");
        }
        Ui.sameLine();
        if (Ui.button("Import saved##plImport", Ui.NORMAL)) toast(Capture.importSaved());
        Ui.tooltip("Writes the saved chests, beds and areas into the capture sheet.");
        Ui.sameLine();
        if (Ui.button("Capture in world##plAim", Ui.PRIMARY)) PlacesView.startAimingInWorld();
        Ui.tooltip("Closes this window: look at a block and press J to capture it as \"" + Capture.type().label
                + "\", K comes back.\nWhat is captured is set on the Capture sheet tab.");
    }

    private static void toast(String msg) {
        MubWidgets.ToastHost.push(msg, SemanticColor.MR);
    }

    // ------------------------------------------------------------------ list

    private static List<Row> rows() {
        List<Row> out = new ArrayList<>();
        for (PlacesView.SavedSpot sp : PlacesView.spots()) {
            Tab kind = sp.kind().toLowerCase(Locale.ROOT).contains("bed") ? Tab.BEDS : Tab.CHESTS;
            out.add(new Row(sp.kind() + "|" + sp.name() + "|" + sp.x() + "," + sp.y() + "," + sp.z(), kind, sp.name(), sp.kind(),
                    new int[]{sp.x(), sp.y(), sp.z()}, null, kind == Tab.CHESTS ? contents(sp.x(), sp.y(), sp.z()) : "", null));
        }
        for (AreasView.AreaEntry a : AreasView.list()) {
            List<int[]> boxes = a.isLast() ? cfg.lastArea : cfg.areas.get(a.name());
            out.add(new Row("area|" + a.name() + "|" + a.isLast(), Tab.AREAS, a.isLast() ? "Last selection" : a.name(),
                    "custom".equalsIgnoreCase(a.role()) ? "area" : a.role(), null, boxes, a.summary(), a));
        }
        for (PlacesView.SchematicEntry sc : PlacesView.schematics()) {
            out.add(new Row("schem|" + sc.index() + sc.name(), Tab.SCHEMATICS, sc.name(), "schematic", new int[]{sc.x(), sc.y(), sc.z()}, null,
                    sc.regions() + (sc.regions() == 1 ? " region" : " regions") + (sc.enabled() ? "" : ", switched off"), null));
        }
        String q = search.get().trim().toLowerCase(Locale.ROOT);
        out.removeIf(r -> tab != Tab.ALL && r.kind != tab
                || !q.isEmpty() && !(r.name + " " + r.use + " " + r.info).toLowerCase(Locale.ROOT).contains(q));
        return out;
    }

    /** "12 stacks, mostly cobblestone", as seen when the chest was opened last. */
    private static String contents(int x, int y, int z) {
        for (Api.IndexedChest c : Api.indexedChests()) {
            if (c.x() != x || c.y() != y || c.z() != z || c.items() == null) continue;
            if (c.items().isEmpty()) return "empty";
            int total = 0;
            String most = "";
            int best = 0;
            for (Map.Entry<String, Integer> e : c.items().entrySet()) {
                total += e.getValue();
                if (e.getValue() > best) {
                    best = e.getValue();
                    most = ChestIndexView.shortItemName(e.getKey()).replace('_', ' ');
                }
            }
            return total + " items, most " + most + " (" + c.age() + ")";
        }
        return "never opened";
    }

    private static WorldOverlay.Category category(Row r) {
        return r.kind == Tab.BEDS ? WorldOverlay.Category.BED : WorldOverlay.Category.CHEST;
    }

    private static void list(float s) {
        float gap = 14f * s, aw = ImGui.getContentRegionAvailX(), ah = ImGui.getContentRegionAvailY();
        float side = Math.max(280f * s, aw * 0.38f);
        List<Row> rows = rows();
        Row sel = null;
        for (Row r : rows) if (r.key.equals(selected)) sel = r;
        Ui.tile("##placesList", null, aw - side - gap, ah, () -> {
            ImGui.setNextItemWidth(Math.min(260f * s, ImGui.getContentRegionAvailX()));
            ImGui.inputTextWithHint("##plSearch", "Search places", search);
            if (tab == Tab.AREAS || tab == Tab.ALL) saveSelection(s);
            Ui.gap(4f);
            Ui.scroll("##plRows", 0f, () -> {
                if (rows.isEmpty()) {
                    Ui.empty("Nothing here yet", "Press \"Capture in world\", look at a chest, bed or corner and press J.");
                    return;
                }
                for (Row r : rows) row(r, s);
            });
        });
        ImGui.sameLine(0f, gap);
        if (ImGui.beginChild("##plSide", 0f, ah, false)) {
            Row shown = sel;
            Ui.tile("##plMap", "Map", 0f, ah * 0.55f, () -> drawMap(rows));
            Ui.gap(4f);
            Ui.tile("##plDetail", shown == null ? "Nothing chosen" : shown.name, 0f, 0f, () -> Ui.scroll("##plDetailS", 0f, () -> detail(shown, s)));
        }
        ImGui.endChild();
    }

    private static void saveSelection(float s) {
        ImGui.setNextItemWidth(160f * s);
        ImGui.inputTextWithHint("##NewAreaName", "Name for a new area", areaName);
        Ui.sameLine();
        if (Ui.button("Save selection##SaveAreaBtn", Ui.NORMAL)) {
            String msg = AreasView.saveCurrent(areaName.get());
            if (msg != null) toast(msg);
        }
        Ui.tooltip("Selection: " + AreasView.currentSelectionSummary());
    }

    private static void row(Row r, float s) {
        ImGui.pushID(r.key);
        float h = 46f * s, bw = r.pos == null || r.kind == Tab.SCHEMATICS ? 0f : Ui.buttonW("Go to");
        Ui.Card c = Ui.card("##place", ImGui.getContentRegionAvailX(), h, r.key.equals(selected), bw + 16f * s);
        if (c.clicked()) {
            selected = r.key;
            if (r.pos != null) map.focus(r.pos[0], r.pos[2]);
            else if (r.boxes != null && !r.boxes.isEmpty()) {
                int[] b = r.boxes.get(0);
                map.focus((b[0] + b[3]) / 2.0, (b[2] + b[5]) / 2.0);
            }
        }
        WorldOverlay.CheckResult check = r.pos == null || r.kind == Tab.SCHEMATICS ? null : WorldOverlay.checkPlace(r.pos, category(r));
        int col = check == null ? UiTheme.ACCENT : check.isProblem() ? UiTheme.ERR
                : check.status() == WorldOverlay.Status.OK ? UiTheme.OK : UiTheme.GUTTER;
        c.dl().addCircleFilled(c.x() + 14f * s, c.y() + h / 2f, 4f * s, UiTheme.u32(col));
        float tx = c.x() + 28f * s, tw = c.w() - bw - 44f * s;
        MubTheme.push(MubTheme.uiBold());
        c.dl().addText(tx, c.y() + 6f * s, UiTheme.u32(UiTheme.FG), Widgets.fit(r.name, tw));
        ImGui.popFont();
        String where = r.pos == null ? "" : r.pos[0] + " " + r.pos[1] + " " + r.pos[2];
        String sub = r.use + (where.isEmpty() ? "" : ", " + where) + (r.info.isEmpty() ? "" : ", " + r.info);
        if (check != null && check.isProblem()) sub = (check.status() == WorldOverlay.Status.BLOCKED ? "Blocked (" : "Not there any more (") + check.detail() + "), " + where;
        UiTheme.push(UiTheme.small);
        c.dl().addText(tx, c.y() + 26f * s, UiTheme.u32(check != null && check.isProblem() ? UiTheme.ERR : UiTheme.DIM), Widgets.fit(sub, tw));
        ImGui.popFont();
        if (bw > 0f) {
            ImGui.setCursorScreenPos(c.x() + c.w() - bw - 8f * s, c.y() + (h - ImGui.getFrameHeight()) / 2f);
            if (Ui.button("Go to", Ui.NORMAL)) ChestIndexView.goThere(r.pos[0], r.pos[1], r.pos[2]);
        }
        c.done(5f);
        ImGui.popID();
    }

    private static void drawMap(List<Row> rows) {
        List<PhaseMap.Cell> cells = new ArrayList<>();
        int chosen = -1;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            List<int[]> boxes = r.boxes != null ? r.boxes
                    : r.pos == null ? null : List.of(new int[]{r.pos[0], r.pos[1], r.pos[2], r.pos[0], r.pos[1], r.pos[2]});
            if (boxes == null || boxes.isEmpty() || r.area != null && r.area.isLast() && !r.key.equals(selected)) continue;
            if (r.key.equals(selected)) chosen = i;
            cells.add(new PhaseMap.Cell(i, r.name, r.boxes != null ? "Draft" : "Running", boxes));
        }
        var hit = map.draw("places", cells, chosen < 0 ? Set.of() : Set.of(chosen), null, ImGui.getContentRegionAvailY() - ImGui.getFrameHeightWithSpacing());
        if (hit != null) selected = rows.get(hit.id()).key;
    }

    private static void detail(Row r, float s) {
        if (r == null) {
            Ui.note("Click a place in the list or on the map.");
            return;
        }
        UiTheme.textColored(UiTheme.DIM, "Used for: " + r.use);
        if (r.pos != null) UiTheme.textColored(UiTheme.DIM, "Position: " + r.pos[0] + " " + r.pos[1] + " " + r.pos[2]);
        if (!r.info.isEmpty()) Ui.note(r.info);
        Ui.gap(4f);
        if (r.pos != null) {
            int px = r.pos[0], py = r.pos[1], pz = r.pos[2];
            if (Ui.button("Show in world", Ui.NORMAL)) ChestIndexView.showInWorld(px, py, pz);
            Ui.flow("Copy position");
            if (Ui.button("Copy position", Ui.NORMAL)) ChestIndexView.copyPos(px, py, pz);
            if (r.kind != Tab.SCHEMATICS) {
                WorldOverlay.Category cat = category(r);
                boolean vis = WorldOverlay.isPointVisible(cat, px, py, pz);
                if (Ui.check("Marked in the world", vis)) WorldOverlay.setPointVisible(cat, px, py, pz, !vis);
            }
            int[] saved = cfg.chests.get(r.name);
            if (saved != null && saved.length >= 3 && saved[0] == px && saved[1] == py && saved[2] == pz) {
                if (Ui.button("Pick again", Ui.NORMAL)) {
                    PresetWorldBridge.startAimBlock(r.name, ref -> {
                        if (ref == null || !ref.set) return;
                        cfg.chests.put(r.name, new int[]{ref.x, ref.y, ref.z});
                        Config.save();
                    });
                }
                Ui.flow("Forget");
                forget(r, () -> {
                    cfg.chests.remove(r.name);
                    Config.save();
                });
            } else if (r.kind != Tab.SCHEMATICS) {
                Ui.note("Comes from the capture sheet; change it there.");
            }
            return;
        }
        AreasView.AreaEntry a = r.area;
        if (Ui.button("Select", Ui.NORMAL)) AreasView.select(a.name());
        Ui.tooltip("Makes it the current selection.");
        Ui.flow("Copy for a script");
        if (Ui.button("Copy for a script", Ui.NORMAL)) {
            Clipboard.set(a.scriptCall());
            toast("Copied " + a.scriptCall());
        }
        Ui.flow("Add to the open job");
        if (Ui.button("Add to the open job", Ui.NORMAL)) {
            ProjectTask task = ProjectTask.forAreaRole(a.name(), a.role());
            GameProjectRuntime.instance().enqueueTask(task);
            toast("Added " + task.displayLabel());
        }
        if (a.isLast()) return;
        boolean vis = WorldOverlay.isAreaVisible(a.name());
        if (Ui.check("Outlined in the world", vis)) WorldOverlay.setAreaVisible(a.name(), !vis);
        forget(r, () -> AreasView.delete(a.name()));
    }

    private static void forget(Row r, Runnable action) {
        if (Ui.button("Forget##forget", Ui.DANGER)) ImGui.openPopup("##forgetPlace");
        if (!ImGui.beginPopup("##forgetPlace")) return;
        ImGui.textUnformatted("Forget \"" + r.name + "\"? Nothing in the world changes.");
        if (Ui.button("Forget it", Ui.DANGER)) {
            action.run();
            selected = "";
            ImGui.closeCurrentPopup();
        }
        Ui.sameLine();
        if (Ui.button("Keep it", Ui.NORMAL)) ImGui.closeCurrentPopup();
        ImGui.endPopup();
    }
}

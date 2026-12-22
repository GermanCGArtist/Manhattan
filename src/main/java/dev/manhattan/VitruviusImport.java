package dev.manhattan;

import dev.liskov.core.SemanticColor;
import dev.liskov.ui.theme.MubWidgets;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import imgui.ImGui;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Brings schematics and Heavymatics from the Vitruvius scene (F6) into a job as ordered steps, and keeps those steps
 * up to date when the scene changes. The .litematic files are read only when the job goes to the fleet.
 */
final class VitruviusImport {
    private VitruviusImport() {}

    private enum Filter { ALL("All"), SCHEM("Schematics"), HEAVY("Heavymatics"), GROUP("Groups");
        final String label;
        Filter(String label) { this.label = label; }
    }

    private static final long REFRESH_MS = 2000L;
    private static final ImString search = new ImString(96);
    private static final Set<UUID> checked = new LinkedHashSet<>();
    private static Filter filter = Filter.ALL;
    private static List<VitruviusBridge.NodeSummary> nodes = List.of();
    private static long nodesAt, linksAt;
    private static String linksFor = "";
    private static Map<String, VitruviusJobImporter.SyncStatus> links = Map.of();

    /** The scene with import buttons; {@code onPick} gets the nodes to import. */
    static void draw(float h, Consumer<List<UUID>> onPick) {
        if (!VitruviusBridge.isAvailable()) {
            Ui.note(VitruviusBridge.statusText());
            return;
        }
        float s = Ui.s();
        long now = System.currentTimeMillis();
        if (now - nodesAt > REFRESH_MS) {
            nodesAt = now;
            nodes = VitruviusBridge.listSceneTree();
        }
        ImGui.setNextItemWidth(-1f);
        ImGui.inputTextWithHint("##vitSearch", "Search the scene", search);
        for (Filter f : Filter.values()) {
            if (f != Filter.ALL) Ui.flow(f.label);
            if (Ui.chip(f.label + "##vit", filter == f)) filter = f;
        }
        Map<UUID, Integer> depth = new HashMap<>();
        for (var n : nodes) depth.put(n.id(), n.parentId() == null ? 0 : depth.getOrDefault(n.parentId(), 0) + 1);
        String q = search.get().trim().toLowerCase(Locale.ROOT);
        Ui.scroll("##vitTree", h, () -> {
            for (var n : nodes) if (matches(n, q)) node(n, depth.getOrDefault(n.id(), 0), s);
            if (nodes.isEmpty()) Ui.note("The scene is empty. Add schematics in Vitruvius (F6).");
        });
        if (checked.isEmpty()) ImGui.beginDisabled();
        if (Ui.button("Add " + checked.size() + " chosen##vitAdd", Ui.PRIMARY)) {
            onPick.accept(new ArrayList<>(checked));
            checked.clear();
        }
        if (checked.isEmpty()) ImGui.endDisabled();
        List<UUID> selected = VitruviusBridge.selectedNodeIds();
        if (!selected.isEmpty()) {
            Ui.sameLine();
            if (Ui.button("Add the " + selected.size() + " selected in Vitruvius##vitSel", Ui.NORMAL)) onPick.accept(selected);
        }
    }

    /** Call right after an item: nodes dragged from the Vitruvius scene window (F6) can be dropped on it. */
    static void dropTarget(Consumer<List<UUID>> onPick) {
        if (!ImGui.beginDragDropTarget()) return;
        Object dropped = ImGui.acceptDragDropPayload(VitruviusBridge.DRAG_PAYLOAD_TYPE);
        if (dropped != null) {
            List<UUID> ids = VitruviusBridge.extractDraggedNodeIds(dropped);
            if (!ids.isEmpty()) onPick.accept(ids);
        }
        ImGui.endDragDropTarget();
    }

    private static void node(VitruviusBridge.NodeSummary n, int depth, float s) {
        ImGui.pushID(n.id().toString());
        float in = depth * 12f * s;
        if (in > 0f) ImGui.indent(in);
        String kind = n.isHeavymatic() ? "Heavymatic" : switch (n.kind()) {
            case "PROJECT" -> "project";
            case "FOLDER" -> "folder";
            case "ASSEMBLY" -> "assembly";
            case "OBJECT", "LOOSE" -> "schematic";
            case "INSTANCE" -> "copy";
            default -> "";
        };
        if (ImGui.checkbox(n.name() + "##n", checked.contains(n.id()))) {
            if (!checked.remove(n.id())) checked.add(n.id());
        }
        ImGui.sameLine(0f, 8f * s);
        UiTheme.textColored(UiTheme.DIM, kind + (n.hasArray() ? ", repeated" : "") + (n.hidden() ? ", hidden" : ""));
        if (in > 0f) ImGui.unindent(in);
        ImGui.popID();
    }

    private static boolean matches(VitruviusBridge.NodeSummary n, String q) {
        if (!q.isEmpty() && !n.name().toLowerCase(Locale.ROOT).contains(q)) return false;
        return switch (filter) {
            case ALL -> true;
            case SCHEM -> n.isSchematic();
            case HEAVY -> n.isHeavymatic();
            case GROUP -> "ASSEMBLY".equals(n.kind()) || "FOLDER".equals(n.kind());
        };
    }

    /** Adds the nodes to the open job as steps in building order. True when anything changed. */
    static boolean into(Project p, List<UUID> ids) {
        VitruviusJobImporter.ImportSummary sum = VitruviusJobImporter.importBundle(p, VitruviusBridge.resolveNodes(ids));
        if (!VitruviusJobImporter.changed(sum)) {
            MubWidgets.ToastHost.push(sum.warnings().isEmpty() ? "No schematics or Heavymatics in what you chose" : sum.warnings().get(0), SemanticColor.WARN);
            return false;
        }
        linksAt = 0L;
        MubWidgets.ToastHost.push(sum.message(), sum.warnings().isEmpty() ? SemanticColor.MR : SemanticColor.WARN);
        return true;
    }

    /** The nodes of the job's enabled steps that changed in Vitruvius since they were added. */
    static List<UUID> changedNodes(Project p) {
        checkLinks(p);
        return VitruviusJobImporter.outOfSyncNodes(p, links);
    }

    /** Takes over the scene's state of nodes the job already has. {@code what} names them in the message. */
    static boolean refresh(Project p, List<UUID> ids, String what) {
        VitruviusJobImporter.ImportSummary sum = VitruviusJobImporter.refresh(p, VitruviusBridge.resolveNodes(ids));
        String warn = String.join(" ", sum.warnings());
        boolean ok = VitruviusJobImporter.changed(sum);
        linksAt = 0L;
        MubWidgets.ToastHost.push(ok ? "Updated " + what + (warn.isEmpty() ? "" : ". " + warn)
                        : "Could not update " + what + ": " + (warn.isEmpty() ? "nothing to read in Vitruvius" : warn),
                ok && warn.isEmpty() ? SemanticColor.MR : SemanticColor.WARN);
        return ok;
    }

    private static void checkLinks(Project p) {
        if (!VitruviusBridge.isAvailable()) {
            links = Map.of();
            linksAt = 0L;
            return;
        }
        long now = System.currentTimeMillis();
        if (p.id.equals(linksFor) && now - linksAt <= REFRESH_MS) return;
        linksFor = p.id;
        linksAt = now;
        links = VitruviusJobImporter.checkSyncStatus(p, VitruviusBridge::nodeFingerprint);
    }

    static VitruviusJobImporter.SyncStatus link(Project p, ProjectTask t) {
        if (t.vitruviusNodeId == null || !VitruviusBridge.isAvailable()) return VitruviusJobImporter.SyncStatus.UNLINKED;
        checkLinks(p);
        return links.getOrDefault(t.id, VitruviusJobImporter.SyncStatus.UNLINKED);
    }

    /** For a step that came from Vitruvius: whether it still matches the scene, and the update button. */
    static void stepLink(Project p, ProjectTask t) {
        VitruviusJobImporter.SyncStatus st = link(p, t);
        if (st == VitruviusJobImporter.SyncStatus.UNLINKED) return;
        Ui.gap(6f);
        switch (st) {
            case IN_SYNC -> UiTheme.textColored(UiTheme.OK, "Matches the Vitruvius scene");
            case MISSING_IN_VITRUVIUS -> UiTheme.textColored(UiTheme.WARN, "No longer in the Vitruvius scene");
            default -> {
                UiTheme.textColored(UiTheme.WARN, "Changed in Vitruvius since it was added");
                Ui.sameLine();
                if (Ui.button("Update this step##vitUpd", Ui.NORMAL)) {
                    try {
                        if (refresh(p, List.of(UUID.fromString(t.vitruviusNodeId)), t.displayLabel())) GameProjectRuntime.instance().saveActive();
                    } catch (IllegalArgumentException e) {
                        MubWidgets.ToastHost.push("Could not update the step: its Vitruvius link is damaged", SemanticColor.WARN);
                    }
                }
            }
        }
    }
}

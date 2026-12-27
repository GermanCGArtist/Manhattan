package dev.manhattan;

import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Smart importer and sync engine converting Vitruvius {@link VitruviusBridge.ResolvedBundle}s (Heavymatics,
 * Schematics, Arrays, Assemblies, Folders) into ordered, editable Fleet {@link Project} tasks and areas.
 *
 * <p>Pure Java (no Minecraft imports), so it is fully unit-tested headlessly. Never loads {@code .litematic} bytes;
 * stores lightweight {@code filePath} references that {@code QueueMod.prepareProjectForFleetSubmit} packs lazily.
 */
public final class VitruviusJobImporter {
    private VitruviusJobImporter() {}

    public enum SyncStatus {
        UNLINKED,
        IN_SYNC,
        OUT_OF_SYNC,
        MISSING_IN_VITRUVIUS
    }

    public record ImportSummary(
            int tasksAdded,
            int tasksUpdated,
            int protectedAreasAdded,
            int stairAreasAdded,
            int placementsAttached,
            int partsRemoved,
            List<String> warnings
    ) {
        public int totalChanges() {
            return tasksAdded + tasksUpdated + protectedAreasAdded + stairAreasAdded + partsRemoved;
        }

        public String message() {
            List<String> parts = new ArrayList<>();
            if (tasksAdded > 0) parts.add(tasksAdded + " task(s) added");
            if (tasksUpdated > 0) parts.add(tasksUpdated + " task(s) updated");
            if (protectedAreasAdded > 0) parts.add(protectedAreasAdded + " protected area(s)");
            if (stairAreasAdded > 0) parts.add(stairAreasAdded + " stair shaft(s)");
            if (placementsAttached > 0) parts.add(placementsAttached + " schematic placement(s)");
            if (partsRemoved > 0) parts.add(partsRemoved + " gone or hidden in Vitruvius");
            String warn = warnings.isEmpty() ? "" : " " + warnings.get(0)
                    + (warnings.size() > 1 ? " (+" + (warnings.size() - 1) + " more)" : "");
            if (parts.isEmpty()) return "Nothing to import." + warn;
            return "Imported: " + String.join(", ", parts) + "." + warn;
        }
    }

    /**
     * Imports a resolved Vitruvius bundle into {@code project}, auto-mapping Heavymatic roles, attaching lightweight
     * schematic placements, and ordering newly imported tasks in canonical construction pipeline order
     * ({@code FILL_WATER -> CLEAR_TREES -> CLEAR_AREA -> SCHEM_BUILD -> FLOOD}).
     *
     * <p>Tasks, areas and placements are found again by node (and region), never by name: a renamed node keeps its
     * task and area name, and two nodes with the same name stay apart. A region or schematic that is gone or hidden
     * loses its area or placement, and its task is switched off (not deleted: its settings are the user's).
     */
    public static ImportSummary importBundle(Project project, VitruviusBridge.ResolvedBundle bundle) {
        return importBundle(project, bundle, false);
    }

    private static ImportSummary importBundle(Project project, VitruviusBridge.ResolvedBundle bundle, boolean refresh) {
        if (project == null || bundle == null || bundle.isEmpty()) {
            return new ImportSummary(0, 0, 0, 0, 0, 0, bundle == null ? List.of() : bundle.warnings());
        }
        project.ensureInitialized();
        project.places.ensureInitialized();

        int tasksAdded = 0;
        int tasksUpdated = 0;
        int protectedAdded = 0;
        int stairsAdded = 0;
        int placementsAttached = 0;
        int removed = 0;
        List<String> warnings = new ArrayList<>(bundle.warnings());
        List<ProjectTask> newlyCreated = new ArrayList<>();
        Project.BasePlaces places = project.places;

        // 1. Group Heavymatic regions by (sourceNodeId, regionName, role) so array copies combine into one multi-box area
        record HvKey(UUID nodeId, String regionName, String role) {}
        Map<HvKey, List<VitruviusBridge.ResolvedHeavymatic>> hvGroups = new LinkedHashMap<>();
        Map<String, String> hvNodes = new LinkedHashMap<>();   // every node seen, hidden ones too -> fingerprint
        Map<String, Set<String>> rolesByRegion = new HashMap<>();
        for (VitruviusBridge.ResolvedHeavymatic hv : bundle.heavymatics()) {
            if (hv == null) continue;
            if (hv.sourceNodeId() != null) hvNodes.putIfAbsent(hv.sourceNodeId().toString(), hv.fingerprint());
            if (hv.hidden() || hv.worldBoxes() == null || hv.worldBoxes().isEmpty()) continue;
            String role = normalizeRole(hv.role());
            String rName = (hv.regionName() == null || hv.regionName().isBlank()) ? hv.name() : hv.regionName();
            hvGroups.computeIfAbsent(new HvKey(hv.sourceNodeId(), rName, role), k -> new ArrayList<>()).add(hv);
            rolesByRegion.computeIfAbsent(hv.sourceNodeId() + "/" + rName, k -> new HashSet<>()).add(role);
        }

        Set<String> liveLinks = new HashSet<>();
        for (Map.Entry<HvKey, List<VitruviusBridge.ResolvedHeavymatic>> entry : hvGroups.entrySet()) {
            HvKey key = entry.getKey();
            List<VitruviusBridge.ResolvedHeavymatic> copies = entry.getValue();
            VitruviusBridge.ResolvedHeavymatic first = copies.get(0);
            List<int[]> allBoxes = new ArrayList<>();
            for (VitruviusBridge.ResolvedHeavymatic c : copies) {
                for (int[] b : c.worldBoxes()) {
                    if (b != null && b.length >= 6) allBoxes.add(normalizeBox(b));
                }
            }
            if (allBoxes.isEmpty()) continue;

            String nodeIdStr = key.nodeId() != null ? key.nodeId().toString() : null;
            // two regions of one node that share a name but not a role are told apart by the role
            String region = rolesByRegion.get(key.nodeId() + "/" + key.regionName()).size() > 1
                    ? key.regionName() + "/" + key.role() : key.regionName();
            String link = nodeIdStr + "/" + region;
            String fp = first.fingerprint();
            boolean work = !"protect".equals(key.role()) && !"stairs".equals(key.role());

            String wanted = buildAreaKey(first.name(), key.regionName());
            String known = nodeIdStr == null ? null : areaOfLink(places, link);
            String areaKey = known;
            if (areaKey == null) {
                boolean same = !places.vitruviusAreas.containsKey(wanted) && (isFree(places, wanted)
                        || (work ? linkedBeforeRegions(project, nodeIdStr, wanted) : key.role().equals(places.areaRoles.get(wanted))));
                areaKey = same ? wanted : freeAreaKey(places, wanted);
            }
            String oldRole = places.areaRoles.get(areaKey);
            boolean wasWork = oldRole != null && !"protect".equals(oldRole) && !"stairs".equals(oldRole);
            if (nodeIdStr != null) {
                places.vitruviusAreas.put(areaKey, link);
                liveLinks.add(link);
            }

            places.areas.remove(areaKey);
            places.protectedAreas.remove(areaKey);
            ("protect".equals(key.role()) ? places.protectedAreas : places.areas).put(areaKey, allBoxes);
            places.areaRoles.put(areaKey, key.role());
            List<ProjectTask> linked = linkedTasks(project, nodeIdStr, region, areaKey);

            if (!work) {
                if ("protect".equals(key.role())) protectedAdded++;
                else stairsAdded++;
                for (ProjectTask t : linked) {
                    t.vitruviusFingerprint = fp;
                    t.vitruviusRegion = region;
                    if (t.enabled) {
                        t.enabled = false;
                        warnings.add("'" + t.displayLabel() + "' was switched off: its area is now a "
                                + ("protect".equals(key.role()) ? "protected area" : "stair shaft") + ".");
                    }
                }
                continue;
            }

            ProjectTask fresh = ProjectTask.forAreaRole(areaKey, key.role());
            for (ProjectTask t : linked) {
                t.areaName = areaKey;
                t.vitruviusRegion = region;
                t.vitruviusFingerprint = fp;
                if (oldRole != null && !oldRole.equals(key.role())) {   // a kind the user chose stays while the role does
                    t.kind = fresh.kind;
                    t.block = fresh.block;
                    if (!wasWork) t.enabled = true;
                }
                tasksUpdated++;
            }
            // a refresh brings back no task the user deleted
            if (linked.isEmpty() && !(refresh && known != null && wasWork)) {
                fresh.id = nextTaskId(project, newlyCreated);
                fresh.vitruviusNodeId = nodeIdStr;
                fresh.vitruviusRegion = region;
                fresh.vitruviusFingerprint = fp;
                fresh.waitForPrevious = null; // Auto barrier across stage transitions
                newlyCreated.add(fresh);
                tasksAdded++;
            }
        }

        // Regions these nodes no longer have (or hide)
        for (Map.Entry<String, String> node : hvNodes.entrySet()) {
            Set<String> gone = new HashSet<>();
            for (Map.Entry<String, String> a : places.vitruviusAreas.entrySet()) {
                if (a.getValue().startsWith(node.getKey() + "/") && !liveLinks.contains(a.getValue())) gone.add(a.getKey());
            }
            for (ProjectTask t : project.tasks) {
                if (t == null || t.kind == ProjectTask.Kind.SCHEM_BUILD || !node.getKey().equals(t.vitruviusNodeId)) continue;
                if (t.vitruviusRegion != null && liveLinks.contains(node.getKey() + "/" + t.vitruviusRegion)) continue;
                t.vitruviusFingerprint = node.getValue();
                if (t.vitruviusRegion == null && t.areaName != null && !places.vitruviusAreas.containsKey(t.areaName)) gone.add(t.areaName);
                if (t.enabled) {
                    t.enabled = false;
                    warnings.add("'" + t.displayLabel() + "' was switched off: its region is gone or hidden in Vitruvius.");
                }
            }
            for (String a : gone) {
                boolean used = project.tasks.stream().anyMatch(t -> t != null && t.enabled && a.equals(t.areaName));
                places.vitruviusAreas.remove(a);
                if (used) continue;   // a task of the user's own works it
                places.areas.remove(a);
                places.protectedAreas.remove(a);
                places.areaRoles.remove(a);
                removed++;
            }
        }

        // 2. Group Schematics by sourceNodeId (so arrayed copies share one SCHEM_BUILD task and placement group name)
        Map<UUID, List<VitruviusBridge.ResolvedSchematic>> schemGroups = new LinkedHashMap<>();
        for (VitruviusBridge.ResolvedSchematic sc : bundle.schematics()) {
            if (sc == null) continue;
            List<VitruviusBridge.ResolvedSchematic> copies = schemGroups.computeIfAbsent(sc.sourceNodeId(), k -> new ArrayList<>());
            if (sc.enabled() && sc.filePath() != null && !sc.filePath().isBlank()) copies.add(sc);
        }

        for (Map.Entry<UUID, List<VitruviusBridge.ResolvedSchematic>> entry : schemGroups.entrySet()) {
            UUID sourceId = entry.getKey();
            List<VitruviusBridge.ResolvedSchematic> copies = entry.getValue();
            String nodeIdStr = sourceId != null ? sourceId.toString() : null;
            List<ProjectTask> linked = new ArrayList<>();
            for (ProjectTask t : project.tasks) {
                if (t != null && nodeIdStr != null && t.kind == ProjectTask.Kind.SCHEM_BUILD && nodeIdStr.equals(t.vitruviusNodeId)) linked.add(t);
            }
            // Replace any previous embedded entries from this same Vitruvius node to keep refreshes clean
            String previous = null;
            if (nodeIdStr != null) {
                for (Project.EmbeddedSchematic es : project.embeddedSchematics) {
                    if (es != null && nodeIdStr.equals(es.vitruviusNodeId) && previous == null) previous = es.name;
                }
                boolean had = project.embeddedSchematics.removeIf(es -> es != null && nodeIdStr.equals(es.vitruviusNodeId));
                if (copies.isEmpty() && had) removed++;
            }
            if (copies.isEmpty()) {
                String fp = fingerprintOf(bundle, sourceId);
                for (ProjectTask t : linked) {
                    t.vitruviusFingerprint = fp;
                    if (!t.enabled) continue;
                    t.enabled = false;
                    warnings.add("'" + t.displayLabel() + "' was switched off: its schematic is hidden in Vitruvius.");
                }
                continue;
            }

            VitruviusBridge.ResolvedSchematic first = copies.get(0);
            String baseName = previous != null && !previous.isBlank() ? previous : stripCellSuffix(first);
            if (baseName.isBlank()) baseName = "Schematic";
            baseName = freePlacementName(project, baseName);   // nodes that share a name must not build each other's schematic

            for (VitruviusBridge.ResolvedSchematic copy : copies) {
                Project.EmbeddedSchematic es = new Project.EmbeddedSchematic();
                es.name = baseName; // Identical group name -> SchemCmd.select(baseName) selects all array copies cleanly!
                es.filePath = copy.filePath();
                es.fileName = fileNameOf(copy.filePath(), baseName + ".litematic");
                es.origin = new int[]{copy.originX(), copy.originY(), copy.originZ()};
                es.rotation = (copy.rotation() == null || copy.rotation().isBlank()) ? "NONE" : copy.rotation();
                es.mirror = (copy.mirror() == null || copy.mirror().isBlank()) ? "NONE" : copy.mirror();
                es.enabled = copy.enabled();
                es.vitruviusNodeId = nodeIdStr;
                es.vitruviusFingerprint = copy.fingerprint();
                project.embeddedSchematics.add(es);
                placementsAttached++;
            }

            for (ProjectTask t : linked) {
                t.placement = baseName;
                t.vitruviusFingerprint = first.fingerprint();
                tasksUpdated++;
            }
            if (linked.isEmpty()) {
                String label = copies.size() > 1
                        ? "Build: " + baseName + " (" + copies.size() + "x)"
                        : "Build: " + baseName;
                ProjectTask task = new ProjectTask(nextTaskId(project, newlyCreated), label, ProjectTask.Kind.SCHEM_BUILD);
                task.placement = baseName;
                task.schemMode = "add";
                task.schemMissing = "skip";
                task.vitruviusNodeId = nodeIdStr;
                task.vitruviusFingerprint = first.fingerprint();
                task.waitForPrevious = null; // Auto barrier across stage transitions
                newlyCreated.add(task);
                tasksAdded++;
            }
        }

        // 3. Auto-order newly created tasks in canonical construction order
        newlyCreated.sort(Comparator.comparingInt(t -> stageRank(t.kind)));
        project.tasks.addAll(newlyCreated);

        return new ImportSummary(tasksAdded, tasksUpdated, protectedAdded, stairsAdded, placementsAttached, removed, List.copyOf(warnings));
    }

    /**
     * Checks live sync status of every task in {@code project} against Vitruvius's current metadata fingerprints.
     */
    public static Map<String, SyncStatus> checkSyncStatus(Project project, Function<UUID, String> liveFingerprintFn) {
        Map<String, SyncStatus> out = new LinkedHashMap<>();
        if (project == null || project.tasks == null) return out;
        for (ProjectTask t : project.tasks) {
            if (t == null || t.id == null) continue;
            if (t.vitruviusNodeId == null || t.vitruviusNodeId.isBlank()) {
                out.put(t.id, SyncStatus.UNLINKED);
                continue;
            }
            UUID uuid = parseUuid(t.vitruviusNodeId);
            if (uuid == null || liveFingerprintFn == null) {
                out.put(t.id, SyncStatus.UNLINKED);
                continue;
            }
            String live = liveFingerprintFn.apply(uuid);
            if (live == null) {
                out.put(t.id, SyncStatus.MISSING_IN_VITRUVIUS);
            } else if (live.equals(t.vitruviusFingerprint)) {
                out.put(t.id, SyncStatus.IN_SYNC);
            } else {
                out.put(t.id, SyncStatus.OUT_OF_SYNC);
            }
        }
        return out;
    }

    /**
     * Non-destructively refreshes a single linked task from a freshly resolved Vitruvius bundle (preserving custom
     * label, layers, expand, block, overrides, and error policies). True when the project changed.
     */
    public static boolean refreshTask(Project project, ProjectTask task, VitruviusBridge.ResolvedBundle bundle) {
        if (project == null || task == null || task.vitruviusNodeId == null || bundle == null) return false;
        return changed(refresh(project, bundle));
    }

    /** {@link #importBundle} for nodes the project already has: tasks the user deleted stay deleted. */
    public static ImportSummary refresh(Project project, VitruviusBridge.ResolvedBundle bundle) {
        return importBundle(project, bundle, true);
    }

    public static boolean changed(ImportSummary s) {
        return s.totalChanges() > 0 || s.placementsAttached() > 0;
    }

    /** The Vitruvius nodes of enabled tasks that {@code status} says have changed since they were imported. */
    public static List<UUID> outOfSyncNodes(Project project, Map<String, SyncStatus> status) {
        Set<UUID> out = new LinkedHashSet<>();
        for (ProjectTask t : project.tasks) {
            if (t == null || !t.enabled || status.get(t.id) != SyncStatus.OUT_OF_SYNC) continue;
            UUID id = parseUuid(t.vitruviusNodeId);
            if (id != null) out.add(id);
        }
        return List.copyOf(out);
    }

    /** Canonical stage ordering for auto-imported construction pipelines. */
    public static int stageRank(ProjectTask.Kind kind) {
        if (kind == null) return 50;
        return switch (kind) {
            case FILL_WATER -> 10;
            case DRAIN -> 15;
            case CLEAR_TREES -> 20;
            case CLEAR_AREA -> 30;
            case MINE, STRIP_MINE -> 35;
            case SCHEM_BUILD -> 40;
            case FLOOD -> 50;
            case RESTOCK -> 60;
            case DUMP -> 70;
            case SCRIPT -> 80;
        };
    }

    private static String areaOfLink(Project.BasePlaces places, String link) {
        for (Map.Entry<String, String> e : places.vitruviusAreas.entrySet()) if (link.equals(e.getValue())) return e.getKey();
        return null;
    }

    private static boolean isFree(Project.BasePlaces places, String key) {
        return !places.areas.containsKey(key) && !places.protectedAreas.containsKey(key);
    }

    private static String freeAreaKey(Project.BasePlaces places, String wanted) {
        for (int i = 2; ; i++) {
            String k = wanted + "_" + i;
            if (isFree(places, k) && !places.vitruviusAreas.containsKey(k)) return k;
        }
    }

    /** Whether a job saved before regions were linked has a task of this node on this area. */
    private static boolean linkedBeforeRegions(Project project, String nodeId, String areaKey) {
        return project.tasks.stream().anyMatch(t -> t != null && nodeId != null && nodeId.equals(t.vitruviusNodeId)
                && t.vitruviusRegion == null && areaKey.equals(t.areaName));
    }

    private static List<ProjectTask> linkedTasks(Project project, String nodeId, String region, String areaKey) {
        List<ProjectTask> out = new ArrayList<>();
        if (nodeId == null) return out;
        for (ProjectTask t : project.tasks) {
            if (t == null || t.kind == ProjectTask.Kind.SCHEM_BUILD || !nodeId.equals(t.vitruviusNodeId)) continue;
            if (t.vitruviusRegion != null ? t.vitruviusRegion.equals(region) : areaKey.equals(t.areaName)) out.add(t);
        }
        return out;
    }

    /** {@code wanted}, or "wanted (2)" when another node's (or an embedded) placement answers to that name. */
    private static String freePlacementName(Project project, String wanted) {
        Set<String> taken = new HashSet<>();
        for (Project.EmbeddedSchematic es : project.embeddedSchematics) if (es != null) taken.add(SchemNames.normalize(es.name));
        String name = wanted;
        for (int i = 2; taken.contains(SchemNames.normalize(name)); i++) name = wanted + " (" + i + ")";
        return name;
    }

    private static String fingerprintOf(VitruviusBridge.ResolvedBundle bundle, UUID node) {
        for (VitruviusBridge.ResolvedSchematic s : bundle.schematics()) {
            if (s != null && java.util.Objects.equals(node, s.sourceNodeId())) return s.fingerprint();
        }
        return null;
    }

    /** An id no task of the project has. */
    public static String nextTaskId(Project project, List<ProjectTask> pending) {
        int max = 0;
        for (ProjectTask t : project.tasks) max = Math.max(max, parseTaskNum(t != null ? t.id : null));
        for (ProjectTask t : pending) max = Math.max(max, parseTaskNum(t != null ? t.id : null));
        return String.format(Locale.ROOT, "t_%03d", max + 1);
    }

    private static int parseTaskNum(String id) {
        if (id == null || !id.startsWith("t_")) return 0;
        try {
            return Integer.parseInt(id.substring(2));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String normalizeRole(String raw) {
        if (raw == null || raw.isBlank()) return "dig";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String buildAreaKey(String nodeName, String regionName) {
        String n = cleanKey(nodeName);
        String r = cleanKey(regionName);
        if (n.isEmpty()) return r.isEmpty() ? "vitruvius_area" : r;
        if (r.isEmpty() || r.equalsIgnoreCase(n)) return n;
        return n + "_" + r;
    }

    private static String cleanKey(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_+|_+$", "");
    }

    private static String stripCellSuffix(VitruviusBridge.ResolvedSchematic s) {
        String name = s.name() == null ? "" : s.name(), suffix = " #" + s.cell();
        return (s.cell() != null && !s.cell().isEmpty() && name.endsWith(suffix)
                ? name.substring(0, name.length() - suffix.length()) : name).trim();
    }

    private static String fileNameOf(String filePath, String fallback) {
        try {
            Path p = Path.of(filePath);
            return p.getFileName() != null ? p.getFileName().toString() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int[] normalizeBox(int[] b) {
        return new int[]{
                Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
        };
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (Exception e) {
            return null;
        }
    }
}

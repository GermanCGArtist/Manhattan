package dev.manhattan;

import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
            List<String> warnings
    ) {
        public int totalChanges() {
            return tasksAdded + tasksUpdated + protectedAreasAdded + stairAreasAdded;
        }

        public String message() {
            List<String> parts = new ArrayList<>();
            if (tasksAdded > 0) parts.add(tasksAdded + " task(s) added");
            if (tasksUpdated > 0) parts.add(tasksUpdated + " task(s) updated");
            if (protectedAreasAdded > 0) parts.add(protectedAreasAdded + " protected area(s)");
            if (stairAreasAdded > 0) parts.add(stairAreasAdded + " stair shaft(s)");
            if (placementsAttached > 0) parts.add(placementsAttached + " schematic placement(s)");
            if (parts.isEmpty()) return "Nothing to import.";
            return "Imported: " + String.join(", ", parts) + ".";
        }
    }

    /**
     * Imports a resolved Vitruvius bundle into {@code project}, auto-mapping Heavymatic roles, attaching lightweight
     * schematic placements, and ordering newly imported tasks in canonical construction pipeline order
     * ({@code FILL_WATER -> CLEAR_TREES -> CLEAR_AREA -> SCHEM_BUILD -> FLOOD}).
     */
    public static ImportSummary importBundle(Project project, VitruviusBridge.ResolvedBundle bundle) {
        if (project == null || bundle == null || bundle.isEmpty()) {
            return new ImportSummary(0, 0, 0, 0, 0, bundle == null ? List.of() : bundle.warnings());
        }
        project.ensureInitialized();

        int tasksAdded = 0;
        int tasksUpdated = 0;
        int protectedAdded = 0;
        int stairsAdded = 0;
        int placementsAttached = 0;
        List<String> warnings = new ArrayList<>(bundle.warnings());
        List<ProjectTask> newlyCreated = new ArrayList<>();

        // 1. Group Heavymatic regions by (sourceNodeId, regionName, role) so array copies combine into one multi-box area
        record HvKey(UUID nodeId, String regionName, String role) {}
        Map<HvKey, List<VitruviusBridge.ResolvedHeavymatic>> hvGroups = new LinkedHashMap<>();
        for (VitruviusBridge.ResolvedHeavymatic hv : bundle.heavymatics()) {
            if (hv == null || hv.hidden() || hv.worldBoxes() == null || hv.worldBoxes().isEmpty()) continue;
            String role = normalizeRole(hv.role());
            String rName = (hv.regionName() == null || hv.regionName().isBlank()) ? hv.name() : hv.regionName();
            HvKey key = new HvKey(hv.sourceNodeId(), rName, role);
            hvGroups.computeIfAbsent(key, k -> new ArrayList<>()).add(hv);
        }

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

            String areaKey = buildAreaKey(first.name(), key.regionName());
            String nodeIdStr = key.nodeId() != null ? key.nodeId().toString() : null;
            String fp = first.fingerprint();

            if ("protect".equals(key.role())) {
                project.places.protectedAreas.put(areaKey, allBoxes);
                project.places.areaRoles.put(areaKey, "protect");
                protectedAdded++;
                continue;
            }
            if ("stairs".equals(key.role())) {
                project.places.areas.put(areaKey, allBoxes);
                project.places.areaRoles.put(areaKey, "stairs");
                stairsAdded++;
                continue;
            }

            project.places.areas.put(areaKey, allBoxes);
            project.places.areaRoles.put(areaKey, key.role());

            ProjectTask existing = findLinkedTask(project, nodeIdStr, areaKey);
            if (existing != null) {
                existing.areaName = areaKey;
                existing.vitruviusFingerprint = fp;
                tasksUpdated++;
            } else {
                ProjectTask task = ProjectTask.forAreaRole(areaKey, key.role());
                task.vitruviusNodeId = nodeIdStr;
                task.vitruviusFingerprint = fp;
                task.waitForPrevious = null; // Auto barrier across stage transitions
                newlyCreated.add(task);
                tasksAdded++;
            }
        }

        // 2. Group Schematics by sourceNodeId (so arrayed copies share one SCHEM_BUILD task and placement group name)
        Map<UUID, List<VitruviusBridge.ResolvedSchematic>> schemGroups = new LinkedHashMap<>();
        for (VitruviusBridge.ResolvedSchematic sc : bundle.schematics()) {
            if (sc == null || !sc.enabled() || sc.filePath() == null || sc.filePath().isBlank()) continue;
            schemGroups.computeIfAbsent(sc.sourceNodeId(), k -> new ArrayList<>()).add(sc);
        }

        for (Map.Entry<UUID, List<VitruviusBridge.ResolvedSchematic>> entry : schemGroups.entrySet()) {
            UUID sourceId = entry.getKey();
            List<VitruviusBridge.ResolvedSchematic> copies = entry.getValue();
            if (copies.isEmpty()) continue;

            String nodeIdStr = sourceId != null ? sourceId.toString() : null;
            VitruviusBridge.ResolvedSchematic first = copies.get(0);
            String baseName = stripCellSuffix(first.name());
            if (baseName.isBlank()) baseName = "Schematic";

            // Replace any previous embedded entries from this same Vitruvius node to keep refreshes clean
            if (nodeIdStr != null) {
                project.embeddedSchematics.removeIf(es -> es != null && nodeIdStr.equals(es.vitruviusNodeId));
            }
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

            ProjectTask existing = findLinkedSchemTask(project, nodeIdStr);
            if (existing != null) {
                existing.placement = baseName;
                existing.vitruviusFingerprint = first.fingerprint();
                tasksUpdated++;
            } else {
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

        return new ImportSummary(tasksAdded, tasksUpdated, protectedAdded, stairsAdded, placementsAttached, List.copyOf(warnings));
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
     * label, layers, expand, block, overrides, and error policies).
     */
    public static boolean refreshTask(Project project, ProjectTask task, VitruviusBridge.ResolvedBundle bundle) {
        if (project == null || task == null || task.vitruviusNodeId == null || bundle == null) return false;
        ImportSummary summary = importBundle(project, bundle);
        return summary.tasksUpdated() > 0 || summary.placementsAttached() > 0 || summary.protectedAreasAdded() > 0;
    }

    /** Canonical stage ordering for auto-imported construction pipelines. */
    public static int stageRank(ProjectTask.Kind kind) {
        if (kind == null) return 50;
        return switch (kind) {
            case FILL_WATER -> 10;
            case DRAIN -> 15;
            case CLEAR_TREES -> 20;
            case CLEAR_AREA -> 30;
            case MINE -> 35;
            case SCHEM_BUILD -> 40;
            case FLOOD -> 50;
            case RESTOCK -> 60;
            case DUMP -> 70;
            case SCRIPT -> 80;
        };
    }

    private static ProjectTask findLinkedTask(Project project, String nodeId, String areaKey) {
        if (nodeId == null) return null;
        for (ProjectTask t : project.tasks) {
            if (t == null) continue;
            if (nodeId.equals(t.vitruviusNodeId) && areaKey.equals(t.areaName)) return t;
        }
        return null;
    }

    private static ProjectTask findLinkedSchemTask(Project project, String nodeId) {
        if (nodeId == null) return null;
        for (ProjectTask t : project.tasks) {
            if (t == null || t.kind != ProjectTask.Kind.SCHEM_BUILD) continue;
            if (nodeId.equals(t.vitruviusNodeId)) return t;
        }
        return null;
    }

    private static String nextTaskId(Project project, List<ProjectTask> pending) {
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

    private static String stripCellSuffix(String name) {
        if (name == null) return "";
        int idx = name.indexOf(" #");
        return (idx > 0 ? name.substring(0, idx) : name).trim();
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

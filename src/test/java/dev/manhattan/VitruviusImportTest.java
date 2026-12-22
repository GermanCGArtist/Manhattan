package dev.manhattan;

import dev.manhattan.project.CampProfile;
import dev.manhattan.project.CampProfileStore;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Offline unit tests for adding work from Vitruvius:
 * {@link VitruviusJobImporter} (role mapping, canonical pipeline ordering, lazy schematic references,
 * out-of-sync detection & non-destructive refresh) and {@link CampProfileStore}.
 */
public final class VitruviusImportTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testHeavymaticAndSchematicPipelineAutoOrder();
        testOutOfSyncAndNonDestructiveRefresh();
        testCampProfileStoreAndApplyPreservesTaskAreas();
        System.out.println("VitruviusImportTest: " + passed + " checks passed.");
    }

    private static void testHeavymaticAndSchematicPipelineAutoOrder() {
        Project proj = new Project("canal_test", "Canal Test", "test_world");
        UUID hvNode = UUID.randomUUID();
        UUID schemNode = UUID.randomUUID();

        // Provide items deliberately out of order: FLOOD, SCHEM, DIG, PROTECT, STAIRS, FILL
        List<VitruviusBridge.ResolvedHeavymatic> heavies = List.of(
                new VitruviusBridge.ResolvedHeavymatic(hvNode, "Canal", "", "flood_basin", "FLOOD",
                        List.of(new int[]{0, 60, 0, 10, 62, 10}), false, "fp_hv_1"),
                new VitruviusBridge.ResolvedHeavymatic(hvNode, "Canal", "", "excavation", "DIG",
                        List.of(new int[]{0, 50, 0, 10, 62, 10}), false, "fp_hv_1"),
                new VitruviusBridge.ResolvedHeavymatic(hvNode, "Canal", "", "outer_wall", "PROTECT",
                        List.of(new int[]{-2, 50, -2, -1, 65, 12}), false, "fp_hv_1"),
                new VitruviusBridge.ResolvedHeavymatic(hvNode, "Canal", "", "access_shaft", "STAIRS",
                        List.of(new int[]{2, 50, 2, 4, 62, 4}), false, "fp_hv_1"),
                new VitruviusBridge.ResolvedHeavymatic(hvNode, "Canal", "", "water_fill", "FILL",
                        List.of(new int[]{0, 61, 0, 10, 63, 10}), false, "fp_hv_1")
        );
        List<VitruviusBridge.ResolvedSchematic> schems = List.of(
                new VitruviusBridge.ResolvedSchematic(schemNode, "BridgePier", "", "/schems/pier.litematic",
                        10, 64, 20, "NONE", "NONE", new int[]{10, 64, 20, 15, 72, 25}, true, false, "fp_sc_1"),
                new VitruviusBridge.ResolvedSchematic(schemNode, "BridgePier #1,0,0", "1,0,0", "/schems/pier.litematic",
                        20, 64, 20, "NONE", "NONE", new int[]{20, 64, 20, 25, 72, 25}, true, false, "fp_sc_1")
        );

        VitruviusJobImporter.ImportSummary sum = VitruviusJobImporter.importBundle(
                proj, new VitruviusBridge.ResolvedBundle(schems, heavies, List.of()));

        eq("tasksAdded", 4, sum.tasksAdded()); // FILL, DIG, SCHEM, FLOOD
        eq("protectedAreasAdded", 1, sum.protectedAreasAdded());
        eq("stairAreasAdded", 1, sum.stairAreasAdded());
        eq("placementsAttached", 2, sum.placementsAttached());

        // Verify canonical pipeline order: FILL_WATER -> CLEAR_AREA -> SCHEM_BUILD -> FLOOD
        eq("stage 0", ProjectTask.Kind.FILL_WATER, proj.tasks.get(0).kind);
        eq("stage 1", ProjectTask.Kind.CLEAR_AREA, proj.tasks.get(1).kind);
        eq("stage 2", ProjectTask.Kind.SCHEM_BUILD, proj.tasks.get(2).kind);
        eq("stage 3", ProjectTask.Kind.FLOOD, proj.tasks.get(3).kind);

        // Verify lazy schematic embedding (filePath set, NO Base64 bytes yet)
        eq("embedded count", 2, proj.embeddedSchematics.size());
        eq("no inline bytes yet", true, proj.embeddedSchematics.get(0).dataBase64 == null);
        eq("no shared files yet", true, proj.embeddedSchematicFiles.isEmpty());
        eq("grouped placement name", "BridgePier", proj.tasks.get(2).placement);
        eq("stairs role saved", "stairs", proj.places.areaRoles.get("canal_access_shaft"));
        eq("protect saved", true, proj.places.protectedAreas.containsKey("canal_outer_wall"));
    }

    private static void testOutOfSyncAndNonDestructiveRefresh() {
        Project proj = new Project("sync_test", "Sync Test", "test_world");
        UUID hvNode = UUID.randomUUID();

        VitruviusBridge.ResolvedBundle initial = new VitruviusBridge.ResolvedBundle(
                List.of(),
                List.of(new VitruviusBridge.ResolvedHeavymatic(hvNode, "Pit", "", "main", "DIG",
                        List.of(new int[]{0, 60, 0, 5, 64, 5}), false, "fp_v1")),
                List.of()
        );
        VitruviusJobImporter.importBundle(proj, initial);
        ProjectTask task = proj.tasks.get(0);
        task.label = "Custom Excavation Label";
        task.layers = 6;

        Map<String, VitruviusJobImporter.SyncStatus> status1 = VitruviusJobImporter.checkSyncStatus(proj, id -> "fp_v1");
        eq("in sync", VitruviusJobImporter.SyncStatus.IN_SYNC, status1.get(task.id));

        Map<String, VitruviusJobImporter.SyncStatus> status2 = VitruviusJobImporter.checkSyncStatus(proj, id -> "fp_v2");
        eq("out of sync", VitruviusJobImporter.SyncStatus.OUT_OF_SYNC, status2.get(task.id));

        Map<String, VitruviusJobImporter.SyncStatus> status3 = VitruviusJobImporter.checkSyncStatus(proj, id -> null);
        eq("missing", VitruviusJobImporter.SyncStatus.MISSING_IN_VITRUVIUS, status3.get(task.id));

        // Refresh from v2 bundle -> boxes update, custom label & layers stay intact
        VitruviusBridge.ResolvedBundle updated = new VitruviusBridge.ResolvedBundle(
                List.of(),
                List.of(new VitruviusBridge.ResolvedHeavymatic(hvNode, "Pit", "", "main", "DIG",
                        List.of(new int[]{10, 60, 10, 15, 64, 15}), false, "fp_v2")),
                List.of()
        );
        boolean refreshed = VitruviusJobImporter.refreshTask(proj, task, updated);
        eq("refreshed", true, refreshed);
        eq("label preserved", "Custom Excavation Label", task.label);
        eq("layers preserved", 6, task.layers);
        eq("new box minX", 10, proj.places.areas.get(task.areaName).get(0)[0]);
        eq("now in sync", VitruviusJobImporter.SyncStatus.IN_SYNC,
                VitruviusJobImporter.checkSyncStatus(proj, id -> "fp_v2").get(task.id));
    }

    private static void testCampProfileStoreAndApplyPreservesTaskAreas() throws Exception {
        Path tmpDir = Files.createTempDirectory("manhattan-camp-test");
        try {
            Project baseProj = new Project("p1", "P1", "worldA");
            baseProj.places.bed = new int[]{10, 64, 10};
            baseProj.places.dumpChest = new int[]{12, 64, 10};
            baseProj.places.areas.put("task_only_area", List.of(new int[]{0, 60, 0, 5, 62, 5}));
            baseProj.survival.eatFoodBelow = 14;

            CampProfileStore store = CampProfileStore.load(tmpDir, "worldA");
            CampProfile camp = CampProfile.captureFrom(baseProj, store.uniqueId("Main Camp"), "Main Camp");
            store.upsert(camp);
            store.save();

            CampProfileStore reloaded = CampProfileStore.load(tmpDir, "worldA");
            eq("reloaded count", 1, reloaded.all().size());
            CampProfile loadedCamp = reloaded.byId("main_camp");
            eq("camp excludes task areas", true, loadedCamp.places.areas.isEmpty());

            Project target = new Project("p2", "P2", "worldA");
            target.places.areas.put("keep_me", List.of(new int[]{100, 60, 100, 110, 65, 110}));
            target.places.areaRoles.put("keep_me", "dig");
            loadedCamp.applyTo(target, false);

            eq("bed applied", 10, target.places.bed[0]);
            eq("dump applied", 12, target.places.dumpChest[0]);
            eq("survival applied", 14, target.survival.eatFoodBelow);
            eq("task area preserved", true, target.places.areas.containsKey("keep_me"));
            eq("task role preserved", "dig", target.places.areaRoles.get("keep_me"));
            eq("campProfileId set", "main_camp", target.campProfileId);
        } finally {
            Files.walk(tmpDir)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
        }
    }

    private static void eq(String label, Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }
}

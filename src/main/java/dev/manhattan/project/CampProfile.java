package dev.manhattan.project;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reusable per-world Camp / Base Profile: stores a camp's beds, supply/return/dump/scaffold/material chests and areas,
 * default protected zones, and {@link Project.SurvivalPolicy} so they can be applied to any Fleet {@link Project} in 1 click.
 * Pure Java + Gson (no Minecraft imports).
 */
public final class CampProfile {
    private static final Gson CLONE_GSON = new GsonBuilder().create();

    public String id = "";
    public String name = "Main Camp";
    public String description = "";
    public long updatedAtMs = 0L;
    public Project.BasePlaces places = new Project.BasePlaces();
    public Project.SurvivalPolicy survival = new Project.SurvivalPolicy();

    public CampProfile() {}

    public CampProfile(String id, String name) {
        this.id = id == null ? "" : id;
        this.name = (name == null || name.isBlank()) ? "Camp" : name.trim();
        this.updatedAtMs = System.currentTimeMillis();
    }

    public void ensureInitialized() {
        if (id == null) id = "";
        if (name == null || name.isBlank()) name = id.isBlank() ? "Camp" : id;
        if (description == null) description = "";
        if (places == null) places = new Project.BasePlaces();
        places.ensureInitialized();
        if (survival == null) survival = new Project.SurvivalPolicy();
        survival.ensureInitialized();
    }

    /**
     * Captures base logistics and survival policy from {@code source} (excluding task-specific {@code places.areas}
     * and {@code places.areaRoles}).
     */
    public static CampProfile captureFrom(Project source, String id, String name) {
        CampProfile cp = new CampProfile(id, name);
        if (source != null) {
            source.ensureInitialized();
            Project.BasePlaces clonedPlaces = deepCopy(source.places, Project.BasePlaces.class);
            if (clonedPlaces != null) {
                clonedPlaces.ensureInitialized();
                clonedPlaces.areas.clear();
                clonedPlaces.areaRoles.clear();
                cp.places = clonedPlaces;
            }
            Project.SurvivalPolicy clonedSurvival = deepCopy(source.survival, Project.SurvivalPolicy.class);
            if (clonedSurvival != null) {
                clonedSurvival.ensureInitialized();
                cp.survival = clonedSurvival;
            }
        }
        cp.updatedAtMs = System.currentTimeMillis();
        cp.ensureInitialized();
        return cp;
    }

    /**
     * Applies this camp's base places and survival policy to {@code target}, preserving {@code target}'s task-specific
     * {@code places.areas} and {@code places.areaRoles} (and optionally merging or preserving existing {@code protectedAreas}).
     */
    public void applyTo(Project target, boolean overwriteProtectedAreas) {
        if (target == null) return;
        ensureInitialized();
        target.ensureInitialized();

        Map<String, List<int[]>> preservedAreas = new LinkedHashMap<>(target.places.areas);
        Map<String, String> preservedRoles = new LinkedHashMap<>(target.places.areaRoles);
        Map<String, List<int[]>> existingProtected = new LinkedHashMap<>(target.places.protectedAreas);

        Project.BasePlaces nextPlaces = deepCopy(this.places, Project.BasePlaces.class);
        if (nextPlaces == null) nextPlaces = new Project.BasePlaces();
        nextPlaces.ensureInitialized();
        nextPlaces.areas.clear();
        nextPlaces.areas.putAll(preservedAreas);
        nextPlaces.areaRoles.clear();
        nextPlaces.areaRoles.putAll(preservedRoles);
        if (!overwriteProtectedAreas) {
            Map<String, List<int[]>> merged = new LinkedHashMap<>(nextPlaces.protectedAreas);
            merged.putAll(existingProtected);
            nextPlaces.protectedAreas = merged;
        }
        target.places = nextPlaces;

        Project.SurvivalPolicy nextSurvival = deepCopy(this.survival, Project.SurvivalPolicy.class);
        if (nextSurvival != null) {
            nextSurvival.ensureInitialized();
            target.survival = nextSurvival;
        }
        target.campProfileId = this.id;
    }

    public String summary() {
        ensureInitialized();
        int beds = places.allBeds().size();
        int chests = places.allToolChests().size() + places.allDumpChests().size()
                + places.allReturnChests().size() + places.allScaffoldChests().size()
                + places.materialChests.size();
        int areas = places.supplyAreas.size() + places.dumpAreas.size()
                + places.returnAreas.size() + places.scaffoldAreas.size()
                + places.materialAreas.size();
        return beds + " bed(s), " + chests + " chest(s), " + areas + " storage area(s)";
    }

    private static <T> T deepCopy(T src, Class<T> type) {
        if (src == null) return null;
        return CLONE_GSON.fromJson(CLONE_GSON.toJson(src), type);
    }
}

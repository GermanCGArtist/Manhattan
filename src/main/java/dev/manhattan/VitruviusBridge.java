package dev.manhattan;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Optional, zero-compile-dependency reflection bridge to Vitruvius's lightweight Scene Graph API ({@code VitruviusApi} v4,
 * live placements from v5).
 *
 * <p>Degrades gracefully when Vitruvius is not installed or is older than API v4. Never triggers full
 * {@code .litematic} loading during browsing or node resolution.
 */
public final class VitruviusBridge {
    private static final String API_CLASS = "dev.vitruvius.api.VitruviusApi";
    private static final int REQUIRED_API_VERSION = 4;

    public static final String DRAG_PAYLOAD_TYPE = "LA_NODES";

    public record NodeSummary(
            UUID id,
            UUID parentId,
            String name,
            String kind,
            String externalTypeId,
            boolean hidden,
            boolean hasArray,
            int childCount
    ) {
        public boolean isHeavymatic() {
            return "EXTERNAL".equals(kind) && "heavymatica:heavymatic".equals(externalTypeId);
        }

        public boolean isSchematic() {
            return "OBJECT".equals(kind);
        }

        public boolean isContainer() {
            return "PROJECT".equals(kind) || "LOOSE".equals(kind) || "FOLDER".equals(kind)
                    || "ASSEMBLY".equals(kind) || "EMPTY".equals(kind);
        }
    }

    public record ResolvedSchematic(
            UUID sourceNodeId,
            String name,
            String cell,
            String filePath,
            int originX,
            int originY,
            int originZ,
            String rotation,
            String mirror,
            int[] worldBounds,
            boolean enabled,
            boolean trimmedDerived,
            String fingerprint
    ) {}

    public record ResolvedHeavymatic(
            UUID sourceNodeId,
            String name,
            String cell,
            String regionName,
            String role,
            List<int[]> worldBoxes,
            boolean hidden,
            String fingerprint
    ) {}

    public record ResolvedBundle(
            List<ResolvedSchematic> schematics,
            List<ResolvedHeavymatic> heavymatics,
            List<String> warnings
    ) {
        public boolean isEmpty() {
            return (schematics == null || schematics.isEmpty())
                    && (heavymatics == null || heavymatics.isEmpty());
        }
    }

    /** A schematic placement of the live Vitruvius scene (API v5), for lists; {@link #placementFile} gives what to build. */
    public record LivePlacement(String id, String name, String sourceFile, int originX, int originY, int originZ,
                                String rotation, String mirror, boolean enabled) {}

    /** The {@code .litematic} and origin that give the blocks the scene shows for a placement. */
    public record PlacementFile(String filePath, int originX, int originY, int originZ) {}

    private static boolean probed = false;
    private static boolean apiReady = false;
    private static String statusReason = "Vitruvius not checked yet.";
    private static Method mSceneAvailable;
    private static Method mSceneTree;
    private static Method mSelectedNodeIds;
    private static Method mResolveNodes;
    private static Method mNodeFingerprint;
    private static Method mLivePlacements;   // API v5; null with an older Vitruvius
    private static Method mPlacementFile;

    private VitruviusBridge() {}

    private static void probe() {
        if (probed) return;
        probed = true;
        try {
            if (!FabricLoader.getInstance().isModLoaded("vitruvius")) {
                statusReason = "Vitruvius mod is not installed.";
                return;
            }
            Class<?> cls = Class.forName(API_CLASS);
            int ver = cls.getField("API_VERSION").getInt(null);
            if (ver < REQUIRED_API_VERSION) {
                statusReason = "Vitruvius API v" + ver + " found; API v" + REQUIRED_API_VERSION + "+ required.";
                return;
            }
            mSceneAvailable = cls.getMethod("sceneAvailable");
            mSceneTree = cls.getMethod("sceneTree");
            mSelectedNodeIds = cls.getMethod("selectedNodeIds");
            mResolveNodes = cls.getMethod("resolveNodes", Collection.class);
            mNodeFingerprint = cls.getMethod("nodeFingerprint", UUID.class);
            if (ver >= 5) {
                mLivePlacements = cls.getMethod("livePlacements");
                mPlacementFile = cls.getMethod("placementFile", String.class);
            }
            apiReady = true;
            statusReason = "Connected to Vitruvius API v" + ver;
        } catch (Throwable t) {
            apiReady = false;
            statusReason = "Vitruvius API unavailable: " + t.getClass().getSimpleName();
        }
    }

    /** True if Vitruvius API v4+ is installed and has an active scene graph. */
    public static boolean isAvailable() {
        probe();
        if (!apiReady) return false;
        try {
            return Boolean.TRUE.equals(mSceneAvailable.invoke(null));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Human-readable availability status for UI tooltips. */
    public static String statusText() {
        probe();
        if (!apiReady) return statusReason;
        return isAvailable() ? statusReason : "Vitruvius loaded, but no editor scene is active yet (join a world first).";
    }

    /** Metadata-only flat tree of the Vitruvius scene graph. Zero schematic loading. */
    public static List<NodeSummary> listSceneTree() {
        if (!isAvailable()) return List.of();
        try {
            Object raw = mSceneTree.invoke(null);
            if (!(raw instanceof List<?> list)) return List.of();
            List<NodeSummary> out = new ArrayList<>(list.size());
            for (Object o : list) {
                if (o == null) continue;
                out.add(new NodeSummary(
                        (UUID) call0(o, "id"),
                        (UUID) call0(o, "parentId"),
                        str(call0(o, "name")),
                        str(call0(o, "kind")),
                        str(call0(o, "externalTypeId")),
                        bool(call0(o, "hidden")),
                        bool(call0(o, "hasArray")),
                        integer(call0(o, "childCount"))
                ));
            }
            return out;
        } catch (Throwable t) {
            return List.of();
        }
    }

    /** Currently selected node UUIDs in Vitruvius's Scene window. */
    public static List<UUID> selectedNodeIds() {
        if (!isAvailable()) return List.of();
        try {
            Object raw = mSelectedNodeIds.invoke(null);
            if (!(raw instanceof Collection<?> col)) return List.of();
            List<UUID> out = new ArrayList<>(col.size());
            for (Object o : col) {
                if (o instanceof UUID u) out.add(u);
            }
            return out;
        } catch (Throwable t) {
            return List.of();
        }
    }

    /** Lazily resolves only the given Vitruvius node UUIDs into schematic descriptors & world-transformed Heavymatic regions. */
    public static ResolvedBundle resolveNodes(Collection<UUID> nodeIds) {
        if (!isAvailable() || nodeIds == null || nodeIds.isEmpty()) {
            return new ResolvedBundle(List.of(), List.of(), List.of());
        }
        try {
            Object bundle = mResolveNodes.invoke(null, nodeIds);
            if (bundle == null) return new ResolvedBundle(List.of(), List.of(), List.of());

            List<ResolvedSchematic> schems = new ArrayList<>();
            Object rawSchems = call0(bundle, "schematics");
            if (rawSchems instanceof List<?> sl) {
                for (Object s : sl) {
                    if (s == null) continue;
                    schems.add(new ResolvedSchematic(
                            (UUID) call0(s, "sourceNodeId"),
                            str(call0(s, "name")),
                            str(call0(s, "cell")),
                            str(call0(s, "filePath")),
                            integer(call0(s, "originX")),
                            integer(call0(s, "originY")),
                            integer(call0(s, "originZ")),
                            str(call0(s, "rotation")),
                            str(call0(s, "mirror")),
                            (int[]) call0(s, "worldBounds"),
                            bool(call0(s, "enabled")),
                            bool(call0(s, "trimmedDerived")),
                            str(call0(s, "fingerprint"))
                    ));
                }
            }

            List<ResolvedHeavymatic> heavies = new ArrayList<>();
            Object rawHeavies = call0(bundle, "heavymatics");
            if (rawHeavies instanceof List<?> hl) {
                for (Object h : hl) {
                    if (h == null) continue;
                    List<int[]> boxes = new ArrayList<>();
                    Object rawBoxes = call0(h, "worldBoxes");
                    if (rawBoxes instanceof List<?> bl) {
                        for (Object b : bl) {
                            if (b instanceof int[] arr && arr.length >= 6) {
                                boxes.add(arr.clone());
                            }
                        }
                    }
                    heavies.add(new ResolvedHeavymatic(
                            (UUID) call0(h, "sourceNodeId"),
                            str(call0(h, "name")),
                            str(call0(h, "cell")),
                            str(call0(h, "regionName")),
                            str(call0(h, "role")),
                            List.copyOf(boxes),
                            bool(call0(h, "hidden")),
                            str(call0(h, "fingerprint"))
                    ));
                }
            }

            List<String> warnings = new ArrayList<>();
            Object rawWarn = call0(bundle, "warnings");
            if (rawWarn instanceof List<?> wl) {
                for (Object w : wl) {
                    if (w != null) warnings.add(String.valueOf(w));
                }
            }
            return new ResolvedBundle(List.copyOf(schems), List.copyOf(heavies), List.copyOf(warnings));
        } catch (Throwable t) {
            return new ResolvedBundle(List.of(), List.of(), List.of(RESOLVE_FAILED + reason(t)));
        }
    }

    static final String RESOLVE_FAILED = "Vitruvius resolve failed: ";

    /** What went wrong inside a call made by reflection (the wrapper itself has no message). */
    static String reason(Throwable t) {
        Throwable c = t;
        while (c instanceof java.lang.reflect.InvocationTargetException && c.getCause() != null) c = c.getCause();
        return c.getMessage() == null || c.getMessage().isBlank() ? c.getClass().getSimpleName() : c.getMessage();
    }

    /** What Vitruvius has placed right now; empty without Vitruvius or with one older than API v5. */
    public static List<LivePlacement> livePlacements() {
        probe();
        if (!apiReady || mLivePlacements == null) return List.of();
        try {
            if (!(mLivePlacements.invoke(null) instanceof List<?> list)) return List.of();
            List<LivePlacement> out = new ArrayList<>(list.size());
            for (Object o : list) {
                out.add(new LivePlacement(str(call0(o, "id")), str(call0(o, "name")), str(call0(o, "sourceFile")),
                        integer(call0(o, "originX")), integer(call0(o, "originY")), integer(call0(o, "originZ")),
                        str(call0(o, "rotation")), str(call0(o, "mirror")), bool(call0(o, "enabled"))));
            }
            return out;
        } catch (Throwable t) {
            System.out.println("[Queue] schem: reading Vitruvius' placements failed: " + reason(t));
            return List.of();
        }
    }

    /** The file to build a live placement from, or null. */
    public static PlacementFile placementFile(String id) {
        probe();
        if (!apiReady || mPlacementFile == null) return null;
        try {
            Object f = mPlacementFile.invoke(null, id);
            return f == null ? null : new PlacementFile(str(call0(f, "filePath")),
                    integer(call0(f, "originX")), integer(call0(f, "originY")), integer(call0(f, "originZ")));
        } catch (Throwable t) {
            System.out.println("[Queue] schem: no file for a Vitruvius placement: " + reason(t));
            return null;
        }
    }

    /** Metadata-only fingerprint for a scene node, or {@code null} if missing/unavailable. */
    public static String nodeFingerprint(UUID nodeId) {
        if (!isAvailable() || nodeId == null) return null;
        try {
            Object r = mNodeFingerprint.invoke(null, nodeId);
            return r instanceof String s ? s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Extracts a {@code List<UUID>} from an ImGui {@code "LA_NODES"} drag-and-drop payload object. */
    public static List<UUID> extractDraggedNodeIds(Object payload) {
        if (!(payload instanceof Collection<?> col)) return List.of();
        List<UUID> out = new ArrayList<>(col.size());
        for (Object o : col) {
            if (o instanceof UUID u) out.add(u);
        }
        return out;
    }

    private static Object call0(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean bool(Object o) {
        return Boolean.TRUE.equals(o);
    }

    private static int integer(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }
}

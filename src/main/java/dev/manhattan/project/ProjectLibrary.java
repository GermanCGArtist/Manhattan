package dev.manhattan.project;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * How a world's projects are organised in the Job Library: nested folders, archived projects, notes and when a
 * project was last sent to the fleet. Kept in {@code <projects>/<world>/_library.json} next to the project files
 * (the store lists no file starting with "_", so this never shows up as a project). The project files themselves stay
 * where they are: moving a project to a folder or archiving it only changes this file.
 */
public final class ProjectLibrary {
    public static final String FILE_NAME = "_library.json";
    /** The folder that is always there and holds everything not put anywhere else. */
    public static final String ROOT = "";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class Folder {
        public String id;
        public String name;
        /** Parent folder id; {@link #ROOT} for a top-level folder. */
        public String parent = ROOT;
        /** A Liskov semantic colour id ("focus", "cta", "warn", ...). */
        public String color = "focus";
        public int order;
        public long createdAtMs;
    }

    public static final class Item {
        public String folder = ROOT;
        public boolean archived;
        public long archivedAtMs;
        public boolean starred;
        public String note = "";
        public String lastJobId = "";
        public long lastQueuedAtMs;
    }

    static final class Data {
        int version = 1;
        List<Folder> folders = new ArrayList<>();
        Map<String, Item> items = new LinkedHashMap<>();
    }

    private final Path file;
    private Data data;

    private ProjectLibrary(Path file, Data data) {
        this.file = file;
        this.data = data;
    }

    /** Loads (or starts) the library of {@code <rootDir>/<world>/}. A broken file is kept aside, never overwritten. */
    public static ProjectLibrary load(Path rootDir, String world) {
        Path f = ProjectStore.worldDir(rootDir, world).resolve(FILE_NAME);
        Data d = null;
        if (Files.isRegularFile(f)) {
            try {
                d = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Data.class);
            } catch (Exception e) {
                try {
                    Files.copy(f, f.resolveSibling(FILE_NAME + ".broken-" + System.currentTimeMillis()));
                } catch (IOException ignored) {
                    // keeping a copy is best effort
                }
            }
        }
        if (d == null) d = new Data();
        if (d.folders == null) d.folders = new ArrayList<>();
        if (d.items == null) d.items = new LinkedHashMap<>();
        d.folders.removeIf(fo -> fo == null || fo.id == null || fo.id.isBlank());
        for (Folder fo : d.folders) {
            if (fo.parent == null || fo.parent.equals(fo.id) || (!fo.parent.isEmpty() && find(d, fo.parent) == null)) {
                fo.parent = ROOT;
            }
            if (fo.name == null || fo.name.isBlank()) fo.name = fo.id;
            if (fo.color == null || fo.color.isBlank()) fo.color = "focus";
        }
        for (Item it : d.items.values()) {
            if (it.folder == null || (!it.folder.isEmpty() && find(d, it.folder) == null)) it.folder = ROOT;
            if (it.note == null) it.note = "";
            if (it.lastJobId == null) it.lastJobId = "";
        }
        return new ProjectLibrary(f, d);
    }

    public void save() throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
        Files.writeString(tmp, GSON.toJson(data), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public Path file() {
        return file;
    }

    // ------------------------------------------------------------------ folders

    private static Folder find(Data d, String id) {
        if (id == null) return null;
        for (Folder f : d.folders) if (id.equals(f.id)) return f;
        return null;
    }

    public Folder folder(String id) {
        return find(data, id);
    }

    /** Sub-folders of {@code parentId}, in their order, then by name. */
    public List<Folder> children(String parentId) {
        String p = parentId == null ? ROOT : parentId;
        List<Folder> out = new ArrayList<>();
        for (Folder f : data.folders) if (p.equals(f.parent)) out.add(f);
        out.sort(Comparator.comparingInt((Folder f) -> f.order).thenComparing(f -> f.name.toLowerCase(Locale.ROOT)));
        return out;
    }

    /** The folders from the top down to {@code id} (empty for the root). */
    public List<Folder> path(String id) {
        List<Folder> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Folder f = find(data, id);
        while (f != null && seen.add(f.id)) {
            out.add(0, f);
            f = find(data, f.parent);
        }
        return out;
    }

    public Folder createFolder(String name, String parentId) {
        String clean = name == null || name.isBlank() ? "New folder" : name.strip();
        String base = clean.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "folder";
        String id = base;
        for (int n = 2; find(data, id) != null; n++) id = base + "_" + n;
        Folder f = new Folder();
        f.id = id;
        f.name = clean;
        f.parent = parentId == null || find(data, parentId) == null ? ROOT : parentId;
        f.order = children(f.parent).size();
        f.createdAtMs = System.currentTimeMillis();
        data.folders.add(f);
        return f;
    }

    public boolean renameFolder(String id, String name) {
        Folder f = find(data, id);
        if (f == null || name == null || name.isBlank()) return false;
        f.name = name.strip();
        return true;
    }

    public boolean setColor(String id, String color) {
        Folder f = find(data, id);
        if (f == null || color == null || color.isBlank()) return false;
        f.color = color;
        return true;
    }

    /** Whether {@code id} is {@code ancestorId} or lies inside it. */
    public boolean isInside(String id, String ancestorId) {
        if (ancestorId == null) return false;
        if (ancestorId.equals(id)) return true;
        for (Folder f : path(id)) if (ancestorId.equals(f.id)) return true;
        return false;
    }

    /** Moves a folder under another one (never into itself or its own sub-folders). */
    public boolean moveFolder(String id, String newParentId) {
        Folder f = find(data, id);
        String target = newParentId == null ? ROOT : newParentId;
        if (f == null) return false;
        if (!target.isEmpty() && (find(data, target) == null || isInside(target, id))) return false;
        f.parent = target;
        f.order = children(target).size();
        return true;
    }

    /** Deletes a folder; its projects and sub-folders move up into its parent (nothing is lost). */
    public boolean deleteFolder(String id) {
        Folder f = find(data, id);
        if (f == null) return false;
        for (Folder c : data.folders) if (id.equals(c.parent)) c.parent = f.parent;
        for (Item it : data.items.values()) if (id.equals(it.folder)) it.folder = f.parent;
        data.folders.remove(f);
        return true;
    }

    // ------------------------------------------------------------------ projects

    /** The entry of a project (created on first use). */
    public Item item(String projectId) {
        return data.items.computeIfAbsent(projectId, k -> new Item());
    }

    public Item peek(String projectId) {
        return data.items.get(projectId);
    }

    public String folderOf(String projectId) {
        Item it = data.items.get(projectId);
        return it == null ? ROOT : it.folder;
    }

    public boolean isArchived(String projectId) {
        Item it = data.items.get(projectId);
        return it != null && it.archived;
    }

    public void moveProject(String projectId, String folderId) {
        item(projectId).folder = folderId == null || (!folderId.isEmpty() && find(data, folderId) == null) ? ROOT : folderId;
    }

    public void setArchived(String projectId, boolean archived) {
        Item it = item(projectId);
        it.archived = archived;
        it.archivedAtMs = archived ? System.currentTimeMillis() : 0L;
    }

    public void noteQueued(String projectId, String jobId) {
        Item it = item(projectId);
        it.lastJobId = jobId == null ? "" : jobId;
        it.lastQueuedAtMs = System.currentTimeMillis();
    }

    /** Projects (ids) that are in {@code folderId} itself (not in sub-folders). */
    public List<String> projectsIn(String folderId, Collection<String> allIds) {
        String fid = folderId == null ? ROOT : folderId;
        List<String> out = new ArrayList<>();
        for (String id : allIds) if (fid.equals(folderOf(id))) out.add(id);
        return out;
    }

    /** How many projects lie in {@code folderId} or any folder inside it. */
    public int countDeep(String folderId, Collection<String> allIds, boolean archived) {
        int n = 0;
        for (String id : allIds) {
            if (isArchived(id) != archived) continue;
            String f = folderOf(id);
            if (folderId.equals(f) || (!f.isEmpty() && isInside(f, folderId))) n++;
        }
        return n;
    }

    /** Drops entries of projects whose file is gone. Returns how many. */
    public int prune(Collection<String> existingIds) {
        Set<String> keep = new HashSet<>(existingIds);
        int before = data.items.size();
        data.items.keySet().removeIf(id -> !keep.contains(id));
        return before - data.items.size();
    }

    public List<Folder> allFolders() {
        return new ArrayList<>(data.folders);
    }
}

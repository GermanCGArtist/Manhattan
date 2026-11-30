package dev.manhattan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.liskov.core.DriveMount;
import dev.liskov.core.LiskovFs;
import dev.liskov.core.LiskovPaths;
import dev.liskov.core.sync.SyncWire;
import dev.liskov.net.LiskovReloadBus;
import dev.liskov.net.LiskovSyncClient;
import dev.liskov.ui.LiskovClientMod;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Persistence and Liskov server-drive sync for {@link JobPreset} (.mpreset JSON files).
 */
public final class JobPresetStore {

    public record ServerFolderInfo(String id, String name) {}

    public static final String FILE_EXT = ".mpreset";
    public static final String FILE_TYPE_ID = "mpreset";

    private static final String SERVER_REL_PREFIX = "manhattan/presets/";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final List<JobPreset> localCache = new ArrayList<>();
    private static final List<JobPreset> serverCache = new ArrayList<>();
    private static boolean initialized = false;
    private static Path localDirOverrideForTests = null;

    private JobPresetStore() {}

    static synchronized void setLocalDirOverrideForTests(Path dir) {
        localDirOverrideForTests = dir;
        localCache.clear();
        serverCache.clear();
    }

    public static Path localDir() {
        if (localDirOverrideForTests != null) {
            return localDirOverrideForTests;
        }
        try {
            if (LiskovFs.isInitialized()) {
                return LiskovFs.get().manhattanDir().resolve("presets");
            }
        } catch (Throwable ignored) {
        }
        try {
            return Migrate.fromOldName("baritonequeue-presets", "manhattan-presets");
        } catch (Throwable ignored) {
            return Path.of("manhattan-presets");
        }
    }

    public static synchronized void init() {
        if (!initialized) {
            initialized = true;
            try {
                Path dir = localDir();
                Files.createDirectories(dir);
            } catch (IOException ignored) {
            }
            try {
                LiskovReloadBus.subscribe(new LiskovReloadBus.Listener() {
                    @Override
                    public void onReload(LiskovReloadBus.ReloadNotice notice) {
                        if (notice != null && notice.relativePath() != null
                                && notice.relativePath().endsWith(FILE_EXT)) {
                            reload();
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
            try {
                if (LiskovFs.isInitialized()) {
                    LiskovClientMod.watcher().watch("manhattan-presets", localDir());
                }
            } catch (Throwable ignored) {
            }
        }
        reload();
    }

    public static synchronized void reload() {
        localCache.clear();
        serverCache.clear();

        Path dir = localDir();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(FILE_EXT))
                        .sorted()
                        .forEach(p -> {
                            JobPreset loaded = loadFromPath(p);
                            if (loaded != null) {
                                loaded.driveId = "local";
                                loaded.sourceFile = p;
                                loaded.relativePath = dir.relativize(p).toString().replace('\\', '/');
                                loaded.cloudOnly = false;
                                loaded.cloudEntry = null;
                                localCache.add(loaded);
                            }
                        });
            } catch (IOException ignored) {
            }
        }

        String sid = activeServerId();
        if (sid != null && !sid.isBlank()) {
            reloadServer(sid);
        }

        Comparator<JobPreset> byName = Comparator.comparing(
                p -> p.name == null ? "" : p.name.toLowerCase(Locale.ROOT));
        localCache.sort(byName);
        serverCache.sort(byName);
    }

    private static void reloadServer(String serverId) {
        try {
            LiskovSyncClient client = LiskovSyncClient.get();
            List<SyncWire.FolderSummary> folders = client.foldersOf(serverId);
            if (folders == null) return;

            DriveMount mount = LiskovFs.isInitialized() ? LiskovFs.get().drives().get(serverId) : null;
            Path mountRoot = mount != null ? mount.rootDir() : null;

            for (SyncWire.FolderSummary folder : folders) {
                if (folder == null || folder.entries == null) continue;
                for (SyncWire.RepoEntry entry : folder.entries) {
                    if (entry == null || entry.relativePath == null) continue;
                    if (!entry.relativePath.endsWith(FILE_EXT) && !FILE_TYPE_ID.equals(entry.fileTypeId)) {
                        continue;
                    }
                    Path cachedFile = mountRoot != null ? resolveSafe(mountRoot, entry.relativePath) : null;
                    JobPreset p = (cachedFile != null && Files.isRegularFile(cachedFile))
                            ? loadFromPath(cachedFile)
                            : null;
                    if (p == null) {
                        p = new JobPreset();
                        p.id = extractIdFromRelPath(entry.relativePath);
                        p.name = p.id;
                        p.authorName = entry.authorName != null ? entry.authorName : "";
                        p.updatedAtMs = entry.updatedAtMs;
                        p.ensureInitialized();
                        p.cloudOnly = true;
                    } else {
                        p.cloudOnly = false;
                    }
                    p.driveId = serverId;
                    p.serverFolderId = folder.folderId != null ? folder.folderId : "shared";
                    p.relativePath = entry.relativePath;
                    p.sourceFile = cachedFile;
                    p.cloudEntry = entry;
                    serverCache.add(p);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static synchronized List<JobPreset> listAll() {
        List<JobPreset> all = new ArrayList<>(localCache.size() + serverCache.size());
        all.addAll(localCache);
        all.addAll(serverCache);
        return all;
    }

    public static synchronized List<JobPreset> listLocal() {
        return new ArrayList<>(localCache);
    }

    public static synchronized List<JobPreset> listServer() {
        return new ArrayList<>(serverCache);
    }

    public static boolean isServerConnected() {
        String sid = activeServerId();
        return sid != null && !sid.isBlank();
    }

    public static String activeServerId() {
        try {
            return LiskovSyncClient.get().activeServerId();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String activeServerName() {
        try {
            return LiskovSyncClient.get().activeServerName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static List<ServerFolderInfo> serverFolders() {
        String sid = activeServerId();
        if (sid == null || sid.isBlank()) return List.of();
        try {
            List<SyncWire.FolderSummary> raw = LiskovSyncClient.get().foldersOf(sid);
            if (raw == null || raw.isEmpty()) return List.of();
            List<ServerFolderInfo> out = new ArrayList<>(raw.size());
            for (SyncWire.FolderSummary f : raw) {
                if (f != null && !f.archived) {
                    out.add(new ServerFolderInfo(f.folderId, f.name != null ? f.name : f.folderId));
                }
            }
            return out;
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    public static synchronized JobPreset saveLocal(JobPreset preset) {
        if (preset == null) throw new IllegalArgumentException("preset must not be null");
        preset.ensureInitialized();
        if (preset.id.isBlank()) {
            preset.id = sanitizeId(preset.name);
        } else {
            preset.id = sanitizeId(preset.id);
        }
        preset.updatedAtMs = System.currentTimeMillis();
        preset.driveId = "local";
        preset.cloudOnly = false;
        preset.cloudEntry = null;

        Path dir = localDir();
        try {
            Files.createDirectories(dir);
            Path target = preset.sourceFile != null && preset.sourceFile.startsWith(dir)
                    ? preset.sourceFile
                    : dir.resolve(preset.id + FILE_EXT);
            String json = GSON.toJson(preset);
            writeUtf8Atomic(target, json);
            preset.sourceFile = target;
            preset.relativePath = dir.relativize(target).toString().replace('\\', '/');
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save preset " + preset.id, e);
        }
        reload();
        return preset;
    }

    public static synchronized JobPreset saveToServer(JobPreset preset, String folderId) {
        if (preset == null) throw new IllegalArgumentException("preset must not be null");
        String sid = activeServerId();
        if (sid == null || sid.isBlank()) {
            throw new IllegalStateException("Not connected to a Liskov server.");
        }
        preset.ensureInitialized();
        if (preset.id.isBlank()) preset.id = sanitizeId(preset.name);
        else preset.id = sanitizeId(preset.id);
        preset.updatedAtMs = System.currentTimeMillis();
        String targetFolder = (folderId == null || folderId.isBlank()) ? "shared" : folderId;
        String rel = SERVER_REL_PREFIX + preset.id + FILE_EXT;

        try {
            Path temp = Files.createTempFile("mpreset-", FILE_EXT);
            try {
                Files.writeString(temp, GSON.toJson(preset), StandardCharsets.UTF_8);
                String[] author = currentAuthor();
                LiskovSyncClient.get().publishPath(
                        targetFolder,
                        temp,
                        rel,
                        FILE_TYPE_ID,
                        author[0],
                        author[1],
                        "Save preset " + preset.name,
                        false
                );
            } finally {
                Files.deleteIfExists(temp);
            }
            preset.driveId = sid;
            preset.serverFolderId = targetFolder;
            preset.relativePath = rel;
            preset.cloudOnly = false;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to publish preset to server", e);
        }
        reload();
        return preset;
    }

    public static synchronized JobPreset publishLocalToServer(JobPreset preset, String folderId) {
        if (preset == null) throw new IllegalArgumentException("preset must not be null");
        saveLocal(preset);
        JobPreset copy = preset.deepCopy(preset.id, preset.name);
        return saveToServer(copy, folderId);
    }

    public static synchronized JobPreset copyServerToLocal(JobPreset serverPreset) {
        if (serverPreset == null) throw new IllegalArgumentException("serverPreset must not be null");
        if (serverPreset.cloudOnly && serverPreset.cloudEntry != null) {
            try {
                LiskovSyncClient.get().requestDownload(serverPreset.cloudEntry);
            } catch (Throwable ignored) {
            }
        }
        JobPreset source = serverPreset;
        if (serverPreset.sourceFile != null && Files.isRegularFile(serverPreset.sourceFile)) {
            JobPreset loaded = loadFromPath(serverPreset.sourceFile);
            if (loaded != null) source = loaded;
        }
        JobPreset localCopy = source.deepCopy(sanitizeId(source.name), source.name);
        return saveLocal(localCopy);
    }

    public static synchronized boolean delete(JobPreset preset) {
        if (preset == null) return false;
        boolean ok = false;
        if (preset.isServerDrive()) {
            try {
                String sid = activeServerId();
                if (sid != null && preset.cloudEntry != null && preset.cloudEntry.repoId != null) {
                    String fid = preset.serverFolderId;
                    if (fid == null || fid.isBlank()) {
                        fid = LiskovSyncClient.get().findFolderIdForRepo(sid, preset.cloudEntry.repoId);
                    }
                    LiskovSyncClient.get().requestDelete(fid, preset.cloudEntry.repoId);
                    ok = true;
                }
            } catch (Throwable ignored) {
            }
        } else {
            try {
                Path target = preset.sourceFile != null
                        ? preset.sourceFile
                        : localDir().resolve(sanitizeId(preset.id) + FILE_EXT);
                ok = Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
        }
        reload();
        return ok;
    }

    public static JobPreset loadFromPath(Path path) {
        if (path == null || !Files.isRegularFile(path)) return null;
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            JobPreset p = GSON.fromJson(json, JobPreset.class);
            if (p == null) return null;
            p.ensureInitialized();
            if (p.id.isBlank()) {
                p.id = extractIdFromRelPath(path.getFileName().toString());
            }
            p.sourceFile = path;
            return p;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String sanitizeId(String raw) {
        if (raw == null || raw.isBlank()) return "preset";
        String s = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_");
        s = s.replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "preset" : s;
    }

    private static String extractIdFromRelPath(String rel) {
        if (rel == null || rel.isBlank()) return "preset";
        int slash = Math.max(rel.lastIndexOf('/'), rel.lastIndexOf('\\'));
        String base = slash >= 0 ? rel.substring(slash + 1) : rel;
        if (base.endsWith(FILE_EXT)) {
            base = base.substring(0, base.length() - FILE_EXT.length());
        }
        return sanitizeId(base);
    }

    private static Path resolveSafe(Path base, String rel) {
        try {
            return LiskovPaths.resolveInside(base, rel);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeUtf8Atomic(Path target, String content) throws IOException {
        try {
            LiskovPaths.writeAtomicUtf8(target, content);
        } catch (NoClassDefFoundError | UnsatisfiedLinkError e) {
            Files.writeString(target, content, StandardCharsets.UTF_8);
        }
    }

    private static String[] currentAuthor() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getUser() != null) {
                return new String[]{mc.getUser().getProfileId().toString(), mc.getUser().getName()};
            }
        } catch (Throwable ignored) {
        }
        return new String[]{"", "Player"};
    }
}

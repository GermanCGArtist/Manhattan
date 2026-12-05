package dev.manhattan.project;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Atomic per-world JSON persistence for {@link CampProfile}s at {@code <projectsRoot>/<world>/_camps.json}.
 * Pure Java + Gson (no Minecraft imports).
 */
public final class CampProfileStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "_camps.json";

    private static final class StoreFile {
        int version = 1;
        List<CampProfile> profiles = new ArrayList<>();
    }

    private final Path file;
    private final List<CampProfile> profiles = new ArrayList<>();

    private CampProfileStore(Path file) {
        this.file = file;
    }

    public static CampProfileStore load(Path projectsRoot, String world) {
        Path f = ProjectStore.worldDir(projectsRoot, world).resolve(FILE_NAME);
        CampProfileStore store = new CampProfileStore(f);
        if (Files.isRegularFile(f)) {
            try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                StoreFile sf = GSON.fromJson(r, StoreFile.class);
                if (sf != null && sf.profiles != null) {
                    for (CampProfile p : sf.profiles) {
                        if (p == null) continue;
                        p.ensureInitialized();
                        if (p.id.isBlank()) p.id = ProjectStore.sanitizeId(p.name);
                        store.profiles.add(p);
                    }
                }
            } catch (Exception ignored) {
                // Corrupt or unreadable camps file: start empty without crashing UI
            }
        }
        return store;
    }

    public Path file() {
        return file;
    }

    public List<CampProfile> all() {
        return List.copyOf(profiles);
    }

    public CampProfile byId(String id) {
        if (id == null || id.isBlank()) return null;
        for (CampProfile p : profiles) {
            if (id.equals(p.id)) return p;
        }
        return null;
    }

    public CampProfile upsert(CampProfile profile) {
        if (profile == null) return null;
        profile.ensureInitialized();
        if (profile.id.isBlank()) {
            profile.id = uniqueId(profile.name);
        }
        profile.updatedAtMs = System.currentTimeMillis();
        for (int i = 0; i < profiles.size(); i++) {
            if (profile.id.equals(profiles.get(i).id)) {
                profiles.set(i, profile);
                return profile;
            }
        }
        profiles.add(profile);
        return profile;
    }

    public boolean delete(String id) {
        if (id == null || id.isBlank()) return false;
        return profiles.removeIf(p -> id.equals(p.id));
    }

    public String uniqueId(String rawName) {
        String base = ProjectStore.sanitizeId(rawName);
        if (byId(base) == null) return base;
        for (int i = 2; i < 1000; i++) {
            String candidate = base + "_" + i;
            if (byId(candidate) == null) return candidate;
        }
        return base + "_" + System.currentTimeMillis();
    }

    public void save() throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        StoreFile sf = new StoreFile();
        sf.profiles = new ArrayList<>(profiles);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(sf, w);
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

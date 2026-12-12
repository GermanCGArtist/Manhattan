package dev.manhattan.jobs;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import dev.manhattan.jobs.Work.Box;

/** Immutable lock snapshot. Authority is one server save, or a single local world. */
public record Protection(long revision, List<Zone> zones) {
    public record Zone(String id, String dimension, List<Box> footprint) {
        public Zone {
            if (id.isBlank() || id.length()>128 || dimension.isBlank() || footprint.isEmpty())
                throw new IllegalArgumentException("Invalid lock");
            footprint = List.copyOf(footprint);
        }
        public boolean contains(int x, int z) {
            for (Box b : footprint)
                if (b.x()<=x && x<=b.east() && b.z()<=z && z<=b.south()) return true;
            return false;
        }
    }
    public Protection { zones = List.copyOf(zones); }
    public static Protection empty() { return new Protection(0,List.of()); }
    public boolean locked(String dimension, int x, int z) {
        for (Zone zone : zones)
            if (zone.dimension.equals(dimension) && zone.contains(x,z)) return true;
        return false;
    }
    public Protection update(long expected, Zone zone, boolean lock) {
        if (revision!=expected) throw new IllegalStateException("Refresh phase locks before editing.");
        var copy = new ArrayList<>(zones);
        boolean exists = copy.removeIf(z -> z.id.equals(zone.id) && z.dimension.equals(zone.dimension));
        if (lock == exists) throw new IllegalStateException("Lock already changed.");
        if (lock) copy.add(zone);
        return new Protection(Math.incrementExact(revision),copy);
    }
    public static void write(Path path, String json) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = Files.createTempFile(path.getParent(),"locks-",".tmp");
        try {
            Files.writeString(tmp,json);
            Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
}

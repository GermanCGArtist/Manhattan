package dev.manhattan.jobs;

import java.util.*;

/** Inclusive voxel geometry. A horizontal lock intentionally ignores elevation. */
public final class Work {
    private Work() {}
    public record World(String server, String dimension) {
        public World {
            if (server.isBlank() || dimension.isBlank()) throw new IllegalArgumentException("Unknown world");
        }
    }
    public record Box(int x, int y, int z, int east, int top, int south) {
        public Box {
            if (x > east || y > top || z > south) throw new IllegalArgumentException("Inverted selection");
        }
        public boolean covers(int a, int b, int c) {
            return x <= a && a <= east && y <= b && b <= top && z <= c && c <= south;
        }
        public boolean overlapsXZ(Box other) {
            return x <= other.east && other.x <= east && z <= other.south && other.z <= south;
        }
        public static Box of(int[] b) {
            return new Box(Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                    Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5]));
        }
        public int[] bounds() { return new int[]{x,y,z,east,top,south}; }
    }
    public enum Action { BREAK, PLACE, FLUID }
    public record Lock(World world, Box footprint) {
        public boolean protects(World here, int x, int z) {
            return world.equals(here) && footprint.x <= x && x <= footprint.east
                    && footprint.z <= z && z <= footprint.south;
        }
    }
    public record Assignment(World world, UUID id, long revision, long expires,
                             Set<Action> actions, List<Box> allowed, List<Box> excluded) {
        public Assignment {
            Objects.requireNonNull(world);
            Objects.requireNonNull(id);
            actions = Set.copyOf(actions);
            allowed = List.copyOf(allowed);
            excluded = List.copyOf(excluded);
        }
        public boolean permits(World here, UUID active, long epoch, long now, Action action,
                               int x, int y, int z, Collection<Lock> locks) {
            return world.equals(here) && id.equals(active) && revision == epoch && now < expires
                    && actions.contains(action) && locks.stream().noneMatch(l -> l.protects(here,x,z))
                    && excluded.stream().noneMatch(b -> b.covers(x,y,z))
                    && allowed.stream().anyMatch(b -> b.covers(x,y,z));
        }
    }
    public record Tile(int x, int z) {}
    public record Chunk(Tile position, List<Box> pieces) {
        public Chunk { pieces = List.copyOf(pieces); }
    }
    public record Phase(Tile position, List<Chunk> chunks) {
        public Phase { chunks = List.copyOf(chunks); }
        public boolean overlaps(Phase other) {
            for (Chunk a : chunks) for (Chunk b : other.chunks)
                if (a.position.equals(b.position))
                    for (Box u : a.pieces) for (Box v : b.pieces)
                        if (u.overlapsXZ(v)) return true;
            return false;
        }
    }
    /** Subtract a cuboid as disjoint slabs, preserving holes in irregular selections. */
    private static void subtract(Box a, Box b, List<Box> out) {
        if (!a.overlapsXZ(b) || a.y > b.top || a.top < b.y) { out.add(a); return; }
        int x = Math.max(a.x,b.x), z = Math.max(a.z,b.z);
        int e = Math.min(a.east,b.east), s = Math.min(a.south,b.south);
        if (a.x < x) out.add(new Box(a.x,a.y,a.z,x-1,a.top,a.south));
        if (e < a.east) out.add(new Box(e+1,a.y,a.z,a.east,a.top,a.south));
        if (a.z < z) out.add(new Box(x,a.y,a.z,e,a.top,z-1));
        if (s < a.south) out.add(new Box(x,a.y,s+1,e,a.top,a.south));
        if (a.y < b.y) out.add(new Box(x,a.y,z,e,b.y-1,s));
        if (b.top < a.top) out.add(new Box(x,b.top+1,z,e,a.top,s));
    }
    public static List<Phase> plan(List<Box> boxes, List<Box> exclusions, int width, int depth) {
        if (width < 1 || depth < 1) throw new IllegalArgumentException("Invalid phase size");
        Map<Tile,List<Box>> chunks = new LinkedHashMap<>();
        for (Box b : boxes) {
            for (int z = b.z >> 4; z <= b.south >> 4; z++)
                for (int x = b.x >> 4; x <= b.east >> 4; x++) {
                    if (chunks.size() >= 262144) throw new IllegalArgumentException("Selection too large");
                    var parts = chunks.computeIfAbsent(new Tile(x,z), k -> new ArrayList<>());
                    List<Box> pieces = List.of(new Box(Math.max(b.x,x*16),b.y,Math.max(b.z,z*16),
                            Math.min(b.east,x*16+15),b.top,Math.min(b.south,z*16+15)));
                    for (var cuts : List.of(exclusions,parts)) for (Box cut : cuts) {
                        var next = new ArrayList<Box>();
                        for (Box piece : pieces) subtract(piece,cut,next);
                        pieces = next;
                    }
                    parts.addAll(pieces);
                }
        }
        Map<Tile,List<Chunk>> groups = new LinkedHashMap<>();
        chunks.forEach((tile,parts) -> {
            if (!parts.isEmpty()) groups.computeIfAbsent(new Tile(Math.floorDiv(tile.x,width),
                    Math.floorDiv(tile.z,depth)), k -> new ArrayList<>()).add(new Chunk(tile,parts));
        });
        return groups.entrySet().stream().map(e -> new Phase(e.getKey(),e.getValue())).toList();
    }
}

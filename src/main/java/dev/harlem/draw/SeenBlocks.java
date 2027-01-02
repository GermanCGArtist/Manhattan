package dev.harlem.draw;


import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * What the client has seen while drawing: the places to stand of every chunk it flew past, every level of them. Kept in
 * files of 16 x 16 chunks beside the draft, the few used last in memory. Over its size limit the files not used for
 * longest go. Safe to read from the finder's thread while the game adds chunks.
 */
public final class SeenBlocks implements Surface {
    private static final int MAGIC = 0x4d525331;   // "MRS1"
    private static final int SIDE = 16;
    private static final int IN_MEMORY = 48;

    /** One chunk: per column the number of spots, then all spots packed (y, headroom, block). */
    private static final class Chunk {
        final byte[] counts = new byte[256];
        int[] spots = new int[0];
        transient int[] starts;

        int start(int col) {
            int[] s = starts;
            if (s == null) {
                s = new int[256];
                int n = 0;
                for (int i = 0; i < 256; i++) {
                    s[i] = n;
                    n += counts[i] & 0xff;
                }
                starts = s;
            }
            return s[col];
        }
    }

    private static final class Region {
        final Map<Integer, Chunk> chunks = new HashMap<>();
        boolean dirty;
    }

    private final Path dir;
    private final long maxBytes;
    private final Map<Long, Region> regions = new LinkedHashMap<>(64, 0.75f, true);
    private final List<String> names = new ArrayList<>();
    private final Map<String, Integer> numbers = new HashMap<>();
    private boolean namesDirty;
    /** Held while files are written; taken before the lock of this object, never after it. */
    private final Object files = new Object();
    private Long writing;

    /** {@code dir} null: memory only (tests). */
    public SeenBlocks(Path dir, long maxBytes) {
        this.dir = dir;
        this.maxBytes = maxBytes;
        if (dir == null) return;
        try {
            Path f = dir.resolve("blocks.txt");
            if (Files.exists(f)) for (String n : Files.readAllLines(f, StandardCharsets.UTF_8)) number(n);
            namesDirty = false;
        } catch (IOException e) {
            clear();   // without the names the numbers mean nothing
        }
    }

    public synchronized int number(String block) {
        Integer n = numbers.get(block);
        if (n != null) return n;
        names.add(block);
        numbers.put(block, names.size() - 1);
        namesDirty = true;
        return names.size() - 1;
    }

    @Override
    public synchronized String blockName(int block) {
        return block >= 0 && block < names.size() ? names.get(block) : "?";
    }

    private static int pack(Spot s) {
        return (s.y() + 2048) << 20 | Math.min(15, Math.max(0, s.headroom())) << 16 | s.block() & 0xffff;
    }

    private static Spot unpack(int v) {
        return new Spot((v >>> 20) - 2048, v & 0xffff, v >>> 16 & 15);
    }

    private static long regionKey(int cx, int cz) {
        return (long) Math.floorDiv(cx, SIDE) << 32 ^ Math.floorDiv(cz, SIDE) & 0xffffffffL;
    }

    private static int inRegion(int cx, int cz) {
        return Math.floorMod(cx, SIDE) * SIDE + Math.floorMod(cz, SIDE);
    }

    /** Takes over what a chunk looks like now; {@code columns} by {@code x * 16 + z}, each from the lowest spot up. */
    public synchronized void put(int cx, int cz, Spot[][] columns) {
        Chunk c = new Chunk();
        int n = 0;
        for (Spot[] col : columns) n += Math.min(255, col.length);
        c.spots = new int[n];
        int at = 0;
        for (int i = 0; i < 256; i++) {
            int m = Math.min(255, columns[i].length);
            c.counts[i] = (byte) m;
            // with too many the lowest ones (caves) go
            for (int k = columns[i].length - m; k < columns[i].length; k++) c.spots[at++] = pack(columns[i][k]);
        }
        Region r = region(regionKey(cx, cz), true);
        r.chunks.put(inRegion(cx, cz), c);
        r.dirty = true;
    }

    public synchronized boolean has(int cx, int cz) {
        Region r = region(regionKey(cx, cz), false);
        return r != null && r.chunks.containsKey(inRegion(cx, cz));
    }

    @Override
    public synchronized Spot[] column(int x, int z) {
        int cx = Math.floorDiv(x, 16), cz = Math.floorDiv(z, 16);
        Region r = region(regionKey(cx, cz), false);
        Chunk c = r == null ? null : r.chunks.get(inRegion(cx, cz));
        if (c == null) return null;
        int col = Math.floorMod(x, 16) * 16 + Math.floorMod(z, 16), n = c.counts[col] & 0xff;
        if (n == 0) return NONE;
        int s = c.start(col);
        Spot[] out = new Spot[n];
        for (int i = 0; i < n; i++) out[i] = unpack(c.spots[s + i]);
        return out;
    }

    // ------------------------------------------------------------------ files

    private Path file(long key) {
        return dir.resolve("r." + (int) (key >> 32) + "." + (int) key + ".seen");
    }

    private Region region(long key, boolean make) {
        Region r = regions.get(key);
        if (r != null) return r.chunks.isEmpty() && !make ? null : r;
        r = dir == null ? null : read(key);
        if (r == null) r = new Region();   // an empty one remembers that there is no file
        regions.put(key, r);
        if (dir != null && regions.size() > IN_MEMORY) {
            var it = regions.entrySet().iterator();
            // one that is not written yet stays until the next save
            while (it.hasNext()) {
                var oldest = it.next();
                if (oldest.getKey() == key || oldest.getValue().dirty || oldest.getKey().equals(writing)) continue;
                it.remove();
                break;
            }
        }
        return r.chunks.isEmpty() && !make ? null : r;
    }

    private Region read(long key) {
        Path f = file(key);
        if (!Files.exists(f)) return null;
        try (InputStream raw = Files.newInputStream(f); DataInputStream in = new DataInputStream(new InflaterInputStream(raw))) {
            if (in.readInt() != MAGIC) return null;
            Region r = new Region();
            int n = in.readInt();
            for (int i = 0; i < n; i++) {
                int at = in.readShort();
                Chunk c = new Chunk();
                in.readFully(c.counts);
                c.spots = new int[in.readInt()];
                for (int k = 0; k < c.spots.length; k++) c.spots[k] = in.readInt();
                r.chunks.put(at, c);
            }
            return r;
        } catch (IOException | RuntimeException e) {
            return null;   // seen again on the next flight
        }
    }

    /** Writes one region as it is now. The slow part works on a copy, so {@link #column} never waits for the disk. */
    private void write(long key, Region r) {
        Map<Integer, Chunk> chunks;
        synchronized (this) {
            chunks = new HashMap<>(r.chunks);   // a chunk is replaced, never changed
            r.dirty = false;
            writing = key;
        }
        try {
            synchronized (files) {
                Files.createDirectories(dir);
                List<String> all = null;
                synchronized (this) {
                    if (regions.get(key) != r) return;   // deleted in the meantime
                    if (namesDirty) all = new ArrayList<>(names);
                    namesDirty = false;
                }
                if (all != null) Files.write(dir.resolve("blocks.txt"), all, StandardCharsets.UTF_8);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new DeflaterOutputStream(bytes)))) {
                    out.writeInt(MAGIC);
                    out.writeInt(chunks.size());
                    for (var e : chunks.entrySet()) {
                        out.writeShort(e.getKey());
                        out.write(e.getValue().counts);
                        out.writeInt(e.getValue().spots.length);
                        for (int v : e.getValue().spots) out.writeInt(v);
                    }
                }
                Path tmp = dir.resolve("seen.tmp");
                Files.write(tmp, bytes.toByteArray());
                Files.move(tmp, file(key), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            synchronized (this) {
                r.dirty = true;   // tried again on the next save
                namesDirty = true;
            }
        } finally {
            synchronized (this) {
                writing = null;
            }
        }
    }

    /** Writes what is new, and drops the files not used for longest when it has become too much. */
    public void save() {
        if (dir == null) return;
        Map<Long, Region> dirty = new LinkedHashMap<>();
        synchronized (this) {
            for (var e : regions.entrySet()) if (e.getValue().dirty) dirty.put(e.getKey(), e.getValue());
        }
        for (var e : dirty.entrySet()) write(e.getKey(), e.getValue());
        synchronized (files) {
            shrink();
        }
    }

    private void shrink() {
        try {
            List<Path> files = files();
            long total = 0;
            for (Path f : files) total += Files.size(f);
            if (total <= maxBytes) return;
            files.sort(Comparator.comparingLong(f -> f.toFile().lastModified()));
            for (Path f : files) {
                if (total <= maxBytes) break;
                total -= Files.size(f);
                Files.delete(f);
            }
        } catch (IOException ignored) {
        }
    }

    private List<Path> files() throws IOException {
        if (dir == null || !Files.isDirectory(dir)) return new ArrayList<>();
        try (var l = Files.list(dir)) {
            return new ArrayList<>(l.filter(f -> f.getFileName().toString().endsWith(".seen")).toList());
        }
    }

    /** Bytes on disk. */
    public long size() {
        long n = 0;
        try {
            for (Path f : files()) n += Files.size(f);
        } catch (IOException ignored) {
        }
        return n;
    }

    public void clear() {
        synchronized (files) {
            synchronized (this) {
                regions.clear();
                names.clear();
                numbers.clear();
                namesDirty = false;
            }
            deleteFiles();
        }
    }

    private void deleteFiles() {
        try {
            for (Path f : files()) Files.delete(f);
            if (dir != null) Files.deleteIfExists(dir.resolve("blocks.txt"));
        } catch (IOException ignored) {
        }
    }
}

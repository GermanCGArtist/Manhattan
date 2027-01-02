package dev.manhattan;

import dev.harlem.Harlem;
import dev.harlem.draw.RoadDraft;
import dev.harlem.draw.SeenBlocks;
import dev.harlem.draw.Surface;
import dev.harlem.model.RoadDb.P;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The road drawing of the world the player is in, and the blocks seen while drawing. Both are kept in files and survive
 * a closed window, a lost connection and a crash; the draft is written about a second after a change.
 */
final class RoadDrafts {
    private RoadDrafts() {}

    /** The blocks seen may take this much on disk, per world and dimension. */
    private static final long MAX_SEEN = 256L << 20;
    /** Chunks this far around the player are looked at while drawing. */
    private static final int RADIUS = 8;
    /** Time per tick for looking at chunks. */
    private static final long BUDGET_NS = 2_000_000;
    /** A chunk is looked at again after this many ticks. */
    private static final int AGAIN = 20 * 120;
    private static final int SAVE_DRAFT = 20, SAVE_SEEN = 20 * 15;

    private static final ExecutorService DISK = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Manhattan road drawing");
        t.setDaemon(true);
        return t;
    });

    private static String world = "";
    private static RoadDraft draft = new RoadDraft(Harlem::db);
    private static long savedVersion;
    private static long lastVersion;
    private static int still;

    private static String seenOf = "";
    private static SeenBlocks seen = new SeenBlocks(null, MAX_SEEN);
    private static final Map<Long, Integer> looked = new HashMap<>();
    private static int ticks;

    static RoadDraft draft() {
        return draft;
    }

    static SeenBlocks seen() {
        return seen;
    }

    private static Path dir(String w) {
        return QueueMod.projectConfigDir().resolve("roads").resolve(w);
    }

    private static Path file(String w) {
        return dir(w).resolve("draft.json");
    }

    static String dimension() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null ? dev.harlem.model.RoadDb.OVERWORLD : mc.level.dimension().identifier().toString();
    }

    /** Every client tick; {@code drawing}: the pen is on or a road is being recorded. */
    static void tick(Minecraft mc, boolean drawing) {
        ticks++;
        if (mc.level == null || mc.player == null) {
            if (still >= 0) flush();
            still = -1;
            return;
        }
        if (still < 0) still = 0;
        String w = Capture.world();
        if (!w.equals(world)) open(w);
        String d = w + "/" + dimension();
        if (!d.equals(seenOf)) {
            saveSeen();
            seenOf = d;
            looked.clear();
            seen = new SeenBlocks(dir(w).resolve("seen").resolve(dimension().replaceAll("[^A-Za-z0-9._-]+", "_")), MAX_SEEN);
        }
        if (draft.version() != lastVersion) {
            lastVersion = draft.version();
            still = 0;
        } else if (savedVersion != lastVersion && ++still >= SAVE_DRAFT) {
            save();
        }
        if (drawing) look(mc);
        if (ticks % SAVE_SEEN == 0) saveSeen();
    }

    private static void open(String w) {
        save();
        world = w;
        draft = new RoadDraft(Harlem::db);
        Path f = file(w);
        try {
            if (Files.exists(f)) draft.load(Files.readString(f, StandardCharsets.UTF_8));
        } catch (Exception e) {
            Path broken = f.resolveSibling("draft-broken-" + System.currentTimeMillis() + ".json");
            try {
                Files.move(f, broken);
                Util.msg("The road drawing could not be read. It was put aside as " + broken.getFileName() + ".");
            } catch (Exception ignored) {
                Util.msg("The road drawing could not be read: " + e.getMessage());
            }
        }
        lastVersion = savedVersion = draft.version();
        still = 0;
        if (!draft.isEmpty()) {
            Util.msg("There is an unpublished road drawing here (" + draft.changedRoads().size() + " roads). /roads opens it.");
        }
    }

    /** Writes the draft when it changed. */
    private static void save() {
        if (world.isEmpty() || savedVersion == draft.version()) return;
        savedVersion = draft.version();
        String json = draft.toJson();
        Path f = file(world);
        DISK.execute(() -> {
            try {
                Files.createDirectories(f.getParent());
                Path tmp = f.resolveSibling("draft.json.tmp");
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Util.msg("The road drawing could not be saved: " + e.getMessage());
                savedVersion = -1;   // again with the next change or second
            }
        });
    }

    private static void saveSeen() {
        SeenBlocks s = seen;
        DISK.execute(s::save);
    }

    /** Everything to disk now (left the world, or the game closes). */
    static void flush() {
        save();
        saveSeen();
    }

    /** The game closes: waits until it is written. */
    static void close() {
        flush();
        DISK.shutdown();
        try {
            DISK.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void forgetSeen() {
        SeenBlocks s = seen;
        looked.clear();
        DISK.execute(s::clear);
    }

    // ------------------------------------------------------------------ looking at chunks

    /** Looks at the nearest chunks not seen lately, for as long as the budget lasts. */
    private static void look(Minecraft mc) {
        int cx = mc.player.blockPosition().getX() >> 4, cz = mc.player.blockPosition().getZ() >> 4;
        long end = System.nanoTime() + BUDGET_NS;
        for (int r = 0; r <= RADIUS; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    Integer at = looked.get(key(cx + dx, cz + dz));
                    if (at != null && ticks - at < AGAIN) continue;
                    if (!lookAt(mc.level, cx + dx, cz + dz)) continue;
                    if (System.nanoTime() > end) return;
                }
            }
        }
        if (looked.size() > 20_000) looked.values().removeIf(t -> ticks - t >= AGAIN);
    }

    private static long key(int cx, int cz) {
        return (long) cx << 32 ^ cz & 0xffffffffL;
    }

    /** Looks at the chunks around a block now, whatever was seen before: the player is about to draw there. */
    static void lookAround(ClientLevel level, int x, int z, int blocks) {
        for (int cx = x - blocks >> 4; cx <= x + blocks >> 4; cx++) for (int cz = z - blocks >> 4; cz <= z + blocks >> 4; cz++) lookAt(level, cx, cz);
    }

    private static boolean lookAt(ClientLevel level, int cx, int cz) {
        LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) return false;
        looked.put(key(cx, cz), ticks);
        LevelChunkSection[] sections = chunk.getSections();
        int minY = level.getMinY();
        List<List<Surface.Spot>> cols = new ArrayList<>(256);
        for (int i = 0; i < 256; i++) cols.add(new ArrayList<>(4));
        // from the top down: the room above is known when the floor is reached
        int[] room = new int[256];
        Arrays.fill(room, 15);
        for (int s = sections.length - 1; s >= 0; s--) {
            LevelChunkSection sec = sections[s];
            if (sec == null || sec.hasOnlyAir()) {
                for (int i = 0; i < 256; i++) room[i] = Math.min(15, room[i] + 16);
                continue;
            }
            for (int yy = 15; yy >= 0; yy--) {
                int y = minY + s * 16 + yy;
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                    int i = x * 16 + z;
                    BlockState st = sec.getBlockState(x, yy, z);
                    Floor f = floor(st);
                    if (f == Floor.FREE) {
                        room[i] = Math.min(15, room[i] + 1);
                        continue;
                    }
                    // a low block (slab, carpet) is stood in, a full one is stood on
                    if (f == Floor.LOW && room[i] >= 1) cols.get(i).add(new Surface.Spot(y, number(st), Math.min(15, room[i] + 1)));
                    if (f == Floor.FULL && room[i] >= 2) cols.get(i).add(new Surface.Spot(y + 1, number(st), room[i]));
                    room[i] = 0;
                }
            }
        }
        Surface.Spot[][] out = new Surface.Spot[256][];
        for (int i = 0; i < 256; i++) {
            List<Surface.Spot> c = cols.get(i);
            java.util.Collections.reverse(c);
            out[i] = c.toArray(Surface.NONE);
        }
        seen.put(cx, cz, out);
        return true;
    }

    private static int number(BlockState st) {
        return seen.number(BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath());
    }

    private enum Floor { FREE, LOW, FULL, SHUT }

    private static final Map<BlockState, Floor> floors = new java.util.IdentityHashMap<>();

    /** What a block is for somebody walking: nothing in the way, a low or a full floor, or neither. */
    private static Floor floor(BlockState st) {
        if (st.isAir()) return Floor.FREE;
        return floors.computeIfAbsent(st, RoadDrafts::floorOf);
    }

    private static Floor floorOf(BlockState st) {
        var b = st.getBlock();
        if (b instanceof DoorBlock door) return door.type().canOpenByHand() ? Floor.FREE : Floor.SHUT;
        if (b instanceof FenceGateBlock) return Floor.FREE;
        if (!st.getFluidState().isEmpty()) return Floor.SHUT;
        if (st.is(BlockTags.FIRE) || st.is(BlockTags.CAMPFIRES) || b == Blocks.SWEET_BERRY_BUSH || b == Blocks.WITHER_ROSE
                || b == Blocks.COBWEB || b == Blocks.POWDER_SNOW || b == Blocks.CACTUS || b == Blocks.MAGMA_BLOCK) return Floor.SHUT;
        var shape = st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) return Floor.FREE;
        double top = shape.max(Direction.Axis.Y);
        boolean wide = shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X) >= 0.6 && shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z) >= 0.6;
        if (!wide || top > 1) return Floor.SHUT;   // panes, fences, walls
        return top <= 0.5 ? Floor.LOW : Floor.FULL;
    }

    /** Whether a hand opens the door at {@code p}; null when that place is not loaded. */
    static Boolean opensDoor(P p) {
        ClientLevel level = Minecraft.getInstance().level;
        BlockPos at = new BlockPos(p.x(), p.y(), p.z());
        if (level == null || !level.isLoaded(at)) return null;
        return dev.harlem.exec.HarlemTravel.opensByHand(level, at);
    }
}

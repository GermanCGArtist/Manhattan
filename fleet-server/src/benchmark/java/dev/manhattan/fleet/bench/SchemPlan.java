package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Test-only: the blocks a SCHEM_BUILD task has to end with, read from the schematics its project carries. Written
 * apart from the Engine's own reader ({@code rust/engine/src/schem.rs}), with Minecraft's turns and mirrors, so the
 * end check does not repeat a mistake of the builder.
 */
final class SchemPlan {
    /** World position ({@link BlockPos#asLong}) to the wanted block, air included. */
    final Map<Long, BlockState> cells = new HashMap<>();
    /** Blocks this Minecraft version does not have: left out, as the Engine leaves them out. */
    final Set<String> unknown = new LinkedHashSet<>();

    private record Region(String name, int[] pos, int[] size, BlockState[] palette, long[] bits) {
    }

    /** @throws IOException with the reason when the project does not carry what {@code placement} names */
    static SchemPlan of(JsonObject project, String placement) throws IOException {
        SchemPlan plan = new SchemPlan();
        for (JsonObject pl : select(project, placement)) {
            int[] origin = ints(pl.get("origin"));
            Mirror mirror = mirror(pl);
            Rotation rot = rotation(pl);
            JsonArray subs = pl.has("subs") && pl.get("subs").isJsonArray() ? pl.getAsJsonArray("subs") : new JsonArray();
            for (Region r : plan.read(bytes(project, pl))) {
                JsonObject sub = null;
                for (JsonElement s : subs) if (r.name.equals(text(s.getAsJsonObject(), "name"))) sub = s.getAsJsonObject();
                if (!subs.isEmpty() && (sub == null || !on(sub))) continue;
                plan.place(r, origin, mirror, rot, sub == null ? r.pos : ints(sub.get("pos")),
                        sub == null ? Mirror.NONE : mirror(sub), sub == null ? Rotation.NONE : rotation(sub));
            }
        }
        if (plan.cells.isEmpty()) throw new IOException("there is nothing to build in the schematic");
        return plan;
    }

    private void place(Region r, int[] origin, Mirror mirror, Rotation rot, int[] at, Mirror subMirror, Rotation subRot) {
        int ax = Math.abs(r.size[0]), ay = Math.abs(r.size[1]), az = Math.abs(r.size[2]);
        BlockState[] turned = new BlockState[r.palette.length];
        for (int i = 0; i < turned.length; i++) {
            if (r.palette[i] != null) turned[i] = r.palette[i].mirror(subMirror).rotate(subRot).mirror(mirror).rotate(rot);
        }
        int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(2, r.palette.length) - 1));
        long mask = (1L << bits) - 1;
        long i = 0;
        for (int y = 0; y < ay; y++) for (int z = 0; z < az; z++) for (int x = 0; x < ax; x++, i++) {
            int v = 0;
            if (r.bits.length > 0) {
                long start = i * bits;
                int a = (int) (start >> 6), off = (int) (start & 63);
                long w = r.bits[a] >>> off;
                if (off + bits > 64) w |= r.bits[a + 1] << (64 - off);
                v = (int) (w & mask);
            }
            if (v >= turned.length || turned[v] == null) continue;
            int[] p = turn(x + min(r.size[0]), z + min(r.size[2]), subMirror, subRot);
            p = turn(p[0] + at[0], p[1] + at[2], mirror, rot);
            long q = BlockPos.asLong(p[0] + origin[0], origin[1] + at[1] + min(r.size[1]) + y, p[1] + origin[2]);
            // later placements win where they overlap, but air never overwrites a block
            if (turned[v].isAir()) cells.putIfAbsent(q, turned[v]);
            else cells.put(q, turned[v]);
        }
    }

    /** A negative size grows the other way from the region's position. */
    private static int min(int size) {
        return size < 0 ? size + 1 : 0;
    }

    private static int[] turn(int x, int z, Mirror m, Rotation r) {
        if (m == Mirror.LEFT_RIGHT) z = -z;
        if (m == Mirror.FRONT_BACK) x = -x;
        return switch (r) {
            case CLOCKWISE_90 -> new int[]{-z, x};
            case CLOCKWISE_180 -> new int[]{-x, -z};
            case COUNTERCLOCKWISE_90 -> new int[]{z, -x};
            default -> new int[]{x, z};
        };
    }

    // ------------------------------------------------------------------------------------ the project's side

    /** The placements a task names: none or "all" for every enabled one, else names, {@code Prefix*} or numbers. */
    private static List<JsonObject> select(JsonObject project, String placement) throws IOException {
        List<JsonObject> all = new ArrayList<>(), out = new ArrayList<>();
        if (project.has("embeddedSchematics") && project.get("embeddedSchematics").isJsonArray()) {
            for (JsonElement e : project.getAsJsonArray("embeddedSchematics")) all.add(e.getAsJsonObject());
        }
        if (placement == null || placement.isBlank() || placement.trim().equalsIgnoreCase("all")) {
            for (JsonObject o : all) if (on(o)) out.add(o);
            if (out.isEmpty()) throw new IOException("the job carries no enabled schematic");
            return out;
        }
        Set<JsonObject> picked = new LinkedHashSet<>();
        for (String part : placement.split(",")) {
            String tok = part.trim();
            if (tok.isEmpty()) continue;
            if (tok.matches("\\d{1,9}")) {
                int n = Integer.parseInt(tok);
                if (n < 1 || n > all.size()) throw new IOException("there is no placement " + n + " (the job carries " + all.size() + ")");
                picked.add(all.get(n - 1));
                continue;
            }
            boolean prefix = tok.endsWith("*");
            String want = tok.replaceAll("\\*+$", "").toLowerCase(Locale.ROOT);
            List<JsonObject> found = hits(all, o -> {
                String n = text(o, "name").toLowerCase(Locale.ROOT);
                return prefix ? n.startsWith(want) : n.equals(want);
            });
            if (found.isEmpty() && !prefix) {
                found = hits(all, o -> plain(text(o, "name")).equals(plain(tok)) || plain(text(o, "fileName")).equals(plain(tok)));
            }
            if (found.isEmpty()) throw new IOException("the job carries no schematic '" + tok + "'");
            picked.addAll(found);
        }
        out.addAll(picked);
        return out;
    }

    /** The enabled ones that match, or all that match when none of them is enabled. */
    private static List<JsonObject> hits(List<JsonObject> all, Predicate<JsonObject> test) {
        List<JsonObject> any = all.stream().filter(test).toList(), on = any.stream().filter(SchemPlan::on).toList();
        return on.isEmpty() ? any : on;
    }

    private static String plain(String s) {
        return s.replaceAll("(\\.litematic)+$", "").replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(Locale.ROOT);
    }

    private static byte[] bytes(JsonObject project, JsonObject pl) throws IOException {
        String data = text(pl, "dataBase64");
        if (data.isBlank() && project.has("embeddedSchematicFiles")) {
            data = text(project.getAsJsonObject("embeddedSchematicFiles"), text(pl, "fileHash"));
        }
        if (data.isBlank()) throw new IOException("the job does not carry the file of schematic '" + text(pl, "name") + "'");
        return Base64.getMimeDecoder().decode(data);
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static boolean on(JsonObject o) {
        return !o.has("enabled") || o.get("enabled").getAsBoolean();
    }

    private static int[] ints(JsonElement e) {
        if (e == null || !e.isJsonArray()) return new int[3];
        JsonArray a = e.getAsJsonArray();
        return new int[]{a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()};
    }

    private static Mirror mirror(JsonObject o) {
        return switch (text(o, "mirror").trim().toUpperCase(Locale.ROOT)) {
            case "LEFT_RIGHT" -> Mirror.LEFT_RIGHT;
            case "FRONT_BACK" -> Mirror.FRONT_BACK;
            default -> Mirror.NONE;
        };
    }

    private static Rotation rotation(JsonObject o) {
        return switch (text(o, "rotation").trim().toUpperCase(Locale.ROOT)) {
            case "CLOCKWISE_90" -> Rotation.CLOCKWISE_90;
            case "CLOCKWISE_180" -> Rotation.CLOCKWISE_180;
            case "COUNTERCLOCKWISE_90" -> Rotation.COUNTERCLOCKWISE_90;
            default -> Rotation.NONE;
        };
    }

    // --------------------------------------------------------------------------------------- .litematic

    private List<Region> read(byte[] file) throws IOException {
        CompoundTag regions = NbtIo.readCompressed(new ByteArrayInputStream(file), NbtAccounter.unlimitedHeap()).getCompoundOrEmpty("Regions");
        List<Region> out = new ArrayList<>();
        for (String name : regions.keySet().stream().sorted().toList()) {
            CompoundTag r = regions.getCompoundOrEmpty(name);
            ListTag pal = r.getListOrEmpty("BlockStatePalette");
            BlockState[] palette = new BlockState[pal.size()];
            for (int i = 0; i < palette.length; i++) palette[i] = state(pal.getCompoundOrEmpty(i));
            out.add(new Region(name, xyz(r.getCompoundOrEmpty("Position")), xyz(r.getCompoundOrEmpty("Size")), palette,
                    r.getLongArray("BlockStates").orElse(new long[0])));
        }
        return out;
    }

    private static int[] xyz(CompoundTag t) {
        return new int[]{t.getIntOr("x", 0), t.getIntOr("y", 0), t.getIntOr("z", 0)};
    }

    private BlockState state(CompoundTag t) {
        String name = t.getStringOr("Name", "minecraft:air");
        Identifier id = Identifier.tryParse(name);
        Block block = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null) {
            unknown.add(name);
            return null;
        }
        BlockState st = block.defaultBlockState();
        CompoundTag props = t.getCompoundOrEmpty("Properties");
        for (Property<?> p : st.getProperties()) st = with(st, p, props.getStringOr(p.getName(), ""));
        return st;
    }

    private static <T extends Comparable<T>> BlockState with(BlockState st, Property<T> p, String value) {
        return p.getValue(value).map(v -> st.setValue(p, v)).orElse(st);
    }

    // ------------------------------------------------------------------------------------ comparing blocks

    /** Set by the neighbours or by use, not by how the block was placed: never a difference. */
    private static boolean derived(String block, String prop) {
        if (Set.of("waterlogged", "distance", "persistent", "snowy", "lit", "triggered", "enabled", "occupied", "power", "powered").contains(prop)) return true;
        boolean connects = block.equals("redstone_wire") || block.endsWith("fence") || block.endsWith("_pane") || block.endsWith("_bars") || block.endsWith("_wall");
        boolean config = Set.of("repeater", "comparator", "note_block").contains(block) || block.contains("door") || block.endsWith("chest") || block.endsWith("fence_gate");
        return connects && Set.of("north", "east", "south", "west", "up").contains(prop)
                || block.endsWith("stairs") && prop.equals("shape")
                || block.endsWith("chest") && prop.equals("type")
                || block.endsWith("fence_gate") && prop.equals("in_wall")
                || config && Set.of("delay", "locked", "mode", "note", "instrument", "hinge", "open").contains(prop);
    }

    static boolean same(BlockState is, BlockState want) {
        if (is == want) return true;
        if (is.getBlock() != want.getBlock()) return false;
        String name = BuiltInRegistries.BLOCK.getKey(want.getBlock()).getPath();
        for (Property<?> p : want.getProperties()) {
            if (!derived(name, p.getName()) && !is.getValue(p).equals(want.getValue(p))) return false;
        }
        return true;
    }
}

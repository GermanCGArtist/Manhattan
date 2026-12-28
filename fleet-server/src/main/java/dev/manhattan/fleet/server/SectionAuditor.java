package dev.manhattan.fleet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.server.FleetModels.FleetJob;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Counts what is left in one chunk of a CLEAR_AREA job: every block but air and bedrock (fluids and plants
 * too) in the chunk's boxes, as the Engine resolves them from the chunk key (rust/core project.rs
 * resolve_section_work). Other kinds count nothing. FleetManager does not ask about a chunk that a later task has
 * flooded or built in.
 */
final class SectionAuditor implements FleetManager.SectionAudit {
    private final MinecraftServer server;
    private String parsedFor;
    private JsonObject project;

    SectionAuditor(MinecraftServer server) {
        this.server = server;
    }

    @Override
    public int left(FleetJob job, String chunkKey) {
        if (job.projectJson == null || chunkKey == null) return 0;
        FleetModels.ChunkEntry ce = job.chunks.get(chunkKey);
        // (the finishing part of a slab holds all of its cells: they are counted once, with it)
        dev.manhattan.jobs.Tunnels.Part tunnel = ce == null ? null : ce.tunnel;
        if (tunnel != null && tunnel.finish != (ce.state == FleetModels.ChunkState.DONE)) return 0;
        if (!job.projectJson.equals(parsedFor)) {
            project = JsonParser.parseString(job.projectJson).getAsJsonObject();
            parsedFor = job.projectJson;
        }
        int slash = chunkKey.indexOf('/');
        if (slash < 0) return 0;
        String taskId = chunkKey.substring(0, slash);
        String[] parts = chunkKey.substring(slash + 1).split(",");
        if (parts.length < 2) return 0;
        int ax = Integer.parseInt(parts[0].trim());
        int az = Integer.parseInt(parts[1].trim());
        JsonObject task = null;
        for (JsonElement te : project.getAsJsonArray("tasks")) {
            JsonObject t = te.getAsJsonObject();
            if (t.has("id") && taskId.equals(t.get("id").getAsString())) task = t;
        }
        if (task == null || !task.has("kind")) return 0;
        boolean strip = tunnel != null && tunnel.strip;
        if (!strip && !"CLEAR_AREA".equalsIgnoreCase(task.get("kind").getAsString())) return 0;
        if (!task.has("areaName")) return 0;
        JsonArray raw = project.getAsJsonObject("places").getAsJsonObject("areas").getAsJsonArray(task.get("areaName").getAsString());
        if (raw == null) return 0;
        int chunkSize = project.has("chunkSize") ? project.get("chunkSize").getAsInt() : 16;
        int chunkSizeY = project.has("chunkSizeY") ? project.get("chunkSizeY").getAsInt() : 0;
        int size = taskId.startsWith("phase_") || chunkSize <= 0 ? 16 : chunkSize;
        int y0 = Integer.MIN_VALUE, y1 = Integer.MAX_VALUE;
        if (parts.length >= 3 && chunkSizeY > 0) {
            y0 = Integer.parseInt(parts[2].trim());
            y1 = y0 + chunkSizeY - 1;
        }
        int expand = task.has("expand") ? task.get("expand").getAsInt() : 0;
        Set<String> preserve = new HashSet<>();
        if (task.has("preserve") && task.get("preserve").isJsonArray()) {
            for (JsonElement p : task.getAsJsonArray("preserve")) {
                String id = p.getAsString().toLowerCase(Locale.ROOT);
                preserve.add(id.contains(":") ? id : "minecraft:" + id);
            }
        }
        ServerLevel level = null;
        for (ServerLevel l : server.getAllLevels()) {
            if (l.dimension().identifier().toString().equals(job.dimension)) level = l;
        }
        if (level == null) return 0;
        if (tunnel != null) {
            int left = 0;
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            for (int[] b : tunnel.boxes) for (int x = b[0]; x <= b[3]; x++) for (int z = b[2]; z <= b[5]; z++) for (int y = b[1]; y <= b[4]; y++) {
                BlockState st = level.getBlockState(p.set(x, y, z));
                if (TunnelWorld.isNothing(st) || st.is(Blocks.BEDROCK) || preserve.contains(BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString())) continue;
                left++;
            }
            // sand and gravel still on the way down from the roof (it landed just after the job was closed)
            for (int[] b : tunnel.boxes) {
                left += level.getEntitiesOfClass(net.minecraft.world.entity.item.FallingBlockEntity.class,
                        new net.minecraft.world.phys.AABB(b[0], b[1], b[2], b[3] + 1, b[4] + 24, b[5] + 1)).size();
            }
            // a torch gone since (water, a creeper) is set again; the floor may be gone with it, that is closed first
            if (ce.reason == null || !ce.reason.startsWith(TunnelJobs.NO_TORCHES)) {
                for (int[] t : tunnel.torches) if (level.getBlockState(p.set(t[0], t[1], t[2])).isAir()) left++;
            }
            return left;
        }
        Set<Long> seen = new HashSet<>();
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        int n = 0;
        for (JsonElement be : raw) {
            JsonArray a = be.getAsJsonArray();
            int bx0 = Math.min(a.get(0).getAsInt(), a.get(3).getAsInt()) - expand;
            int by0 = Math.min(a.get(1).getAsInt(), a.get(4).getAsInt());
            int bz0 = Math.min(a.get(2).getAsInt(), a.get(5).getAsInt()) - expand;
            int bx1 = Math.max(a.get(0).getAsInt(), a.get(3).getAsInt()) + expand;
            int by1 = Math.max(a.get(1).getAsInt(), a.get(4).getAsInt());
            int bz1 = Math.max(a.get(2).getAsInt(), a.get(5).getAsInt()) + expand;
            int x0 = Math.max(bx0, ax), x1 = Math.min(bx1, ax + size - 1);
            int z0 = Math.max(bz0, az), z1 = Math.min(bz1, az + size - 1);
            int ya = Math.max(by0, y0), yb = Math.min(by1, y1);
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) for (int y = ya; y <= yb; y++) {
                q.set(x, y, z);
                if (!seen.add(q.asLong())) continue;
                BlockState st = level.getBlockState(q);
                if (st.isAir() || st.is(Blocks.BEDROCK)) continue;
                if (!preserve.isEmpty() && preserve.contains(BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString())) continue;
                n++;
            }
        }
        return n;
    }
}

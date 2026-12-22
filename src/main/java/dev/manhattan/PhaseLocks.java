package dev.manhattan;

import com.google.gson.Gson;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.jobs.Protection;
import dev.manhattan.jobs.Work;
import dev.manhattan.project.GameProjectRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import java.nio.file.*;
import java.util.*;

/** Main-thread cache. Unreadable protection data must block automated edits. */
public final class PhaseLocks {
    private static final Gson JSON = new Gson();
    private static volatile Protection local = Protection.empty(), remote = Protection.empty();
    private static Object level;
    private static Path file;
    private static String dimension = "";
    private static boolean pending;
    private static String error;
    private PhaseLocks() {}

    public static void tick(Minecraft mc) {
        if (level == mc.level) return;
        level = mc.level;
        local = null;
        if (level == null) return;
        dimension = mc.level.dimension().identifier().toString();
        String key = UUID.nameUUIDFromBytes(GameProjectRuntime.world().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        file = mc.gameDirectory.toPath().resolve("manhattan-locks").resolve(key+".json");
        try {
            local = Files.notExists(file) ? Protection.empty() :
                    Objects.requireNonNull(JSON.fromJson(Files.readString(file),Protection.class));
            error = null;
        } catch (Exception ex) { error = "Cannot read locks. Work blocked: "+ex.getMessage(); }
    }
    public static boolean overlaps(List<int[]> boxes) {
        if (local == null || remote == null) return true;
        for (var snapshot : List.of(local,remote)) for (var zone : snapshot.zones()) {
            if (!zone.dimension().equals(dimension)) continue;
            for (var protectedBox : zone.footprint()) for (int[] raw : boxes)
                if (protectedBox.overlapsXZ(Work.Box.of(raw))) return true;
        }
        return false;
    }

    public static boolean locked(BlockPos pos) {
        var mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) return false;
        if (mc.level != level || local == null || remote == null) return true;
        var fleet = FleetClient.instance();
        var grant = fleet.activeGrant();
        if (dev.manhattan.fleet.FleetWorker.instance().state() == dev.manhattan.fleet.FleetWorker.State.WORKING
                && (!fleet.isWorkerActive() || grant == null || grant.idle || grant.leaseEpoch <= 0
                || grant.leaseExpiresAtMs <= System.currentTimeMillis())) return true;
        return local.locked(dimension,pos.getX(),pos.getZ()) || remote.locked(dimension,pos.getX(),pos.getZ());
    }
    private static void stopAffected() {
        var runtime = GameProjectRuntime.instance();
        var project = runtime.runningProject();
        if (project == null || !runtime.running()) return;
        String id = runtime.telemetry().taskId();
        for (var task : project.tasks) if (task.id.equals(id) && task.areaName != null) {
            var boxes = project.places.areas.get(task.areaName);
            if (boxes != null && overlaps(boxes)) runtime.stopQueue("Section protected: "+task.displayLabel());
            break;
        }
    }

    public static void reset() { remote = Protection.empty(); pending = false; }
    public static void receive(Protection next, boolean waiting) {
        remote = Objects.requireNonNull(next);
        pending = waiting;
        if (!next.zones().isEmpty()) stopAffected();
        var mc = Minecraft.getInstance();
        if (mc != null && mc.gameMode != null && mc.gameMode.isDestroying() && !next.zones().isEmpty())
            mc.gameMode.stopDestroyBlock();
    }
    static List<Protection.Zone> visible() {
        var out=new ArrayList<Protection.Zone>();
        if (local!=null && remote!=null) for (var snapshot : List.of(local,remote))
            for (var zone : snapshot.zones()) if (zone.dimension().equals(dimension)) out.add(zone);
        return out;
    }

    static void button(String id,List<int[]> boxes) {
        var fleet=FleetClient.instance();
        boolean online=fleet.isConnected();
        if (local==null || remote==null || pending || (online && !fleet.isEditorAllowed())) return;
        for (var zone:(online?remote:local).zones()) {
            if (zone.id().equals(id) && zone.dimension().equals(dimension)) {
                if (Ui.button("Unprotect##map",Ui.NORMAL)) change(zone,false,online);
                return;
            }
        }
        if (overlaps(boxes)) { imgui.ImGui.textWrapped("Protected by another section's protection (see Protected sections)."); return; }
        if (Ui.button("Protect##map",Ui.NORMAL))
            change(new Protection.Zone(id,dimension,boxes.stream().map(Work.Box::of).toList()),true,online);
    }

    static void controls(dev.manhattan.project.Project project) {
        if (error != null) imgui.ImGui.textWrapped(error);
        if (local == null || remote == null || file == null) return;
        FleetClient fleet = FleetClient.instance();
        boolean online = fleet.isConnected();
        if (pending) imgui.ImGui.textWrapped("Waiting for the bots to confirm the protection.");
        if (online && !fleet.isEditorAllowed()) imgui.ImGui.textWrapped("You need fleet editor rights to protect sections.");
        if (!imgui.ImGui.collapsingHeader("Protected sections")) return;
        var current = online ? remote : local;
        for (var zone : current.zones()) {
            if (!zone.dimension().equals(dimension)) continue;
            if (Ui.button("Unprotect##"+zone.id(),Ui.NORMAL)) change(zone,false,online);
            imgui.ImGui.sameLine();
            var first = zone.footprint().getFirst();
            imgui.ImGui.text("Protected at "+first.x()+", "+first.z()+" ("+zone.footprint().size()+" boxes)");
        }
        for (var task : project.tasks) {
            if (task == null || task.id == null || !task.id.startsWith("phase_")) continue;
            var boxes = project.places.areas.get(task.areaName);
            if (boxes == null || boxes.isEmpty()) continue;
            if (current.zones().stream().anyMatch(z -> z.id().equals(task.id) && z.dimension().equals(dimension))) continue;
            if (Ui.button("Protect##"+task.id,Ui.NORMAL)) change(new Protection.Zone(task.id,dimension,
                    boxes.stream().map(Work.Box::of).toList()),true,online);
            imgui.ImGui.sameLine();
            imgui.ImGui.text(task.label);
        }
    }
    private static void change(Protection.Zone zone, boolean lock, boolean online) {
        try {
            if (online) {
                if (!pending && FleetClient.instance().isEditorAllowed())
                    FleetClient.instance().editLock(remote.revision(),zone,lock);
            } else {
                var next = local.update(local.revision(),zone,lock);
                Protection.write(file,JSON.toJson(next));
                local = next;
                if (lock) stopAffected();
                if (lock && Minecraft.getInstance().gameMode != null)
                    Minecraft.getInstance().gameMode.stopDestroyBlock();
            }
            error = null;
        } catch (Exception ex) { error = ex.getMessage(); }
    }
}

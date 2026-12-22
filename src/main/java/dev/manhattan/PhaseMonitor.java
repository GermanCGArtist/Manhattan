package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.jobs.Work;
import dev.manhattan.project.*;
import imgui.ImGui;
import net.minecraft.client.Minecraft;
import java.util.*;

final class PhaseMonitor {
    private static String operation="", selected="", export="";
    private static final PhaseMap map=new PhaseMap();
    private static PhaseMap.Hit hit;
    private static final imgui.type.ImString rename=new imgui.type.ImString(128);
    private static String folder;
    private static String state(GameProjectRuntime rt, Project p, ProjectTask t) {
        if (!rt.phaseAvailable(p,t)) return "Locked";
        var s = rt.taskState(t.id);
        if (s==TaskQueue.TaskLedger.State.PENDING && t.requiresDone.stream()
                .anyMatch(id->rt.taskState(id)!=TaskQueue.TaskLedger.State.DONE)) return "Waiting";
        return switch (s) {
            case DONE -> "Done";
            case FAILED -> "Failed";
            case RUNNING -> "Running";
            case DEFERRED -> "Deferred";
            default -> "Pending";
        };
    }
    /** Whether the job has steps that are split into sections. */
    static boolean hasSections(Project p) {
        return p.tasks.stream().anyMatch(t->t!=null && t.operationId!=null && p.places.areas.containsKey(t.areaName));
    }
    static void draw(Project p, GameProjectRuntime rt, float mapHeight) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Map<String,List<ProjectTask>> groups = new LinkedHashMap<>();
        for (var t : p.tasks) if (t!=null && t.operationId!=null && p.places.areas.containsKey(t.areaName))
            groups.computeIfAbsent(t.operationId,id->new ArrayList<>()).add(t);
        if (groups.isEmpty()) {
            ImGui.textWrapped("This job has no sections. Dig, mine, fill and clear steps are split into sections when you add them with New job.");
            return;
        }
        String here=p.world+"/"+mc.level.dimension().identifier()+"/"+p.id;
        if (!here.equals(folder) || !groups.containsKey(operation)) {
            folder=here; operation=groups.keySet().iterator().next(); selected=""; export="";
        }
        if (ImGui.beginCombo("##operation",groups.get(operation).getFirst().label)) {
            for (var e : groups.entrySet()) if (ImGui.selectable(e.getValue().getFirst().label+"##"+e.getKey())) {
                operation=e.getKey(); selected="";
            }
            ImGui.endCombo();
        }
        var tasks=groups.get(operation);
        int index=0;
        var cells=new ArrayList<PhaseMap.Cell>();
        for (var t:tasks) {
            if (selected.equals(t.id)) index=cells.size();
            cells.add(new PhaseMap.Cell(cells.size(),t.label,state(rt,p,t),p.places.areas.get(t.areaName)));
        }
        if (!tasks.get(index).id.equals(selected)) {
            map.reset(); hit=null; selected=tasks.get(index).id; rename.set(tasks.get(index).label);
        }
        float height=mapHeight;
        var pick=map.draw("monitor",cells,Set.of(index),p,height);
        if (pick!=null) {
            hit=pick;
            index=pick.id();
            selected=tasks.get(index).id;
            rename.set(tasks.get(index).label);
        }
        ProjectTask focus=tasks.get(index);
        var fleet=FleetClient.instance().snapshot();
        if (hit!=null) {
            int x=hit.x()>>4,z=hit.z()>>4;
            ImGui.text("Chunk "+x+", "+z+"   /   X "+hit.x()+"   Z "+hit.z());
            for (var area:MapLayers.regions()) if (hit.x()>=area.x1() && hit.x()<=area.x2()
                    && hit.z()>=area.z1() && hit.z()<=area.z2())
                ImGui.textWrapped(area.label()+" / "+area.state()+" / "+area.detail());
        }
        PhaseLocks.button(focus.id,p.places.areas.get(focus.areaName));
        if (!rt.running()) {
            ImGui.setNextItemWidth(180*Ui.s());
            ImGui.inputText("##phaseName",rename);
            ImGui.sameLine();
            if (Ui.button("Rename",Ui.NORMAL) && !rename.get().isBlank()) {
                focus.label=rename.get().trim(); rt.saveActive();
            }
            ImGui.sameLine();
            if (Ui.button("Copy as new job",Ui.NORMAL)) { PhaseEditor.duplicate(p,tasks); }
        }
        ImGui.textWrapped(focus.label+" / "+state(rt,p,focus));
        ImGui.textWrapped(Areas.describe(p.places.areas.get(focus.areaName)));
        var record=rt.loadLedgerCached(p.id).get(focus.id);
        if (record!=null) {
            ImGui.text("Attempts "+record.tries()+"   Remaining "+record.left());
            if (record.reason()!=null) ImGui.textWrapped(record.reason());
        }
        for (String id : focus.requiresDone) if (rt.taskState(id)!=TaskQueue.TaskLedger.State.DONE)
            for (var t : p.tasks) if (id.equals(t.id)) ImGui.textWrapped("Waiting for "+t.label+" / "+state(rt,p,t));
        if (fleet!=null) for (var bot : fleet.bots)
            if (bot.activeChunkKey!=null && bot.activeChunkKey.startsWith(focus.id+"/"))
                ImGui.textWrapped(bot.name+" / "+bot.activeChunkKey+" / "+bot.phase+" "+bot.alertSummary);
        if (record!=null && (record.state()==TaskQueue.TaskLedger.State.FAILED
                || record.state()==TaskQueue.TaskLedger.State.DEFERRED) && Ui.button("Retry section",Ui.NORMAL)) rt.retryTask(focus.id);
        if (Ui.button("Copy report",Ui.NORMAL)) {
            var path=IncidentBundle.captureAndWrite("phase",focus.id+" / "+focus.label+" / "+record);
            export=path==null?"Could not write the report":path.toString();
        }
        if (WorkBoundary.lastDenial()!=null) ImGui.textWrapped("Last blocked action: "+WorkBoundary.lastDenial());
        ImGui.textWrapped(export);
    }
}

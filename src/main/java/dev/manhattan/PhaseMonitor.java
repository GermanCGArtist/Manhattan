package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.jobs.Work;
import dev.manhattan.project.*;
import imgui.ImGui;
import net.minecraft.client.Minecraft;
import java.util.*;

final class PhaseMonitor {
    private static String operation="", selected="", export="";
    private static double cx,cz;
    private static float zoom=1;
    private static Project owner;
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
    private static int color(String s) {
        return switch (s) {
            case "Done" -> 0x9939b968;
            case "Failed" -> 0xaa4346f4;
            case "Running" -> 0xaaee9346;
            case "Locked" -> 0xaaed67ae;
            case "Pending" -> 0x99797572;
            default -> 0xaa36c4fc;
        };
    }
    static void draw(Project p, GameProjectRuntime rt) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Map<String,List<ProjectTask>> groups = new LinkedHashMap<>();
        for (var t : p.tasks) if (t!=null && t.operationId!=null && p.places.areas.containsKey(t.areaName))
            groups.computeIfAbsent(t.operationId,id->new ArrayList<>()).add(t);
        if (groups.isEmpty()) {
            ImGui.textWrapped("Add spatial work in Create job to monitor its phases here.");
            return;
        }
        if (owner!=p || !groups.containsKey(operation)) {
            owner=p; operation=groups.keySet().iterator().next(); selected=""; export="";
        }
        if (ImGui.beginCombo("Operation",groups.get(operation).getFirst().label)) {
            for (var e : groups.entrySet()) if (ImGui.selectable(e.getValue().getFirst().label+"##"+e.getKey())) {
                operation=e.getKey(); selected="";
            }
            ImGui.endCombo();
        }
        var tasks=groups.get(operation);
        float w=Math.max(10,ImGui.getContentRegionAvailX()), h=Math.clamp(ImGui.getContentRegionAvailY()-110f,110f,520f);
        if (selected.isEmpty() || ImGui.button("Fit map")) {
            IntSummaryStatistics xs=new IntSummaryStatistics(), zs=new IntSummaryStatistics();
            for (var t : tasks) for (var box : p.places.areas.get(t.areaName)) {
                xs.accept(box[0]); xs.accept(box[3]); zs.accept(box[2]); zs.accept(box[5]);
            }
            cx=(xs.getMin()+xs.getMax()+1d)/2;
            cz=(zs.getMin()+zs.getMax()+1d)/2;
            zoom=Math.min(w/(xs.getMax()-xs.getMin()+4f),h/(zs.getMax()-zs.getMin()+4f));
            selected=tasks.getFirst().id;
        }
        float x=ImGui.getCursorScreenPosX(), z=ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##livePhases",w,h);
        boolean hover=ImGui.isItemHovered();
        if (hover) {
            float wheel=ImGui.getIO().getMouseWheel();
            if (wheel!=0) zoom=Math.clamp(zoom*(wheel>0?1.25f:.8f),.001f,32f);
            if (ImGui.isMouseDragging(0)) {
                cx-=ImGui.getIO().getMouseDeltaX()/zoom;
                cz-=ImGui.getIO().getMouseDeltaY()/zoom;
            }
        }
        float ox=x+w/2, oz=z+h/2;
        var dl=ImGui.getWindowDrawList();
        dl.pushClipRect(x,z,x+w,z+h,true);
        Terrain.draw(mc.level,dl,ox,oz,w,h,cx,cz,zoom,Integer.MAX_VALUE);
        ProjectTask focus=tasks.getFirst();
        int n=0;
        for (var t : tasks) {
            n++;
            String status=state(rt,p,t);
            boolean label=true;
            for (int[] raw : p.places.areas.get(t.areaName)) {
                var b=Work.Box.of(raw);
                float a=ox+(float)(b.x()-cx)*zoom, c=oz+(float)(b.z()-cz)*zoom;
                float r=ox+(float)(b.east()+1-cx)*zoom, e=oz+(float)(b.south()+1-cz)*zoom;
                if (r<x || a>x+w || e<z || c>z+h) continue;
                if (hover && ImGui.isMouseClicked(0) && ImGui.getMousePosX()>=a && ImGui.getMousePosX()<r
                        && ImGui.getMousePosY()>=c && ImGui.getMousePosY()<e) selected=t.id;
                dl.addRectFilled(a,c,r,e,color(status));
                dl.addRect(a,c,r,e,t.id.equals(selected)?0xffffffff:0x66525149);
                if (label && r-a>12 && e-c>12) {
                    dl.addText(a+1,c+1,0xffffffff,n+(status.equals("Failed")?"!":status.equals("Locked")?"L":""));
                    label=false;
                }
            }
            if (t.id.equals(selected)) focus=t;
        }
        var fleet=FleetClient.instance().snapshot();
        if (fleet!=null) for (var bot : fleet.bots) {
            if (!bot.online || !mc.level.dimension().identifier().toString().equals(bot.dimension)) continue;
            float a=ox+(float)(bot.x-cx)*zoom,b=oz+(float)(bot.z-cz)*zoom;
            dl.addCircleFilled(a,b,4,0xffffffff);
            dl.addText(a+5,b,0xffffffff,bot.name);
        }
        dl.popClipRect();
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
                || record.state()==TaskQueue.TaskLedger.State.DEFERRED) && ImGui.button("Retry phase")) rt.retryTask(focus.id);
        if (ImGui.button("Export incident")) {
            var path=IncidentBundle.captureAndWrite("phase",focus.id+" / "+focus.label+" / "+record);
            export=path==null?"Export failed":path.toString();
        }
        if (WorkBoundary.lastDenial()!=null) ImGui.textWrapped("Last denied action: "+WorkBoundary.lastDenial());
        ImGui.textWrapped(export);
    }
}

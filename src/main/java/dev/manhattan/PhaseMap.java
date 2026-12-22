package dev.manhattan;

import dev.harlem.Harlem;
import dev.manhattan.fleet.FleetClient;
import dev.manhattan.jobs.Work;
import dev.manhattan.project.Project;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.type.ImInt;
import net.minecraft.client.Minecraft;
import java.util.*;

/** Shared X/Z viewport for job authoring and inspection. */
final class PhaseMap {
    record Cell(int id,String name,String status,List<int[]> boxes) {}
    record Hit(int id,int x,int z) {}
    private double cx,cz;
    private float zoom,ox,oz;
    float centerX() { return ox; }
    float centerZ() { return oz; }
    private boolean fit=true, surface=true, roads=true, markers=true, grid=true, dragged, pressing;
    private final ImInt slice=new ImInt(64);
    void reset() { fit=true; }
    private double[] focus;
    /** Centres the map on a block the next time it is drawn. */
    void focus(double x,double z) { focus=new double[]{x,z}; }
    private float x(double value) { return ox+(float)(value-cx)*zoom; }
    private float z(double value) { return oz+(float)(value-cz)*zoom; }

    static int tint(String status) {
        return switch(status) {
            case "Done" -> 0x9939b968;
            case "Failed" -> 0xb24346f4;
            case "Running" -> 0xacee9346;
            case "Locked" -> 0xbcdb62b6;
            case "Waiting","Deferred" -> 0xaa36c4fc;
            case "Draft" -> 0x384adbc2;
            default -> 0x786e635c;
        };
    }

    Hit draw(String id,List<Cell> cells,Set<Integer> selection,Project project,float height) {
        var mc=Minecraft.getInstance();
        if (mc.level==null) return null;
        ImGui.pushID(id);
        if (Ui.chip("Fit",false)) fit=true;
        ImGui.sameLine();
        if (Ui.chip(surface?"From above":"One layer",!surface)) surface=!surface;
        ImGui.sameLine();
        if (ImGui.checkbox("Grid",grid)) grid=!grid;
        ImGui.sameLine();
        if (ImGui.checkbox("Roads",roads)) roads=!roads;
        ImGui.sameLine();
        if (ImGui.checkbox("Markers",markers)) markers=!markers;
        if (!surface) {
            ImGui.setNextItemWidth(120*Ui.s());
            ImGui.inputInt("Height",slice);
            slice.set(Math.clamp(slice.get(),mc.level.getMinY(),mc.level.getMaxY()-1));
        }
        float w=Math.max(10,ImGui.getContentRegionAvailX()),h=Math.max(110,height);
        float left=ImGui.getCursorScreenPosX(),top=ImGui.getCursorScreenPosY();
        ox=left+w/2; oz=top+h/2;
        if (focus!=null || (fit && cells.isEmpty())) {
            cx=focus!=null?focus[0]:mc.player==null?0:mc.player.getX();
            cz=focus!=null?focus[1]:mc.player==null?0:mc.player.getZ();
            if (focus!=null ? zoom<1 || zoom>12 : true) zoom=3;
            fit=false; focus=null;
        }
        if (fit) {
            IntSummaryStatistics xs=new IntSummaryStatistics(),zs=new IntSummaryStatistics();
            for (var cell:cells) for (var b:cell.boxes) {
                xs.accept(b[0]); xs.accept(b[3]); zs.accept(b[2]); zs.accept(b[5]);
            }
            cx=(xs.getMin()+xs.getMax()+1d)/2; cz=(zs.getMin()+zs.getMax()+1d)/2;
            zoom=Math.max(.00001f,Math.min(w/(xs.getMax()-xs.getMin()+4f),h/(zs.getMax()-zs.getMin()+4f)));
            fit=false;
        }
        ImGui.invisibleButton("##canvas",w,h);
        float mx=ImGui.getMousePosX(),mz=ImGui.getMousePosY();
        boolean hover=ImGui.isItemHovered();
        if (ImGui.isMouseClicked(0)) {
            pressing=hover; dragged=false;
        }
        boolean click=pressing && hover && !dragged && ImGui.isMouseReleased(0);
        if (ImGui.isMouseReleased(0)) pressing=false;
        if (ImGui.isItemActive() && ImGui.isMouseDragging(0)) {
            dragged=true;
            cx-=ImGui.getIO().getMouseDeltaX()/zoom;
            cz-=ImGui.getIO().getMouseDeltaY()/zoom;
        }
        if (hover) {
            float wheel=ImGui.getIO().getMouseWheel();
            if (wheel!=0) {
                float old=zoom;
                zoom=Math.clamp(old*(wheel>0?1.25f:.8f),.00001f,64f);
                cx+=(mx-ox)*(1/old-1/zoom); cz+=(mz-oz)*(1/old-1/zoom);
            }
        }
        int wx=(int)Math.floor(cx+(mx-ox)/zoom),wz=(int)Math.floor(cz+(mz-oz)/zoom);
        ImDrawList dl=ImGui.getWindowDrawList();
        dl.pushClipRect(left,top,left+w,top+h,true);
        dl.addRectFilled(left,top,left+w,top+h,UiTheme.u32(UiTheme.BG));
        Terrain.draw(mc.level,dl,ox,oz,w,h,cx,cz,zoom,surface?Integer.MAX_VALUE:slice.get());
        Hit hit=null;
        String tip="X "+wx+"  Z "+wz+"   Chunk "+(wx>>4)+", "+(wz>>4);
        for (Cell cell:cells) {
            boolean chosen=selection.contains(cell.id);
            float lx=Float.MAX_VALUE,lz=Float.MAX_VALUE,rx=-Float.MAX_VALUE,rz=-Float.MAX_VALUE;
            for (int[] b:cell.boxes) {
                float a=x(b[0]),c=z(b[2]),r=x(b[3]+1),t=z(b[5]+1);
                if (a>left+w || c>top+h || r<left || t<top) continue;
                lx=Math.min(lx,a); lz=Math.min(lz,c); rx=Math.max(rx,r); rz=Math.max(rz,t);
                dl.addRectFilled(a,c,r,t,tint(cell.status));
                if (grid || chosen) dl.addRect(a,c,r,t,chosen?0xff7aeaff:0x88777569);
                if (hover && wx>=b[0] && wx<=b[3] && wz>=b[2] && wz<=b[5]) {
                    tip=cell.name+" / "+cell.status+"\nX "+wx+"  Y "+b[1]+" to "+b[4]+"  Z "+wz
                            +"\nChunk "+(wx>>4)+", "+(wz>>4);
                    dl.addRect(a,c,r,t,0xffffffff);
                    if (click) hit=new Hit(cell.id,wx,wz);
                }
            }
            if (cell.boxes.size()==1 && rx>lx && rz>lz)
                dl.addRect(lx,lz,rx,rz,chosen?0xff7aeaff:0xbaffffff,0f,0,chosen?2f:1f);
            if (rx-lx>15 && rz-lz>13) {
                String text=rx-lx>ImGui.calcTextSizeX(cell.name)+10?cell.name:Integer.toString(cell.id+1);
                dl.addText(lx+4,lz+4,0xff181716,text);
                dl.addText(lx+3,lz+3,0xffffffff,text);
            }
        }
        if (roads && Harlem.db()!=null) for (var road:Harlem.db().roads) for (var way:road.carriageways)
            for (int i=1;i<way.vertices.size();i++) {
                var a=way.vertices.get(i-1); var b=way.vertices.get(i);
                dl.addLine(x(a.x()),z(a.z()),x(b.x()),z(b.z()),0xff79bfff,2f);
            }
        for (var lock:PhaseLocks.visible()) for (Work.Box b:lock.footprint()) {
            dl.addRectFilled(x(b.x()),z(b.z()),x(b.east()+1),z(b.south()+1),0x779b499c);
            dl.addRect(x(b.x()),z(b.z()),x(b.east()+1),z(b.south()+1),0xffec89e5);
        }
        if (markers) {
            if (project!=null) {
            point(dl,project.places.bed,"Bed");
            point(dl,project.places.dumpChest,"Dump");
            point(dl,project.places.toolChest,"Tools");
            for (int[] p:project.places.materialChests) point(dl,p,"Supply");
            }
            var fleet=FleetClient.instance().snapshot();
            if (fleet!=null && fleet.bots!=null) for (var bot:fleet.bots)
                if (bot.online && mc.level.dimension().identifier().toString().equals(bot.dimension))
                    point(dl,new int[]{bot.x,bot.y,bot.z},bot.name);
            if (mc.player!=null) dl.addCircleFilled(x(mc.player.getX()),z(mc.player.getZ()),4,0xffffffff);
        }
        dl.popClipRect();
        if (hover && !ImGui.isMouseDragging(0)) ImGui.setTooltip(tip);
        ImGui.popID();
        return hit;
    }
    private void point(ImDrawList dl,int[] p,String name) {
        if (p==null || p.length<3) return;
        float a=x(p[0]+.5),b=z(p[2]+.5);
        dl.addCircleFilled(a,b,3,0xff62e7ff);
        dl.addText(a+5,b,0xffffffff,name);
    }
}

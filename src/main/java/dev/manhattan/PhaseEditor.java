package dev.manhattan;

import dev.manhattan.jobs.Work;
import dev.manhattan.project.*;
import imgui.ImGui;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.Minecraft;
import java.util.*;
import static dev.manhattan.UiTheme.*;

/** Draft phases become native tasks with embedded, immutable-at-submit area snapshots. */
final class PhaseEditor {
    private static final ImInt width = new ImInt(4), depth = new ImInt(4), height = new ImInt(64);
    private static final ImString title = new ImString("Excavation",96);
    private static final ImString blocks = new ImString("minecraft:stone",256);
    private static final List<Work.Phase> phases = new ArrayList<>();
    private static final Set<Work.Phase> selected = new LinkedHashSet<>();
    private static Project owner;
    private static String world;
    private static String message = "";
    private static ProjectTask.Kind kind = ProjectTask.Kind.CLEAR_AREA;
    private static double cx,cz;
    private static float zoom;
    private static boolean surface = true;

    static void draw(Project project, GameProjectRuntime runtime) {
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        String here = GameProjectRuntime.world() + "/" + level.dimension().identifier();
        if (owner != project || !here.equals(world)) {
            owner = project;
            world = here;
            phases.clear();
            selected.clear();
            message = "";
        }
        ImGui.inputText("Job name", title);
        if (ImGui.beginCombo("Operation",kind.name())) {
            for (var option : List.of(ProjectTask.Kind.CLEAR_AREA, ProjectTask.Kind.MINE,
                    ProjectTask.Kind.CLEAR_TREES, ProjectTask.Kind.DRAIN, ProjectTask.Kind.FLOOD))
                if (ImGui.selectable(option.name(),option==kind)) kind = option;
            ImGui.endCombo();
        }
        if (kind == ProjectTask.Kind.MINE) ImGui.inputText("Blocks (CSV)",blocks);
        ImGui.inputInt("Phase width (chunks)",width);
        ImGui.inputInt("Phase depth (chunks)",depth);
        if (ImGui.button("Use selection")) load(Areas.read());
        ImGui.sameLine();
        if (ImGui.beginCombo("##importArea","Import area")) {
            for (String name : Areas.savedNames()) if (ImGui.selectable(name)) load(Areas.getBoxes(name));
            ImGui.endCombo();
        }
        if (!phases.isEmpty()) {
            if (ImGui.button(surface ? "Surface" : "Slice")) surface = !surface;
            if (!surface) ImGui.inputInt("Height",height);
            ImGui.sameLine();
            ImGui.text(phases.size()+" phases / "+selected.size()+" selected");
            map();
            ImGui.textWrapped("Click to select. Drag to pan. Scroll to zoom. Hatched terrain is unknown.");
            if (selected.size()>1 && ImGui.button("Merge")) {
                var combined = selected.stream().flatMap(p->p.chunks().stream()).toList();
                phases.removeAll(selected);
                phases.add(new Work.Phase(combined.getFirst().position(),combined));
                selected.clear();
            }
            if (!selected.isEmpty()) {
                if (ImGui.button("Split to chunks")) {
                    phases.removeAll(selected);
                    for (var p : selected) for (var c : p.chunks())
                        phases.add(new Work.Phase(c.position(),List.of(c)));
                    selected.clear();
                }
                ImGui.sameLine();
                if (ImGui.button("Exclude")) { phases.removeAll(selected); selected.clear(); }
            }
            if (runtime.running()) ImGui.textWrapped("Stop the queue before adding phases.");
            else if (!phases.isEmpty() && ImGui.button("Add phases to folder")) save(runtime);
        }
        if (!message.isBlank()) ImGui.textWrapped(message);
    }

    private static void load(List<int[]> boxes) {
        phases.clear();
        selected.clear();
        message = "";
        if (boxes == null || boxes.isEmpty()) { message = "Select an area first."; return; }
        try {
            var bounds = boxes.stream().map(Work.Box::of).toList();
            var plan = Work.plan(bounds,List.of(),width.get(),depth.get());
            if (plan.size()>4096) throw new IllegalArgumentException("Increase phase dimensions (4096 maximum phases).");
            var xs = bounds.stream().flatMapToInt(b->java.util.stream.IntStream.of(b.x(),b.east())).summaryStatistics();
            var zs = bounds.stream().flatMapToInt(b->java.util.stream.IntStream.of(b.z(),b.south())).summaryStatistics();
            cx = (xs.getMin()+xs.getMax()+1d)/2;
            cz = (zs.getMin()+zs.getMax()+1d)/2;
            zoom = Math.min(12f,Math.min(ImGui.getContentRegionAvailX()/(xs.getMax()-xs.getMin()+3),
                    220f/(zs.getMax()-zs.getMin()+3)));
            phases.addAll(plan);
        } catch (IllegalArgumentException ex) { message = ex.getMessage(); }
    }

    private static void map() {
        float w = Math.max(10,ImGui.getContentRegionAvailX()), h = 240;
        float x = ImGui.getCursorScreenPosX(), z = ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##phaseMap",w,h);
        boolean hover = ImGui.isItemHovered();
        if (hover) {
            float wheel = ImGui.getIO().getMouseWheel();
            if (wheel!=0) zoom = Math.clamp(zoom*(wheel>0?1.25f:.8f),.001f,32f);
            if (ImGui.isMouseDragging(0)) {
                cx -= ImGui.getIO().getMouseDeltaX()/zoom;
                cz -= ImGui.getIO().getMouseDeltaY()/zoom;
            }
        }
        var dl = ImGui.getWindowDrawList();
        dl.pushClipRect(x,z,x+w,z+h,true);
        dl.addRectFilled(x,z,x+w,z+h,u32(BG));
        float ox=x+w/2, oz=z+h/2;
        Terrain.draw(Minecraft.getInstance().level,dl,ox,oz,w,h,cx,cz,zoom,surface?Integer.MAX_VALUE:height.get());
        float mx = ImGui.getMousePosX(), mz = ImGui.getMousePosY();
        int n=0;
        for (var p : phases) {
            n++;
            boolean label = true, hit = false;
            for (var chunk : p.chunks()) for (var b : chunk.pieces()) {
                float a=ox+(float)(b.x()-cx)*zoom, c=oz+(float)(b.z()-cz)*zoom;
                float r=ox+(float)(b.east()+1-cx)*zoom, t=oz+(float)(b.south()+1-cz)*zoom;
                if (r<x || t<z || a>x+w || c>z+h) continue;
                dl.addRectFilled(a,c,r,t,selected.contains(p)?0x9940c8ff:0x335ed58c);
                dl.addRect(a,c,r,t,0x888cd8ff);
                if (label && r-a>15 && t-c>15) { dl.addText(a+2,c+1,0xffffffff,""+n); label=false; }
                if (hover && mx>=a && mx<r && mz>=c && mz<t) hit=true;
            }
            if (hit && ImGui.isMouseClicked(0) && !selected.remove(p)) selected.add(p);
        }
        dl.popClipRect();
    }

    private static void save(GameProjectRuntime runtime) {
        var mine = Arrays.stream(blocks.get().split(",")).map(String::trim).filter(s->!s.isBlank()).toList();
        if (title.get().isBlank() || (kind==ProjectTask.Kind.MINE && mine.isEmpty())) {
            message = "Enter a job name and mining targets."; return;
        }
        append(owner,kind,title.get(),phases,mine);
        runtime.saveActive();
        message = "Added "+phases.size()+" phases to "+owner.name+".";
        phases.clear();
        selected.clear();
    }

    static void append(Project owner, ProjectTask.Kind kind, String label, List<Work.Phase> phases, List<String> mine) {
        int n=0;
        String job = UUID.randomUUID().toString();
        for (var phase : phases) {
            String id = "phase_"+job+"_"+(++n);
            var task = new ProjectTask(id,label+" / "+n,kind);
            task.areaName = id;
            task.waitForPrevious = n==1 && !owner.tasks.isEmpty();
            task.errorPolicy = ProjectTask.ErrorPolicy.SKIP;
            if (kind==ProjectTask.Kind.MINE) task.mineBlocks.addAll(mine);
            owner.places.areas.put(id,phase.chunks().stream().flatMap(c->c.pieces().stream())
                    .map(Work.Box::bounds).toList());
            owner.tasks.add(task);
        }
    }
}

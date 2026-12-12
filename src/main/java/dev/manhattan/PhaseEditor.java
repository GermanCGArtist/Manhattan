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
    private static CampProfileStore camps;
    private static CampProfile base;
    private static List<int[]> captured;
    private static final ImString fill = new ImString("minecraft:dirt",128);
    private static final ImString coordinates = new ImString("",128);
    private static float mapWidth = 300;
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
            camps = CampProfileStore.load(GameProjectRuntime.projectsRoot(),GameProjectRuntime.world());
            base = null;
            captured = null;
            world = here;
            phases.clear();
            selected.clear();
            message = "";
        }
        mapWidth = Math.max(50,ImGui.getContentRegionAvailX());
        if (captured != null) { load(captured); captured = null; }
        ImGui.inputText("Job name", title);
        if (ImGui.beginCombo("Base",base==null?"Use folder settings":base.name)) {
            if (ImGui.selectable("Use folder settings")) base=null;
            for (var camp : camps.all()) if (ImGui.selectable(camp.name+"##"+camp.id)) base=camp;
            ImGui.endCombo();
        }
        if (base!=null) ImGui.textWrapped("Saving applies this base to the entire folder.");
        if (ImGui.beginCombo("Operation",kind.name())) {
            for (var option : List.of(ProjectTask.Kind.CLEAR_AREA, ProjectTask.Kind.MINE,
                    ProjectTask.Kind.CLEAR_TREES, ProjectTask.Kind.DRAIN, ProjectTask.Kind.FLOOD, ProjectTask.Kind.FILL_WATER))
                if (ImGui.selectable(option.name(),option==kind)) kind = option;
            ImGui.endCombo();
        }
        if (kind == ProjectTask.Kind.MINE) ImGui.inputText("Blocks (CSV)",blocks);
        if (kind == ProjectTask.Kind.FILL_WATER) ImGui.inputText("Fill material",fill);
        ImGui.inputInt("Phase width (chunks)",width);
        ImGui.inputInt("Phase depth (chunks)",depth);
        if (ImGui.button("Pick corners in world")) {
            PresetWorldBridge.startAimArea("Aim at corner 1 and press J", ImGuiManager::closeShell,
                    () -> ImGuiManager.openShell(Shell.lastMode()), area -> captured=area.boxes);
        }
        if (ImGui.collapsingHeader("Enter coordinates")) {
            ImGui.inputText("x y z x y z",coordinates);
            if (ImGui.button("Preview coordinates")) {
                try {
                    int[] box = Arrays.stream(coordinates.get().trim().split("[, ]+")).mapToInt(Integer::parseInt).toArray();
                    if (box.length!=6) throw new IllegalArgumentException("Expected six coordinates");
                    load(List.of(box));
                } catch (IllegalArgumentException ex) { message = ex.getMessage(); phases.clear(); }
            }
        }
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
            var level = Minecraft.getInstance().level;
            for (var b : bounds) if (b.y()<level.getMinY() || b.top()>=level.getMaxY()
                    || b.x() < -30000000 || b.east()>30000000 || b.z() < -30000000 || b.south()>30000000)
                throw new IllegalArgumentException("Selection outside this world");
            var plan = Work.plan(bounds,List.of(),width.get(),depth.get());
            if (plan.size()>4096) throw new IllegalArgumentException("Increase phase dimensions (4096 maximum phases).");
            var xs = bounds.stream().flatMapToInt(b->java.util.stream.IntStream.of(b.x(),b.east())).summaryStatistics();
            var zs = bounds.stream().flatMapToInt(b->java.util.stream.IntStream.of(b.z(),b.south())).summaryStatistics();
            cx = (xs.getMin()+xs.getMax()+1d)/2;
            cz = (zs.getMin()+zs.getMax()+1d)/2;
            zoom = Math.min(12f,Math.min(mapWidth/(xs.getMax()-xs.getMin()+3),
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
        if (kind==ProjectTask.Kind.FILL_WATER && QueueMod.projectResolveItem(fill.get())==null) {
            message="Choose a valid fill item."; return;
        }
        if (kind==ProjectTask.Kind.MINE && mine.stream().anyMatch(id->QueueMod.projectResolveItem(id)==null)) {
            message="Unknown mining target."; return;
        }
        if (base!=null) base.applyTo(owner,false);
        int start=owner.tasks.size();
        PhaseTasks.append(owner,kind,title.get(),phases,mine);
        if (kind==ProjectTask.Kind.FILL_WATER)
            for (int i=start;i<owner.tasks.size();i++) owner.tasks.get(i).block=fill.get();
        runtime.saveActive();
        message = "Added "+phases.size()+" phases to "+owner.name+".";
        phases.clear();
        selected.clear();
    }

}

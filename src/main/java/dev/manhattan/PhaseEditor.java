package dev.manhattan;

import com.google.gson.Gson;
import dev.manhattan.jobs.Work;
import dev.manhattan.jobs.Protection;
import dev.manhattan.project.*;
import imgui.ImGui;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import java.nio.file.*;
import java.util.*;

final class PhaseEditor {
    private static final Gson JSON=new Gson();
    static final PhaseMap map=new PhaseMap();
    private static final ImInt width=new ImInt(),depth=new ImInt(),workers=new ImInt();
    private static final ImString title=new ImString(96),blocks=new ImString(512),keep=new ImString(512),
            fill=new ImString(128),coords=new ImString(160),tag=new ImString(64),name=new ImString(100),baseName=new ImString(80);
    static int currentStep() { return step; }
    static int selectionCount() { return selection.size(); }
    private static final Set<Integer> selection=new LinkedHashSet<>();
    private static final String[] steps={"Job","Area","Sections","Review"};
    private static final Map<ProjectTask.Kind,String> operations=new LinkedHashMap<>();
    static {
        operations.put(ProjectTask.Kind.CLEAR_AREA,"Excavate");
        operations.put(ProjectTask.Kind.MINE,"Mine selected blocks");
        operations.put(ProjectTask.Kind.CLEAR_TREES,"Clear trees");
        operations.put(ProjectTask.Kind.FILL_WATER,"Fill water with blocks");
        operations.put(ProjectTask.Kind.DRAIN,"Drain");
        operations.put(ProjectTask.Kind.FLOOD,"Flood");
    }

    private static Project owner;
    private static String world,message="";
    private static CampProfileStore camps;
    private static PhaseDraft draft;
    private static List<int[]> picked;
    private static int step;
    private static Path directory;
    private static final Map<String,Path> saved=new TreeMap<>();
    private static String dimension() { return Minecraft.getInstance().level.dimension().identifier().toString(); }
    private static void init(Project p) {
        String context=GameProjectRuntime.world()+"/"+dimension();
        if (owner!=null && Objects.equals(owner.id,p.id) && context.equals(world)) {
            owner=p;
            return;
        }
        owner=p; world=context; picked=null;
        camps=CampProfileStore.load(GameProjectRuntime.projectsRoot(),GameProjectRuntime.world());
        directory=GameProjectRuntime.projectsRoot().resolve("drafts").resolve(key(context));
        restore(new PhaseDraft()); refresh();
    }
    private static String key(String s) {
        return UUID.nameUUIDFromBytes(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
    private static void restore(PhaseDraft value) {
        draft=value; draft.dimension=dimension();
        title.set(value.title); blocks.set(value.targets); keep.set(value.preserve);
        fill.set(value.fill); tag.set(value.tag); workers.set(value.workers);
        width.set(value.width); depth.set(value.depth);
        coords.set(""); selection.clear(); name.set(""); step=0; message=""; map.reset();
    }
    private static void sync() {
        draft.title=title.get().trim(); draft.targets=blocks.get(); draft.preserve=keep.get();
        draft.fill=fill.get().trim(); draft.width=width.get(); draft.depth=depth.get();
        draft.workers=workers.get(); draft.tag=tag.get().trim();
    }
    private static void refresh() {
        saved.clear();
        if (!Files.isDirectory(directory)) return;
        try (var paths=Files.list(directory)) {
            for (var p:paths.filter(a->a.toString().endsWith(".draft")).toList()) {
                try {
                    var data=JSON.fromJson(Files.readString(p),PhaseDraft.class);
                    if (data.dimension.equals(dimension())) saved.put(data.title,p);
                } catch (Exception e) { message="Unreadable draft: "+p.getFileName(); }
            }
        } catch (Exception e) { message=e.getMessage(); }
    }
    static void duplicate(Project p,List<ProjectTask> tasks) {
        init(p);
        var first=tasks.getFirst();
        var copy=new PhaseDraft();
        copy.title=first.label.split(" / ",2)[0]+" copy";
        copy.kind=first.kind; copy.targets=String.join(", ",first.mineBlocks);
        copy.preserve=String.join(", ",first.preserve); copy.pickup=first.pickupAfter; copy.dump=first.dumpAfter;
        if (first.block!=null) copy.fill=first.block;
        var sections=new ArrayList<PhaseDraft.Part>();
        for (var t:tasks) {
            var boxes=p.places.areas.get(t.areaName).stream().map(Work.Box::of).toList();
            var chunks=Work.plan(boxes,List.of(),1,1).stream().flatMap(ph->ph.chunks().stream()).toList();
            if (!chunks.isEmpty()) sections.add(new PhaseDraft.Part(t.label.contains(" / ")?t.label.substring(t.label.lastIndexOf(" / ")+3):t.label,new Work.Phase(chunks.getFirst().position(),chunks)));
        }
        copy.change(sections); restore(copy); step=2;
    }

    static void draw(Project project,GameProjectRuntime rt) {
        if (Minecraft.getInstance().level==null) return;
        init(project);
        try {
            if (picked!=null) {
                var boxes=picked; picked=null; load(boxes,false);
            }
            for (int i=0;i<steps.length;i++) {
                if (i!=0) ImGui.sameLine();
                if (ImGui.radioButton((i+1)+" "+steps[i],step==i)) { step=i; message=""; }
            }
            ImGui.separator();
            switch (step) {
                case 0 -> setup();
                case 1 -> area();
                case 2 -> sections();
                case 3 -> review(rt);
            }
            sync();
            ImGui.separator();
            if (step>0) {
                if (ImGui.button("Back")) { step--; message=""; }
                ImGui.sameLine();
            }
            if (step<3) {
                if (ImGui.button("Next: "+steps[step+1])) {
                    if (step==0) validateOptions();
                    if (step>0 && draft.parts.isEmpty()) throw new IllegalArgumentException("Add an area first.");
                    step++; message="";
                }
                ImGui.sameLine();
            }
            if (ImGui.button(saved.containsKey(draft.title)?"Update draft":"Save draft")) {
                if (draft.title.isBlank()) throw new IllegalArgumentException("Name this draft first.");
                Protection.write(directory.resolve(key(draft.title)+".draft"),JSON.toJson(draft));
                refresh(); message="Saved for this world and dimension.";
            }
        } catch (Exception e) { message=Objects.toString(e.getMessage(),"Invalid job"); }
        if (!message.isBlank()) ImGui.textWrapped(message);
    }
    private static void setup() throws Exception {
        if (ImGui.beginCombo("Drafts","Load saved job...")) {
            try {
                for (var e:saved.entrySet()) if (ImGui.selectable(e.getKey())) {
                    var data=JSON.fromJson(Files.readString(e.getValue()),PhaseDraft.class);
                    if (!dimension().equals(data.dimension) || !operations.containsKey(data.kind))
                        throw new IllegalArgumentException("This draft belongs to a different dimension or operation.");
                    restore(data);
                }
            } finally { ImGui.endCombo(); }
        }
        ImGui.inputText("Job name",title);
        if (ImGui.beginCombo("Operation",operations.get(draft.kind))) {
            for (var e:operations.entrySet()) if (ImGui.selectable(e.getValue(),e.getKey()==draft.kind)) {
                draft.kind=e.getKey(); draft.pickup=false; draft.dump=false;
            }
            ImGui.endCombo();
        }
        if (draft.kind==ProjectTask.Kind.CLEAR_AREA) {
            ImGui.inputTextWithHint("Preserve","Optional block IDs, comma separated",keep);
            if (ImGui.checkbox("Collect drops",draft.pickup)) draft.pickup=!draft.pickup;
            ImGui.sameLine();
            if (ImGui.checkbox("Unload after phase",draft.dump)) draft.dump=!draft.dump;
        }
        if (draft.kind==ProjectTask.Kind.MINE) ImGui.inputText("Mine only",blocks);
        if (draft.kind==ProjectTask.Kind.FILL_WATER) ImGui.inputText("Fill block",fill);
        var base=camps.byId(draft.base);
        if (ImGui.beginCombo("Base",draft.base.isBlank()?"Use folder settings":base==null?"Missing base":base.name)) {
            if (ImGui.selectable("Use folder settings")) draft.base="";
            for (var c:camps.all()) if (ImGui.selectable(c.name+"##"+c.id)) draft.base=c.id;
            ImGui.endCombo();
        }
        if (ImGui.collapsingHeader("Create base from folder")) {
            ImGui.inputText("Base name",baseName);
            if (ImGui.button("Save current infrastructure")) {
                var label=baseName.get().trim();
                if (label.isEmpty()) throw new IllegalArgumentException("Enter a base name.");
                var profile=CampProfile.captureFrom(owner,camps.uniqueId(label),label);
                camps.upsert(profile); camps.save(); draft.base=profile.id;
                message="Saved "+label;
            }
        }
        if (base!=null) ImGui.textWrapped(base.summary());
        if (base!=null) ImGui.textWrapped("Applying this base updates storage and survival settings for the entire folder.");
        if (ImGui.smallButton("Configure storage and beds")) ProjectPanel.openBase();
        ImGui.sameLine();
        if (ImGui.smallButton("Schematics and other tasks")) ProjectPanel.openTasks();
        if (ImGui.checkbox("Wait for all earlier tasks",draft.barrier)) draft.barrier=!draft.barrier;
        if (!draft.barrier) ImGui.textWrapped("Area jobs wait for overlapping sections. Independent work can run in parallel.");
        if (ImGui.collapsingHeader("Fleet assignment")) {
            ImGui.inputInt("Max workers",workers);
            ImGui.inputTextWithHint("Pool tag","Any worker",tag);
            ImGui.textWrapped("Applied to the folder when you choose Fleet review.");
        }
    }
    private static void area() {
        ImGui.textWrapped("Choose the footprint and height. Each section spans the original Y range.");
        ImGui.setNextItemWidth(115); ImGui.inputInt("Chunks X",width);
        ImGui.sameLine(); ImGui.setNextItemWidth(115); ImGui.inputInt("Chunks Z",depth);
        sync();
        if (ImGui.button("Pick two corners")) {
            PresetWorldBridge.startAimArea("Aim at corner 1 and press J",ImGuiManager::closeShell,
                    ()->ImGuiManager.openShell(Shell.lastMode()),ref->picked=ref.boxes);
        }
        ImGui.sameLine();
        if (ImGui.button("Use selection")) load(Areas.read(),false);
        if (ImGui.beginCombo("Saved areas","Import...")) {
            try {
                for (String s:Areas.savedNames()) if (ImGui.selectable(s)) load(Areas.getBoxes(s),false);
            } finally { ImGui.endCombo(); }
        }
        ImGui.inputTextWithHint("Corners","x y z   x y z",coords);
        if (ImGui.button("Replace")) load(corners(),false);
        ImGui.sameLine();
        if (ImGui.button("Add box")) load(corners(),true);
        ImGui.sameLine();
        if (ImGui.button("Subtract box")) {
            var cut=Work.Box.of(corners().getFirst()); generate(draft.boxes(),List.of(cut));
        }
        if (!draft.parts.isEmpty()) {
            if (ImGui.button("Regrid current area")) generate(draft.boxes(),List.of());
            ImGui.sameLine(); ImGui.text(draft.parts.size()+" sections");
            ImGui.textWrapped("Regridding resets manual splits and names. Use Undo to restore them.");
        }
        undo();
    }
    private static List<int[]> corners() {
        int[] box=Arrays.stream(coords.get().trim().split("[, ]+")).mapToInt(Integer::parseInt).toArray();
        if (box.length!=6) throw new IllegalArgumentException("Enter six coordinates.");
        return List.of(box);
    }
    private static void load(List<int[]> raw,boolean add) {
        if (raw==null || raw.isEmpty()) throw new IllegalArgumentException("Select an area first.");
        var boxes=new ArrayList<Work.Box>();
        if (add) boxes.addAll(draft.boxes());
        raw.forEach(b->boxes.add(Work.Box.of(b)));
        generate(boxes,List.of());
    }
    private static void generate(List<Work.Box> boxes,List<Work.Box> cuts) {
        bounds(boxes); draft.generate(boxes,cuts); step=2;
        selection.clear(); map.reset(); message="";
    }
    private static void bounds(List<Work.Box> boxes) {
        var level=Minecraft.getInstance().level;
        for (var b:boxes) if (b.y()<level.getMinY() || b.top()>=level.getMaxY() || b.x()< -30000000
                || b.east()>30000000 || b.z()< -30000000 || b.south()>30000000)
            throw new IllegalArgumentException("Selection extends beyond this world.");
    }
    private static void undo() {
        if (ImGui.smallButton("Undo geometry")) {
            if (draft.undo()) { selection.clear(); map.reset(); message=""; }
            else message="No earlier layout in this session.";
        }
    }

    private static void sections() {
        if (draft.parts.isEmpty()) { ImGui.text("No sections. Import an area or undo."); undo(); return; }
        List<PhaseMap.Cell> cells=new ArrayList<>();
        for (var part:draft.parts) {
            var boxes=part.bounds();
            cells.add(new PhaseMap.Cell(cells.size(),part.name(),PhaseLocks.overlaps(boxes)?"Locked":"Draft",boxes));
        }
        ImGui.text(draft.parts.size()+(draft.parts.size()==1?" section":" sections")+"   /   "+selection.size()+" selected");
        var hit=map.draw("creation",cells,selection,owner,Math.clamp(ImGui.getContentRegionAvailY()-165,110f,460f));
        if (hit!=null) {
            if (!selection.add(hit.id())) selection.remove(hit.id());
            if (selection.size()==1) name.set(draft.parts.get(selection.iterator().next()).name());
        }
        ImGui.textWrapped("Click to toggle sections. Drag to pan. Scroll to zoom. Purple areas are protected.");
        for (String op:List.of("Merge","Split","Exclude")) {
            if (ImGui.smallButton(op)) { draft.edit(selection,op,""); selection.clear(); message=""; }
            ImGui.sameLine();
        }
        if (ImGui.smallButton("Clear selection")) selection.clear();
        ImGui.sameLine(); undo();
        if (selection.size()==1) {
            ImGui.setNextItemWidth(180); ImGui.inputText("##sectionName",name);
            ImGui.sameLine();
            if (ImGui.button("Rename")) draft.edit(selection,"Rename",name.get());
            var selected=draft.parts.get(selection.iterator().next());
            ImGui.sameLine();
            PhaseLocks.button("draft_"+key(selected.phase().toString()),selected.bounds());
        }
    }
    private static void validateOptions() {
        if (draft.title.isBlank()) throw new IllegalArgumentException("Name the job first.");
        if (draft.workers<1) throw new IllegalArgumentException("At least one worker is required.");
        if (!draft.base.isEmpty() && camps.byId(draft.base)==null) throw new IllegalArgumentException("Choose a valid base.");
        var list=PhaseDraft.ids(draft.kind==ProjectTask.Kind.MINE?draft.targets:
                draft.kind==ProjectTask.Kind.CLEAR_AREA?draft.preserve:"");
        if (draft.kind==ProjectTask.Kind.MINE && list.isEmpty()) throw new IllegalArgumentException("List the mining targets.");
        for (String s:list) {
            var id=Identifier.tryParse(s);
            if (id==null || !BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("Unknown block: "+s);
        }
        if (draft.kind==ProjectTask.Kind.FILL_WATER &&
                !(QueueMod.projectResolveItem(draft.fill) instanceof net.minecraft.world.item.BlockItem))
            throw new IllegalArgumentException("Select a placeable fill block.");
    }
    private static void review(GameProjectRuntime rt) {
        ImGui.textWrapped(owner.name+" / "+draft.title+" / "+operations.get(draft.kind));
        validateOptions();
        if (draft.parts.isEmpty()) throw new IllegalArgumentException("Add an area first.");
        bounds(draft.boxes());
        int locked=0,chunks=0;
        if (draft.kind==ProjectTask.Kind.MINE) ImGui.textWrapped("Mine only: "+draft.targets);
        if (draft.kind==ProjectTask.Kind.CLEAR_AREA && !draft.preserve.isBlank()) ImGui.textWrapped("Preserve: "+draft.preserve);
        if (draft.kind==ProjectTask.Kind.FILL_WATER) ImGui.textWrapped("Material: "+draft.fill);
        ImGui.textWrapped(draft.barrier?"Starts after all earlier tasks.":"Starts after overlapping phases.");
        ImGui.textWrapped("Fleet: up to "+draft.workers+" workers / "+(draft.tag.isBlank()?"any pool":draft.tag));
        for (var part:draft.parts) {
            if (PhaseLocks.overlaps(part.bounds())) locked++;
            chunks+=part.phase().chunks().size();
        }
        ImGui.text(draft.parts.size()+" sections   /   "+chunks+" chunks   /   "+locked+" protected");
        var camp=camps.byId(draft.base);
        var places=camp==null?owner.places:camp.places;
        ImGui.textWrapped("Base: "+(camp==null?"Folder settings":camp.name)+"   /   "+places.materialChests.size()+" supply chests");
        if (draft.dump && !places.hasAnyDumpStorage()) throw new IllegalArgumentException("Set dump storage before unloading.");
        if (locked>0) ImGui.textWrapped("Protected sections will wait for a manual unlock and restart.");
        if (rt.running()) { ImGui.textWrapped("Stop the running queue before changing its folder."); return; }
        ImGui.textWrapped("Running or submitting includes all enabled work in this folder.");
        boolean add=ImGui.button("Add to folder"); ImGui.sameLine();
        boolean run=ImGui.button("Add and run folder"); ImGui.sameLine();
        boolean fleet=ImGui.button("Add and review Fleet");
        if (!(add || run || fleet)) return;
        if (run && locked==draft.parts.size()) throw new IllegalArgumentException("All sections are protected.");
        int original=owner.tasks.size();
        var oldPlaces=owner.places;
        var oldSurvival=owner.survival;
        var oldBase=owner.campProfileId;
        try {
            if (camp!=null) camp.applyTo(owner,false);
            draft.append(owner);
            rt.saveActive();
        } catch (RuntimeException e) {
            while (owner.tasks.size()>original) owner.places.areas.remove(owner.tasks.removeLast().areaName);
            owner.places=oldPlaces; owner.survival=oldSurvival; owner.campProfileId=oldBase;
            throw e;
        }
        if (fleet) ProjectPanel.fleetSetup(draft.workers,draft.tag);
        else ProjectPanel.openMonitor();
        restore(new PhaseDraft());
        if (run) message=Objects.toString(rt.startQueue(),"Folder started.");
    }
}

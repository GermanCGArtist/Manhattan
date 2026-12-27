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

/** The New job page: what to do, where, and a last look before the job is created (or steps are added to a job). */
final class PhaseEditor {
    private static final Gson JSON=new Gson();
    static final PhaseMap map=new PhaseMap();
    private static final ImInt width=new ImInt(),depth=new ImInt(),workers=new ImInt();
    private static final ImString title=new ImString(96),blocks=new ImString(512),keep=new ImString(512),
            fill=new ImString(128),coords=new ImString(160),tag=new ImString(64),name=new ImString(100);
    /** 0: what and where, 1: review. */
    static int currentStep() { return step; }
    static int selectionCount() { return selection.size(); }
    private static final Set<Integer> selection=new LinkedHashSet<>();
    private static final String[] steps={"What and where","Review"};
    private static final Map<ProjectTask.Kind,String> operations=new LinkedHashMap<>();
    static {
        operations.put(ProjectTask.Kind.CLEAR_AREA,"Dig");
        operations.put(ProjectTask.Kind.MINE,"Mine");
        operations.put(ProjectTask.Kind.STRIP_MINE,"Strip mine");
        operations.put(ProjectTask.Kind.FILL_WATER,"Fill water");
        operations.put(ProjectTask.Kind.CLEAR_TREES,"Clear trees");
        operations.put(ProjectTask.Kind.SCHEM_BUILD,"Build");
        operations.put(ProjectTask.Kind.DRAIN,"Drain");
        operations.put(ProjectTask.Kind.FLOOD,"Flood");
    }
    /** The job the steps go into; null: a new job. */
    private static String target;
    private static boolean script;

    /** Opens the page: for a new job, or to add steps with an area to the job {@code id}. */
    static void open(String id) {
        if (!Objects.equals(id,target)) owner=null;
        target=id; script=false;
        ImGuiManager.openShell(Shell.Page.NEW_JOB);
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
        if (draft.placement==null) draft.placement="";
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
                } catch (Exception e) { message="A saved draft cannot be read: "+p.getFileName(); }
            }
        } catch (Exception e) { message=e.getMessage(); }
    }
    static void duplicate(Project p,List<ProjectTask> tasks) {
        target=null; init(fresh());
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
        copy.change(sections); target=null; restore(copy); ImGuiManager.openShell(Shell.Page.NEW_JOB);
    }

    private static Project fresh() { return ProjectStore.createDefault(GameProjectRuntime.world(),"draft","New job"); }

    static void render(float x,float w,float h) {
        if (Minecraft.getInstance().level==null) return;
        var rt=GameProjectRuntime.instance();
        var active=rt.activeProject();
        if (target!=null && (active==null || !target.equals(active.id))) { target=null; owner=null; }
        init(target==null?(owner==null || !"draft".equals(owner.id)?fresh():owner):active);
        Ui.page("newjob",x,w,h,target==null?"New job":"Add to "+owner.name,(step+1)+" of "+steps.length+": "+steps[step],()->{
            if (Ui.button("Cancel##njCancel",Ui.NORMAL)) { restore(new PhaseDraft()); Shell.show(Shell.Page.JOBS); }
        },()->body(rt));
    }

    private static void body(GameProjectRuntime rt) {
        float s=Ui.s(),gap=14*s,aw=ImGui.getContentRegionAvailX(),foot=ImGui.getFrameHeightWithSpacing()+22*s;
        float ah=ImGui.getContentRegionAvailY()-foot-(message.isBlank()?0:ImGui.getTextLineHeightWithSpacing()*2);
        if (picked!=null) {
            var boxes=picked; picked=null; guard(()->load(boxes,false));
        }
        if (step==0) {
            float lw=Math.max(300*s,Math.min(440*s,aw*0.36f));
            Ui.tile("##njWhat","What to do",lw,ah,()->Ui.scroll("##njWhatS",0,()->guard(PhaseEditor::setup)));
            ImGui.sameLine(0,gap);
            if (script) Ui.tile("##njScript","From JavaScript",()->{ if (Ui.button("Back to the map##njMap",Ui.GHOST)) script=false; },0,ah,
                    ()->Ui.scroll("##njScriptS",0,()->JavaScriptJobs.draw(rt)));
            else if (draft.kind==ProjectTask.Kind.SCHEM_BUILD) Ui.tile("##njWhere","What to build",0,ah,()->Ui.scroll("##njBuildS",0,PhaseEditor::placements));
            else Ui.tile("##njWhere","Where",0,ah,()->Ui.scroll("##njWhereS",0,()->{ guard(PhaseEditor::area); guard(PhaseEditor::sections); }));
        } else Ui.tile("##njReview","Review",0,ah,()->Ui.scroll("##njReviewS",0,()->guard(()->review(rt))));
        sync();
        if (!message.isBlank()) Widgets.wrapped(UiTheme.WARN,message);
        Ui.gap(2);
        if (Ui.button((saved.containsKey(draft.title)?"Update draft":"Save draft")+"##njSave",Ui.NORMAL)) guard(()->{
            if (draft.title.isBlank()) throw new IllegalArgumentException("Give the job a name first.");
            Protection.write(directory.resolve(key(draft.title)+".draft"),JSON.toJson(draft));
            refresh(); message="Draft saved for this world and dimension.";
        });
        if (step==1) {
            Ui.sameLine();
            if (Ui.button("Back##njBack",Ui.NORMAL)) { step=0; message=""; }
        } else {
            Ui.sameLine();
            if (Ui.button("Next: Review##njNext",Ui.PRIMARY)) guard(()->{ validateOptions(); needArea(); step=1; message=""; });
        }
    }
    private interface Action { void run() throws Exception; }
    private static void guard(Action a) {
        try { a.run(); } catch (Exception e) { message=Objects.toString(e.getMessage(),"That is not a valid job."); }
    }
    private static void needArea() {
        if (draft.kind==ProjectTask.Kind.SCHEM_BUILD) {
            if (draft.placement.isBlank()) throw new IllegalArgumentException("Choose what to build first.");
        } else if (draft.parts.isEmpty()) throw new IllegalArgumentException("Choose an area first.");
    }

    private static boolean card(String label,String hint,boolean on,float w) {
        float s=Ui.s(),h=54*s;
        var c=Ui.card("##njc_"+label,w,h,on,0);
        c.dl().addText(c.x()+12*s,c.y()+9*s,UiTheme.u32(UiTheme.FG),Widgets.fit(label,w-20*s));
        UiTheme.push(UiTheme.small);
        c.dl().addText(c.x()+12*s,c.y()+31*s,UiTheme.u32(UiTheme.DIM),Widgets.fit(hint,w-20*s));
        ImGui.popFont();
        return c.clicked();
    }
    private static void kind(ProjectTask.Kind k) {
        if (draft.kind==k) return;
        draft.kind=k; draft.pickup=false; draft.dump=false; message=""; script=false;
    }
    private static void setup() throws Exception {
        float s=Ui.s(),gap=8*s,cw=(ImGui.getContentRegionAvailX()-gap)/2,col=140*s;
        boolean water=draft.kind==ProjectTask.Kind.DRAIN || draft.kind==ProjectTask.Kind.FLOOD;
        if (card("Dig","Clear every block of an area",draft.kind==ProjectTask.Kind.CLEAR_AREA,cw)) kind(ProjectTask.Kind.CLEAR_AREA);
        ImGui.sameLine(0,gap);
        if (card("Mine","Only the blocks you name",draft.kind==ProjectTask.Kind.MINE,cw)) kind(ProjectTask.Kind.MINE);
        if (card("Fill water","Replace water with a block",draft.kind==ProjectTask.Kind.FILL_WATER,cw)) kind(ProjectTask.Kind.FILL_WATER);
        ImGui.sameLine(0,gap);
        if (card("Clear trees","Fell and collect",draft.kind==ProjectTask.Kind.CLEAR_TREES,cw)) kind(ProjectTask.Kind.CLEAR_TREES);
        if (card("Build","From a schematic",draft.kind==ProjectTask.Kind.SCHEM_BUILD,cw)) kind(ProjectTask.Kind.SCHEM_BUILD);
        ImGui.sameLine(0,gap);
        if (card("Drain or flood","Take water out or let it in",water,cw) && !water) kind(ProjectTask.Kind.DRAIN);
        if (card("Strip mine","Shaft and branches, by a fleet",draft.kind==ProjectTask.Kind.STRIP_MINE,cw)) kind(ProjectTask.Kind.STRIP_MINE);
        Ui.gap(8);
        Ui.heading("Details");
        if (water) {
            Ui.field("Direction",col);
            if (Ui.chip("Drain",draft.kind==ProjectTask.Kind.DRAIN)) draft.kind=ProjectTask.Kind.DRAIN;
            Ui.sameLine();
            if (Ui.chip("Flood",draft.kind==ProjectTask.Kind.FLOOD)) draft.kind=ProjectTask.Kind.FLOOD;
        }
        text("Name","What you call this job",title,col);
        if (draft.kind==ProjectTask.Kind.CLEAR_AREA) {
            text("Keep these blocks","none, or block names",keep,col);
            if (Ui.check("Collect drops",draft.pickup)) draft.pickup=!draft.pickup;
        }
        if (named()) text(draft.kind==ProjectTask.Kind.MINE?"Blocks to mine":"Ores to take","iron_ore, deepslate_iron_ore",blocks,col);
        if (draft.kind==ProjectTask.Kind.FILL_WATER) text("Fill with","dirt",fill,col);
        if (draft.kind==ProjectTask.Kind.CLEAR_AREA || draft.kind==ProjectTask.Kind.CLEAR_TREES || draft.kind==ProjectTask.Kind.MINE) {
            if (Ui.check("Unload after each section",draft.dump)) draft.dump=!draft.dump;
        }
        if (target!=null && Ui.check("Wait until all earlier steps are done",draft.barrier)) draft.barrier=!draft.barrier;
        var base=camps.byId(draft.base);
        String none=target==null?"Set up later":"As the job has it";
        Ui.field("Base camp",col);
        ImGui.setNextItemWidth(-1);
        if (ImGui.beginCombo("##njBase",draft.base.isBlank()?none:base==null?"No longer there":base.name)) {
            if (ImGui.selectable(none)) draft.base="";
            for (var c:camps.all()) if (ImGui.selectable(c.name+"##"+c.id)) draft.base=c.id;
            ImGui.endCombo();
        }
        if (base!=null) Ui.note(base.summary()+(target==null?"":" Replaces the beds, chests and survival settings of the whole job."));
        Ui.field("Bots at most",col);
        ImGui.setNextItemWidth(110*s); ImGui.inputInt("##njBots",workers);
        text("Only bots tagged","any bot",tag,col);
        Ui.gap(8);
        Ui.heading("Start from something else");
        if (Ui.button("Saved draft##njDraft",Ui.NORMAL)) { refresh(); ImGui.openPopup("##njDrafts"); }
        if (ImGui.beginPopup("##njDrafts")) {
            try {
                if (saved.isEmpty()) Ui.note("No drafts for this world.");
                for (var e:saved.entrySet()) if (ImGui.menuItem(e.getKey())) {
                    var data=JSON.fromJson(Files.readString(e.getValue()),PhaseDraft.class);
                    if (!dimension().equals(data.dimension) || !operations.containsKey(data.kind))
                        throw new IllegalArgumentException("This draft belongs to another dimension.");
                    restore(data);
                }
            } finally { ImGui.endPopup(); }
        }
        if (target!=null) return;
        Ui.flow("JavaScript");
        if (Ui.button("JavaScript##njJs",Ui.NORMAL)) script=true;
        Ui.flow("Only a name");
        if (Ui.button("Only a name##njEmpty",Ui.NORMAL)) { sync(); create(GameProjectRuntime.instance()); }
        Ui.tooltip("Creates the job without steps. Add them on the Jobs page, also from Vitruvius (F6).");
    }
    private static void text(String label,String hint,ImString value,float col) {
        Ui.field(label,col); ImGui.setNextItemWidth(-1);
        ImGui.inputTextWithHint("##nj_"+label,hint,value);
    }
    private static void placements() {
        var all=PlacesView.schematics();
        if (all.isEmpty()) { Ui.empty("No schematics placed","Place one with Litematica or Vitruvius first; it shows up here."); return; }
        if (Ui.check("Everything that is switched on","all".equals(draft.placement))) draft.placement="all".equals(draft.placement)?"":"all";
        var chosen=new LinkedHashSet<>(PhaseDraft.ids(draft.placement));
        for (var sc:all) {
            if (Ui.check(sc.name()+", at "+sc.x()+" "+sc.y()+" "+sc.z()+(sc.enabled()?"":", switched off")+"##pl"+sc.index(),chosen.contains(sc.name()))) {
                chosen.remove("all");
                if (!chosen.remove(sc.name())) chosen.add(sc.name());
                draft.placement=String.join(",",chosen);
            }
        }
    }
    private static void area() {
        float s=Ui.s();
        if (Ui.button("Pick two corners",draft.parts.isEmpty()?Ui.PRIMARY:Ui.NORMAL)) {
            PresetWorldBridge.startAimArea("Aim at corner 1 and press J",ref->{ if (ref!=null) picked=ref.boxes; });
        }
        Ui.flow("Use selection");
        if (Ui.button("Use selection",Ui.NORMAL)) load(Areas.read(),false);
        Ui.flow("Saved area");
        if (Ui.button("Saved area",Ui.NORMAL)) ImGui.openPopup("##njSaved");
        if (ImGui.beginPopup("##njSaved")) {
            try {
                for (String n:Areas.savedNames()) if (ImGui.menuItem(n)) load(Areas.getBoxes(n),false);
            } finally { ImGui.endPopup(); }
        }
        Ui.flow("Undo"); undo();
        Ui.field("Corners",110*s);
        ImGui.setNextItemWidth(Math.max(120*s,ImGui.getContentRegionAvailX()-250*s));
        ImGui.inputTextWithHint("##njCorners","x y z   x y z",coords);
        Ui.sameLine();
        if (Ui.button("Set##njSet",Ui.NORMAL)) load(corners(),false);
        Ui.sameLine();
        if (Ui.button("Add##njAdd",Ui.NORMAL)) load(corners(),true);
        Ui.sameLine();
        if (Ui.button("Cut out##njCut",Ui.NORMAL)) {
            var cut=Work.Box.of(corners().getFirst()); generate(draft.boxes(),List.of(cut));
        }
        Ui.field("Section size",110*s);
        ImGui.setNextItemWidth(100*s); ImGui.inputInt("by##njW",width);
        Ui.sameLine(); ImGui.setNextItemWidth(100*s); ImGui.inputInt("chunks##njD",depth);
        sync();
        if (!draft.parts.isEmpty()) {
            Ui.flow("Divide again");
            if (Ui.button("Divide again",Ui.NORMAL)) generate(draft.boxes(),List.of());
            Ui.tooltip("Makes new sections of this size. Names and splits you made are lost; Undo brings them back.");
        }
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
        bounds(boxes); draft.generate(boxes,cuts); step=0;
        selection.clear(); map.reset(); message="";
    }
    private static void bounds(List<Work.Box> boxes) {
        var level=Minecraft.getInstance().level;
        for (var b:boxes) if (b.y()<level.getMinY() || b.top()>=level.getMaxY() || b.x()< -30000000
                || b.east()>30000000 || b.z()< -30000000 || b.south()>30000000)
            throw new IllegalArgumentException("Selection extends beyond this world.");
    }
    private static void undo() {
        if (Ui.button("Undo",Ui.NORMAL)) {
            if (draft.undo()) { selection.clear(); map.reset(); message=""; }
            else message="Nothing to undo.";
        }
    }

    private static void sections() {
        List<PhaseMap.Cell> cells=new ArrayList<>();
        for (var part:draft.parts) {
            var boxes=part.bounds();
            cells.add(new PhaseMap.Cell(cells.size(),part.name(),PhaseLocks.overlaps(boxes)?"Locked":"Draft",boxes));
        }
        float s=Ui.s();
        var hit=map.draw("creation",cells,selection,target==null?null:owner,Math.max(130*s,ImGui.getContentRegionAvailY()-150*s));
        if (draft.parts.isEmpty()) { Ui.note("Nothing chosen yet. The map shows where you are."); return; }
        if (hit!=null) {
            if (!selection.add(hit.id())) selection.remove(hit.id());
            if (selection.size()==1) name.set(draft.parts.get(selection.iterator().next()).name());
        }
        ImGui.textUnformatted(size()+", "+draft.parts.size()+(draft.parts.size()==1?" section":" sections"));
        Ui.note("Click sections to choose them, drag to move the map, scroll to zoom. Purple is protected.");
        if (selection.isEmpty()) return;
        for (var op:Map.of("Merge","Join","Split","Split by chunk","Exclude","Leave out").entrySet()) {
            if (Ui.button(op.getValue()+"##njop",Ui.NORMAL)) { draft.edit(selection,op.getKey(),""); selection.clear(); message=""; return; }
            Ui.sameLine();
        }
        if (Ui.button("Choose none",Ui.GHOST)) { selection.clear(); return; }
        if (selection.size()==1) {
            ImGui.setNextItemWidth(180*s); ImGui.inputText("##sectionName",name);
            Ui.sameLine();
            if (Ui.button("Rename",Ui.NORMAL)) draft.edit(selection,"Rename",name.get());
            var selected=draft.parts.get(selection.iterator().next());
            Ui.sameLine();
            PhaseLocks.button("draft_"+key(selected.phase().toString()),selected.bounds());
        }
    }
    /** "64 x 40 blocks, 12 high, 30720 blocks" */
    private static String size() {
        var boxes=draft.boxes();
        int x0=Integer.MAX_VALUE,x1=Integer.MIN_VALUE,y0=x0,y1=x1,z0=x0,z1=x1; long volume=0;
        for (var b:boxes) {
            x0=Math.min(x0,b.x()); x1=Math.max(x1,b.east()); y0=Math.min(y0,b.y()); y1=Math.max(y1,b.top());
            z0=Math.min(z0,b.z()); z1=Math.max(z1,b.south());
            volume+=(long)(b.east()-b.x()+1)*(b.top()-b.y()+1)*(b.south()-b.z()+1);
        }
        return (x1-x0+1)+" x "+(z1-z0+1)+" blocks, "+(y1-y0+1)+" high, "+volume+" blocks in all";
    }
    /** Work on blocks the player names. */
    private static boolean named() { return draft.kind==ProjectTask.Kind.MINE || draft.kind==ProjectTask.Kind.STRIP_MINE; }
    private static void validateOptions() {
        if (draft.title.isBlank()) throw new IllegalArgumentException("Give the job a name first.");
        if (draft.workers<1) throw new IllegalArgumentException("At least one bot is needed.");
        if (!draft.base.isEmpty() && camps.byId(draft.base)==null) throw new IllegalArgumentException("That base camp is gone; choose another.");
        var list=PhaseDraft.ids(named()?draft.targets:
                draft.kind==ProjectTask.Kind.CLEAR_AREA?draft.preserve:"");
        if (named() && list.isEmpty()) throw new IllegalArgumentException("Name the blocks to mine.");
        for (String s:list) {
            var id=Identifier.tryParse(s);
            if (id==null || !BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalArgumentException("Unknown block: "+s);
        }
        if (draft.kind==ProjectTask.Kind.FILL_WATER &&
                !(QueueMod.projectResolveItem(draft.fill) instanceof net.minecraft.world.item.BlockItem))
            throw new IllegalArgumentException("Fill with a block that can be placed.");
    }
    private static void review(GameProjectRuntime rt) {
        validateOptions(); needArea();
        boolean build=draft.kind==ProjectTask.Kind.SCHEM_BUILD;
        float col=170*Ui.s();
        if (!build) bounds(draft.boxes());
        int locked=0,chunks=0;
        for (var part:draft.parts) {
            if (PhaseLocks.overlaps(part.bounds())) locked++;
            chunks+=part.phase().chunks().size();
        }
        line("Job",target==null?draft.title:owner.name+", new steps: "+draft.title,col);
        line("What",operations.get(draft.kind)+(named()?": "+draft.targets:draft.kind==ProjectTask.Kind.FILL_WATER?" with "+draft.fill
                :build?": "+("all".equals(draft.placement)?"everything that is switched on":draft.placement):""),col);
        if (draft.kind==ProjectTask.Kind.CLEAR_AREA && !draft.preserve.isBlank()) line("Keeps",draft.preserve,col);
        if (!build) {
            line("Size",size(),col);
            line("Sections",draft.parts.size()+" in "+chunks+" chunks"+(locked>0?", "+locked+" protected":""),col);
        }
        if (target!=null) line("Starts",draft.barrier?"after all earlier steps":"as soon as nothing overlaps",col);
        var camp=camps.byId(draft.base);
        var places=camp==null?owner.places:camp.places;
        line("Base camp",camp!=null?camp.name+", "+places.materialChests.size()+" supply chests":target==null?"not set up yet":"as the job has it",col);
        line("Fleet","up to "+draft.workers+(draft.workers==1?" bot":" bots")+(draft.tag.isBlank()?"":" tagged "+draft.tag),col);
        Ui.gap(8);
        if (draft.dump && !places.hasAnyDumpStorage()) Widgets.wrapped(UiTheme.WARN,"There is nowhere to unload yet. Choose a base camp, or set a dump chest under Base and survival before you start.");
        if (locked>0) Ui.note("Protected sections wait until you remove the protection.");
        if (rt.running()) { Widgets.wrapped(UiTheme.WARN,"A job is running on this computer. Stop it before you create or change one; Save draft keeps this."); return; }
        if (target!=null) Ui.note("Running it includes all steps of the job that are switched on.");
        String verb=target==null?"Create job":"Add to the job";
        boolean add=Ui.button(verb,Ui.PRIMARY); Ui.sameLine();
        boolean run=Ui.button(target==null?"Create and run here":"Add and run here",Ui.NORMAL);
        var fc=dev.manhattan.fleet.FleetClient.instance();
        boolean fleet=false;
        if (fc.isConnected() && fc.isEditorAllowed()) {
            Ui.sameLine();
            fleet=Ui.button(target==null?"Create and run on the fleet":"Add and run on the fleet",Ui.NORMAL);
        }
        if (!(add || run || fleet)) return;
        if ((run || fleet) && !build && locked==draft.parts.size()) throw new IllegalArgumentException("All sections are protected.");
        if ((run || fleet) && draft.dump && !places.hasAnyDumpStorage()) throw new IllegalArgumentException("Set a place to unload before you start.");
        int bots=draft.workers; String only=draft.tag;
        Project done=create(rt);
        ProjectPanel.fleetSetup(bots,only);
        String error=run?rt.startQueue():fleet?ProjectPanel.submitToFleet(done):null;
        if (error!=null && !error.isBlank()) dev.liskov.ui.theme.MubWidgets.ToastHost.push(error,dev.liskov.core.SemanticColor.WARN);
    }
    private static void line(String label,String value,float col) {
        Ui.field(label,col); ImGui.textWrapped(value);
    }
    /** Writes the draft into its job, or into a new one, and shows that job. */
    private static Project create(GameProjectRuntime rt) {
        if (rt.running()) throw new IllegalStateException("Stop the running job first.");
        if (draft.title.isBlank()) throw new IllegalArgumentException("Give the job a name first.");
        var camp=camps.byId(draft.base);
        Project p;
        if (target==null) {
            String base=ProjectStore.sanitizeId(draft.title),id=base;
            var used=new HashSet<>(rt.projectIds());
            for (int n=2;used.contains(id);n++) id=base+"_"+n;
            p=rt.createProject(id,draft.title);
        } else p=owner;
        int original=p.tasks.size();
        var oldPlaces=p.places; var oldSurvival=p.survival; var oldBase=p.campProfileId;
        try {
            if (camp!=null) { camp.applyTo(p,false); p.campProfileId=camp.id; }
            if (!draft.parts.isEmpty() || draft.kind==ProjectTask.Kind.SCHEM_BUILD && !draft.placement.isBlank()) draft.append(p);
            rt.saveActive();
        } catch (RuntimeException e) {
            if (target==null) rt.trashProject(p.id);
            else {
                while (p.tasks.size()>original) p.places.areas.remove(p.tasks.removeLast().areaName);
                p.places=oldPlaces; p.survival=oldSurvival; p.campProfileId=oldBase;
            }
            throw e;
        }
        target=null; owner=null;
        JobsPage.openJob(p.id);
        return p;
    }
}

package dev.manhattan;

import com.google.gson.*;
import dev.manhattan.jobs.Work;
import dev.manhattan.project.*;
import imgui.ImGui;
import imgui.type.ImString;
import java.util.*;
import java.util.concurrent.*;

final class JavaScriptJobs {
    private static final ImString source = new ImString("""
            const job = manhattan.createJob("Excavation");
            job.excavate({area: "pit", phaseSize: [4,4]});
            job.run();
            """,65537);
    private static String trust, submitted, message = "";
    private static CompletableFuture<String> future;
    private static Object level;
    private static Project preview;
    private static boolean run;

    static void draw(GameProjectRuntime runtime) {
        var current = net.minecraft.client.Minecraft.getInstance().level;
        if (level != current) { level = current; trust = null; preview = null; submitted = null; }
        ImGui.textWrapped("Paste a script that describes the job. Reading it only shows its steps; nothing starts.");
        if (ImGui.inputTextMultiline("##jsJob",source,-1,185)) {
            trust = null; preview = null; submitted = null; message = "";
        }
        String text = source.get();
        String hash = ScriptCompiler.digest(text);
        if (!hash.equals(trust)) {
            if (Ui.button("I trust this script",Ui.NORMAL)) trust = hash;
        } else if (future == null && Ui.button("Read it",Ui.NORMAL)) {
            preview = null;
            submitted = hash;
            message = "Compiling...";
            future = CompletableFuture.supplyAsync(() -> {
                try { return ScriptCompiler.compile(text,hash); }
                catch (Exception ex) { throw new CompletionException(ex); }
            });
        }
        if (future != null && future.isDone()) {
            try {
                if (hash.equals(submitted) && hash.equals(trust)) {
                    var json = JsonParser.parseString(future.join()).getAsJsonObject();
                    preview = parse(json);
                    run = json.get("run").getAsBoolean();
                    message = preview.name+", "+preview.tasks.size()+" steps";
                }
            } catch (RuntimeException e) {
                preview = null;
                message = String.valueOf(e.getCause()==null?e:e.getCause());
            } finally { future = null; }
        }
        ImGui.textWrapped(message);
        if (preview == null || !hash.equals(trust)) return;
        for (var t : preview.tasks) ImGui.text(t.label);
        if (!runtime.running() && Ui.button(run ? "Create job and run here" : "Create job",Ui.PRIMARY)) {
            Project target = runtime.createProject(preview.id,preview.name);
            target.tasks = preview.tasks;
            target.places = preview.places;
            target.survival = preview.survival;
            target.campProfileId = preview.campProfileId;
            runtime.saveActive();
            String error = run ? runtime.startQueue() : null;
            message = error == null ? "Created "+target.name : error;
            preview = null;
            JobsPage.openJob(target.id);
        }
    }

    private static Project parse(JsonObject root) {
        String name = root.get("name").getAsString();
        if (name.isBlank() || name.length()>96) throw new IllegalArgumentException("Invalid job name");
        String world = GameProjectRuntime.world();
        Project p = ProjectStore.createDefault(world,"js_"+UUID.randomUUID(),name);
        if (root.has("base")) {
            String base = root.get("base").getAsString();
            var camps = CampProfileStore.load(GameProjectRuntime.projectsRoot(),world);
            camps.all().stream().filter(c->base.equals(c.name)||base.equals(c.id)).findFirst()
                    .orElseThrow(()->new IllegalArgumentException("Unknown base: "+base)).applyTo(p,false);
        }
        int index=0;
        for (var entry : root.getAsJsonArray("operations")) {
            JsonObject op = entry.getAsJsonObject();
            if (++index>64) throw new IllegalArgumentException("Too many operations");
            var kind = ProjectTask.Kind.valueOf(op.get("kind").getAsString());
            if (op.has("after") && (index<2 || op.get("after").getAsInt()!=index-2))
                throw new IllegalArgumentException("Only a dependency on the preceding operation is supported");
            if (kind==ProjectTask.Kind.SCHEM_BUILD) {
                keys(op,"kind","schematic","after");
                String placement = op.get("schematic").getAsString();
                if (placement.isBlank()) throw new IllegalArgumentException("Missing schematic placement");
                ProjectTask t = new ProjectTask("build_"+index,"Build "+placement,kind);
                t.placement = placement;
                t.waitForPrevious = true;
                for (ProjectTask prior : p.tasks) t.requiresDone.add(prior.id);
                p.tasks.add(t);
                continue;
            }
            if (!Set.of(ProjectTask.Kind.CLEAR_AREA,ProjectTask.Kind.MINE,ProjectTask.Kind.STRIP_MINE,ProjectTask.Kind.CLEAR_TREES,
                    ProjectTask.Kind.FLOOD,ProjectTask.Kind.DRAIN).contains(kind))
                throw new IllegalArgumentException("Unsupported operation");
            keys(op,"kind","area","minY","maxY","phaseSize","after","blocks","preserve");
            String area = op.get("area").getAsString();
            var saved = Areas.getBoxes(area);
            if (saved==null || saved.isEmpty()) throw new IllegalArgumentException("Unknown area: "+area);
            int min = op.has("minY") ? op.get("minY").getAsInt() : Integer.MIN_VALUE;
            int max = op.has("maxY") ? op.get("maxY").getAsInt() : Integer.MAX_VALUE;
            List<Work.Box> bounds = new ArrayList<>();
            for (int[] raw : saved) {
                var b = Work.Box.of(raw);
                int y = Math.max(min,b.y()), top = Math.min(max,b.top());
                if (y<=top) bounds.add(new Work.Box(b.x(),y,b.z(),b.east(),top,b.south()));
            }
            if (bounds.isEmpty()) throw new IllegalArgumentException("No selected blocks in height range");
            var size = op.getAsJsonArray("phaseSize");
            var phases = Work.plan(bounds,List.of(),size==null?4:size.get(0).getAsInt(),size==null?4:size.get(1).getAsInt());
            if (phases.size()+p.tasks.size()>4096) throw new IllegalArgumentException("Too many phases");
            List<String> blocks = new ArrayList<>();
            if (kind==ProjectTask.Kind.MINE || kind==ProjectTask.Kind.STRIP_MINE) {
                for (var id : op.getAsJsonArray("blocks")) blocks.add(id.getAsString());
                if (blocks.isEmpty()) throw new IllegalArgumentException("Missing mining targets");
            } else if (op.has("blocks")) throw new IllegalArgumentException("Use mine() for selective mining");
            int from = p.tasks.size();
            PhaseTasks.append(p,kind,kind+" "+area,phases,blocks);
            if (op.has("preserve")) {
                if (kind!=ProjectTask.Kind.CLEAR_AREA) throw new IllegalArgumentException("Only excavation supports preserve");
                for (var block : op.getAsJsonArray("preserve")) {
                    String id = block.getAsString();
                    if (QueueMod.projectResolveItem(id)==null) throw new IllegalArgumentException("Unknown protected block "+id);
                    for (int i=from;i<p.tasks.size();i++) p.tasks.get(i).preserve.add(id);
                }
            }
        }
        if (p.tasks.isEmpty()) throw new IllegalArgumentException("Empty job");
        return p;
    }
    private static void keys(JsonObject object,String... accepted) {
        var keys = Set.of(accepted);
        for (var key : object.keySet()) if (!keys.contains(key))
            throw new IllegalArgumentException("Unsupported option: "+key);
    }
}

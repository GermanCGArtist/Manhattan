package dev.manhattan;

import dev.manhattan.jobs.Work;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import java.util.*;

/** Authoring model. Each chunk retains the exact clipped cuboids; no bounding-box merges. */
final class PhaseDraft {
    record Part(String name, Work.Phase phase) {
        List<int[]> bounds() {
            return phase.chunks().stream().flatMap(c->c.pieces().stream()).map(Work.Box::bounds).toList();
        }
    }
    String title="", base="", targets="minecraft:stone", preserve="", fill="minecraft:dirt";
    String tag="", dimension="";
    /** For a build job: schematic names as in {@link ProjectTask#placement}. */
    String placement="";
    ProjectTask.Kind kind=ProjectTask.Kind.CLEAR_AREA;
    int width=4, depth=4, workers=2;
    boolean dump, pickup, barrier;
    List<Part> parts=List.of();
    private transient Deque<List<Part>> history;

    void change(List<Part> next) {
        if (next.size()>4096) throw new IllegalArgumentException("Limit is 4096 phases. Use larger sections.");
        if (history==null) history=new ArrayDeque<>();
        if (history.size()==12) history.removeFirst();
        history.addLast(parts);
        parts=List.copyOf(next);
    }
    boolean undo() {
        if (history==null || history.isEmpty()) return false;
        parts=history.removeLast();
        return true;
    }
    void generate(List<Work.Box> boxes, List<Work.Box> exclusions) {
        List<Part> next=new ArrayList<>();
        for (var phase:Work.plan(boxes,exclusions,width,depth))
            next.add(new Part("Section "+(next.size()+1),phase));
        if (next.isEmpty()) throw new IllegalArgumentException("No blocks remain in this selection.");
        change(next);
    }
    List<Work.Box> boxes() {
        return parts.stream().flatMap(p->p.phase.chunks().stream()).flatMap(c->c.pieces().stream()).toList();
    }
    void edit(Set<Integer> selection,String command,String name) {
        if (selection.isEmpty()) throw new IllegalArgumentException("Select a section on the map first.");
        var next=new ArrayList<Part>();
        var merged=new ArrayList<Work.Chunk>();
        if (command.equals("Merge")) {
            if (selection.size()<2) throw new IllegalArgumentException("Choose two or more sections.");
            for (int i=0;i<parts.size();i++) if (selection.contains(i)) merged.addAll(parts.get(i).phase.chunks());
        }
        for (int i=0;i<parts.size();i++) {
            Part part=parts.get(i);
            if (!selection.contains(i)) { next.add(part); continue; }
            switch (command) {
                case "Merge" -> {
                    if (!merged.isEmpty()) {
                        next.add(new Part(part.name,new Work.Phase(merged.getFirst().position(),merged)));
                        merged.clear();
                    }
                }
                case "Split" -> {
                    int n=0;
                    for (var chunk:part.phase.chunks())
                        next.add(new Part(part.name+"."+(++n),new Work.Phase(chunk.position(),List.of(chunk))));
                }
                case "Rename" -> {
                    if (name.isBlank() || selection.size()!=1) throw new IllegalArgumentException("Name a single section.");
                    next.add(new Part(name.trim(),part.phase));
                }
                case "Exclude" -> {}
                default -> throw new IllegalArgumentException("Unknown phase action");
            }
        }
        change(next);
    }
    static List<String> ids(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s->!s.isEmpty()).distinct().toList();
    }
    void append(Project project) {
        if (kind==ProjectTask.Kind.SCHEM_BUILD) {
            if (placement.isBlank() || title.isBlank()) throw new IllegalArgumentException("A name and a schematic are required.");
            var ids=new HashSet<String>();
            for (var t:project.tasks) ids.add(t.id);
            int n=project.tasks.size()+1;
            while (ids.contains("t"+n)) n++;
            var build=new ProjectTask("t"+n,title.trim(),kind);
            build.placement=placement.trim();
            build.dumpAfter=dump;
            if (barrier) build.waitForPrevious=true;
            project.tasks.add(build);
            return;
        }
        if (parts.isEmpty() || title.isBlank()) throw new IllegalArgumentException("A name and working area are required.");
        int start=project.tasks.size();
        PhaseTasks.append(project,kind,title.trim(),parts.stream().map(Part::phase).toList(),ids(targets));
        for (int i=0;start+i<project.tasks.size();i++) {
            var t=project.tasks.get(start+i);
            t.label=kind==ProjectTask.Kind.STRIP_MINE?title.trim():title.trim()+" / "+parts.get(i).name;
            t.pickupAfter=pickup;
            t.dumpAfter=dump;
            if (kind==ProjectTask.Kind.FILL_WATER) t.block=fill.trim();
            if (kind==ProjectTask.Kind.CLEAR_AREA) t.preserve.addAll(ids(preserve));
            if (barrier) for (var before:project.tasks.subList(0,start))
                if (before.enabled && !t.requiresDone.contains(before.id)) t.requiresDone.add(before.id);
        }
    }
}

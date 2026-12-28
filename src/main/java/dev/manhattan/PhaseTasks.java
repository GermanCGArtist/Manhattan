package dev.manhattan;

import dev.manhattan.jobs.Work;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import java.util.*;

final class PhaseTasks {
    static void append(Project owner, ProjectTask.Kind kind, String label, List<Work.Phase> phases, List<String> mine) {
        int n=0;
        if (kind==ProjectTask.Kind.STRIP_MINE) {
            // one mine, not one for every section of the map
            var pieces = phases.stream().flatMap(p->p.chunks().stream()).flatMap(c->c.pieces().stream()).map(Work.Box::bounds).toList();
            var boxes = dev.manhattan.jobs.Tunnels.merge(pieces).stream().map(Work.Box::of).toList();
            phases = List.of(new Work.Phase(new Work.Tile(0,0), List.of(new Work.Chunk(new Work.Tile(0,0), boxes))));
        }
        String job = UUID.randomUUID().toString();
        var earlierTasks = List.copyOf(owner.tasks);
        for (var phase : phases) {
            String id = "phase_"+job+"_"+(++n);
            var task = new ProjectTask(id,label+" / "+n,kind);
            task.areaName = id;
            task.operationId = job;
            task.waitForPrevious = false;
            for (ProjectTask before : earlierTasks) {
                if (!before.enabled || job.equals(before.operationId)) continue;
                var earlier = owner.places.areas.get(before.areaName);
                if (earlier == null || earlier.isEmpty() || before.expand != 0 ||
                        earlier.stream().map(Work.Box::of).anyMatch(a -> phase.chunks().stream()
                                .anyMatch(c -> c.pieces().stream().anyMatch(a::overlapsXZ)))) {
                    task.requiresDone.add(before.id);
                }
            }
            task.errorPolicy = ProjectTask.ErrorPolicy.SKIP;
            if (kind==ProjectTask.Kind.MINE || kind==ProjectTask.Kind.STRIP_MINE) task.mineBlocks.addAll(mine);
            owner.places.areas.put(id,phase.chunks().stream().flatMap(c->c.pieces().stream())
                    .map(Work.Box::bounds).toList());
            owner.tasks.add(task);
        }
    }
}

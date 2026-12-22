package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetProtocol;
import dev.manhattan.project.GameProjectRuntime;
import dev.manhattan.project.Project;
import dev.manhattan.project.ProjectTask;
import dev.manhattan.project.TaskQueue;
import imgui.ImGui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** What the Monitor page can do about the running work: pause, retry what failed, and see the other bots. */
final class MonitorActions {
    private MonitorActions() {}

    static void togglePause() {
        boolean pause = !PauseWatch.isPaused();
        PauseWatch.setPaused(pause);
        GameProjectRuntime rt = GameProjectRuntime.instance();
        if (!rt.running()) return;
        if (pause) rt.scheduler().pause();
        else rt.scheduler().resume();
    }

    /** The steps of the open job that failed or were put off. */
    static List<ProjectTask> failedSteps() {
        List<ProjectTask> out = new ArrayList<>();
        GameProjectRuntime rt = GameProjectRuntime.instance();
        Project p = rt.activeProject();
        if (p == null || p.tasks == null) return out;
        for (ProjectTask t : p.tasks) {
            if (t == null || t.id == null) continue;
            TaskQueue.TaskLedger.State st = rt.taskState(t.id);
            if (st == TaskQueue.TaskLedger.State.FAILED || st == TaskQueue.TaskLedger.State.DEFERRED) out.add(t);
        }
        return out;
    }

    static int retryFailed() {
        List<ProjectTask> failed = failedSteps();
        for (ProjectTask t : failed) GameProjectRuntime.instance().retryTask(t.id);
        return failed.size();
    }

    /** "Retry failed" with the number of failed steps; nothing while none failed. */
    static void retryRow() {
        int n = failedSteps().size();
        if (n == 0) return;
        Ui.gap(4f);
        if (Ui.button("Retry " + n + " failed step" + (n == 1 ? "" : "s") + "##monRetry", Ui.NORMAL)) retryFailed();
    }

    static void bots() {
        FleetClient fc = FleetClient.instance();
        FleetProtocol.FleetSnapshot snap = fc.isConnected() ? fc.snapshot() : null;
        if (snap == null || snap.bots == null || snap.bots.isEmpty()) {
            Ui.note("No fleet server here: only this bot works.");
            return;
        }
        for (FleetProtocol.BotInfo b : snap.bots) {
            if (!b.online || !FleetPanel.isWorker(b)) continue;
            boolean working = b.activeChunkKey != null && !b.activeChunkKey.isBlank();
            UiTheme.textColored(b.inDanger ? UiTheme.ERR : working ? UiTheme.OK : UiTheme.WARN, b.name);
            ImGui.sameLine(0f, 8f * Ui.s());
            String what = working ? (b.step == null || b.step.isBlank() ? b.activeChunkKey : b.step)
                    : b.held ? "held" : b.idleReason == null || b.idleReason.isBlank() ? "idle" : b.idleReason;
            UiTheme.textColored(UiTheme.DIM, Widgets.fit(what, ImGui.getContentRegionAvailX()));
            Ui.tooltip(what + String.format(Locale.ROOT, "%nHealth %.0f, food %d, %d free slots", b.health, b.food, b.freeSlots));
        }
    }
}

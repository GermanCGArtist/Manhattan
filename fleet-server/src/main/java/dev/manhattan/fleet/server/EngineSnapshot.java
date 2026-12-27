package dev.manhattan.fleet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Collection;

/**
 * The fleet snapshot for Engine bots: {@code {"jobs":[{"jobId","status"}]}}, all an Engine reads of the full one. It is
 * sent when it changes and every {@link #REPEAT_TICKS} as a safety net.
 */
final class EngineSnapshot {
    static final int REPEAT_TICKS = 200;

    private JsonObject sent;
    private int ticks;

    static JsonObject of(Collection<FleetModels.FleetJob> jobs) {
        JsonArray list = new JsonArray();
        for (FleetModels.FleetJob job : jobs) {
            JsonObject o = new JsonObject();
            o.addProperty("jobId", job.jobId);
            o.addProperty("status", job.status.name());
            list.add(o);
        }
        JsonObject body = new JsonObject();
        body.add("jobs", list);
        return body;
    }

    /** The next look sends it whatever it says: a bot joined with a state the others may not have been sent. */
    void sendNext() {
        sent = null;
    }

    /** The body to send now, or null. {@code passed} is the number of ticks since the last look. */
    JsonObject due(Collection<FleetModels.FleetJob> jobs, int passed) {
        ticks += passed;
        JsonObject now = of(jobs);
        if (now.equals(sent) && ticks < REPEAT_TICKS) return null;
        sent = now;
        ticks = 0;
        return now;
    }
}

package dev.manhattan.fleet;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The leases this bot has reported but the server has not acknowledged yet. A lease for one of them that arrives
 * meanwhile is a late copy (the answer to a claim sent before the report) and is dropped.
 *
 * <p>Once the server acknowledges the report, a lease for that chunk is real again: the server only sends one if it
 * still counts the chunk as this bot's. B2 Los2, 2026-12-05: the job was cancelled and added again, its chunks kept
 * their keys and started at epoch 1 again, and the bot dropped every lease it had reported under the old job. The
 * server re-sent the lease on each claim (renewing it), so the bot stood still for good while the panel said WORKING.
 * The job id is part of the key for the same reason.
 */
public final class ReportedLeases {
    private final int capacity;
    /** "jobId|chunkKey#epoch" -> outbox message id of its report, oldest first. */
    private final LinkedHashMap<String, String> unacked = new LinkedHashMap<>();

    public ReportedLeases(int capacity) {
        this.capacity = Math.max(1, capacity);
    }

    static String key(String jobId, String chunkKey, long epoch) {
        return (jobId == null ? "" : jobId) + "|" + chunkKey + "#" + epoch;
    }

    public synchronized void reported(String jobId, String chunkKey, long epoch, String msgId) {
        String k = key(jobId, chunkKey, epoch);
        unacked.remove(k);
        unacked.put(k, msgId == null ? "" : msgId);
        while (unacked.size() > capacity) {
            Iterator<String> it = unacked.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    /** The server answered the report (accepted or not): leases for that chunk count again. */
    public synchronized void acked(String msgId) {
        if (msgId == null || msgId.isEmpty()) return;
        unacked.entrySet().removeIf(e -> msgId.equals(e.getValue()));
    }

    public synchronized boolean isLateCopy(String jobId, String chunkKey, long epoch) {
        return unacked.containsKey(key(jobId, chunkKey, epoch));
    }

    public synchronized int size() {
        return unacked.size();
    }

    synchronized Map<String, String> snapshot() {
        return new LinkedHashMap<>(unacked);
    }
}

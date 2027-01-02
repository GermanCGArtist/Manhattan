package dev.manhattan;

import dev.harlem.draw.RoadDraft;
import dev.harlem.model.RoadDb.P;
import dev.harlem.model.RoadDb.Road;
import dev.midtown.api.EngineSelector;
import dev.midtown.api.EngineStatus;
import dev.midtown.api.GoalSpec;
import dev.midtown.api.PathEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * Sends this player's own bot along a drawn line before it is published, and notes where it could not walk or was slow.
 * It walks from one place to the next and never breaks or places a block; a place it cannot reach is noted and skipped.
 */
final class RoadTestRide {
    private static final RoadTestRide INSTANCE = new RoadTestRide();

    static RoadTestRide get() {
        return INSTANCE;
    }

    /** One place of trouble. */
    record Trouble(P at, String text) {}

    /** Blocks between two goals. */
    private static final double STEP = 16;
    /** A sprinting bot needs about 4 ticks a block; over this it was held up. */
    private static final double SLOW = 10;

    private boolean active;
    private String roadId = "", name = "";
    private List<P> goals = List.of();
    private int next, ticks;
    private P from;
    private boolean savedBreak, savedPlace;
    private final List<Trouble> trouble = new ArrayList<>();

    private RoadTestRide() {}

    boolean active() {
        return active;
    }

    List<Trouble> trouble() {
        return trouble;
    }

    void clear() {
        trouble.clear();
    }

    /** What the last ride was along. */
    String roadId() {
        return roadId;
    }

    String line() {
        return active ? "Test ride on " + name + ": " + next + " / " + goals.size() + (trouble.isEmpty() ? "" : ", " + trouble.size() + " problems") + "   /roads ride stop" : null;
    }

    /** Starts at the nearer end, or against the line only when it is not one-way. Returns a message. */
    String start(Road r, String line, boolean oneWay) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return "Not in a world.";
        if (QueueMod.runner.running()) return "A script is running. Stop it first.";
        if (!RoadDrafts.dimension().equals(r.dimension)) return r.name + " is in another dimension.";
        List<P> pts = new ArrayList<>(RoadDraft.points(r, line));
        if (pts.size() < 2) return r.name + " has no line yet.";
        BlockPos b = mc.player.blockPosition();
        P me = new P(b.getX(), b.getY(), b.getZ());
        if (!oneWay && me.dist(pts.get(pts.size() - 1)) < me.dist(pts.get(0))) java.util.Collections.reverse(pts);
        List<P> out = new ArrayList<>();
        out.add(pts.get(0));
        for (int i = 0; i + 1 < pts.size(); i++) {
            P p = pts.get(i), q = pts.get(i + 1);
            int n = (int) Math.ceil(p.dist(q) / STEP);
            for (int k = 1; k <= n; k++) {
                double t = (double) k / n;
                out.add(new P((int) Math.round(p.x() + t * (q.x() - p.x())), (int) Math.round(p.y() + t * (q.y() - p.y())), (int) Math.round(p.z() + t * (q.z() - p.z()))));
            }
        }
        if (active) stop();
        PathEngine e = EngineSelector.current();
        e.cancel();
        savedBreak = e.allowBreak();
        savedPlace = e.allowPlace();
        e.setAllowBreak(false);
        e.setAllowPlace(false);
        trouble.clear();
        goals = out;
        next = 0;
        roadId = r.id;
        name = r.name;
        active = true;
        go(e);
        return "Test ride on " + r.name + " started. /roads ride stop ends it.";
    }

    String stop() {
        if (!active) return "No test ride is running.";
        PathEngine e = EngineSelector.current();
        e.cancel();
        end(e);
        return "Test ride stopped at " + next + " of " + goals.size() + ", " + trouble.size() + " problems.";
    }

    private void end(PathEngine e) {
        e.setAllowBreak(savedBreak);
        e.setAllowPlace(savedPlace);
        active = false;
    }

    private void go(PathEngine e) {
        ticks = 0;
        BlockPos b = Minecraft.getInstance().player.blockPosition();
        from = new P(b.getX(), b.getY(), b.getZ());
        P g = goals.get(next);
        e.goToDirect(GoalSpec.near(new BlockPos(g.x(), g.y(), g.z()), 1));
    }

    void tick(Minecraft mc) {
        if (!active) return;
        PathEngine e = EngineSelector.current();
        if (mc.player == null || mc.level == null) {
            end(e);
            return;
        }
        ticks++;
        P g = goals.get(next);
        BlockPos b = mc.player.blockPosition();
        P me = new P(b.getX(), b.getY(), b.getZ());
        EngineStatus st = e.rawStatus();
        boolean there = me.dist(g) <= 2;
        double far = Math.max(4, from.dist(g));
        boolean gaveUp = !there && ticks > 10 && (st == EngineStatus.FAILED || st == EngineStatus.IDLE || st == EngineStatus.DONE);
        if (!there && !gaveUp && ticks < 200 + far * SLOW * 3) return;
        if (!there) trouble.add(new Trouble(g, "Could not get here from " + me.text() + "."));
        else if (next > 0 && ticks > 40 + far * SLOW) trouble.add(new Trouble(g, "Slow: " + Math.round(ticks / 20.0) + " s for " + Math.round(far) + " blocks."));
        if (++next < goals.size()) {
            go(e);
            return;
        }
        e.cancel();
        end(e);
        Util.msg("Test ride on " + name + " done: " + (trouble.isEmpty() ? "no problems." : trouble.size() + " problems, marked in the world and listed in /roads."));
    }
}

package dev.survivalkit;

import dev.midtown.api.EngineSelector;
import dev.midtown.api.GoalSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;

import static dev.survivalkit.Config.cfg;

/**
 * Walks to a bed and clicks it once so the server makes it the respawn point (a fleet bot taking a job: a death then
 * respawns at the job's camp, not at an old base or the world spawn hundreds of blocks away).
 *
 * <p>The server sets the respawn point before it checks the time, so a daytime click works: it answers "Respawn
 * point set" (only when the point changed) and then "You can sleep only at night". Either answer, "monsters
 * nearby", or falling asleep means the bed is the respawn point now (checked against ServerPlayer.startSleepInBed in
 * 26.3). A bot that falls asleep is woken again at once.
 */
final class SpawnProcess {
    private enum State { IDLE, PATHING, CLICKING }

    private static final int MIN_PATH_TIMEOUT = 20 * 90;
    private static final int CLICK_EVERY = 15;
    private static final int MAX_CLICKS = 5;

    private State state = State.IDLE;
    private BlockPos bed;
    private int timer, clicks, pathTimeout;
    /** The last outcome: null while running or idle, "" when the bed is the respawn point, else why not. */
    private String result;
    private volatile String lastKey;
    private Boolean breakBefore;

    boolean busy() {
        return state != State.IDLE;
    }

    String result() {
        return result;
    }

    /** Starts the trip; returns null when started, else why not. */
    String start(int[] pos) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return "not in a world";
        if (mc.level.dimension() != Level.OVERWORLD) return "not in the overworld (a bed explodes elsewhere)";
        BlockPos bp = Util.pos(pos);
        if (bp == null) return "no bed";
        if (busy()) return null;
        bed = bp;
        timer = 0;
        clicks = 0;
        result = null;
        lastKey = null;
        double dist = Math.sqrt(bed.distSqr(p.blockPosition()));
        pathTimeout = (int) Math.max(MIN_PATH_TIMEOUT, (dist * cfg.ticksPerBlock) * 2 + 400);
        if (breakBefore == null) breakBefore = dev.buildtools.Api.setOwnBreak(false);
        state = State.PATHING;
        Util.msg("Setting the respawn point at the job's bed " + bed.toShortString() + " (" + Math.round(dist) + " blocks away).");
        EngineSelector.current().goTo(GoalSpec.near(bed, 1));
        return null;
    }

    void stop() {
        if (state != State.IDLE) EngineSelector.current().cancel();
        finish("stopped");
    }

    /** Server answers to a bed click, by translation key (system chat and action bar). */
    void onGameMessage(Component message) {
        if (message != null && message.getContents() instanceof TranslatableContents t) {
            String key = t.getKey();
            if (key.startsWith("block.minecraft.bed.") || key.equals("block.minecraft.set_spawn")
                    || key.equals("block.minecraft.spawn.not_valid")) {
                lastKey = key;
            }
            // A respawn somewhere else because the bed is gone: the record no longer holds.
            if (key.equals("block.minecraft.spawn.not_valid")) {
                cfg.spawnBed = null;
                cfg.spawnServer = null;
                Config.save();
            }
        }
    }

    void tick() {
        if (state == State.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || mc.level == null) { finish("left the world"); return; }
        timer++;
        switch (state) {
            case PATHING -> {
                if (timer > pathTimeout) { EngineSelector.current().cancel(); finish("could not reach the bed"); return; }
                if (BedWatch.gone(mc, p, bed)) { EngineSelector.current().cancel(); finish("there is no bed at " + bed.toShortString()); return; }
                if (Math.sqrt(bed.distSqr(p.blockPosition())) <= 2.5) {
                    EngineSelector.current().cancel();
                    state = State.CLICKING;
                    timer = 0;
                    return;
                }
                if (!EngineSelector.current().isBusy()) EngineSelector.current().goTo(GoalSpec.near(bed, 1));
            }
            case CLICKING -> {
                String key = lastKey;
                if (p.isSleeping() || "block.minecraft.set_spawn".equals(key) || "block.minecraft.bed.no_sleep".equals(key)
                        || "block.minecraft.bed.not_safe".equals(key)) {
                    if (p.isSleeping() && p.connection != null) {
                        p.connection.send(new ServerboundPlayerCommandPacket(p, ServerboundPlayerCommandPacket.Action.STOP_SLEEPING));
                    }
                    cfg.spawnBed = new int[]{bed.getX(), bed.getY(), bed.getZ()};
                    cfg.spawnServer = serverId(mc);
                    Config.save();
                    Util.msg("Respawn point set at the bed " + bed.toShortString() + ".");
                    finish("");
                    return;
                }
                if ("block.minecraft.bed.obstructed".equals(key) || "block.minecraft.bed.occupied".equals(key)) {
                    finish(key.endsWith("obstructed") ? "the bed is obstructed" : "the bed is occupied");
                    return;
                }
                if ("block.minecraft.bed.too_far_away".equals(key)) {
                    lastKey = null;
                    state = State.PATHING;
                    timer = 0;
                    EngineSelector.current().goTo(GoalSpec.near(bed, 0));
                    return;
                }
                if (timer % CLICK_EVERY == 1) {
                    if (clicks++ >= MAX_CLICKS) { finish("the server did not answer the bed click"); return; }
                    Util.readyToOpen(p);
                    BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(bed), Direction.UP, bed, false);
                    mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
                }
            }
            default -> { }
        }
    }

    private void finish(String why) {
        if (state != State.IDLE && why != null && !why.isEmpty()) {
            Util.msg("Could not set the respawn point" + (bed != null ? " at " + bed.toShortString() : "") + ": " + why + ".");
        }
        state = State.IDLE;
        result = why;
        if (breakBefore != null) {
            boolean prev = breakBefore;
            breakBefore = null;
            dev.buildtools.Api.setOwnBreak(prev);
        }
    }

    /** True when the last confirmed respawn point on this server is this bed. */
    static boolean isSpawnAt(int[] pos) {
        if (pos == null || pos.length != 3 || cfg.spawnBed == null) return false;
        return Arrays.equals(cfg.spawnBed, pos) && serverId(Minecraft.getInstance()).equals(cfg.spawnServer);
    }

    static String serverId(Minecraft mc) {
        if (mc == null) return "";
        var server = mc.getCurrentServer();
        if (server != null) return "server:" + server.ip;
        var sp = mc.getSingleplayerServer();
        if (sp != null) return "world:" + sp.getWorldData().getLevelName();
        return "";
    }
}

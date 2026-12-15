package dev.manhattan;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static dev.manhattan.Config.cfg;

/**
 * Things the script waits for. The game thread makes one, calls start(), then tick() every game tick until done.
 * When an "on" block or a respawn interrupts, suspend() is called and later resume() (by default: cancel, then
 * start again from scratch, which is right for Midtown tasks that look at the world afresh).
 */
final class Actions {
    private Actions() {}

    abstract static class Action {
        boolean done;
        String error;     // set = the script gets an error at that line (try/catch can catch it)
        Object result;
        int ticks;        // ticks since start (for the timeout)
        Estimate estimate = new Estimate();

        abstract void start();

        abstract void tick();

        void cancel() {}

        void suspend() { cancel(); }

        void resume() {
            done = false;
            ticks = 0;
            start();
        }

        /** Whether the general timeout (timeout(seconds) in the script) applies. */
        boolean timed() { return true; }

        /** The stall check: true while it should count (Midtown is busy). */
        boolean stalled() { return false; }

        void finish(Object result) {
            this.result = result;
            done = true;
        }

        void fail(String why) {
            error = why;
            done = true;
        }
    }

    /** Explicit single-column work, independent of movement path permissions. */
    static final class Pillar extends Action {
        private static final String OWNER = "manhattan-pillar";
        private final BlockPos top;
        private BlockPos next;
        private WorkBoundary boundary;
        private int wait;

        private final java.util.function.Predicate<net.minecraft.world.item.ItemStack> suitable;

        Pillar(BlockPos top) { this(top, null); }
        Pillar(BlockPos top, java.util.function.Predicate<net.minecraft.world.item.ItemStack> suitable) {
            this.top = top;
            this.suitable = suitable;
        }

        void start() {
            var mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null || dev.manhattan.fleet.FleetClient.instance().isWorkerActive()) {
                fail("Pillaring requires a local player.");
                return;
            }
            next = mc.player.blockPosition();
            if (next.getX() != top.getX() || next.getZ() != top.getZ() || next.getY() > top.getY()
                    || top.getY() > mc.level.getMaxY() - 1) {
                fail("Stand directly below the pillar target.");
                return;
            }
            if (next.equals(top)) { finish(true); return; }
            boundary = new WorkBoundary(java.util.List.of(new int[]{next.getX(),next.getY(),next.getZ(),
                    top.getX(),top.getY()-1,top.getZ()}), pos -> pos.equals(next),
                    dev.manhattan.jobs.Work.Action.PLACE);
            wait = 0;
        }

        void tick() {
            var mc = Minecraft.getInstance();
            var player = mc.player;
            if (player == null || mc.level == null || ++wait > 80
                    || player.getBlockX() != top.getX() || player.getBlockZ() != top.getZ()) {
                cancel();
                fail("Lost the pillar or could not place the next block.");
                return;
            }
            if (next.equals(top)) {
                cancel();
                if (player.onGround() && player.blockPosition().equals(top)) finish(true);
                return;
            }
            if (!dev.midtown.body.BodyController.INSTANCE.acquire(mc, OWNER)) return;
            // A player stopped at the edge can clip an overhang on the
            // next jump. Centre on the footing before leaving the ground.
            if (player.onGround()) {
                double dx = next.getX() + 0.5 - player.getX(), dz = next.getZ() + 0.5 - player.getZ();
                if (dx * dx + dz * dz > 0.025) {
                    player.setYRot(dev.midtown.body.BodyController.yawTo(dx, dz));
                    dev.midtown.body.BodyController.INSTANCE.setMovementKeys(mc, true, false, false, false, false, false, false);
                    return;
                }
                dev.midtown.body.BodyController.INSTANCE.clearMovementKeys(mc);
                if (player.getDeltaMovement().horizontalDistanceSqr() > 0.0009) return;
            }
            dev.midtown.body.BodyController.INSTANCE.setMovementKeys(mc, false, false, false, false, true, false, false);
            if (player.getY() < next.getY() + 1.0) return;
            boundary.run(() -> {
                if (mc.level.getBlockState(next).isAir()
                        && (suitable == null ? dev.midtown.body.HotbarController.selectExpendableBlock(mc, player)
                        : dev.midtown.body.HotbarController.selectItem(mc, player, suitable))
                        && WorkBoundary.permits(next, dev.manhattan.jobs.Work.Action.PLACE)
                        && dev.midtown.body.BodyController.INSTANCE.placePillarBlock(mc, player, next)
                        && !mc.level.getBlockState(next).canBeReplaced()) {
                    next = next.above();
                    wait = 0;
                }
            });
        }

        void cancel() {
            dev.midtown.body.BodyController.INSTANCE.releaseIfOwner(Minecraft.getInstance(), OWNER);
        }
    }

    // ------------------------------------------------------------------ done on the game thread at once

    /** A function that changes the game (a message, a setting, the selection ...): run by the game thread, then on. */
    static final class Now extends Action {
        private final java.util.function.Supplier<Object> body;

        Now(java.util.function.Supplier<Object> body) {
            this.body = body;
            this.estimate = new Estimate();
        }

        void start() {
            try {
                finish(body.get());
            } catch (Values.ScriptError e) {
                fail(e.getMessage());
            }
        }

        void tick() {}

        @Override void suspend() {}

        @Override void resume() {}

        @Override boolean timed() { return false; }
    }

    // ------------------------------------------------------------------ waiting

    static final class Wait extends Action {
        private int left;

        Wait(double seconds) {
            left = Math.max(1, (int) Math.round(seconds * 20));
            estimate = Estimate.time(left);
        }

        void start() {}

        void tick() {
            if (--left <= 0) finish(null);
        }

        @Override void suspend() {}            // the time spent in the "on" block counts as waited

        @Override void resume() {}

        @Override boolean timed() { return false; }
    }

    // ------------------------------------------------------------------ Midtown

    /** A Midtown command; done when Midtown has been idle for 2 seconds. Stuck tasks are restarted, then skipped. */
    static class MidtownCommand extends Action {
        private static final int START_WAIT = 2;
        private static final int KICK_TICKS = 20 * 60 * 3;
        private static final int MAX_KICKS = 3;
        private static final int IDLE_DONE = 6;

        final String command;
        private int sinceStart, idle, noProgress, still, kicks, gotoRetries;

        private boolean nearGotoTarget() {
            var p = Minecraft.getInstance().player;
            if (p == null || command == null) return true;
            try {
                String[] w = Util.normalize(command).trim().split("\\s+");
                if (w.length >= 4) {
                    double dx = p.getX() - (Integer.parseInt(w[1]) + 0.5), dz = p.getZ() - (Integer.parseInt(w[3]) + 0.5);
                    return dx * dx + dz * dz <= 2.25 && Math.abs(p.getY() - Integer.parseInt(w[2])) <= 1.5;
                }
                if (w.length == 3) {
                    double dx = p.getX() - (Integer.parseInt(w[1]) + 0.5), dz = p.getZ() - (Integer.parseInt(w[2]) + 0.5);
                    return dx * dx + dz * dz <= 2.25;
                }
            } catch (RuntimeException e) {
                return true;
            }
            return true;
        }
        private double ax, ay, az;
        private boolean anchored;
        private boolean wasBusyOnSuspend;

        /** How many idle ticks to wait after Midtown reaches DONE/FAILED before finishing. */
        protected int terminalSettleTicks() {
            return 2;
        }

        /** Whether this came from a literal "#cmd" line in a script (the only case that is deprecated). */
        private final boolean legacy;

        /** Used by the native script functions (goto(), mine(), clear_trees() ...): no deprecation warning. */
        MidtownCommand(String command) {
            this(command, false);
        }

        /** A literal "#cmd" line typed in a script: runs the same, but warns that it is deprecated. */
        static MidtownCommand legacy(String command) {
            return new MidtownCommand(command, true);
        }

        private MidtownCommand(String command, boolean legacy) {
            this(command, legacy, Estimate.of(command));
        }

        protected MidtownCommand(String label, Estimate estimate) {
            this(label, false, estimate);
        }

        private MidtownCommand(String command, boolean legacy, Estimate estimate) {
            this.command = command;
            this.legacy = legacy;
            this.estimate = estimate != null ? estimate : new Estimate();
        }

        protected boolean dispatch(boolean warnLegacy) {
            return execute(command, warnLegacy);
        }

        protected String displayName() {
            return "'#" + command + "'";
        }

        void start() {
            sinceStart = 0;
            idle = 0;
            noProgress = 0;
            still = 0;
            anchored = false;
            wasBusyOnSuspend = false;
            if (!dispatch(legacy)) fail("Midtown did not accept " + displayName() + " (check the spelling).");
        }

        static boolean execute(String command, boolean warnLegacy) {
            try {
                String norm = Util.normalize(command);
                String trimmed = norm.trim();
                if (trimmed.isEmpty()) return false;
                String[] parts = trimmed.split("\\s+");
                String cmd = parts[0].toLowerCase();
                var engine = dev.midtown.api.EngineSelector.current();
                if (warnLegacy) Util.warn("shim-" + cmd,"Legacy '#" + cmd + "' command is deprecated; use native script functions (goto(), mine(), ...).");
                switch (cmd) {
                    case "goto" -> {
                        if (parts.length >= 4) {
                            int x = Integer.parseInt(parts[1]);
                            int y = Integer.parseInt(parts[2]);
                            int z = Integer.parseInt(parts[3]);
                            engine.goTo(dev.midtown.api.GoalSpec.exact(new net.minecraft.core.BlockPos(x, y, z)));
                            return true;
                        }
                        if (parts.length >= 3) {
                            int x = Integer.parseInt(parts[1]);
                            int z = Integer.parseInt(parts[2]);
                            engine.goTo(dev.midtown.api.GoalSpec.xz(x, z));
                            return true;
                        }
                        return false;
                    }
                    case "mine" -> {
                        if (parts.length < 2) return false;
                        String[] targets = java.util.Arrays.copyOfRange(parts, 1, parts.length);
                        engine.mine(dev.midtown.api.BlockFilter.ofNames(targets));
                        return true;
                    }
                    case "stop", "cancel" -> {
                        engine.cancel();
                        return true;
                    }
                    case "p", "pause" -> {
                        PauseWatch.handleCommand("pause");
                        engine.pause();
                        return true;
                    }
                    case "r", "resume", "unpause" -> {
                        PauseWatch.handleCommand("resume");
                        engine.resume();
                        return true;
                    }
                    case "set" -> {
                        if (parts.length >= 3) {
                            return engine.setSetting(parts[1], parts[2]);
                        }
                        return false;
                    }
                    case "sel", "selection" -> {
                        if (parts.length < 2) return false;
                        String sub = parts[1].toLowerCase();
                        if (sub.equals("clear") || sub.equals("c") || sub.equals("clearall")) {
                            Areas.clearSelection();
                            return true;
                        }
                        if (sub.equals("ca") || sub.equals("cleararea")) {
                            return QueueMod.clear.begin() == null;
                        }
                        if (sub.equals("pos1") || sub.equals("1") || sub.equals("p1")) {
                            net.minecraft.core.BlockPos p = parts.length >= 5
                                    ? new net.minecraft.core.BlockPos(Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), Integer.parseInt(parts[4]))
                                    : Minecraft.getInstance().player.blockPosition();
                            Areas.setPos1(p);
                            return true;
                        }
                        if (sub.equals("pos2") || sub.equals("2") || sub.equals("p2")) {
                            net.minecraft.core.BlockPos p = parts.length >= 5
                                    ? new net.minecraft.core.BlockPos(Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), Integer.parseInt(parts[4]))
                                    : Minecraft.getInstance().player.blockPosition();
                            Areas.setPos2(p);
                            return true;
                        }
                        if (sub.equals("set") && parts.length >= 8) {
                            net.minecraft.core.BlockPos a = new net.minecraft.core.BlockPos(Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), Integer.parseInt(parts[4]));
                            net.minecraft.core.BlockPos b = new net.minecraft.core.BlockPos(Integer.parseInt(parts[5]), Integer.parseInt(parts[6]), Integer.parseInt(parts[7]));
                            Areas.setSingleBox(a, b);
                            return true;
                        }
                        if (sub.equals("replace") && parts.length >= 4) {
                            String to = parts[parts.length - 1].toLowerCase();
                            if (!to.equals("air") && !to.equals("minecraft:air")) return false;
                            java.util.List<int[]> boxes = Areas.read();
                            if (boxes.isEmpty()) return false;
                            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
                            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
                            for (int[] b : boxes) {
                                minX = Math.min(minX, b[0]); minY = Math.min(minY, b[1]); minZ = Math.min(minZ, b[2]);
                                maxX = Math.max(maxX, b[3]); maxY = Math.max(maxY, b[4]); maxZ = Math.max(maxZ, b[5]);
                            }
                            String[] from = java.util.Arrays.copyOfRange(parts, 2, parts.length - 1);
                            engine.mine(dev.midtown.api.BlockFilter.ofNames(from),
                                    dev.midtown.api.Area.of(minX, minY, minZ, maxX, maxY, maxZ));
                            return true;
                        }
                        return false;
                    }
                    default -> {
                        if (parts.length >= 2 && engine.setSetting(cmd, parts[1])) return true;
                        if (parts.length >= 2 && (cmd.equals("acceptablethrowawayitems")
                                || cmd.equals("allowinventory")
                                || cmd.equals("buildinlayers")
                                || cmd.equals("layerorder"))) {
                            return true;
                        }
                        return false;
                    }
                }
            } catch (Throwable t) {
                return false;
            }
        }

        void tick() {
            estimate.tick();
            if (++sinceStart < START_WAIT) return;
            if (Util.midtownBusy() || QueueMod.clear.working()) {
                idle = 0;
                if (stuck()) {
                    Util.warn("queue", displayName() + " made no progress for " + cfg.stallMinutes
                            + " min, so I stopped it and go on. "
                            + "Change the limit with stall(minutes) in the script or /queue stall <minutes|off>.");
                    dev.midtown.api.EngineSelector.current().cancel();
                    QueueMod.clear.cancel();
                    finish(false);
                }
                return;
            }
            noProgress = 0;
            var st = dev.midtown.api.EngineSelector.current().status();
            boolean walking = command != null && command.startsWith("goto");
            int needIdle = (st == dev.midtown.api.EngineStatus.DONE || st == dev.midtown.api.EngineStatus.FAILED)
                    ? (walking && st == dev.midtown.api.EngineStatus.DONE ? 10 : terminalSettleTicks())
                    : IDLE_DONE;
            if (++idle >= needIdle) {
                // A lagging server can reject the last steps and move the player
                // back after the client arrived. Walk again from where it put us.
                if (walking && st == dev.midtown.api.EngineStatus.DONE && gotoRetries < 3 && !nearGotoTarget()) {
                    gotoRetries++;
                    idle = 0;
                    execute(command, false);
                    return;
                }
                if (st == dev.midtown.api.EngineStatus.FAILED && command != null && command.startsWith("goto")) {
                    // the walk gave up short of the goal: goto() returns false instead of reporting success
                    Util.msg("goto " + command.substring(4).trim() + ": did not get there, Midtown found no way to it.");
                    finish(false);
                } else {
                    finish(true);
                }
            }
        }

        @Override
        boolean stalled() {
            return noProgress > 1200;
        }

        int noProgressTicks() {
            return noProgress;
        }

        private boolean stuck() {
            var p = Minecraft.getInstance().player;
            if (p == null) return false;
            boolean moved = !anchored || p.distanceToSqr(ax, ay, az) > 9;
            if (moved) { ax = p.getX(); ay = p.getY(); az = p.getZ(); anchored = true; }
            boolean better = estimate.progressed();
            if (estimate.measurable() ? better : moved) noProgress = 0;
            else noProgress++;
            // standing still for minutes while busy: do what you would do by hand, start it again
            if (moved || better || p.isSleeping() || Minecraft.getInstance().gui.screen() != null) still = 0;
            else if (++still > KICK_TICKS && kicks < MAX_KICKS) {
                kicks++;
                still = 0;
                Util.msg("The task has stood still for " + KICK_TICKS / 1200 + " min without getting anywhere. Starting "
                        + displayName() + " again (" + kicks + "/" + MAX_KICKS + ").");
                dev.midtown.api.EngineSelector.current().cancel();
                if (!dispatch(false)) fail("Engine did not accept " + displayName() + " when restarting it.");
                return false;
            }
            int limit = Runner.stallLimit();
            return limit > 0 && noProgress > limit;
        }

        @Override
        void cancel() {
            dev.midtown.api.EngineSelector.current().cancel();
        }

        @Override
        void suspend() {
            wasBusyOnSuspend = Util.midtownBusy() && !QueueMod.clear.working();
            if (wasBusyOnSuspend) {
                dev.midtown.api.EngineSelector.current().cancel();
            } else {
                dev.midtown.api.EngineSelector.current().pause();
            }
        }

        @Override
        void resume() {
            if (!done && wasBusyOnSuspend) {
                wasBusyOnSuspend = false;
                start();
            } else {
                dev.midtown.api.EngineSelector.current().resume();
            }
        }
    }

    /** Mines matching blocks inside an explicit {@link dev.midtown.api.Area} directly without mutating global selection. */
    static final class MineArea extends MidtownCommand {
        private final dev.midtown.api.BlockFilter filter;
        private final dev.midtown.api.Area box;

        MineArea(dev.midtown.api.BlockFilter filter, dev.midtown.api.Area box, String label) {
            super(label == null || label.isBlank() ? "mine" : label, new Estimate());
            this.filter = filter;
            this.box = box;
        }

        @Override
        protected int terminalSettleTicks() {
            return 4;
        }

        @Override
        protected boolean dispatch(boolean warnLegacy) {
            if (filter == null || filter.isEmpty()) return false;
            dev.midtown.api.EngineSelector.current().mine(filter, box);
            return true;
        }

        @Override
        protected String displayName() {
            return "'" + command + "'";
        }

        @Override
        void suspend() {
            cancel();
        }

        @Override
        void resume() {
            done = false;
            ticks = 0;
            start();
        }
    }

    /** "/command": sent to the server, or to a client command (our own /survival, /buildtools ... too). */
    static final class ChatCommand extends Action {
        private final String command;
        private int since;

        ChatCommand(String command) {
            this.command = command;
        }

        void start() {
            since = 0;
            var p = Minecraft.getInstance().player;
            if (p != null) p.connection.sendCommand(command);
        }

        void tick() {
            if (++since < 10) return;
            if (Modules.busy()) return;   // /buildtools scaffold collect, /survival restock now ... take a while
            finish(null);
        }

        @Override void suspend() {}

        @Override void resume() {}
    }

    // ------------------------------------------------------------------ chests

    static final class Chest extends Action {
        private final ChestOp op;
        private final BlockPos at;
        private boolean begun;

        Chest(ChestOp op, BlockPos at) {
            this.op = op;
            this.at = at;
        }

        void start() {
            begun = QueueMod.chest.begin(op, at);
            if (!begun) fail("The chest helper is busy.");
        }

        void tick() {
            if (QueueMod.chest.working()) return;
            String failed = QueueMod.chest.failure();
            if (failed != null) fail(failed);
            else finish((double) QueueMod.chest.moved());
        }

        @Override
        void cancel() {
            QueueMod.chest.cancel();
        }
    }

    /** One crafting step of a Westside craft job, done by {@link CraftProcess}; the result is how many were made. */
    static final class Craft extends Action {
        private final dev.westside.recipe.Recipe recipe;
        private final int count;
        private final BlockPos table;

        Craft(dev.westside.recipe.Recipe recipe, int count, BlockPos table) {
            this.recipe = recipe;
            this.count = count;
            this.table = table;
        }

        void start() {
            String err = QueueMod.craft.begin(recipe, count, table);
            if (err != null) fail(err);
            else if (!QueueMod.craft.working()) finish((double) QueueMod.craft.produced());
        }

        void tick() {
            if (QueueMod.craft.working()) return;
            String failed = QueueMod.craft.failure();
            if (failed != null) fail(failed);
            else finish((double) QueueMod.craft.produced());
        }

        @Override
        void cancel() {
            QueueMod.craft.cancel();
        }
    }

    /** trade(): executes a villager trade with {@link TradeProcess}; the result is a map of what happened. */
    static final class Trade extends Action {
        private final java.util.UUID villager;
        private final TradeSpec spec;

        Trade(java.util.UUID villager, net.minecraft.world.item.Item item) {
            this(villager, TradeSpec.sellOnly(item));
        }

        Trade(java.util.UUID villager, TradeSpec spec) {
            this.villager = villager;
            this.spec = spec;
        }

        void start() {
            String err = QueueMod.trade.begin(villager, spec);
            if (err != null) fail(err);
            else if (!QueueMod.trade.working()) finish(result());
        }

        void tick() {
            if (QueueMod.trade.working()) return;
            String failed = QueueMod.trade.failure();
            if (failed != null) fail(failed);
            else finish(result());
        }

        private Object result() {
            java.util.Map<Object, Object> m = Values.newMap();
            m.put("traded", (double) QueueMod.trade.traded());
            m.put("got", (double) QueueMod.trade.got());
            m.put("xp", (double) QueueMod.trade.xp());
            m.put("item", QueueMod.trade.gotName());
            m.put("sold_out", QueueMod.trade.soldOut());
            m.put("no_offer", QueueMod.trade.noOffer());
            return m;
        }

        @Override
        void cancel() {
            QueueMod.trade.cancel();
        }
    }

    // ------------------------------------------------------------------ the built-in helpers (sleep, fill water ...)

    /**
     * A feature that runs as its own Midtown process: start it, then wait while it is busy.
     * start returns an error text or null; result is read when it ends.
     */
    static final class Feature extends Action {
        private final Supplier<String> starter;
        private final BooleanSupplier busy;
        private final Runnable stopper;
        private final Supplier<Object> resultOf;
        private int since;
        private Runnable pauser;            // set: an interruption pauses it instead of cancelling it ...
        private Supplier<String> resumer;   // ... and this carries on where it was (same answers as starter)

        Feature(Supplier<String> starter, BooleanSupplier busy, Runnable stopper, Supplier<Object> resultOf) {
            this.starter = starter;
            this.busy = busy;
            this.stopper = stopper;
            this.resultOf = resultOf;
        }

        Feature withEstimate(Estimate e) {
            estimate = e;
            return this;
        }

        /** An "on" block or a respawn pauses it; afterwards it carries on where it was instead of starting over. */
        Feature resumable(Runnable pauser, Supplier<String> resumer) {
            this.pauser = pauser;
            this.resumer = resumer;
            return this;
        }

        void start() {
            since = 0;
            begin(starter.get());
        }

        private void begin(String err) {
            if (err == null) return;
            if (err.isEmpty()) finish(false);   // nothing to do right now (not night, no water ...): not an error
            else fail(err);
        }

        void tick() {
            estimate.tick();
            if (++since < 5) return;   // let it get going
            if (busy.getAsBoolean()) return;
            Object r = resultOf == null ? null : resultOf.get();
            if (r instanceof Modules.Failure f) fail(f.why());
            else finish(r);
        }

        @Override
        void cancel() {
            if (stopper != null) stopper.run();
        }

        @Override
        void suspend() {
            if (pauser != null) pauser.run();
            else cancel();
        }

        @Override
        void resume() {
            if (resumer == null) { super.resume(); return; }
            done = false;
            ticks = 0;
            since = 0;
            begin(resumer.get());
        }

        @Override
        boolean timed() {
            return true;
        }
    }
}

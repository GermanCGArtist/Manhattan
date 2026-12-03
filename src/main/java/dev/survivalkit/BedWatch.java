package dev.survivalkit;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;

import java.util.HashMap;
import java.util.Map;

/**
 * Decides whether a configured bed is really gone. One look is not enough: right after a respawn or when the bot
 * walks back toward the base, the client can hold the bed's chunk before its blocks read right, so every bed reads
 * as air for a second or two. That made bots switch beds or halt the whole project while the beds stood there.
 * A bed now counts as gone only when it read as missing on every look for {@link #CONFIRM_MS} (at least
 * {@link #CONFIRM_READS} looks, none more than {@link #GAP_MS} apart), and never in the first 10 s after a respawn.
 */
public final class BedWatch {
    private BedWatch() {}

    public static final double TRUST_WITHIN = 48;
    static final int RESPAWN_GRACE_TICKS = 200;
    static final long CONFIRM_MS = 5_000;
    static final int CONFIRM_READS = 3;
    static final long GAP_MS = 3_000;

    private static final class Streak {
        long first;
        long last;
        int reads;
    }

    private static final Map<Long, Streak> STREAKS = new HashMap<>();

    /** True when the bed at pos has read as missing long enough to believe it. Safe to call every tick. */
    public static boolean gone(Minecraft mc, LocalPlayer p, BlockPos pos) {
        if (pos == null) return false;
        Boolean missing = readsMissing(mc, p, pos);
        if (missing == null) return false;   // no verdict possible: keep the streak as it is
        return record(pos.asLong(), missing, System.currentTimeMillis());
    }

    /** One look: true = no bed there, false = bed there, null = cannot tell (far, unloaded, just respawned). */
    static Boolean readsMissing(Minecraft mc, LocalPlayer p, BlockPos pos) {
        if (mc == null || mc.level == null || p == null) return null;
        if (mc.level.dimension() != Level.OVERWORLD) return null;
        // A respawned player is a new entity starting at tickCount 0: the chunks around it are still arriving.
        if (p.tickCount < RESPAWN_GRACE_TICKS || p.isDeadOrDying()) return null;
        if (!mc.level.hasChunkAt(pos)) return null;
        if (pos.distSqr(p.blockPosition()) > TRUST_WITHIN * TRUST_WITHIN) return null;
        return !(mc.level.getBlockState(pos).getBlock() instanceof BedBlock);
    }

    /** The debounce itself, without Minecraft (tested). */
    static synchronized boolean record(long key, boolean missing, long now) {
        if (!missing) {
            STREAKS.remove(key);
            return false;
        }
        Streak s = STREAKS.get(key);
        if (s == null || now - s.last > GAP_MS) {
            s = new Streak();
            s.first = now;
            STREAKS.put(key, s);
        }
        s.last = now;
        s.reads++;
        return s.reads >= CONFIRM_READS && now - s.first >= CONFIRM_MS;
    }

    static synchronized void clear() {
        STREAKS.clear();
    }
}

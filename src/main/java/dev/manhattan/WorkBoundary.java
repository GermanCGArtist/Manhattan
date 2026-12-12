package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.jobs.Work;
import dev.manhattan.jobs.Work.Action;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.FallingBlock;
import java.util.*;
import java.util.function.Predicate;

/** A write grant is installed only while its owning operation advances on the client thread. */
public final class WorkBoundary {
    private static final ThreadLocal<WorkBoundary> ACTIVE = new ThreadLocal<>();
    private static volatile String lastDenial;
    private final Object level;
    private final Work.Assignment assignment;
    private final Work.World world;
    private final Predicate<BlockPos> mask;
    private final String lease;
    private final UUID token = UUID.randomUUID();

    public WorkBoundary(List<int[]> boxes, Predicate<BlockPos> mask, Action... actions) {
        var mc = Minecraft.getInstance();
        level = Objects.requireNonNull(mc.level);
        world = new Work.World(dev.manhattan.project.GameProjectRuntime.world(),mc.level.dimension().identifier().toString());
        var grant = FleetClient.instance().activeGrant();
        lease = grant == null || grant.idle ? null : grant.jobId+"/"+grant.chunkKey;
        assignment = new Work.Assignment(world,token,lease==null?0:grant.leaseEpoch,Long.MAX_VALUE,
                Set.of(actions),boxes.stream().map(Work.Box::of).toList(),List.of());
        this.mask = mask;
    }

    public void run(Runnable step) {
        WorkBoundary previous = ACTIVE.get();
        ACTIVE.set(this);
        try { step.run(); }
        finally { if (previous==null) ACTIVE.remove(); else ACTIVE.set(previous); }
    }

    public static String lastDenial() { return lastDenial; }

    private boolean inside(BlockPos pos, Action action) {
        var mc = Minecraft.getInstance();
        if (pos == null || mc.level!=level || mc.player==null || !mc.level.hasChunkAt(pos)
                || dev.buildtools.Api.protectedAt(pos) || !mask.test(pos)) return false;
        var fleet = FleetClient.instance();
        var grant = fleet.activeGrant();
        long epoch=0;
        if (lease!=null) {
            if (!fleet.isWorkerActive() || grant==null || grant.idle || grant.leaseEpoch<=0
                    || !lease.equals(grant.jobId+"/"+grant.chunkKey)
                    || grant.leaseExpiresAtMs<=System.currentTimeMillis()) return false;
            epoch=grant.leaseEpoch;
        } else if (grant!=null && !grant.idle) return false;
        return assignment.permits(world,token,epoch,System.currentTimeMillis(),action,
                pos.getX(),pos.getY(),pos.getZ(),List.of());
    }

    public static boolean permits(BlockPos pos, Action action) {
        var active=ACTIVE.get();
        if (active!=null && active.inside(pos,action) && active.contained(pos,action)) return true;
        lastDenial = action+" denied at "+(pos==null?"unknown":pos.toShortString())
                +" (bounds, protection, containment or assignment)";
        return false;
    }

    private boolean contained(BlockPos pos, Action action) {
        var level = Minecraft.getInstance().level;
        if (action==Action.BREAK && level.getBlockState(pos.above()).getBlock() instanceof FallingBlock
                && !inside(pos.above(),action)) return false;
        if (action==Action.FLUID) {
            for (var dir : net.minecraft.core.Direction.values()) {
                if (dir==net.minecraft.core.Direction.UP) continue;
                var neighbor=pos.relative(dir);
                if (!inside(neighbor,action) && (!level.hasChunkAt(neighbor)
                        || level.getBlockState(neighbor).canBeReplaced())) return false;
            }
        }
        if (action==Action.PLACE && Minecraft.getInstance().player.getMainHandItem().getItem()
                instanceof net.minecraft.world.item.BlockItem item && item.getBlock() instanceof FallingBlock
                && level.getBlockState(pos.below()).canBeReplaced() && !inside(pos.below(),action)) return false;
        return true;
    }
}

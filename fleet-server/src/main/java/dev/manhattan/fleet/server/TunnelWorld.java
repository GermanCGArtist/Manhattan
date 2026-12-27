package dev.manhattan.fleet.server;

import dev.manhattan.jobs.Tunnels;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.function.Function;

/** A dimension as {@link Tunnels} sees it. Reading a block loads its chunk. */
final class TunnelWorld implements Tunnels.Cells {
    /** Sky light from here on is daylight: a way out, not a cave. */
    private static final int DAYLIGHT = 8;
    private final ServerLevel level;
    private final BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();

    private TunnelWorld(ServerLevel level) {
        this.level = level;
    }

    static Function<String, Tunnels.Cells> of(MinecraftServer server) {
        return dimension -> {
            for (ServerLevel l : server.getAllLevels()) {
                if (l.dimension().identifier().toString().equals(dimension)) return new TunnelWorld(l);
            }
            return null;
        };
    }

    private BlockState at(int x, int y, int z) {
        return level.getBlockState(q.set(x, y, z));
    }

    @Override public boolean solid(int x, int y, int z) {
        BlockState s = at(x, y, z);
        return !s.isAir() && !s.getCollisionShape(level, q).isEmpty();
    }

    @Override public boolean fluid(int x, int y, int z) {
        return !at(x, y, z).getFluidState().isEmpty();
    }

    @Override public boolean water(int x, int y, int z) {
        return at(x, y, z).getFluidState().is(net.minecraft.tags.FluidTags.WATER);
    }

    @Override public boolean canopy(int x, int y, int z) {
        BlockState s = at(x, y, z);
        return s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS);
    }

    @Override public boolean outdoors(int x, int y, int z) {
        at(x, y, z);
        return y >= level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
    }

    @Override public boolean daylight(int x, int y, int z) {
        return outdoors(x, y, z) || level.getBrightness(LightLayer.SKY, q.set(x, y, z)) >= DAYLIGHT;
    }

    @Override public boolean empty(int x, int y, int z) {
        return isNothing(at(x, y, z));
    }

    /** Air, or a torch: the bots leave theirs in a finished tunnel. */
    static boolean isNothing(BlockState s) {
        return s.isAir() || BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().endsWith("torch");
    }
}

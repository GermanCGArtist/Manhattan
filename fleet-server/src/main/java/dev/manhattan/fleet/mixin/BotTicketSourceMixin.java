package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.manhattan.fleet.server.BotDistances;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The level a chunk with players starts at, see {@link BotTicketTrackerMixin}. The spawn counter keeps its own. */
@Mixin(targets = "net.minecraft.server.level.DistanceManager$FixedPlayerDistanceChunkTracker")
public abstract class BotTicketSourceMixin {
    @ModifyReturnValue(method = "getLevelFromSource", at = @At("RETURN"))
    private int fleet$start(int level, long chunk) {
        return level == 0 && this instanceof BotDistances.Tracker t ? t.fleet$sourceLevel(chunk) : level;
    }
}

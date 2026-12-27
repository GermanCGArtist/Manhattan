package dev.manhattan.fleet.mixin;

import dev.manhattan.fleet.server.BotDistances;
import net.minecraft.server.level.ChunkTracker;
import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Loading tickets go to every chunk whose level, its distance to the nearest player, is within the view distance. A
 * chunk with only bots starts at a higher level instead of 0, so its tickets end sooner, and a player's still win.
 */
@Mixin(targets = "net.minecraft.server.level.DistanceManager$PlayerTicketTracker")
public abstract class BotTicketTrackerMixin implements BotDistances.Tracker {
    @Shadow private int viewDistance;
    @Shadow @Final DistanceManager this$0;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fleet$ready(CallbackInfo ci) {
        ((BotDistances.Chunks) this$0).fleet$tracker(this);
    }

    @Inject(method = "updateViewDistance", at = @At("TAIL"))
    private void fleet$newView(CallbackInfo ci) {
        ((BotDistances.Chunks) this$0).fleet$reseat();
    }

    @Override
    public int fleet$sourceLevel(long chunk) {
        return ((BotDistances.Chunks) this$0).fleet$sourceLevel(chunk, viewDistance);
    }

    @Override
    public void fleet$reseat(long chunk) {
        ((ChunkTracker) (Object) this).update(chunk, fleet$sourceLevel(chunk), false);
    }
}

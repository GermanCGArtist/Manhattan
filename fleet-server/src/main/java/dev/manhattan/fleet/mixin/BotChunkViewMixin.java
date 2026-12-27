package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.manhattan.fleet.server.BotDistances;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** A bot that asks for more chunks than {@link BotDistances} loads around it would wait for them forever. */
@Mixin(ChunkMap.class)
public abstract class BotChunkViewMixin implements BotDistances.Holder {
    @Shadow private int serverViewDistance;

    @Shadow public abstract DistanceManager getDistanceManager();

    @Override
    public BotDistances.Chunks fleet$chunks() {
        return (BotDistances.Chunks) getDistanceManager();
    }

    @ModifyReturnValue(method = "getPlayerViewDistance", at = @At("RETURN"))
    private int fleet$noFurtherThanLoaded(int asked, ServerPlayer player) {
        return BotDistances.isBot(player.getUUID())
                ? Math.min(asked, serverViewDistance - fleet$chunks().fleet$viewCut()) : asked;
    }
}

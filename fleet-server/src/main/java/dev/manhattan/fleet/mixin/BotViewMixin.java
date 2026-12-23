package dev.manhattan.fleet.mixin;

import dev.manhattan.fleet.server.BotView;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Engine bots are not sent the entities they would throw away ({@link BotView}). ServerPlayer has its own version of the
 * method for spectators; for everyone but an Engine bot both run unchanged.
 */
@Mixin({Entity.class, ServerPlayer.class})
public abstract class BotViewMixin {
    @Inject(method = "broadcastToPlayer", at = @At("HEAD"), cancellable = true)
    private void fleet$onlyWhatBotsUse(ServerPlayer viewer, CallbackInfoReturnable<Boolean> cir) {
        if (BotView.hides((Entity) (Object) this, viewer)) cir.setReturnValue(false);
    }
}

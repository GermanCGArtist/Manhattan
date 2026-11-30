package dev.manhattan.mixin;

import dev.manhattan.headless.FreeLook;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** While {@link FreeLook} is active the mouse turns the camera, not the player the bot is steering. */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerFreeLookMixin {
    @Redirect(method = "turnPlayer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;turn(DD)V"))
    private void manhattan$turnCamera(LocalPlayer player, double dx, double dy) {
        if (FreeLook.active()) FreeLook.turn(dx, dy);
        else player.turn(dx, dy);
    }
}

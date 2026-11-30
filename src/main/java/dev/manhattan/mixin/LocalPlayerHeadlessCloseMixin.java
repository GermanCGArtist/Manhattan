package dev.manhattan.mixin;

import dev.manhattan.headless.HeadlessContainers;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Closing a container the bot opened without a screen must not close the screen the user has open (chat, a map):
 * vanilla's {@code clientSideCloseContainer()} always calls {@code setScreen(null)}.
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerHeadlessCloseMixin {
    @Inject(method = "clientSideCloseContainer", at = @At("HEAD"))
    private void manhattan$noteHidden(CallbackInfo ci) {
        HeadlessContainers.beforeClientClose((LocalPlayer) (Object) this);
    }

    @Redirect(method = "clientSideCloseContainer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private void manhattan$keepUserScreen(Gui gui, Screen screen) {
        if (HeadlessContainers.shouldCloseScreen()) gui.setScreen(screen);
    }
}

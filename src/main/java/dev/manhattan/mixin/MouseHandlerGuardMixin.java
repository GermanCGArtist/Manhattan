package dev.manhattan.mixin;

import dev.manhattan.BotWindowGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.lwjgl.sdl.SDLMouse;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Blocks {@code MouseHandler.grabMouse()} (and suppresses OS cursor warping in
 * {@code releaseMouse()}) whenever {@link BotWindowGuard#shouldBlockMouseGrab(Minecraft)} returns
 * {@code true}.
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerGuardMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow private boolean mouseGrabbed;

    @Inject(method = "grabMouse()V", at = @At("HEAD"), cancellable = true)
    private void manhattan$guardGrabMouse(CallbackInfo ci) {
        if (BotWindowGuard.shouldBlockMouseGrab(this.minecraft)) {
            this.mouseGrabbed = false;
            ci.cancel();
        }
    }

    @Inject(method = "releaseMouse()V", at = @At("HEAD"), cancellable = true)
    private void manhattan$guardReleaseMouse(CallbackInfo ci) {
        if (!this.mouseGrabbed) return;
        if (BotWindowGuard.shouldBlockMouseGrab(this.minecraft)) {
            this.mouseGrabbed = false;
            if (this.minecraft != null
                    && this.minecraft.getWindow() != null
                    && this.minecraft.getWindow().handle() != 0L) {
                SDLMouse.SDL_SetWindowRelativeMouseMode(this.minecraft.getWindow().handle(), false);
            }
            ci.cancel();
        }
    }
}

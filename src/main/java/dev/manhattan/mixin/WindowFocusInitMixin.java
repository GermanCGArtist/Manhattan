package dev.manhattan.mixin;

import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.platform.MonitorManager;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.WindowEventHandler;
import com.mojang.renderpearl.api.device.GpuBackend;
import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * MC 26.3's {@code Window.<init>} initializes {@code focused = true} without checking SDL flags.
 * When launched hidden with {@code SDL_WINDOW_ACTIVATE_WHEN_SHOWN=0}, SDL never sends a focus-lost
 * event because focus was never gained, leaving {@code Window.isFocused() == true} indefinitely.
 * Syncs {@code focused} from real {@code SDL_WINDOW_INPUT_FOCUS} right after creation.
 */
@Mixin(Window.class)
public abstract class WindowFocusInitMixin {
    @Shadow @Final private long handle;
    @Shadow private boolean focused;

    @Inject(
            method = "<init>(Lcom/mojang/blaze3d/platform/WindowEventHandler;Lcom/mojang/blaze3d/platform/DisplayData;Ljava/lang/String;ZLjava/lang/String;Lcom/mojang/blaze3d/platform/MonitorManager;Lcom/mojang/renderpearl/api/device/GpuBackend;I)V",
            at = @At("TAIL"))
    private void manhattan$syncInitialWindowFocus(
            WindowEventHandler eventHandler,
            DisplayData displayData,
            String fullscreenVideoModeString,
            boolean exclusiveFullscreen,
            String title,
            MonitorManager monitorManager,
            GpuBackend gpuBackend,
            int initialWidth,
            CallbackInfo ci) {
        if (this.handle != 0L) {
            this.focused = (SDLVideo.SDL_GetWindowFlags(this.handle) & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0L;
        }
    }
}

package dev.manhattan;

import dev.manhattan.fleet.FleetClient;
import dev.manhattan.fleet.FleetMode;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLVideo;

/**
 * Prevents background/hidden bot windows (e.g. launched via ModsUndBots with
 * {@code SDL_WINDOW_ACTIVATE_WHEN_SHOWN=0} or parked off-screen) from hijacking or warping
 * the user's OS cursor via {@code MouseHandler.grabMouse()} / {@code releaseMouse()}.
 */
public final class BotWindowGuard {
    private BotWindowGuard() {}

    /**
     * Pure decision helper: returns {@code true} when mouse grabbing and cursor warping must be
     * blocked for this client instance.
     */
    public static boolean shouldBlockMouseGrab(
            boolean noMouseGrabProp,
            boolean hiddenWindowProp,
            boolean hasProfileId,
            boolean isWorkerMode,
            boolean windowFocused) {
        if (noMouseGrabProp || hiddenWindowProp) return true;
        if (hasProfileId && isWorkerMode) return true;
        return !windowFocused;
    }

    /**
     * Queries the native SDL3 window focus flag so Minecraft's {@code Window.focused} cannot remain
     * stuck {@code true} when the window was created without activation.
     */
    public static boolean isWindowActuallyFocused(Minecraft mc) {
        if (mc == null || mc.getWindow() == null) return false;
        long handle = mc.getWindow().handle();
        if (handle == 0L) return false;
        try {
            return (SDLVideo.SDL_GetWindowFlags(handle) & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0L;
        } catch (Throwable ignored) {
            return mc.isWindowActive();
        }
    }

    /**
     * Returns {@code true} if this client must not call {@code grabMouse()} or warp the OS cursor.
     */
    public static boolean shouldBlockMouseGrab(Minecraft mc) {
        boolean noMouseGrab = Boolean.getBoolean("modsundbots.noMouseGrab");
        boolean hiddenWindow = Boolean.getBoolean("modsundbots.hiddenWindow");
        String profileId = System.getProperty("modsundbots.profileId");
        boolean hasProfileId = profileId != null && !profileId.isBlank();
        boolean isWorkerMode = false;
        try {
            isWorkerMode = FleetClient.instance().mode() == FleetMode.WORKER;
        } catch (Throwable ignored) {
        }
        return shouldBlockMouseGrab(
                noMouseGrab,
                hiddenWindow,
                hasProfileId,
                isWorkerMode,
                isWindowActuallyFocused(mc));
    }
}

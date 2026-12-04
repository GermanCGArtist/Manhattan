package dev.manhattan;

import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Puts text on the system clipboard, any length.
 *
 * <p>Minecraft's {@code KeyboardHandler.setClipboard} encodes the text on LWJGL's thread stack (64 KB by default), so
 * a longer text throws {@code OutOfMemoryError: Out of stack space} - "Copy report" on a job's failure record crashed
 * the UI that way (2026-12-04). This encodes the text on the heap and hands it to SDL directly.
 */
public final class Clipboard {
    private Clipboard() {}

    /** Copies {@code text}; returns false if no clipboard could take it. Render thread only. */
    public static boolean set(String text) {
        if (text == null) text = "";
        ByteBuffer buf = null;
        try {
            buf = MemoryUtil.memUTF8(text, true);
            if (org.lwjgl.sdl.SDLClipboard.SDL_SetClipboardText(buf)) return true;
        } catch (Throwable ignored) {
            // no SDL window (tests, ...): try the game's way below
        } finally {
            if (buf != null) MemoryUtil.memFree(buf);
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.keyboardHandler != null && text.length() < 16_000) {
                mc.keyboardHandler.setClipboard(text);
                return true;
            }
        } catch (Throwable ignored) {
            // nothing else to try
        }
        return false;
    }
}

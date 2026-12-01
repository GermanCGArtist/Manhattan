package dev.manhattan;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * A second chat for the bot's own messages ("Took 42 iron_block ...", "Traded with the toolsmith ..."), so they do not
 * crowd out what players write. Bottom-right corner, vanilla font, never takes input. New lines show for
 * {@link #SHOW_MS} and then fade like chat; with the chat screen open the last {@link #OPEN_LINES} lines stay visible.
 * The full history is in the workspace's Log panel ({@link LogBuffer}). {@code Config.botChatSeparate = false}
 * sends the messages to the normal chat again.
 */
final class BotChatHud {
    private BotChatHud() {}

    private static final int KEEP = 100;           // lines kept for the open-chat view
    private static final int CLOSED_LINES = 8;     // most lines shown while playing
    private static final int OPEN_LINES = 20;      // lines shown while the chat screen is open
    private static final long SHOW_MS = 10_000;    // a line stays this long ...
    private static final long FADE_MS = 1_000;     // ... then fades out over this
    private static final int MAX_WIDTH = 320;      // gui pixels
    private static final int MARGIN = 4;

    private record Line(String text, boolean error, long at) {}

    private static final Deque<Line> lines = new ArrayDeque<>();

    static void register() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritonequeue", "bot_chat"), BotChatHud::extract);
    }

    /** Adds a bot message (any thread). */
    static void add(String text) {
        boolean error = LogBuffer.classify(text) == LogBuffer.Kind.ERROR || text.startsWith("PROBLEM");
        synchronized (lines) {
            lines.addLast(new Line(text, error, System.currentTimeMillis()));
            while (lines.size() > KEEP) lines.removeFirst();
        }
    }

    static void clear() {
        synchronized (lines) {
            lines.clear();
        }
    }

    private static void extract(GuiGraphicsExtractor g, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return;   // F1 hides HUD elements already
        List<Line> snapshot;
        synchronized (lines) {
            if (lines.isEmpty()) return;
            snapshot = new ArrayList<>(lines);
        }
        boolean open = mc.gui.screen() instanceof ChatScreen;
        long now = System.currentTimeMillis();
        Font font = mc.font;

        // the right half of the screen (the normal chat has the left), above the hearts and food bar
        int right = g.guiWidth() - MARGIN;
        int width = Math.max(120, Math.min(MAX_WIDTH, g.guiWidth() / 2 - 2 * MARGIN));
        int bottom = g.guiHeight() - (open ? 16 : 42);

        // newest first: wrap each message, stop when the line budget is used up
        int budget = open ? OPEN_LINES : CLOSED_LINES;
        List<FormattedCharSequence> rows = new ArrayList<>();
        List<Integer> alphas = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        for (int i = snapshot.size() - 1; i >= 0 && rows.size() < budget; i--) {
            Line l = snapshot.get(i);
            int alpha = 255;
            if (!open) {
                long age = now - l.at();
                if (age >= SHOW_MS + FADE_MS) break;   // older lines are faded out as well
                if (age > SHOW_MS) alpha = (int) (255 * (1 - (age - SHOW_MS) / (double) FADE_MS));
            }
            if (alpha < 8) break;
            List<FormattedCharSequence> wrapped = font.split(Component.literal(l.text()), width - 6);
            for (int k = wrapped.size() - 1; k >= 0 && rows.size() < budget; k--) {
                rows.add(wrapped.get(k));
                alphas.add(alpha);
                colors.add(l.error() ? 0xFF6B6B : 0xE0E0E0);
            }
        }
        if (rows.isEmpty()) return;

        int lineH = 9;
        int x0 = right - width;
        int top = bottom - rows.size() * lineH;
        if (open) {   // a title so it reads as its own chat
            g.fill(x0, top - 11, right, top, 0xA0000000);
            g.text(font, "Manhattan", x0 + 3, top - 10, 0xFF8FB3FF, true);
        }
        for (int r = 0; r < rows.size(); r++) {
            int y = bottom - (r + 1) * lineH;
            int a = alphas.get(r);
            int bg = (int) (a * (open ? 0.63 : 0.5)) << 24;
            g.fill(x0, y, right, y + lineH, bg);
            g.text(font, rows.get(r), x0 + 3, y + 1, (a << 24) | colors.get(r), true);
        }
    }
}

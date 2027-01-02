package dev.manhattan;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/** The help on screen while the road pen is on, a road is recorded or a test ride runs. */
final class RoadPenHud {
    private RoadPenHud() {}

    private record Line(String text, int color) {}

    static void register() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritonequeue", "road_pen"), RoadPenHud::extract);
    }

    private static void extract(GuiGraphicsExtractor g, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || Shell.isOpen()) return;
        List<Line> lines = new ArrayList<>();
        RoadPen pen = RoadPen.get();
        if (pen.on()) {
            lines.add(new Line(pen.title(), 0xFFFFFFFF));
            lines.add(new Line(pen.help(), 0xFFC8D4E0));
            if (!pen.message().isEmpty()) lines.add(new Line(pen.message(), pen.messageBad() ? 0xFFFF7B6B : 0xFF7BE08A));
            lines.add(new Line(pen.keysLine(), 0xFF8A94A0));
        }
        String rec = RoadsEditor.get().recordingLine();
        if (rec != null) lines.add(new Line(rec, 0xFFFF8BE0));
        String ride = RoadTestRide.get().line();
        if (ride != null) lines.add(new Line(ride, 0xFF7BE08A));
        if (lines.isEmpty()) return;
        Font font = mc.font;
        int w = 0;
        for (Line l : lines) w = Math.max(w, font.width(l.text));
        int x = (g.guiWidth() - w) / 2, y = 6;
        g.fill(x - 5, y - 4, x + w + 5, y + lines.size() * 11 + 2, 0xB0101418);
        for (Line l : lines) {
            g.text(font, l.text, x, y, l.color, true);
            y += 11;
        }
    }
}

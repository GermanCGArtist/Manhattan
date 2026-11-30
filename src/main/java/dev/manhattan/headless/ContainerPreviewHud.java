package dev.manhattan.headless;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * A small live view of the container the bot holds open without a screen, in the top-right corner: the slots at half
 * size with their items, and above them what the bot is doing. Drawn with the vanilla HUD (item icons), never takes
 * input, and stays visible under chat.
 */
public final class ContainerPreviewHud {
    private ContainerPreviewHud() {}

    private static final float SCALE = 0.5f;
    private static final int MARGIN = 4;
    private static final int LINGER_TICKS = 30;   // keep the last view a moment after it closes (a quick chest trip)

    private static boolean enabled = true;
    private static AbstractContainerMenu last;
    private static String lastLabel = "", lastDetail = "";
    private static int linger;

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static boolean enabled() {
        return enabled;
    }

    public static void register() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritonequeue", "container_preview"), ContainerPreviewHud::extract);
    }

    /** Called every client tick: keeps the last menu for a moment after it closed. */
    public static void tick() {
        AbstractContainerMenu now = HeadlessContainers.current();
        if (now != null) {
            last = now;
            lastLabel = HeadlessContainers.label();
            lastDetail = HeadlessContainers.detail();
            linger = LINGER_TICKS;
        } else if (linger > 0 && --linger == 0) {
            last = null;
        }
    }

    private static void extract(GuiGraphicsExtractor g, DeltaTracker delta) {
        if (!enabled || last == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return;
        Font font = mc.font;

        int maxX = 0, maxY = 0;
        for (Slot s : last.slots) {
            maxX = Math.max(maxX, s.x + 16);
            maxY = Math.max(maxY, s.y + 16);
        }
        int minX = maxX, minY = maxY;
        for (Slot s : last.slots) {
            minX = Math.min(minX, s.x);
            minY = Math.min(minY, s.y);
        }
        int gridW = (int) ((maxX - minX + 4) * SCALE);
        int gridH = (int) ((maxY - minY + 4) * SCALE);
        int textW = Math.max(font.width(lastLabel), font.width(lastDetail));
        int w = Math.max(gridW, textW) + 6;
        int textLines = (lastLabel.isEmpty() ? 0 : 1) + (lastDetail.isEmpty() ? 0 : 1);
        int h = gridH + textLines * 10 + 6;
        int x0 = g.guiWidth() - w - MARGIN;
        int y0 = MARGIN;
        int alpha = linger < LINGER_TICKS && HeadlessContainers.current() == null ? 0x60 : 0xB0;

        g.fill(x0, y0, x0 + w, y0 + h, alpha << 24);
        g.outline(x0, y0, w, h, 0x80FFFFFF);
        int ty = y0 + 3;
        if (!lastLabel.isEmpty()) {
            g.text(font, lastLabel, x0 + 3, ty, 0xFFFFFFFF, true);
            ty += 10;
        }
        if (!lastDetail.isEmpty()) {
            g.text(font, lastDetail, x0 + 3, ty, 0xFFC8C8C8, true);
            ty += 10;
        }

        int gx = x0 + w - gridW - 3;
        g.pose().pushMatrix();
        g.pose().translate(gx, ty);
        g.pose().scale(SCALE, SCALE);
        for (Slot s : last.slots) {
            int sx = s.x - minX + 2, sy = s.y - minY + 2;
            g.fill(sx - 1, sy - 1, sx + 17, sy + 17, 0x40FFFFFF);
            ItemStack st = s.getItem();
            if (st.isEmpty()) continue;
            g.item(st, sx, sy);
            g.itemDecorations(font, st, sx, sy);
        }
        g.pose().popMatrix();
    }
}

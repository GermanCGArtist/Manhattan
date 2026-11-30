package dev.manhattan.headless;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;

import java.util.function.BooleanSupplier;

/**
 * While the bot drives (a script runs or Midtown walks), the camera and the mouse belong to the user and the player's
 * rotation belongs to the bot. The camera renders from {@link #yaw}/{@link #pitch}, which the mouse turns; the player
 * keeps the rotation Midtown and the trade code give it, which is what the server sees (real, smooth rotations: no
 * anti-cheat trouble). When the bot stops, the player turns to where the user looks, so nothing jumps.
 */
public final class FreeLook {
    private FreeLook() {}

    private static boolean enabled = true;
    private static boolean on;
    private static float yaw, pitch;
    private static BooleanSupplier botDriving = () -> false;

    /** Set once at start-up: when the bot counts as driving. */
    public static void setBotDriving(BooleanSupplier s) {
        botDriving = s == null ? () -> false : s;
    }

    /** Option "freeLook". */
    public static void setEnabled(boolean b) {
        enabled = b;
    }

    public static boolean enabled() {
        return enabled;
    }

    private static boolean pauseInMenus;

    /** Option "pauseInMenus": true = single-player pauses for menus even while the bot works (vanilla). */
    public static void setPauseInMenus(boolean b) {
        pauseInMenus = b;
    }

    /** While the bot works, a menu does not pause single-player (see MinecraftKeepRunningMixin). */
    public static boolean keepRunningInMenus() {
        return !pauseInMenus && botDriving.getAsBoolean();
    }

    /** True while the camera is detached from the player's rotation. */
    public static boolean active() {
        return on;
    }

    public static float yaw() {
        return yaw;
    }

    public static float pitch() {
        return pitch;
    }

    /** The mouse moved (same scale as {@code Entity.turn}). */
    public static void turn(double dx, double dy) {
        yaw += (float) dx * 0.15f;
        pitch = Mth.clamp(pitch + (float) dy * 0.15f, -90.0f, 90.0f);
    }

    public static void tick(Minecraft mc) {
        LocalPlayer p = mc == null ? null : mc.player;
        if (p == null) {
            on = false;
            return;
        }
        boolean want = enabled && botDriving.getAsBoolean();
        if (want && !on) {
            yaw = p.getYRot();
            pitch = p.getXRot();
            on = true;
        } else if (!want && on) {
            on = false;
            p.setYRot(yaw);
            p.setXRot(pitch);
            p.yRotO = yaw;
            p.xRotO = pitch;
        }
    }
}

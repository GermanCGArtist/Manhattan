package dev.manhattan.mixin;

import dev.manhattan.headless.FreeLook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * In single-player every vanilla screen except chat and container screens pauses the game. While the bot works, a menu
 * (inventory, options, the map, the game menu) must not stop it: the game only pauses for a loading overlay then.
 * {@code set("pauseInMenus", true)} brings vanilla's behaviour back.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftKeepRunningMixin {
    @Redirect(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;isPausing()Z"))
    private boolean manhattan$keepRunning(Gui gui) {
        if (FreeLook.keepRunningInMenus()) return gui.overlay() != null && gui.overlay().isPausing();
        return gui.isPausing();
    }
}

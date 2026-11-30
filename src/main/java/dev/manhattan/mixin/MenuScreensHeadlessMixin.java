package dev.manhattan.mixin;

import dev.manhattan.headless.HeadlessContainers;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A container the bot opened gets its menu but no screen (see {@link HeadlessContainers}). */
@Mixin(MenuScreens.class)
public abstract class MenuScreensHeadlessMixin {
    @Inject(method = "create", at = @At("HEAD"), cancellable = true)
    private static <T extends AbstractContainerMenu> void manhattan$openHidden(MenuType<T> type, Minecraft mc, int containerId, Component title, CallbackInfo ci) {
        if (HeadlessContainers.openHidden(type, mc, containerId)) ci.cancel();
    }
}

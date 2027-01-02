package dev.manhattan.mixin;

import dev.manhattan.headless.HeadlessContainers;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Your inventory stays open while the bot works, but while the bot holds a chest or villager open (the server knows only
 * one open container) or crafts in your 2x2 grid, a click into it would go to the wrong place: it waits a moment.
 */
@Mixin(AbstractContainerScreen.class)
public abstract class ContainerScreenGuardMixin<T extends AbstractContainerMenu> {
    @Shadow @Final protected T menu;

    // 26.3: the int-button overload (the MouseButtonEvent one hands on to it); 26.4: the only one, with the slot's widget
    @Inject(method = {"slotClicked(Lnet/minecraft/world/inventory/Slot;IILnet/minecraft/world/inventory/ContainerInput;)V",
            "slotClicked(Lnet/minecraft/client/gui/components/inventory/SlotWidget;IILnet/minecraft/world/inventory/ContainerInput;)V"},
            at = @At("HEAD"), cancellable = true)
    private void manhattan$waitForBot(CallbackInfo ci) {
        if (HeadlessContainers.blocksUserClick(menu)) ci.cancel();
    }

    /**
     * Closing your inventory calls {@code closeContainer()}, which would close the bot's hidden chest or villager on the
     * server (it is the open container there). While the bot holds one, only your screen closes.
     */
    @Redirect(method = "onClose", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;closeContainer()V"))
    private void manhattan$keepBotContainer(LocalPlayer player) {
        if (player.containerMenu != menu && HeadlessContainers.isHidden(player.containerMenu)) {
            Minecraft.getInstance().gui.setScreen(null);
            return;
        }
        player.closeContainer();
    }
}

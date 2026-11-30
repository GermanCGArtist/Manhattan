package dev.manhattan.mixin;

import dev.manhattan.headless.FreeLook;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** While {@link FreeLook} is active the camera looks where the user's mouse points, not where the bot turns. */
@Mixin(Camera.class)
public abstract class CameraFreeLookMixin {
    @Redirect(method = "alignWithEntity",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewYRot(F)F"))
    private float manhattan$viewYaw(Entity entity, float partial) {
        if (FreeLook.active() && entity == Minecraft.getInstance().player) return FreeLook.yaw();
        return entity.getViewYRot(partial);
    }

    @Redirect(method = "alignWithEntity",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewXRot(F)F"))
    private float manhattan$viewPitch(Entity entity, float partial) {
        if (FreeLook.active() && entity == Minecraft.getInstance().player) return FreeLook.pitch();
        return entity.getViewXRot(partial);
    }
}

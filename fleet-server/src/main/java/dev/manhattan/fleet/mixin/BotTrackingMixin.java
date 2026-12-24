package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.manhattan.fleet.server.BotTracking;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** An Engine bot's position packet looks through the world's entities only every few ticks ({@link BotTracking}). */
@Mixin(ChunkMap.class)
public abstract class BotTrackingMixin {
    @WrapOperation(method = "move", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private ObjectCollection<?> fleet$lookNowAndThen(Int2ObjectMap<?> entities, Operation<ObjectCollection<?>> all,
                                                     ServerPlayer player) {
        return BotTracking.skip(player.getUUID(), player.level().getServer().getTickCount())
                ? ObjectLists.emptyList() : all.call(entities);
    }
}

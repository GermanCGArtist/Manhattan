package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.manhattan.fleet.server.BotDrops;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The drops of a block a player broke, and only those: dropResources and popResource themselves stay untouched. */
@Mixin(Block.class)
public abstract class BotDropsMixin {
    @WrapOperation(method = "playerDestroy", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/Block;dropResources(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/item/ItemStack;)V"))
    private void fleet$intoTheBotsInventory(BlockState state, Level level, BlockPos pos, BlockEntity blockEntity, Entity breaker,
                                            ItemStack tool, Operation<Void> vanilla) {
        if (level instanceof ServerLevel here && breaker instanceof ServerPlayer player
                && BotDrops.take(state, here, pos, blockEntity, player, tool)) return;
        vanilla.call(state, level, pos, blockEntity, breaker, tool);
    }
}

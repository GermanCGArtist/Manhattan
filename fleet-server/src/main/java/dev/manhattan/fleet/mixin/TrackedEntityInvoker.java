package dev.manhattan.fleet.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Set;

/** One tracked entity and who is sent it. */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public interface TrackedEntityInvoker {
    @Invoker("updatePlayer")
    void fleet$updatePlayer(ServerPlayer player);

    @Accessor("entity")
    Entity fleet$entity();

    @Accessor("seenBy")
    Set<ServerPlayerConnection> fleet$seenBy();
}

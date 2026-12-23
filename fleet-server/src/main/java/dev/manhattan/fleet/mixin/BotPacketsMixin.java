package dev.manhattan.fleet.mixin;

import dev.manhattan.fleet.server.BotPackets;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Engine bots are not sent the packets they have no use for ({@link BotPackets}); everybody else is. */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class BotPacketsMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V",
            at = @At("HEAD"), cancellable = true)
    private void fleet$skipUnused(Packet<?> packet, ChannelFutureListener listener, CallbackInfo ci) {
        if (listener == null && (Object) this instanceof ServerGamePacketListenerImpl game
                && BotPackets.unused(game.player.getUUID(), packet)) {
            ci.cancel();
        }
    }
}

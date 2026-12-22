package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.manhattan.fleet.botlogin.BotLogin;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;
import java.util.List;
import java.util.Optional;

/** Fleet bots have their own cap, take no player slot, and never become operators. */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Shadow @Final private MinecraftServer server;
    @Shadow @Final private List<ServerPlayer> players;

    @Inject(method = "canPlayerLogin", at = @At("RETURN"), cancellable = true)
    private void fleet$botCap(SocketAddress address, NameAndId who, CallbackInfoReturnable<Component> cir) {
        if (cir.getReturnValue() != null || !BotLogin.isBot(who)) return;
        Component refusal = BotLogin.refusal(server, who, players);
        if (refusal != null) cir.setReturnValue(refusal);
    }

    @ModifyExpressionValue(method = "canPlayerLogin", at = @At(value = "INVOKE", target = "Ljava/util/List;size()I"))
    private int fleet$botsTakeNoSlot(int online) {
        return BotLogin.active(server) ? online - BotLogin.onlineBots(players) : online;
    }

    @Inject(method = "op(Lnet/minecraft/server/players/NameAndId;Ljava/util/Optional;Ljava/util/Optional;)V",
            at = @At("HEAD"), cancellable = true)
    private void fleet$neverOp(NameAndId who, Optional<?> permissions, Optional<?> bypass, CallbackInfo ci) {
        if (BotLogin.isBot(who)) {
            LoggerFactory.getLogger("manhattan-fleet").warn("[Fleet] {} is a bot and was NOT made an operator", who.name());
            ci.cancel();
        }
    }
}

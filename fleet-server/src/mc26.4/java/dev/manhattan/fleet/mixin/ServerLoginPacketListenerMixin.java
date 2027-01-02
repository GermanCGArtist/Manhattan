package dev.manhattan.fleet.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.authlib.GameProfile;
import dev.manhattan.fleet.botlogin.BotLogin;
import dev.manhattan.fleet.botlogin.BotLoginState;
import dev.manhattan.fleet.botlogin.BotRoster;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.crypto.SessionKeys;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fleet bot login: a registered bot gets an encrypted connection without the Mojang check, then has to answer the
 * challenge of {@link BotLogin}. Only names with + are touched; every other login runs the vanilla code.
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class ServerLoginPacketListenerMixin implements BotLoginState {
    @Shadow @Final private MinecraftServer server;
    @Shadow private String requestedUsername;

    @Shadow public abstract void disconnect(Component reason);
    @Shadow private void applyConnectionEncryption(GameProfile profile, SessionKeys keys) {}

    @Unique private volatile String fleet$botName;
    @Unique private volatile byte[] fleet$sessionHash;
    @Unique private volatile byte[] fleet$nonce;
    @Unique private volatile boolean fleet$proven;

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true)
    private void fleet$hello(ServerboundHelloPacket packet, CallbackInfo ci) {
        if (requestedUsername != null || !BotRoster.isBotName(packet.name()) || !BotLogin.active(server)) return;
        if (BotLogin.roster().isRegistered(packet.name())) {
            fleet$botName = packet.name();
        } else {
            disconnect(Component.literal(BotLogin.REFUSED + "not a registered bot"));
            ci.cancel();
        }
    }

    /** The "ask Mojang" flag: it goes into the key packet and into what both sides sign. */
    @ModifyArg(method = "handleHello", index = 3, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/crypto/SessionKeyExchange$ServerSideFactory;createServerSide(Lio/netty/channel/ChannelId;Ljava/lang/String;IZ)Lnet/minecraft/util/crypto/SessionKeyExchange;"))
    private boolean fleet$noMojangCheck(boolean shouldAuthenticate) {
        return shouldAuthenticate && fleet$botName == null;
    }

    /**
     * The keys are agreed and the client has signed them: instead of asking Mojang, switch encryption on and go on to
     * the challenge. The signature takes in both public keys and the shared secret, so it is this connection's alone.
     */
    @Inject(method = "handleKey", cancellable = true, at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/atomic/AtomicInteger;incrementAndGet()I"))
    private void fleet$key(ServerboundKeyPacket packet, CallbackInfo ci, @Local SessionKeys keys) {
        String name = fleet$botName;
        if (name == null) return;
        fleet$sessionHash = keys.computeIntegrityDigest();
        applyConnectionEncryption(UUIDUtil.createOfflineProfile(name), keys);
        ci.cancel();
    }

    /** The last gate: whatever happened before, a bot without a proof never gets past here. */
    @Inject(method = "verifyLoginAndFinishConnectionSetup", at = @At("HEAD"), cancellable = true)
    private void fleet$requireProof(GameProfile profile, CallbackInfo ci) {
        if (fleet$botName != null && !fleet$proven) {
            disconnect(Component.literal(BotLogin.REFUSED + "wrong or missing secret"));
            ci.cancel();
        }
    }

    @Override public String fleet$botName() { return fleet$botName; }
    @Override public byte[] fleet$sessionHash() { return fleet$sessionHash; }
    @Override public byte[] fleet$nonce() { return fleet$nonce; }
    @Override public void fleet$setNonce(byte[] nonce) { fleet$nonce = nonce; }
    @Override public void fleet$setProven() { fleet$proven = true; }
}

package dev.manhattan.fleet.mixin;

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
import net.minecraft.util.Crypt;
import net.minecraft.util.CryptException;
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
    @Shadow private void startClientVerification(GameProfile profile) {}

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

    /** The hello packet's "ask Mojang" flag. */
    @ModifyArg(method = "handleHello", index = 3, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/login/ClientboundHelloPacket;<init>(Ljava/lang/String;[B[BZ)V"))
    private boolean fleet$noMojangCheck(boolean shouldAuthenticate) {
        return shouldAuthenticate && fleet$botName == null;
    }

    /** Encryption is on: instead of asking Mojang, go on to the challenge. */
    @Inject(method = "handleKey", cancellable = true, at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/network/Connection;setEncryptionKey(Ljavax/crypto/Cipher;Ljavax/crypto/Cipher;)V"))
    private void fleet$key(ServerboundKeyPacket packet, CallbackInfo ci) {
        String name = fleet$botName;
        if (name == null) return;
        try {
            var keys = server.getKeyPair();
            fleet$sessionHash = Crypt.digestData("", keys.getPublic(), packet.getSecretKey(keys.getPrivate()));
        } catch (CryptException e) {
            throw new IllegalStateException("Protocol error", e);
        }
        startClientVerification(UUIDUtil.createOfflineProfile(name));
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

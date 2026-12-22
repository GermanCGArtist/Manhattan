package dev.manhattan.fleet.mixin;

import dev.manhattan.fleet.botlogin.BotLogin;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Admitted Fleet bots need no whitelist entry and no free player slot; bans still apply to them. */
@Mixin(DedicatedPlayerList.class)
public abstract class DedicatedPlayerListMixin {
    @Inject(method = {"isWhiteListed", "canBypassPlayerLimit"}, at = @At("HEAD"), cancellable = true)
    private void fleet$admitBots(NameAndId who, CallbackInfoReturnable<Boolean> cir) {
        if (BotLogin.isAdmitted(((PlayerList) (Object) this).getServer(), who)) cir.setReturnValue(true);
    }
}

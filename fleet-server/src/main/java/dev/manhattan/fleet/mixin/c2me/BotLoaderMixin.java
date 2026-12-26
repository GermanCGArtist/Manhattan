package dev.manhattan.fleet.mixin.c2me;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.manhattan.fleet.server.BotDistances;
import net.minecraft.server.level.ChunkMap;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * C2ME loads the ground beyond the simulation distance with a loader of its own, which walks a spiral as far as the
 * view distance around every chunk with a player. Around a chunk with only bots the spiral ends sooner. Runs on C2ME's
 * scheduler thread. Its mixin config is not required: another C2ME only loses this ({@link BotDistances#tick}).
 */
@Pseudo
@Mixin(targets = "com.ishland.c2me.notickvd.common.PlayerNoTickLoader", remap = false)
public abstract class BotLoaderMixin {
    @Shadow @Final private ChunkMap tacs;

    // The lambda in the constructor that makes the spiral of a chunk.
    @ModifyExpressionValue(method = "/^lambda\\$new\\$[0-9]+$/", require = 0, at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lcom/ishland/c2me/notickvd/common/PlayerNoTickLoader;viewDistance:I"))
    private int fleet$shorterForBots(int distance, long chunk) {
        BotDistances.c2meAsked();
        BotDistances.Chunks chunks = ((BotDistances.Holder) tacs).fleet$chunks();
        return chunks.fleet$onlyBots(chunk) ? Math.max(1, distance - chunks.fleet$viewCut()) : distance;
    }
}

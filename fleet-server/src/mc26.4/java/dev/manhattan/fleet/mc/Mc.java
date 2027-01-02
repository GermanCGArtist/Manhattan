package dev.manhattan.fleet.mc;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/** What is called differently from one Minecraft version to the next. */
public final class Mc {
    private Mc() {}

    /** The experience of an ore, silverfish and the like. */
    public static void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, ServerPlayer player) {
        state.spawnAfterBreak(level, pos, tool, true, player);
    }

    /** Runs a command as the server. Its result, or what is wrong with it. */
    public static int execute(MinecraftServer server, String command) throws CommandSyntaxException {
        CommandSourceStack source = server.createCommandSourceStack().withSuppressedOutput();
        return server.getCommands().parseBox().parse(command, ParseContext.of(source)).unpack()
                .executeAll(source, (context, success, result) -> {});
    }

    /** The biome at a block, from the noise where the chunk is not there. */
    public static Holder<Biome> uncachedBiome(ServerLevel level, int x, int y, int z) {
        return level.getUncachedBiome(x, y, z);
    }
}

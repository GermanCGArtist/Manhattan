package dev.manhattan.fleet.server;

import dev.manhattan.fleet.mc.Mc;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Puts what an Engine bot breaks in the section it has leased straight into its inventory (botDropsToInventory, off by
 * default): thousands of items lying about are the largest cost of many digging bots. What does not fit falls as usual.
 *
 * <p>Only a player's own break asks this (BotDropsMixin). Pistons, explosions, water and blocks that pop off by
 * themselves drop as before, so farms and dupers do not notice it.
 */
public final class BotDrops {
    /** Whether this player may have the drops of a block it broke there. */
    interface Rule {
        boolean allows(ServerPlayer player, BlockPos pos);
    }

    private static final Rule NOBODY = (player, pos) -> false;
    private static volatile Rule rule = NOBODY;

    private BotDrops() {}

    static void use(Rule next) {
        rule = next == null ? NOBODY : next;
    }

    static boolean on() {
        return rule != NOBODY;
    }

    /** Does what Block.dropResources does, with the bot's inventory before the ground; false: not done, drop as usual. */
    public static boolean take(BlockState state, ServerLevel level, BlockPos pos, BlockEntity blockEntity, ServerPlayer player, ItemStack tool) {
        if (!level.getGameRules().get(GameRules.BLOCK_DROPS) || !rule.allows(player, pos)) return false;
        for (ItemStack drop : Block.getDrops(state, level, pos, blockEntity, player, tool)) {
            if (drop.isEmpty()) continue;
            Item item = drop.getItem();
            int count = drop.getCount();
            player.getInventory().add(drop);
            int taken = count - drop.getCount();
            if (taken > 0) player.awardStat(Stats.ITEM_PICKED_UP.get(item), taken);
            if (!drop.isEmpty()) Block.popResource(level, pos, drop);
        }
        Mc.spawnAfterBreak(state, level, pos, tool, player);
        return true;
    }
}

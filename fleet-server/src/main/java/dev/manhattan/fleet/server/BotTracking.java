package dev.manhattan.fleet.server;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * How often an Engine bot's own moves make the server look for entities the bot should see. Vanilla goes through every
 * tracked entity of the world for each position packet: 64 bots over the drops of their digging spent two thirds of the
 * main thread there, with ticks of two seconds. The world's tick looks anyway when a player enters another section, and a
 * new entity is shown to everybody near it at once, so once every few ticks is enough for a bot.
 */
public final class BotTracking {
    private static volatile EngineBots bots;
    private static volatile int every = 1;
    /** By player, the server tick of the last look. Main thread only. */
    private static final Map<UUID, Integer> LAST = new HashMap<>();

    private BotTracking() {}

    /** @param ticks 1 or less: every packet, as vanilla does */
    public static void use(EngineBots engineBots, int ticks) {
        bots = engineBots;
        every = ticks;
    }

    /** Whether this position packet of the player may go without the look at every entity. */
    public static boolean skip(UUID player, int tick) {
        EngineBots b = bots;
        if (b == null || every <= 1 || !b.contains(player)) return false;
        Integer last = LAST.get(player);
        if (last != null && tick >= last && tick - last < every) return true;
        LAST.put(player, tick);
        return false;
    }

    public static void forget(UUID player) {
        LAST.remove(player);
    }
}

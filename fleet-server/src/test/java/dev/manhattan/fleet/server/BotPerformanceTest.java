package dev.manhattan.fleet.server;

import java.util.UUID;

/** What the server does differently for Engine bots (docs/FLEET.md, "Many bots on one server"). */
final class BotPerformanceTest {
    private BotPerformanceTest() {}

    static int runAll() throws Exception {
        recognition();
        distances();
        return 2;
    }

    private static void recognition() {
        EngineBots bots = new EngineBots();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        check(bots.hello(a, "engine") && bots.contains(a), "an Engine's hello");
        check(!bots.hello(a, "engine") && bots.size() == 1, "the same hello again changes nothing");
        check(!bots.hello(b, "") && !bots.contains(b), "a hello without the field: a Java client or an older Engine");
        check(!bots.hello(b, "java") && !bots.contains(b), "another client");
        check(bots.hello(a, "") && !bots.contains(a), "the last hello counts");
        bots.hello(a, "engine");
        check(bots.forget(a) && !bots.contains(a), "forgotten on disconnect");
        check(!bots.forget(b), "nobody to forget");
    }

    private static void distances() {
        EngineBots bots = new EngineBots();
        UUID a = UUID.randomUUID();
        bots.hello(a, "engine");
        BotDistances.use(bots, 4, 6);
        check(BotDistances.isBot(a) && !BotDistances.isBot(UUID.randomUUID()), "only bots get their own distances");
        check(BotDistances.simulation(16) == 4 && BotDistances.view(32, 16) == 6, "shorter than the server's");
        check(BotDistances.simulation(3) == 3 && BotDistances.view(5, 3) == 5, "never longer than the server's");
        BotDistances.use(bots, 8, 6);
        check(BotDistances.view(32, 16) == 8, "everything that ticks is loaded");
        BotDistances.use(bots, 0, 6);
        check(BotDistances.simulation(16) == 16 && BotDistances.view(32, 16) == 16, "0 keeps the server's simulation distance");
        BotDistances.use(bots, 1, 0);
        check(BotDistances.simulation(16) == 2 && BotDistances.view(32, 16) == 32, "0 keeps the server's view distance");
        BotDistances.use(bots, 0, 0);
        check(!BotDistances.isBot(a), "both off: a bot is like anybody");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("BotPerformanceTest: " + what);
    }
}

package dev.manhattan.fleet.server;

import java.util.UUID;

/** What the server does differently for Engine bots (docs/FLEET.md, "Many bots on one server"). */
final class BotPerformanceTest {
    private BotPerformanceTest() {}

    static int runAll() throws Exception {
        recognition();
        return 1;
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

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("BotPerformanceTest: " + what);
    }
}

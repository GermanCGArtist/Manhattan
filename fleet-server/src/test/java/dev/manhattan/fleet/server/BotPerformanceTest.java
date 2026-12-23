package dev.manhattan.fleet.server;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import java.util.UUID;

/** What the server does differently for Engine bots (docs/FLEET.md, "Many bots on one server"). */
final class BotPerformanceTest {
    private BotPerformanceTest() {}

    static int runAll() throws Exception {
        recognition();
        entityFilter();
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

    /** The Engine's table against this Minecraft's own entity types: a stale table would hide a new mob from the bots. */
    private static void entityFilter() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int shown = 0;
        for (EntityType<?> t : BuiltInRegistries.ENTITY_TYPE) {
            String name = BuiltInRegistries.ENTITY_TYPE.getKey(t).getPath();
            boolean wanted = name.equals("item") || name.equals("falling_block") || t.getCategory() == MobCategory.MONSTER;
            check(BotView.keeps(t) == wanted, name + (wanted ? " must be shown" : " must be hidden"));
            if (wanted) shown++;
        }
        check(shown == BotView.keptNames().size(), "every name in the table is an entity type");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("BotPerformanceTest: " + what);
    }
}

package dev.manhattan.fleet.server;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** What the server does differently for Engine bots (docs/FLEET.md, "Many bots on one server"). */
final class BotPerformanceTest {
    private BotPerformanceTest() {}

    static int runAll() throws Exception {
        recognition();
        distances();
        entityFilter();
        leanSnapshot();
        dropsNeedALease();
        return 5;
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

    /** The Engine's table against this Minecraft's own entity types: a stale table would hide a new mob from the bots. */
    private static void entityFilter() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int shown = 0;
        for (EntityType<?> t : BuiltInRegistries.ENTITY_TYPE) {
            String name = BuiltInRegistries.ENTITY_TYPE.getKey(t).getPath();
            boolean wanted = name.equals("item") || name.equals("falling_block") || BotView.HARMLESS.contains(name) || t.getCategory() == MobCategory.MONSTER;
            check(BotView.keeps(t) == wanted, name + (wanted ? " must be shown" : " must be hidden"));
            if (wanted) shown++;
        }
        check(shown == BotView.keptNames().size(), "every name in the table is an entity type");
    }

    private static void leanSnapshot() {
        FleetModels.FleetJob job = new FleetModels.FleetJob();
        job.jobId = "job_1";
        job.status = FleetModels.JobStatus.ACTIVE;
        List<FleetModels.FleetJob> jobs = List.of(job);
        EngineSnapshot s = new EngineSnapshot();
        check("{\"jobs\":[{\"jobId\":\"job_1\",\"status\":\"ACTIVE\"}]}".equals(String.valueOf(s.due(jobs, 10))), "the job states, nothing else");
        check(s.due(jobs, 10) == null, "nothing changed: nothing sent");
        job.status = FleetModels.JobStatus.PAUSED;
        check(s.due(jobs, 10) != null, "a new state goes out");
        check(s.due(List.of(), 10) != null && s.due(List.of(), 10) == null, "a removed job goes out");
        check(s.due(List.of(), EngineSnapshot.REPEAT_TICKS - 20) == null, "not yet 10 s");
        check(s.due(List.of(), 10) != null, "again after 10 s");
        s.sendNext();
        check(s.due(List.of(), 1) != null, "again after a bot joined");
    }

    private static void dropsNeedALease() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        FleetConfig config = new FleetConfig();
        FleetManager fm = new FleetManager(config, clock::get);
        String ow = "minecraft:overworld", bot = UUID.randomUUID().toString(), idle = UUID.randomUUID().toString();
        for (String u : List.of(bot, idle)) fm.registerBot(u, u.substring(0, 6), FleetModels.ClientMode.WORKER, List.of(), null, ow, 0, 64, 0);
        String project = """
                {"chunkSize":16,"places":{"areas":{"a":[[2,60,2,40,70,10]]}},
                 "tasks":[{"id":"dig","kind":"CLEAR_AREA","areaName":"a"}]}""";
        FleetModels.FleetJob job = fm.submitJob("p", "p", project, ow, new FleetModels.AssignmentPolicy(),
                List.of(new FleetModels.ChunkSpec("dig/0,0", 0, 0, 8, 8)), List.of(), "Ed");
        check(!fm.leaseCovers(bot, ow, 5, 65, 5), "no lease yet");
        check(!fm.claimWork(bot, ow, 0, 64, 0, null).idle, "the bot gets the section");
        check(fm.leaseCovers(bot, ow, 5, 65, 5) && fm.leaseCovers(bot, ow, 15, 60, 10), "inside the section's box");
        check(!fm.leaseCovers(bot, ow, 16, 65, 5), "the next section of the same area");
        check(!fm.leaseCovers(bot, ow, 1, 65, 5) && !fm.leaseCovers(bot, ow, 5, 71, 5), "in the section, outside the area");
        check(!fm.leaseCovers(bot, "minecraft:the_nether", 5, 65, 5), "another dimension");
        check(!fm.leaseCovers(idle, ow, 5, 65, 5), "a bot without a lease");
        fm.bot(bot).mode = FleetModels.ClientMode.BOTH;
        check(!fm.leaseCovers(bot, ow, 5, 65, 5), "only a WORKER");
        fm.bot(bot).mode = FleetModels.ClientMode.WORKER;
        clock.addAndGet(config.leaseTtlSeconds * 1000L);
        check(!fm.leaseCovers(bot, ow, 5, 65, 5), "the lease has run out");
        fm.cancelJob(job.jobId);
        check(!fm.leaseCovers(bot, ow, 5, 65, 5), "the job is gone");
        check(!new FleetConfig().botDropsToInventory, "off unless someone turns it on");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("BotPerformanceTest: " + what);
    }
}

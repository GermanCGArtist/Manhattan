package dev.manhattan.fleet.bench;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Test-only: the server's side of the experiment format (docs/EXPERIMENTS.md). Every line is {@code DEMING_METRIC} and
 * one JSON object: every five seconds the tick time, entities, players and memory, and each player's death with its
 * real damage source (an Engine only knows who hurt the bot last).
 */
final class Metrics {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-metrics");
    private static boolean on;

    private Metrics() {}

    static void register() {
        if (on) return;
        on = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 100 == 0) sample(server);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(entity instanceof ServerPlayer p)) return;
            JsonObject o = line("death");
            o.addProperty("worker", p.getGameProfile().name());
            o.addProperty("cause", source.getMsgId());
            o.addProperty("killer", kind(source.getEntity()));
            LOG.info("DEMING_METRIC {}", o);
        });
    }

    /** "skeleton", or null for no entity. */
    static String kind(Entity e) {
        return e == null ? null : e.getType().toShortString();
    }

    private static JsonObject line(String event) {
        JsonObject o = new JsonObject();
        o.addProperty("v", 1);
        o.addProperty("event", event);
        o.addProperty("ts_ms", System.currentTimeMillis());
        return o;
    }

    private static void metric(String name, double value, String unit) {
        JsonObject o = line("metric");
        o.addProperty("name", name);
        o.addProperty("value", Math.round(value * 100) / 100.0);
        o.addProperty("unit", unit);
        LOG.info("DEMING_METRIC {}", o);
    }

    private static void sample(MinecraftServer server) {
        int entities = 0;
        for (Entity e : server.overworld().getAllEntities()) if (!(e instanceof ServerPlayer)) entities++;
        Runtime rt = Runtime.getRuntime();
        metric("mspt", server.getAverageTickTimeNanos() / 1e6, "ms");
        metric("entities", entities, "count");
        metric("players", server.getPlayerList().getPlayerCount(), "count");
        metric("server_heap", (rt.totalMemory() - rt.freeMemory()) / 1048576.0, "MB");
    }
}

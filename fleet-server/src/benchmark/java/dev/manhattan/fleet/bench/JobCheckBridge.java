package dev.manhattan.fleet.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.manhattan.fleet.server.FleetManager;
import dev.manhattan.fleet.server.FleetModels.*;
import dev.manhattan.fleet.server.FleetServerMod;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.gamerules.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Test-only: runs small Fleet jobs of every kind on a flat world, one after the other, and checks the world after each.
 * Inert unless {@code server.properties} names the case file in {@code manhattan-jobcheck} (written by
 * {@code tests/suite/job_check.py}). A case has {@code setup} commands, the {@code project}, its {@code sections}, the
 * {@code state} every section must end in (DONE, DEFERRED or FAILED), a {@code reason} text one of them must give, a
 * section that may be handed out only {@code once} and {@code checks}: commands that must succeed.
 */
public final class JobCheckBridge implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-jobcheck");

    private JsonArray cases;
    private int bots, index = -1, ticks, stepTick;
    private String jobId;
    private boolean finished;

    @Override
    public void onInitialize() {
        Path props = Path.of("server.properties");
        if (!Files.exists(props)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(props, StandardCharsets.UTF_8)) {
            p.load(r);
            String file = p.getProperty("manhattan-jobcheck", "");
            if (file.isBlank()) return;
            JsonObject o = JsonParser.parseString(Files.readString(Path.of(file), StandardCharsets.UTF_8)).getAsJsonObject();
            cases = o.getAsJsonArray("cases");
            bots = o.get("bots").getAsInt();
        } catch (Exception e) {
            LOG.error("cannot read the case file: {}", e.toString());
            return;
        }
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            server.getGameRules().set(GameRules.KEEP_INVENTORY, true, server);
            // (slimes spawn on a flat world and shove the bots about)
            run(server, "difficulty peaceful");
            run(server, "time set noon");
            run(server, "gamerule advance_time false");
            // (grass grew over a block of dirt before the check read it)
            run(server, "gamerule random_tick_speed 0");
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private static void run(MinecraftServer server, String cmd) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    private static boolean holds(MinecraftServer server, String cmd) {
        try {
            return server.getCommands().getDispatcher().execute(cmd, server.createCommandSourceStack().withSuppressedOutput()) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void tick(MinecraftServer server) {
        FleetServerMod mod = FleetServerMod.instance();
        FleetManager fm = mod != null ? mod.manager() : null;
        if (finished || fm == null || ++ticks % 10 != 0) return;
        if (index < 0) {
            int workers = 0;
            for (BotRecord b : fm.botsView()) if (b.online && b.mode != ClientMode.EDITOR) workers++;
            if (workers < bots) return;
            // a paused job keeps the Engine's bots waiting between the cases (with none they leave)
            JsonObject idle = new JsonObject();
            idle.addProperty("id", "idle");
            fm.submitJob("idle", "idle", idle.toString(), "minecraft:overworld", new AssignmentPolicy(),
                    List.of(new ChunkSpec("idle/0,0", 0, 0, 0, 0)), List.of(), "JobCheck").status = JobStatus.PAUSED;
            next(server);
            return;
        }
        JsonObject c = cases.get(index).getAsJsonObject();
        if (jobId == null) {
            // the setup has settled and the bots have their items
            if (ticks < stepTick + 60) return;
            List<ChunkSpec> sections = new ArrayList<>();
            for (JsonElement e : c.getAsJsonArray("sections")) {
                String[] at = e.getAsString().substring(e.getAsString().indexOf('/') + 1).split(",");
                int x = Integer.parseInt(at[0]), z = Integer.parseInt(at[1]);
                sections.add(new ChunkSpec(e.getAsString(), Math.floorDiv(x, 16), Math.floorDiv(z, 16), x + 8, z + 8));
            }
            var policy = new AssignmentPolicy();
            policy.maxBots = bots;
            JsonObject project = c.getAsJsonObject("project");
            jobId = fm.submitJob(project.get("id").getAsString(), project.get("id").getAsString(), project.toString(),
                    "minecraft:overworld", policy, sections, List.of(), "JobCheck").jobId;
            stepTick = ticks;
            return;
        }
        FleetJob job = fm.jobsView().get(jobId);
        ChunkState want = ChunkState.valueOf(c.get("state").getAsString());
        int there = 0, over = 0;
        StringBuilder why = new StringBuilder();
        for (ChunkEntry ce : job.chunks.values()) {
            if (ce.state == want) there++;
            if (ce.state == ChunkState.DONE || ce.state == ChunkState.FAILED) over++;
            why.append(ce.chunkKey).append('=').append(ce.state).append(" (").append(ce.reason).append(") ");
        }
        boolean timeout = ticks > stepTick + 20 * c.get("seconds").getAsInt();
        if (there < job.chunks.size() && over < job.chunks.size() && !timeout) return;
        List<String> bad = new ArrayList<>();
        if (there < job.chunks.size()) bad.add(timeout ? "timeout" : "wrong end state");
        if (c.has("reason") && !why.toString().contains(c.get("reason").getAsString())) bad.add("reason lacks '" + c.get("reason").getAsString() + "'");
        if (c.has("once")) {
            ChunkEntry ce = job.chunks.get(c.get("once").getAsString());
            if (ce == null || ce.leaseEpoch != 1) bad.add(c.get("once").getAsString() + " handed out " + (ce == null ? 0 : ce.leaseEpoch) + " times");
        }
        for (JsonElement e : c.getAsJsonArray("checks")) if (!holds(server, e.getAsString())) bad.add(e.getAsString());
        JsonObject r = new JsonObject();
        r.addProperty("case", c.get("name").getAsString());
        r.addProperty("pass", bad.isEmpty());
        r.addProperty("seconds", (ticks - stepTick) / 20);
        r.addProperty("sections", why.toString().trim());
        JsonArray f = new JsonArray();
        bad.stream().limit(20).forEach(f::add);
        r.add("failed", f);
        r.addProperty("failed_checks", bad.size());
        LOG.info("JOBCHECK {}", r);
        if (!job.status.ended()) fm.cancelJob(jobId);
        next(server);
    }

    private void next(MinecraftServer server) {
        jobId = null;
        stepTick = ticks;
        if (++index >= cases.size()) {
            finished = true;
            LOG.info("JOBCHECK_END");
            return;
        }
        for (JsonElement e : cases.get(index).getAsJsonObject().getAsJsonArray("setup")) run(server, e.getAsString());
        for (ServerPlayer p : server.getPlayerList().getPlayers()) p.getFoodData().setFoodLevel(20);
    }
}

package dev.manhattan.fleet.bench;

import dev.manhattan.fleet.mc.Args;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.manhattan.fleet.server.BotDistances;
import dev.manhattan.fleet.server.EngineBots;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Test only, for tests/suite/bot_distance_check.py: {@code /botdist} puts players that never connected into the
 * overworld's chunk tickets and counts the chunks that tick and that are loaded.
 */
public final class BotDistanceBridge implements ModInitializer {
    private final EngineBots bots = new EngineBots();
    private final Map<String, ServerPlayer> players = new HashMap<>();
    private final Map<String, SectionPos> at = new HashMap<>();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, env) -> dispatcher.register(Commands.literal("botdist")
                .then(Commands.literal("use").then(num("sim").then(num("view").executes(c -> {
                    BotDistances.use(bots, IntegerArgumentType.getInteger(c, "sim"), IntegerArgumentType.getInteger(c, "view"));
                    BotDistances.recheck(c.getSource().getServer());
                    return 1;
                }))))
                .then(Commands.literal("server").then(num("sim").then(num("view").executes(c -> {
                    var chunks = c.getSource().getServer().overworld().getChunkSource();
                    chunks.setSimulationDistance(IntegerArgumentType.getInteger(c, "sim"));
                    chunks.setViewDistance(IntegerArgumentType.getInteger(c, "view"));
                    return 1;
                }))))
                .then(Commands.literal("put").then(name().then(num("x").then(num("z").executes(c -> {
                    ServerLevel level = c.getSource().getServer().overworld();
                    String n = StringArgumentType.getString(c, "name");
                    ServerPlayer p = players.computeIfAbsent(n, k -> new ServerPlayer(level.getServer(), level,
                            new GameProfile(UUID.randomUUID(), k), ClientInformation.createDefault()));
                    SectionPos to = SectionPos.of(new ChunkPos(IntegerArgumentType.getInteger(c, "x"), IntegerArgumentType.getInteger(c, "z")), 0);
                    SectionPos from = at.put(n, to);
                    if (from != null) tickets(level).removePlayer(from, p);
                    tickets(level).addPlayer(to, p);
                    return 1;
                })))))
                .then(Commands.literal("gone").then(name().executes(c -> {
                    String n = StringArgumentType.getString(c, "name");
                    ServerPlayer p = players.remove(n);
                    bots.forget(p.getUUID());   // as on a disconnect: forgotten first, then out of the world
                    tickets(c.getSource().getServer().overworld()).removePlayer(at.remove(n), p);
                    return 1;
                })))
                .then(Commands.literal("hello").then(name().then(name("client").executes(c -> {
                    ServerPlayer p = players.get(StringArgumentType.getString(c, "name"));
                    if (bots.hello(p.getUUID(), StringArgumentType.getString(c, "client"))) BotDistances.recheck(p);
                    return 1;
                }))))
                .then(Commands.literal("count").then(num("x").then(num("z").executes(c -> {
                    ServerLevel level = c.getSource().getServer().overworld();
                    int cx = IntegerArgumentType.getInteger(c, "x"), cz = IntegerArgumentType.getInteger(c, "z");
                    int ticking = 0, loaded = 0;
                    for (int x = cx - 45; x <= cx + 45; x++) {
                        for (int z = cz - 45; z <= cz + 45; z++) {
                            if (tickets(level).inEntityTickingRange(ChunkPos.pack(x, z))) ticking++;
                            if (level.getChunkSource().getChunkNow(x, z) != null) loaded++;
                        }
                    }
                    LoggerFactory.getLogger("manhattan-fleet-bench").info("BOTDIST ticking={} loaded={}", ticking, loaded);
                    return 1;
                }))))));
    }

    private static DistanceManager tickets(ServerLevel level) {
        return (DistanceManager) ((BotDistances.Holder) level.getChunkSource().chunkMap).fleet$chunks();
    }

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<net.minecraft.commands.CommandSourceStack, Integer> num(String n) {
        return Commands.argument(n, Args.integer());
    }

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<net.minecraft.commands.CommandSourceStack, String> name(String... n) {
        return Commands.argument(n.length == 0 ? "name" : n[0], Args.word());
    }
}

package dev.manhattan.fleet.bench;

import dev.manhattan.fleet.mc.Args;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.NameAndId;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.UUID;

/**
 * Test only, for tests/suite/bot_login_check.py: {@code /botlogincheck <name>} asks the player list whether a person
 * with a Mojang account could log in now, since the test has no account to try it with.
 */
public final class BotLoginBridge implements ModInitializer {
    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, env) -> dispatcher.register(
                Commands.literal("botlogincheck").then(Commands.argument("name", Args.word()).executes(ctx -> {
                    String name = StringArgumentType.getString(ctx, "name");
                    Component no = ctx.getSource().getServer().getPlayerList().canPlayerLogin(
                            new InetSocketAddress("127.0.0.1", 1), new NameAndId(UUID.randomUUID(), name));
                    LoggerFactory.getLogger("manhattan-fleet-bench").info("BOTLOGIN {} {}", name,
                            no == null ? "ALLOWED" : "REFUSED " + no.getString());
                    return 1;
                }))));
    }
}

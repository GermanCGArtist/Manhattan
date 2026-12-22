package dev.manhattan.fleet.botlogin;

import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.buffer.Unpooled;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets registered bots join an online-mode server without a Mojang account. The connection is encrypted as usual, only
 * the Mojang check is replaced by a proof of the shared secret ({@link BotProof}). Everyone else logs in as always.
 */
public final class BotLogin {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet");
    public static final Identifier CHANNEL = Identifier.fromNamespaceAndPath("manhattan", "bot_login");
    /** The launcher stops retrying on a kick that starts with this. */
    public static final String REFUSED = "Bot login refused: ";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile BotRoster roster;
    /** Bot uuid -> the roster generation its last login was proven under. */
    private static final Map<UUID, Integer> PROVEN = new ConcurrentHashMap<>();

    private BotLogin() {}

    public static void init(Path configDir) {
        roster = new BotRoster(configDir.resolve("manhattan-fleet-bots.json"),
                configDir.resolve("manhattan-fleet-bots-pairing.json"));
        logError();

        ServerLoginConnectionEvents.QUERY_START.register((handler, server, sender, synchronizer) -> {
            BotLoginState st = (BotLoginState) handler;
            if (st.fleet$botName() == null) return;
            byte[] nonce = new byte[BotProof.NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            st.fleet$setNonce(nonce);
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeByte(BotProof.VERSION);
            buf.writeBytes(nonce);
            sender.sendPacket(CHANNEL, buf);
        });
        ServerLoginNetworking.registerGlobalReceiver(CHANNEL, (server, handler, understood, buf, synchronizer, sender) -> {
            BotLoginState st = (BotLoginState) handler;
            String name = st.fleet$botName();
            int gen = -1;
            if (understood && name != null && st.fleet$nonce() != null && buf.readableBytes() == BotProof.PROOF_BYTES) {
                byte[] answer = new byte[BotProof.PROOF_BYTES];
                buf.readBytes(answer);
                gen = roster.check(name, st.fleet$nonce(), st.fleet$sessionHash(), answer);
            }
            if (gen < 0) {
                handler.disconnect(Component.literal(REFUSED + "wrong or missing secret"));
                return;
            }
            PROVEN.put(UUIDUtil.createOfflinePlayerUUID(name), gen);
            st.fleet$setProven();
        });
    }

    public static BotRoster roster() {
        return roster;
    }

    public static void reload() {
        roster.reload();
        logError();
    }

    private static void logError() {
        if (roster.error() != null) {
            LOG.error("[Fleet] Bot login is off: config/manhattan-fleet-bots.json {}", roster.error());
        }
    }

    /** Offline-mode servers let anyone in under any name: the exemptions for bots must not apply there. */
    public static boolean active(MinecraftServer server) {
        BotRoster r = roster;
        return r != null && r.enabled() && server.usesAuthentication();
    }

    public static boolean isBot(NameAndId who) {
        return BotRoster.isBotName(who.name()) && who.id().equals(UUIDUtil.createOfflinePlayerUUID(who.name()));
    }

    public static boolean isBot(ServerPlayer player) {
        return isBot(new NameAndId(player.getGameProfile()));
    }

    /** A registered bot on a server where bot login is on. */
    public static boolean isAdmitted(MinecraftServer server, NameAndId who) {
        return active(server) && isBot(who) && roster.isRegistered(who.name());
    }

    public static int onlineBots(List<ServerPlayer> players) {
        int n = 0;
        for (ServerPlayer p : players) if (isBot(p)) n++;
        return n;
    }

    /**
     * Why this bot may not enter the world, or null. Asked at login and again right before the bot is placed in the
     * world, on the server thread, so a rotated secret or a full cap also stops a bot halfway through joining.
     */
    public static Component refusal(MinecraftServer server, NameAndId who, List<ServerPlayer> players) {
        if (!server.usesAuthentication()) return null;
        if (!isAdmitted(server, who)) return Component.literal(REFUSED + who.name() + " is not a registered bot");
        Integer gen = PROVEN.get(who.id());
        if (gen == null || gen != roster.generation()) return Component.literal(REFUSED + "the secret has changed");
        if (server.getPlayerList().isOp(who)) return Component.literal(REFUSED + "a bot must not be an operator");
        int others = 0;
        for (ServerPlayer p : players) if (isBot(p) && !p.getUUID().equals(who.id())) others++;
        return others >= roster.cap() ? Component.literal("All " + roster.cap() + " bot slots are taken") : null;
    }

    /** Kicks the online bots that may no longer be there. Returns how many. */
    public static int kickStale(MinecraftServer server, String reason) {
        if (!server.usesAuthentication()) return 0;
        int n = 0;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            if (!isBot(p)) continue;
            Integer gen = PROVEN.get(p.getUUID());
            if (isAdmitted(server, new NameAndId(p.getGameProfile())) && gen != null && gen == roster.generation()) continue;
            p.connection.disconnect(Component.literal(REFUSED + reason));
            n++;
        }
        return n;
    }
}

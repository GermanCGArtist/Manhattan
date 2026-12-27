package dev.manhattan.fleet.server;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * How far around an Engine bot the server ticks and loads chunks. Minecraft has one simulation distance and one view
 * distance for everybody: with a view distance of 32 a bot that asks for 5 chunks still keeps 4,225 of them loaded.
 *
 * <p>Both only ever make a distance shorter, and only for a chunk in which nobody but bots stands: where a player is
 * near, the player's own distances cover the ground as always.
 */
public final class BotDistances {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-fleet-server");
    private static final int SHORTEST = 2;
    private static final int CHECK_EVERY_TICKS = 200;

    private static volatile EngineBots bots;
    private static volatile int simulation;
    private static volatile int view;
    /** C2ME loads the chunks beyond the simulation distance itself; true once its loader asked us how far. */
    private static volatile boolean c2meAsked;
    private static int silentChecks;

    private BotDistances() {}

    /** What a level's chunk tickets offer, implemented by the mixin on DistanceManager. */
    public interface Chunks {
        /** Looks again at who stands where, after a player became a bot or the settings changed. Main thread. */
        void fleet$recheck();

        /** Whether only bots stand in this chunk. Any thread. */
        boolean fleet$onlyBots(long chunk);

        /** By how many chunks a bot's view distance is shorter than everybody's. Any thread. */
        int fleet$viewCut();

        /** The level at which a chunk with only bots starts to spread loading tickets that reach {@code reach} chunks. */
        int fleet$sourceLevel(long chunk, int reach);

        void fleet$tracker(Tracker tracker);

        /** The tracker got a new reach. */
        void fleet$reseat();
    }

    /** The loading tickets around players, implemented by the mixin on DistanceManager's PlayerTicketTracker. */
    public interface Tracker {
        /** The level an occupied chunk starts at: 0, or more when only bots stand there. */
        int fleet$sourceLevel(long chunk);

        void fleet$reseat(long chunk);
    }

    /** Access to {@link Chunks} from a level's ChunkMap. */
    public interface Holder {
        Chunks fleet$chunks();
    }

    /** @param simulationDistance,viewDistance 0 or less: the server's own */
    public static void use(EngineBots engineBots, int simulationDistance, int viewDistance) {
        bots = engineBots;
        simulation = simulationDistance;
        view = viewDistance;
    }

    public static boolean isBot(UUID player) {
        EngineBots b = bots;
        return b != null && (simulation > 0 || view > 0) && b.contains(player);
    }

    /** A bot's simulation distance on a server with this one. */
    public static int simulation(int server) {
        int s = simulation;
        return s <= 0 ? server : Math.min(server, Math.max(SHORTEST, s));
    }

    /** A bot's view distance; never shorter than its simulation distance, since only loaded chunks can tick. */
    public static int view(int server, int serverSimulation) {
        int v = view;
        return v <= 0 ? server : Math.min(server, Math.max(v, simulation(serverSimulation)));
    }

    public static void recheck(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) recheck(level);
    }

    public static void recheck(ServerPlayer player) {
        recheck(player.level());
    }

    private static void recheck(ServerLevel level) {
        ((Holder) level.getChunkSource().chunkMap).fleet$chunks().fleet$recheck();
    }

    public static boolean c2me() {
        return C2me.LOADED;
    }

    public static void c2meAsked() {
        c2meAsked = true;
    }

    /** Says so once when this C2ME does not ask us: its loader changed, and bots load as much as players do. */
    public static void tick(int tick) {
        if (tick % CHECK_EVERY_TICKS != 0 || c2meAsked || silentChecks < 0 || view <= 0 || !c2me()) return;
        EngineBots b = bots;
        if (b == null || b.size() == 0) return;
        if (++silentChecks < 2) return;
        silentChecks = -1;
        LOG.warn("[Fleet] botViewDistance has no effect on the chunks this version of C2ME loads: bots load as many as players.");
    }

    /** On its own, so that unit tests without a Fabric loader can use the rest. */
    private static final class C2me {
        static final boolean LOADED = FabricLoader.getInstance().isModLoaded("c2me-notickvd");
    }
}

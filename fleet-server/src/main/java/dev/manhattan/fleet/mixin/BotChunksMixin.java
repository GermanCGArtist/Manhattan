package dev.manhattan.fleet.mixin;

import dev.manhattan.fleet.server.BotDistances;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A chunk in which only Engine bots stand ticks and loads less ground around it ({@link BotDistances}). */
@Mixin(DistanceManager.class)
public abstract class BotChunksMixin implements BotDistances.Chunks {
    @Shadow @Final private Long2ObjectMap<ObjectSet<ServerPlayer>> playersPerChunk;
    @Shadow @Final private TicketStorage ticketStorage;
    @Shadow private int simulationDistance;

    @Shadow private int getPlayerTicketLevel() { throw new AssertionError(); }
    @Shadow protected abstract void updatePlayerTickets(int viewDistance);

    /** Read by C2ME's loader on its own thread. */
    @Unique private final Set<Long> fleet$botChunks = ConcurrentHashMap.newKeySet();
    /** The level of the simulation ticket of chunks whose ticket is not the server's usual one. */
    @Unique private final Long2IntMap fleet$tickets = new Long2IntOpenHashMap();
    // No initial values: DistanceManager's own constructor may set these before a mixin's would run.
    @Unique private BotDistances.Tracker fleet$tracker;
    @Unique private volatile int fleet$viewDistance;
    @Unique private volatile int fleet$viewCut;
    @Unique private boolean fleet$playerCame;
    @Unique private boolean fleet$newSimulation;
    @Unique private boolean fleet$inViewChange;
    /** C2ME keeps the tracker's tickets to the simulation distance and loads the rest itself. */
    @Unique private boolean fleet$trackerSimulates;

    // Before anything else in addPlayer: C2ME hands the chunk to its loader's thread in the middle of it.
    @Inject(method = "addPlayer", at = @At("HEAD"))
    private void fleet$whoComes(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        long chunk = pos.chunk().pack();
        ObjectSet<ServerPlayer> here = playersPerChunk.get(chunk);
        fleet$playerCame = false;
        if (BotDistances.isBot(player.getUUID()) && (here == null || fleet$allBots(here))) fleet$botChunks.add(chunk);
        else fleet$playerCame = fleet$botChunks.remove(chunk);
    }

    @Inject(method = "addPlayer", at = @At("TAIL"))
    private void fleet$came(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        fleet$apply(pos.chunk().pack());
        if (fleet$playerCame) fleet$reloadC2me();
    }

    @Inject(method = "removePlayer", at = @At("TAIL"))
    private void fleet$left(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        long chunk = pos.chunk().pack();
        ObjectSet<ServerPlayer> here = playersPerChunk.get(chunk);
        if (here != null && !here.isEmpty()) {
            if (fleet$look(chunk, here)) fleet$reloadC2me();
            return;
        }
        fleet$botChunks.remove(chunk);
        if (fleet$tickets.containsKey(chunk)) {
            ticketStorage.removeTicket(chunk, new Ticket(TicketType.PLAYER_SIMULATION, fleet$tickets.remove(chunk)));
        }
    }

    @Inject(method = "updateSimulationDistance", at = @At("HEAD"))
    private void fleet$beforeSimulation(int distance, CallbackInfo ci) {
        fleet$newSimulation = distance != simulationDistance;
    }

    @Inject(method = "updateSimulationDistance", at = @At("TAIL"))
    private void fleet$afterSimulation(int distance, CallbackInfo ci) {
        if (!fleet$newSimulation) return;
        fleet$tickets.clear();   // it just gave every one of these tickets the usual level
        fleet$recheck();
    }

    @Inject(method = "updatePlayerTickets", at = @At("HEAD"))
    private void fleet$newView(int distance, CallbackInfo ci) {
        fleet$viewDistance = distance;
        fleet$viewCut = distance - BotDistances.view(distance, simulationDistance);
        fleet$inViewChange = true;
    }

    @Inject(method = "updatePlayerTickets", at = @At("RETURN"))
    private void fleet$newViewDone(int distance, CallbackInfo ci) {
        fleet$inViewChange = false;
    }

    @Override
    public void fleet$recheck() {
        for (Long2ObjectMap.Entry<ObjectSet<ServerPlayer>> e : playersPerChunk.long2ObjectEntrySet()) {
            fleet$look(e.getLongKey(), e.getValue());
        }
        fleet$viewCut = fleet$viewDistance - BotDistances.view(fleet$viewDistance, simulationDistance);
        fleet$reloadC2me();
    }

    /** Takes over who stands in an occupied chunk; true when that changed whether it is the bots' alone. */
    @Unique
    private boolean fleet$look(long chunk, ObjectSet<ServerPlayer> here) {
        boolean changed = fleet$allBots(here) ? fleet$botChunks.add(chunk) : fleet$botChunks.remove(chunk);
        fleet$apply(chunk);
        return changed;
    }

    /** Gives an occupied chunk the tickets it should have. */
    @Unique
    private void fleet$apply(long chunk) {
        int usual = getPlayerTicketLevel();
        int want = usual;
        if (fleet$botChunks.contains(chunk)) {
            want = Math.max(usual, ChunkLevel.byStatus(FullChunkStatus.ENTITY_TICKING) - BotDistances.simulation(simulationDistance));
        }
        int had = fleet$tickets.containsKey(chunk) ? fleet$tickets.get(chunk) : usual;
        ticketStorage.addTicket(chunk, new Ticket(TicketType.PLAYER_SIMULATION, want));
        if (had != want) ticketStorage.removeTicket(chunk, new Ticket(TicketType.PLAYER_SIMULATION, had));
        if (want == usual) {
            fleet$tickets.remove(chunk);
        } else {
            ticketStorage.removeTicket(chunk, new Ticket(TicketType.PLAYER_SIMULATION, usual));
            fleet$tickets.put(chunk, want);
        }
        if (fleet$tracker != null) fleet$tracker.fleet$reseat(chunk);
    }

    @Unique
    private static boolean fleet$allBots(ObjectSet<ServerPlayer> players) {
        for (ServerPlayer p : players) {
            if (!BotDistances.isBot(p.getUUID())) return false;
        }
        return true;
    }

    /** C2ME keeps the distance it started a chunk with; given the view distance again it starts all of them anew. */
    @Unique
    private void fleet$reloadC2me() {
        if (fleet$viewDistance > 0 && BotDistances.c2me()) updatePlayerTickets(fleet$viewDistance);
    }

    @Override
    public boolean fleet$onlyBots(long chunk) {
        return fleet$botChunks.contains(chunk);
    }

    @Override
    public int fleet$viewCut() {
        return fleet$viewCut;
    }

    @Override
    public int fleet$sourceLevel(long chunk, int reach) {
        if (!fleet$botChunks.contains(chunk)) return 0;
        return fleet$trackerSimulates ? Math.min(reach, simulationDistance - BotDistances.simulation(simulationDistance))
                : reach - BotDistances.view(reach, simulationDistance);
    }

    @Override
    public void fleet$tracker(BotDistances.Tracker tracker) {
        fleet$tracker = tracker;
    }

    @Override
    public void fleet$reseat() {
        fleet$trackerSimulates = !fleet$inViewChange;
        for (long chunk : fleet$botChunks) fleet$tracker.fleet$reseat(chunk);
    }
}

package dev.manhattan.fleet.server;

import dev.manhattan.fleet.mixin.ChunkMapAccessor;
import dev.manhattan.fleet.mixin.TrackedEntityInvoker;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Sends Engine bots only the entities the Engine keeps: items, hostile mobs, what those ride, fish and falling blocks. It throws all others
 * away, and with many bots most of the tracking work was showing them each other. Only what is sent to a bot changes:
 * the entities themselves, collisions and mob targets are the server's own, and every other player sees everything.
 */
public final class BotView {
    /** The Engine's own table (rust/engine/data/mc26_3_entities.tsv), copied into the jar by the build. */
    private static final String TABLE = "/manhattan-fleet/mc26_3_entities.tsv";

    /**
     * Harmless, but the Engine needs them (MOUNTS and is_fish in rust/engine/src/entities.rs, whose test compares the lists).
     * Only a mount's moves are sent, not its rider's, and the server puts no block where a fish swims.
     */
    static final Set<String> HARMLESS = Set.of(
            "chicken", "horse", "skeleton_horse", "camel", "nautilus", "strider", "pig",
            "salmon", "cod", "tropical_fish", "pufferfish", "squid", "glow_squid");

    private static volatile EngineBots bots = new EngineBots();
    private static volatile boolean on;

    private BotView() {}

    /** The names (without "minecraft:") of the entity types an Engine keeps. */
    static Set<String> keptNames() {
        Set<String> out = new HashSet<>();
        out.add("falling_block");
        out.addAll(HARMLESS);
        try (InputStream in = BotView.class.getResourceAsStream(TABLE)) {
            if (in == null) throw new IOException("missing " + TABLE);
            var lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = lines.readLine()) != null; ) {
                String[] f = line.split("\t");
                if (f.length == 3 && (f[2].equals("item") || f[2].equals("hostile"))) out.add(f[1]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /** Built at the first question, when the registries are complete. */
    private static final class Kept {
        static final Set<EntityType<?>> TYPES = new HashSet<>();

        static {
            Set<String> names = keptNames();
            for (EntityType<?> t : BuiltInRegistries.ENTITY_TYPE) {
                var key = BuiltInRegistries.ENTITY_TYPE.getKey(t);
                if (key.getNamespace().equals("minecraft") && names.contains(key.getPath())) TYPES.add(t);
            }
        }
    }

    static boolean keeps(EntityType<?> type) {
        return Kept.TYPES.contains(type);
    }

    static void use(EngineBots engineBots, boolean filter) {
        bots = engineBots;
        on = filter;
    }

    static boolean on() {
        return on;
    }

    /** Asked for every pair of an entity and a player near it, so the cheap answers come first. */
    public static boolean hides(Entity entity, ServerPlayer viewer) {
        return on && !(entity instanceof ItemEntity) && bots.contains(viewer.getUUID()) && !keeps(entity.getType());
    }

    /** Shows or takes away what this player already sees: vanilla only looks again when something changes section. */
    static void recheck(ServerPlayer player) {
        if (player.isRemoved()) return;
        var map = ((ChunkMapAccessor) player.level().getChunkSource().chunkMap).fleet$entityMap();
        for (Object tracked : map.values()) ((TrackedEntityInvoker) tracked).fleet$updatePlayer(player);
    }
}

package dev.manhattan.fleet.server;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;

import java.util.Set;
import java.util.UUID;

/**
 * Packets an Engine bot is not sent: what a player only sees or hears (break particles, arm swings, cracks, sounds, light,
 * the locator bar, turned heads). The Engine has no handler for any of them. With 64 bots digging in one place they were
 * nine of ten packets, some 200,000 a second, each written to its socket alone: the server's network threads took
 * 25 of 32 cores for that and its answers to the bots came seconds late.
 */
public final class BotPackets {
    /** A packet the Engine learns to read has to leave this list. */
    private static final Set<Class<?>> UNUSED = Set.of(
            ClientboundLevelEventPacket.class,
            ClientboundLevelParticlesPacket.class,
            ClientboundSwingAnimationPacket.class,
            ClientboundAnimatePacket.class,
            ClientboundHurtAnimationPacket.class,
            ClientboundBlockDestructionPacket.class,
            ClientboundSoundPacket.class,
            ClientboundSoundEntityPacket.class,
            ClientboundLightUpdatePacket.class,
            ClientboundTrackedWaypointPacket.class,
            ClientboundRotateHeadPacket.class,
            ClientboundMoveEntityPacket.Rot.class,
            ClientboundSetEntityMotionPacket.class,
            ClientboundUpdateAttributesPacket.class);

    private static volatile EngineBots bots;

    private BotPackets() {}

    /** Null: everybody is sent everything. */
    public static void use(EngineBots engineBots) {
        bots = engineBots;
    }

    public static boolean unused(UUID player, Packet<?> packet) {
        EngineBots b = bots;
        return b != null && UNUSED.contains(packet.getClass()) && b.contains(player);
    }
}

package dev.manhattan.fleet.server;

import dev.manhattan.fleet.wire.FleetWire;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which connected players are Rust Engine bots: they said so in their hello ({@link FleetWire#CLIENT_ENGINE}). A Java
 * client with the Manhattan mod never is one, since a person may be watching its screen.
 *
 * <p>Any client can claim this, so it may only be used to send that client less.
 */
public final class EngineBots {
    private final Set<UUID> bots = ConcurrentHashMap.newKeySet();

    /** Takes over what a hello says; true when it changed what the server knew about this connection. */
    public boolean hello(UUID player, String client) {
        return FleetWire.CLIENT_ENGINE.equals(client) ? bots.add(player) : bots.remove(player);
    }

    /** The connection is gone, or its hello was refused; true when it was a bot. */
    public boolean forget(UUID player) {
        return bots.remove(player);
    }

    public boolean contains(UUID player) {
        return bots.contains(player);
    }

    public int size() {
        return bots.size();
    }

    public void clear() {
        bots.clear();
    }
}

package io.canvasmc.canvas.network;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.concurrent.TimeUnit;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;

/**
 * Gives every player connection a small number, so that a set of connections can be stored as a bit set.
 */
public final class ConnectionSlots {

    public static final int NONE = -1;
    // long after the last region forgot about the player
    private static final long QUARANTINE_NANOS = TimeUnit.SECONDS.toNanos(60L);

    private static final BitSet USED = new BitSet();
    private static final ArrayDeque<Released> RELEASED = new ArrayDeque<>();

    private record Released(int slot, long time) {
    }

    private ConnectionSlots() {
    }

    /**
     * Must only be called by the thread that owns the player.
     *
     * @return the slot of the connection, or {@link #NONE} for connections that plugins made up, these are always handled one by one
     */
    public static int of(final ServerPlayerConnection connection) {
        if (!(connection instanceof final ServerGamePacketListenerImpl listener) || listener.getClass() != ServerGamePacketListenerImpl.class) {
            return NONE;
        }
        final Connection network = listener.connection;
        return network != null && network.getClass() == Connection.class ? network.canvas$slot() : NONE;
    }

    public static synchronized int acquire() {
        final long now = System.nanoTime();
        for (Released released = RELEASED.peek(); released != null && now - released.time > QUARANTINE_NANOS; released = RELEASED.peek()) {
            RELEASED.remove();
            USED.clear(released.slot);
        }
        final int slot = USED.nextClearBit(0);
        USED.set(slot);
        return slot;
    }

    public static synchronized void release(final int slot) {
        RELEASED.add(new Released(slot, System.nanoTime()));
    }
}

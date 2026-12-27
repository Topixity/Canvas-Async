package io.canvasmc.canvas.network;

import io.canvasmc.canvas.util.TrackingPlayerSet;
import io.netty.channel.EventLoop;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The packets a region sends while it holds back the flushes of its players: during a tick, and while it handles incoming packets.
 * <p>
 * In a crowd nearly every packet goes to everybody nearby. Putting each of them into the queue of each receiver costs players times
 * players on the region thread. Here such a packet is stored once, together with a bit set of its receivers, and a packet for one player
 * goes to a list that only the region thread writes to, see {@link Outbox}. Afterwards the event loops put both together, connection by
 * connection, in exactly the order in which the packets were sent.
 * <p>
 * Only the thread of the region writes. Other threads that send to one of the players meanwhile remember how much there was at that
 * moment, see {@link Outbox#barrier()}, and the event loop writes this much first. So a packet which was sent because of another one never
 * overtakes it.
 */
public final class RegionPacketLog {

    static final Logger LOGGER = LoggerFactory.getLogger("RegionPacketLog");
    static final boolean VERIFY = Boolean.getBoolean("canvas.verify.packetLog");
    private static final boolean ENABLED = !Boolean.getBoolean("canvas.disablePacketLog");

    /** For fewer receivers it is not worth to look at the entry for every connection of the region. */
    private static final int MIN_RECEIVERS = 6;
    static final int SECTION_SIZE = 64; // a power of two

    private static final VarHandle SIZE;

    static {
        try {
            SIZE = MethodHandles.lookup().findVarHandle(RegionPacketLog.class, "size", int.class);
        } catch (final ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    /** Packets that do not take part in any of the hooks of a single connection. */
    private static final ClassValue<Boolean> WITHOUT_HOOKS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                for (final String name : new String[]{"hasFinishListener", "isReady", "getExtraPackets", "isTerminal"}) {
                    if (type.getMethod(name).getDeclaringClass() != Packet.class) {
                        return Boolean.FALSE;
                    }
                }
                return type.getMethod("onPacketDispatch", ServerPlayer.class).getDeclaringClass() == Packet.class;
            } catch (final ReflectiveOperationException | LinkageError ex) {
                return Boolean.FALSE;
            }
        }
    };

    static final class Section {
        final Packet<?>[] packets = new Packet<?>[SECTION_SIZE];
        final long[] receivers;
        // The bytes of the packets, see PacketFrames. Any event loop fills this in, the last one wins, all of them have the same content.
        private final @Nullable Object[] frames = new Object[SECTION_SIZE];
        @Nullable Section next;

        Section(final int words) {
            this.receivers = new long[SECTION_SIZE * words];
        }

        /** @param keep see {@link PacketFrames#encodeOnce} */
        byte @Nullable [] frame(final int index, final PacketEncoder<?> encoder, final int threshold, final boolean keep) {
            Object frame = FRAME.getAcquire(this.frames, index);
            if (frame == null) {
                frame = PacketFrames.encode(encoder, this.packets[index], threshold);
                if (!keep) {
                    return (byte[])frame;
                }
                FRAME.setRelease(this.frames, index, frame == null ? NO_FRAME : frame);
            }
            return frame instanceof final byte[] bytes ? bytes : null;
        }
    }

    private static final VarHandle FRAME = MethodHandles.arrayElementVarHandle(Object[].class);
    private static final Object NO_FRAME = new Object();
    private static final int NO_THRESHOLD = Integer.MIN_VALUE;
    private final AtomicInteger frameThreshold = new AtomicInteger(NO_THRESHOLD);

    /**
     * All connections of a server have the same compression settings, unless a plugin changed something.
     *
     * @return whether the frames in this log can be used with this compression threshold
     */
    boolean hasFramesFor(final int threshold) {
        final int current = this.frameThreshold.get();
        return current == threshold || (current == NO_THRESHOLD && (this.frameThreshold.compareAndSet(NO_THRESHOLD, threshold) || this.frameThreshold.get() == threshold));
    }

    final Object token = new Object(); // for remembered bytes that are only valid for this log, without holding on to the log itself
    private final RegionizedWorldData region;
    private final Thread owner = Thread.currentThread();
    final int words; // length of the bit set of one entry
    private final long[] attached;
    private final long[] receivers; // everybody who got something
    private final Connection[] connections;
    private int connectionCount;
    @Nullable Section first; // created with the first entry, most regions are too small to have one; published by the size
    private @Nullable Section last;
    private int lastStart; // index of the first entry in the last section
    private int size; // written by the owner, read by everybody
    private boolean closed; // by the owner, before the event loops get the rest

    private RegionPacketLog(final RegionizedWorldData region, final int words, final int players) {
        this.region = region;
        this.words = words;
        this.attached = new long[words];
        this.receivers = new long[words];
        this.connections = new Connection[players];
    }

    /**
     * Has to be followed by {@link #close(RegionPacketLog)} on the same thread.
     *
     * @return null if packets have to be sent one by one
     */
    public static @Nullable RegionPacketLog open(final RegionizedWorldData region, final List<ServerPlayer> players) {
        if (!ENABLED || players.isEmpty() || region.canvas$packetLog != null) {
            return null;
        }
        int maxSlot = -1;
        for (final ServerPlayer player : players) {
            maxSlot = Math.max(maxSlot, ConnectionSlots.of(player.connection));
        }
        if (maxSlot < 0) {
            return null;
        }
        final RegionPacketLog log = new RegionPacketLog(region, (maxSlot >> 6) + 1, players.size());
        for (final ServerPlayer player : players) {
            final int slot = ConnectionSlots.of(player.connection);
            if (slot != ConnectionSlots.NONE && player.connection.connection.canvas$attach(log, slot)) {
                log.attached[slot >> 6] |= 1L << slot;
                log.connections[log.connectionCount++] = player.connection.connection;
            }
        }
        region.canvas$packetLog = log;
        return log;
    }

    /** From now on packets for this connection are sent the regular way. Everything before that has to be submitted by the caller. */
    public void detach(final Outbox outbox) {
        if (Thread.currentThread() != this.owner) {
            LOGGER.error("A connection left the packet log of a region on another thread", new Throwable());
            return;
        }
        this.attached[outbox.word] &= ~outbox.mask;
    }

    boolean isReceiver(final Outbox outbox) {
        return (this.receivers[outbox.word] & outbox.mask) != 0L;
    }

    /** Whether one of the entries in this range is meant for the connection. Can be called by any thread that got the end from {@link #size()}. */
    boolean hasEntryFor(final Outbox outbox, final int from, final int to) {
        Section section = this.first;
        for (int start = 0; start < to; start += SECTION_SIZE, section = section.next) {
            for (int i = Math.max(from - start, 0), end = Math.min(to - start, SECTION_SIZE); i < end; ++i) {
                if ((section.receivers[i * this.words + outbox.word] & outbox.mask) != 0L) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isWithoutHooks(final Packet<?> packet) {
        return WITHOUT_HOOKS.get(packet.getClass());
    }

    /**
     * Sends the packet to all players in the set, like calling {@link ServerPlayerConnection#send(Packet)} for each of them.
     *
     * @return false if nothing was done
     */
    public static boolean broadcast(final ServerLevel level, final TrackingPlayerSet players, final Packet<?> packet) {
        if (players.size() < MIN_RECEIVERS || players.hasMembersWithoutSlot()) {
            return false;
        }
        final RegionizedWorldData region = TickRegionScheduler.getCurrentRegionizedWorldData();
        final RegionPacketLog log = region == null || region.world != level ? null : region.canvas$packetLog;
        if (log == null || !isWithoutHooks(packet) || SenderThreadPackets.contains(packet)) {
            return false;
        }
        log.broadcast(players, packet);
        return true;
    }

    private void broadcast(final TrackingPlayerSet players, final Packet<?> packet) {
        final long[] slots = players.slots();
        final long[] attached = this.attached;
        final int words = this.words;
        final int size = this.size;
        Section section = this.last;
        if (section == null) {
            this.first = this.last = section = new Section(words);
        } else if (size - this.lastStart == SECTION_SIZE) {
            this.last = section = section.next = new Section(words);
            this.lastStart = size;
        }
        final int index = size - this.lastStart;

        long all = 0L;
        long others = 0L; // joined after the log was opened, or left it
        for (int word = 0, to = index * words; word < slots.length; ++word) {
            final long wanted = slots[word];
            if (word >= words) {
                others |= wanted;
                continue;
            }
            final long receivers = wanted & attached[word];
            section.receivers[to + word] = receivers;
            this.receivers[word] |= receivers;
            all |= receivers;
            others |= wanted & ~attached[word];
        }
        if (all != 0L) {
            section.packets[index] = packet;
            SIZE.setRelease(this, size + 1);
        }
        if (others != 0L || VERIFY) {
            for (int i = players.size() - 1; i >= 0; --i) {
                final ServerPlayerConnection player = players.raw()[i];
                final Outbox outbox = ((net.minecraft.server.network.ServerGamePacketListenerImpl)player).connection.canvas$outbox();
                if (outbox == null || outbox.log != this || outbox.isClosed()) {
                    player.send(packet);
                } else if (VERIFY) {
                    outbox.expect(packet);
                }
            }
        }
    }

    int size() {
        return (int)SIZE.getAcquire(this);
    }

    /** Whether the region sends nothing more with this log. An event loop may see it late, but always when it writes the last packets. */
    boolean isClosed() {
        return this.closed;
    }

    /**
     * Passes everything on to the event loops and lets the connections flush again.
     */
    public static void close(final @Nullable RegionPacketLog log) {
        if (log != null) {
            log.region.canvas$packetLog = null;
            log.submit();
        }
    }

    private void submit() {
        this.closed = true;
        List<Batch> batches = null;
        for (int i = 0; i < this.connectionCount; ++i) {
            final Connection connection = this.connections[i];
            final Outbox outbox = connection.canvas$outbox();
            if (outbox == null || outbox.log != this) {
                continue; // left before
            }
            outbox.close();
            if (!outbox.hasContent()) {
                connection.canvas$detach();
                continue;
            }
            final EventLoop eventLoop = connection.canvas$lockForBatch();
            if (eventLoop == null) {
                // there are other packets in the queue which have to be first
                connection.canvas$flush(outbox.barrier());
                connection.canvas$detach();
                continue;
            }
            if (batches == null) {
                batches = new ArrayList<>(8);
            }
            Batch batch = null;
            for (int j = 0; j < batches.size(); ++j) {
                if (batches.get(j).eventLoop == eventLoop) {
                    batch = batches.get(j);
                    break;
                }
            }
            if (batch == null) {
                batches.add(batch = new Batch(eventLoop));
            }
            batch.add(connection, outbox);
        }
        if (batches == null) {
            return;
        }
        try {
            for (final Batch batch : batches) {
                batch.eventLoop.execute(batch);
            }
        } finally {
            for (final Batch batch : batches) {
                for (int i = 0; i < batch.count; ++i) {
                    batch.connections[i].canvas$detach();
                    batch.connections[i].canvas$unlockAfterBatch();
                }
            }
        }
    }

    /** The connections of one event loop. */
    private static final class Batch implements Runnable {
        private final EventLoop eventLoop;
        private Connection[] connections = new Connection[16];
        private Outbox[] outboxes = new Outbox[16];
        private int count;

        private Batch(final EventLoop eventLoop) {
            this.eventLoop = eventLoop;
        }

        private void add(final Connection connection, final Outbox outbox) {
            if (this.count == this.connections.length) {
                this.connections = Arrays.copyOf(this.connections, this.count << 1);
                this.outboxes = Arrays.copyOf(this.outboxes, this.count << 1);
            }
            connection.canvas$submittedWrites().getAndIncrement();
            this.connections[this.count] = connection;
            this.outboxes[this.count++] = outbox;
        }

        @Override
        public void run() {
            for (int i = 0; i < this.count; ++i) {
                try {
                    this.connections[i].canvas$submittedWrites().getAndDecrement();
                    this.connections[i].canvas$writeAndFlush(this.outboxes[i]);
                } catch (final Throwable thrown) {
                    LOGGER.error("Failed to write packets", thrown);
                }
            }
        }
    }

    static void mismatch(final Connection connection, final String what) {
        LOGGER.error("VERIFY packetLog: {} for {}", what, connection.getPlayer());
    }
}

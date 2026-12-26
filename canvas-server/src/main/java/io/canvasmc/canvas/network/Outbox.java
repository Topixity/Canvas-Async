package io.canvasmc.canvas.network;

import io.netty.util.concurrent.FastThreadLocal;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

/**
 * What one connection gets while a {@link RegionPacketLog} is open: its own packets, and the ones in the log that are meant for it.
 */
public final class Outbox {

    private static final Packet<?>[] NO_PACKETS = new Packet<?>[0];
    private static final int[] NO_POSITIONS = new int[0];
    private static final FastThreadLocal<byte[]> BYTES = new FastThreadLocal<>() {
        @Override
        protected byte[] initialValue() {
            return new byte[16 * 1024];
        }
    };
    private static final VarHandle SIZE;
    private static final VarHandle PACKETS;
    private static final VarHandle POSITIONS;

    static {
        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            SIZE = lookup.findVarHandle(Outbox.class, "size", int.class);
            PACKETS = lookup.findVarHandle(Outbox.class, "packets", Packet[].class);
            POSITIONS = lookup.findVarHandle(Outbox.class, "positions", int[].class);
        } catch (final ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    final RegionPacketLog log;
    final int word;
    final long mask;

    // written by the region thread only, published by the size
    private Packet<?>[] packets = NO_PACKETS;
    private int[] positions = NO_POSITIONS; // number of entries of the log that come before the packet
    private int size;
    private boolean closed;

    // used by the event loop only
    private RegionPacketLog.Section section;
    private int logIndex;
    private int index;
    private @Nullable PacketEncoder<?> encoder; // null: every packet has to pass the pipeline
    private int threshold;
    private byte @Nullable [] bytes; // collected frames
    private int length;
    private int count;

    private final @Nullable List<Packet<?>> expected = RegionPacketLog.VERIFY ? new ArrayList<>() : null;
    private final @Nullable List<Packet<?>> written = RegionPacketLog.VERIFY ? new ArrayList<>() : null;

    public Outbox(final RegionPacketLog log, final int slot) {
        this.log = log;
        this.word = slot >> 6;
        this.mask = 1L << slot;
        this.section = log.first;
    }

    /** Everything that was sent up to a moment. */
    public record Barrier(Outbox outbox, int logSize, int size) {
        /** On the event loop. */
        public void write(final Connection connection) {
            this.outbox.write(connection, this.logSize, this.size);
        }
    }

    public void add(final Packet<?> packet) {
        final int size = this.size;
        if (size == this.packets.length) {
            final int capacity = Math.max(8, size << 1);
            PACKETS.setRelease(this, Arrays.copyOf(this.packets, capacity));
            POSITIONS.setRelease(this, Arrays.copyOf(this.positions, capacity));
        }
        this.packets[size] = packet;
        this.positions[size] = this.log.size();
        SIZE.setRelease(this, size + 1);
        if (this.expected != null) {
            this.expected.add(packet);
        }
    }

    public RegionPacketLog log() {
        return this.log;
    }

    /** From now on the region thread sends to this connection the regular way. */
    public void close() {
        this.closed = true;
    }

    public boolean isClosed() {
        return this.closed;
    }

    void expect(final Packet<?> packet) {
        this.expected.add(packet);
    }

    public boolean hasContent() {
        return this.size != 0 || this.log.isReceiver(this);
    }

    /** Can be called by any thread. */
    public Barrier barrier() {
        final int size = (int)SIZE.getAcquire(this); // first, the positions of these packets are within the log then
        return new Barrier(this, this.log.size(), size);
    }

    /** On the event loop, after the log was closed. */
    public void writeAndFlush(final Connection connection) throws Exception {
        this.write(connection, this.log.size(), this.size);
        final OutboundPipeline pipeline = connection.canvas$outboundPipeline();
        if (pipeline.isDirect(connection.channel)) {
            pipeline.flush();
        } else {
            connection.channel.flush();
        }
        if (this.expected != null && connection.isConnected()) {
            this.verify(connection);
        }
    }

    private void write(final Connection connection, final int logSize, final int size) {
        final OutboundPipeline pipeline = connection.canvas$outboundPipeline();
        pipeline.update();
        this.threshold = pipeline.compressionThreshold();
        this.encoder = pipeline.isDirect(connection.channel) && this.log.hasFramesFor(this.threshold) && !PacketFrames.isObserved() ? pipeline.encoder() : null;
        this.bytes = BYTES.get();
        this.write0(connection, logSize, size);
        this.passOn(connection);
        this.encoder = null;
        this.bytes = null;
    }

    private void write0(final Connection connection, final int logSize, final int size) {
        if (this.index < size) {
            final Packet<?>[] packets = (Packet<?>[])PACKETS.getAcquire(this);
            final int[] positions = (int[])POSITIONS.getAcquire(this);
            do {
                final int index = this.index++;
                this.writeLog(connection, positions[index]);
                this.write(connection, packets[index]);
            } while (this.index < size);
        }
        this.writeLog(connection, logSize);
    }

    private void writeLog(final Connection connection, final int end) {
        final int words = this.log.words;
        final long mask = this.mask;
        int logIndex = this.logIndex;
        while (logIndex < end) {
            final int first = logIndex & (RegionPacketLog.SECTION_SIZE - 1);
            if (first == 0 && logIndex != 0) {
                this.section = this.section.next;
            }
            final RegionPacketLog.Section section = this.section;
            final long[] receivers = section.receivers;
            final int last = Math.min(RegionPacketLog.SECTION_SIZE, first + end - logIndex);
            for (int i = first, at = first * words + this.word; i < last; ++i, at += words) {
                if ((receivers[at] & mask) != 0L) {
                    this.write(connection, section, i);
                }
            }
            logIndex += last - first;
            this.logIndex = logIndex;
        }
    }

    private void write(final Connection connection, final RegionPacketLog.Section section, final int index) {
        final byte[] frame = this.encoder == null ? null : section.frame(index, this.encoder, this.threshold);
        if (frame == null) {
            this.write(connection, section.packets[index]);
            return;
        }
        if (this.length + frame.length > this.bytes.length) {
            this.passOn(connection);
        }
        System.arraycopy(frame, 0, this.bytes, this.length, frame.length);
        this.length += frame.length;
        ++this.count;
        if (this.written != null) {
            this.written.add(section.packets[index]);
        }
    }

    private void passOn(final Connection connection) {
        if (this.length != 0) {
            connection.canvas$outboundPipeline().write(this.bytes, this.length);
            connection.canvas$countWritten(this.count);
            this.length = 0;
            this.count = 0;
        }
    }

    private void write(final Connection connection, final Packet<?> packet) {
        this.passOn(connection);
        connection.canvas$write(packet);
        if (this.written != null) {
            this.written.add(packet);
        }
    }

    private void verify(final Connection connection) {
        final List<Packet<?>> expected = this.expected;
        final List<Packet<?>> written = this.written;
        for (int i = 0; i < Math.max(expected.size(), written.size()); ++i) {
            final Packet<?> want = i < expected.size() ? expected.get(i) : null;
            final Packet<?> got = i < written.size() ? written.get(i) : null;
            if (want != got) {
                RegionPacketLog.mismatch(connection, "packet " + i + " of " + expected.size() + " is " + got + " instead of " + want);
                return;
            }
        }
    }
}

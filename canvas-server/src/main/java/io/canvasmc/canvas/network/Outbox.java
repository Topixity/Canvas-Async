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
    private static final int CAPACITY = 16 * 1024;
    private static final byte[] NO_BYTES = new byte[0];
    private static final FastThreadLocal<byte[]> BYTES = new FastThreadLocal<>(); // empty while an outbox uses it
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
    private RegionPacketLog.@Nullable Section section;
    private int sectionStart; // index of its first entry
    private int logIndex; // the next entry, in this section or directly behind it
    private int index;
    private @Nullable PacketEncoder<?> directEncoder; // null: every packet has to pass the pipeline
    private @Nullable PacketEncoder<?> encoder; // the same, or null if the frames of the log cannot be used
    private int threshold;
    private boolean writing;
    private boolean keepBytes; // the region sends nothing more with this log, so the bytes of a packet can be used for the other receivers
    private byte @Nullable [] bytes; // collected frames
    private int length;
    private int count;

    private final @Nullable List<Packet<?>> expected = RegionPacketLog.VERIFY ? new ArrayList<>() : null;
    private final @Nullable List<Packet<?>> written = RegionPacketLog.VERIFY ? new ArrayList<>() : null;

    public Outbox(final RegionPacketLog log, final int slot) {
        this.log = log;
        this.word = slot >> 6;
        this.mask = 1L << slot;
    }

    /** Everything that was sent up to a moment. */
    public record Barrier(Outbox outbox, int logSize, int size) {
        /** On the event loop. */
        public void write(final Connection connection) {
            this.outbox.write(connection, this.logSize, this.size);
        }

        /** Can be called by any thread, does not hold on to the log. */
        public Object token() {
            return this.outbox.log.token;
        }

        /** Whether the region sent anything to this connection after these sizes. Can be called by any thread. */
        public boolean hasMoreThan(final int logSize, final int size) {
            return this.size > size || this.outbox.log.hasEntryFor(this.outbox, logSize, this.logSize);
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
        int size = (int)SIZE.getAcquire(this);
        while (true) {
            final int logSize = this.log.size();
            // Both have to belong to the same moment. If there is another packet now, it may be in front of the last entries of the log.
            final int current = (int)SIZE.getAcquire(this);
            if (current == size) {
                return new Barrier(this, logSize, size);
            }
            size = current;
        }
    }

    /** On the event loop: whether something in here was not written yet. */
    public boolean hasUnwritten() {
        return this.barrier().hasMoreThan(this.logIndex, this.index);
    }

    /** On the event loop, after the log was closed. */
    public void writeAll(final Connection connection) {
        this.barrier().write(connection);
    }

    /** On the event loop, after the log was closed. */
    public void writeAndFlush(final Connection connection) throws Exception {
        this.writeAll(connection);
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

    /**
     * A handler of a plugin can send something in response to one of these packets, or because the channel is not writable any more, and that can get here
     * again. So the position is always right when something is written: it is behind the packet when that is given to the pipeline, and in front of it when
     * the bytes of earlier ones are. The inner call continues there, and the outer one behind the last packet of the inner.
     */
    private void write(final Connection connection, final int logSize, final int size) {
        if (this.writing) {
            final byte[] outer = this.bytes;
            this.bytes = new byte[CAPACITY]; // what is in there may still be needed
            try {
                this.write0(connection, logSize, size);
                this.passOn(connection);
            } finally {
                this.length = 0;
                this.count = 0;
                this.bytes = outer;
            }
            return;
        }
        final byte[] shared = BYTES.get();
        // a handler can send to another connection of this event loop, which writes its own outbox then
        final byte[] bytes = shared == null || shared == NO_BYTES ? new byte[CAPACITY] : shared;
        BYTES.set(NO_BYTES);
        this.bytes = bytes;
        this.keepBytes = this.log.isClosed();
        this.writing = true;
        try {
            this.lookAtPipeline(connection);
            this.write0(connection, logSize, size);
            this.passOn(connection);
        } finally {
            this.writing = false;
            this.length = 0;
            this.count = 0;
            this.directEncoder = null;
            this.encoder = null;
            this.bytes = null;
            BYTES.set(bytes);
        }
    }

    /** Whenever something else could have run, a plugin may change the pipeline at any time. */
    private void lookAtPipeline(final Connection connection) {
        final OutboundPipeline pipeline = connection.canvas$outboundPipeline();
        pipeline.update();
        this.threshold = pipeline.compressionThreshold();
        this.directEncoder = pipeline.isDirect(connection.channel) && !PacketFrames.isObserved() ? pipeline.encoder() : null;
        this.encoder = this.directEncoder != null && this.log.hasFramesFor(this.threshold) ? this.directEncoder : null;
    }

    private void write0(final Connection connection, final int logSize, final int size) {
        for (int index; (index = this.index) < size;) {
            this.writeLog(connection, ((int[])POSITIONS.getAcquire(this))[index]);
            if (this.index != index) {
                continue;
            }
            final Packet<?> packet = ((Packet<?>[])PACKETS.getAcquire(this))[index];
            final byte[] frame = this.frame(packet);
            if (this.hasToPassOn(frame)) {
                this.passOn(connection);
                continue; // look at everything again
            }
            this.index = index + 1;
            this.write(connection, packet, frame);
        }
        this.writeLog(connection, logSize);
    }

    private void writeLog(final Connection connection, final int end) {
        final int words = this.log.words;
        final long mask = this.mask;
        next:
        for (int logIndex; (logIndex = this.logIndex) < end;) {
            if (this.section == null) {
                this.section = this.log.first;
            } else if (logIndex == this.sectionStart + RegionPacketLog.SECTION_SIZE) {
                this.section = this.section.next;
                this.sectionStart = logIndex;
            }
            final RegionPacketLog.Section section = this.section;
            final long[] receivers = section.receivers;
            final int start = this.sectionStart;
            final int last = Math.min(RegionPacketLog.SECTION_SIZE, end - start);
            for (int i = logIndex - start, at = i * words + this.word; i < last; ++i, at += words) {
                if ((receivers[at] & mask) != 0L) {
                    final int position = start + i;
                    final byte[] frame = this.encoder == null ? null : section.frame(i, this.encoder, this.threshold, this.keepBytes);
                    if (this.hasToPassOn(frame)) {
                        this.logIndex = position;
                        this.passOn(connection);
                        continue next; // look at everything again
                    }
                    this.logIndex = position + 1;
                    this.write(connection, section.packets[i], frame);
                    if (this.logIndex != position + 1) {
                        continue next;
                    }
                }
            }
            this.logIndex = start + last;
        }
    }

    private byte @Nullable [] frame(final Packet<?> packet) {
        if (this.directEncoder == null || !(packet instanceof final ReusedPacket reused)) {
            return null;
        }
        return this.keepBytes ? PacketFrames.encodeOnce(this.directEncoder, packet, reused, this.threshold, this.log.token)
            : PacketFrames.encode(this.directEncoder, packet, this.threshold);
    }

    /** @param frame the bytes of the next packet, or null if it has to pass the pipeline */
    private boolean hasToPassOn(final byte @Nullable [] frame) {
        return this.length != 0 && (frame == null || this.length + frame.length > this.bytes.length);
    }

    private void passOn(final Connection connection) {
        final int length = this.length;
        if (length != 0) {
            final int count = this.count;
            this.length = 0;
            this.count = 0;
            connection.canvas$write(this.bytes, length, count);
            this.lookAtPipeline(connection);
        }
    }

    private void write(final Connection connection, final Packet<?> packet, final byte @Nullable [] frame) {
        if (frame != null) {
            System.arraycopy(frame, 0, this.bytes, this.length, frame.length);
            this.length += frame.length;
            ++this.count;
        } else {
            connection.canvas$write(packet);
            this.lookAtPipeline(connection);
        }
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

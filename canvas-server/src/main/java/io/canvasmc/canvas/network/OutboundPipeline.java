package io.canvasmc.canvas.network;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Set;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import org.jspecify.annotations.Nullable;

/**
 * Knows which handlers the outgoing data of a connection passes. Plugins add handlers to look at packets or to change them, and may do so
 * at any time. All of these always have to see everything, only a pipeline without any of them can be short cut.
 * <p>
 * Only for the event loop.
 */
public final class OutboundPipeline {

    // the next handler of a context, the interface has no way to walk through a pipeline without a copy of it
    private static final @Nullable VarHandle NEXT = findNext();
    private static final Set<Class<?>> KNOWN = Set.of(
        SmallWriteCollector.class, FlushConsolidationHandler.class, ReadTimeoutHandler.class, FlowControlHandler.class,
        Varint21LengthFieldPrepender.class, CompressionEncoder.class, PacketEncoder.class, PacketBundleUnpacker.class, Connection.PassThrough.class
    );

    private static @Nullable VarHandle findNext() {
        try {
            final Class<?> type = Class.forName("io.netty.channel.AbstractChannelHandlerContext", false, ChannelHandlerContext.class.getClassLoader());
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "next", type);
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }

    private final Channel channel;
    private ChannelHandlerContext[] contexts = new ChannelHandlerContext[0];
    private int length = -1;
    private boolean seesPackets = true;
    private @Nullable ChannelHandlerContext foreign; // one that is not part of the server
    private @Nullable SmallWriteCollector collector; // null: bytes cannot be written directly
    private @Nullable ChannelHandlerContext collectorContext;
    private @Nullable PacketEncoder<?> encoder;
    private @Nullable CompressionEncoder compression;

    /**
     * @param channel the channel itself, not a wrapper
     */
    public OutboundPipeline(final Channel channel) {
        this.channel = channel;
    }

    /**
     * Has to be called before the other methods whenever something else could have run on the event loop.
     */
    void update() {
        // nothing can be short cut as long as this one is there
        if (this.foreign == null || this.foreign.isRemoved()) {
            this.scanIfChanged();
        }
    }

    private void scanIfChanged() {
        if (NEXT == null) {
            return;
        }
        ChannelHandlerContext context = this.channel.pipeline().firstContext();
        int count = 0;
        while (context != null && count < this.length && this.contexts[count] == context) {
            ++count;
            context = (ChannelHandlerContext)NEXT.getVolatile(context);
        }
        if (context != null || count != this.length) {
            this.scan();
        }
    }

    private void scan() {
        int count = 0;
        int encoderIndex = -1;
        int foreignIndex = -1;
        int collectorIndex = -1;
        int prependerIndex = -1;
        CompressionEncoder compression = null;
        for (ChannelHandlerContext context = this.channel.pipeline().firstContext(); context != null; context = (ChannelHandlerContext)NEXT.getVolatile(context)) {
            if (count == this.contexts.length) {
                this.contexts = Arrays.copyOf(this.contexts, count + 16);
            }
            this.contexts[count] = context;
            final ChannelHandler handler = context.handler();
            if (handler instanceof ChannelOutboundHandler) {
                final Class<?> type = handler.getClass();
                if (!KNOWN.contains(type)) {
                    foreignIndex = count;
                } else if (type == PacketEncoder.class) {
                    encoderIndex = count;
                } else if (type == SmallWriteCollector.class) {
                    collectorIndex = count;
                } else if (type == Varint21LengthFieldPrepender.class) {
                    prependerIndex = count;
                } else if (type == CompressionEncoder.class) {
                    compression = (CompressionEncoder)handler;
                }
            }
            ++count;
        }
        Arrays.fill(this.contexts, count, this.contexts.length, null);
        this.length = count;

        // the first one is closest to the socket
        this.foreign = foreignIndex == -1 ? null : this.contexts[foreignIndex];
        this.seesPackets = encoderIndex == -1 || foreignIndex > encoderIndex;
        final boolean direct = foreignIndex == -1 && collectorIndex == 0 && prependerIndex > 0 && encoderIndex > prependerIndex;
        this.collectorContext = direct ? this.contexts[collectorIndex] : null;
        this.collector = direct ? (SmallWriteCollector)this.collectorContext.handler() : null;
        this.encoder = direct ? (PacketEncoder<?>)this.contexts[encoderIndex].handler() : null;
        this.compression = direct ? compression : null;
    }

    /**
     * Whether something that is not part of the server can see or replace packets before they are encoded. Does not need {@link #update()}.
     */
    public boolean seesPackets(final Channel writtenTo) {
        if (writtenTo != this.channel) {
            return true;
        }
        this.scanIfChanged();
        return this.seesPackets;
    }

    /**
     * @param writtenTo the channel the connection writes to, plugins can wrap it
     */
    boolean isDirect(final Channel writtenTo) {
        return this.collector != null && writtenTo == this.channel;
    }

    PacketEncoder<?> encoder() {
        return this.encoder;
    }

    /** Packets of this size and above get compressed, negative if there is no compression. */
    int compressionThreshold() {
        return this.compression == null ? -1 : this.compression.getThreshold();
    }

    /** Only if {@link #isDirect}. */
    public void write(final byte[] bytes, final int length) {
        this.collector.write(this.collectorContext, bytes, length);
    }

    /**
     * Flushes at once. Meant for the end of a batch, the regular flush waits for more packets.
     */
    void flush() throws Exception {
        this.collector.flush(this.collectorContext);
    }
}

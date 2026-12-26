package io.canvasmc.canvas.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelPromise;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Set;
import net.minecraft.network.Varint21LengthFieldPrepender;
import org.jspecify.annotations.Nullable;

/**
 * The way of a small frame from the handler that creates it to the collector next to the socket. Everything in between passes it on unchanged, unless
 * a plugin or encryption is there. Without those, the frame is written into the collected bytes at once, instead of into a buffer of its own that each
 * handler has to pass on.
 * <p>
 * Belongs to one handler of one connection, only for its event loop.
 */
public final class FramePath {

    // the previous handler of a context is the next one for a write
    private static final @Nullable VarHandle PREVIOUS = findPrevious();
    private static final boolean DISABLED = Boolean.getBoolean("canvas.disableFramePath");
    // these pass on every write as it is
    private static final Set<Class<?>> PASS_ON = Set.of(FlushConsolidationHandler.class, ReadTimeoutHandler.class, FlowControlHandler.class);

    private static @Nullable VarHandle findPrevious() {
        try {
            final Class<?> type = Class.forName("io.netty.channel.AbstractChannelHandlerContext", false, ChannelHandlerContext.class.getClassLoader());
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "prev", type);
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }

    private ChannelHandlerContext[] contexts = new ChannelHandlerContext[8]; // from the handler to the collector
    private int length;
    private @Nullable ChannelHandlerContext obstacle;

    /**
     * Writes the frame with this body, if the way is free. Same as passing the frame to the next handler.
     *
     * @param from  the context of the handler that creates the frame
     * @param body  released if this returns true
     * @param zero  whether there is a zero in front of the body, for a body that is not compressed on a connection with compression
     * @return false if nothing was done
     */
    public boolean write(final ChannelHandlerContext from, final ByteBuf body, final boolean zero, final ChannelPromise promise) {
        if (this.obstacle != null && !this.obstacle.isRemoved() || PREVIOUS == null || DISABLED) {
            return false;
        }
        if (!this.isUnchanged(from) && !this.scan(from)) {
            return false;
        }
        final ChannelHandlerContext context = this.contexts[this.length - 1];
        return ((SmallWriteCollector)context.handler()).writeFrame(context, body, zero, promise);
    }

    private boolean isUnchanged(final ChannelHandlerContext from) {
        final ChannelHandlerContext[] contexts = this.contexts;
        final int length = this.length;
        if (length == 0 || contexts[0] != from) {
            return false;
        }
        ChannelHandlerContext context = from;
        for (int i = 1; i < length; ++i) {
            context = (ChannelHandlerContext)PREVIOUS.getVolatile(context);
            if (context != contexts[i]) {
                return false;
            }
        }
        return true;
    }

    private boolean scan(final ChannelHandlerContext from) {
        this.length = 0;
        this.obstacle = null;
        Arrays.fill(this.contexts, null);
        int length = 0;
        int prependers = 0;
        for (ChannelHandlerContext context = from; context != null; context = (ChannelHandlerContext)PREVIOUS.getVolatile(context)) {
            if (length == this.contexts.length) {
                this.contexts = Arrays.copyOf(this.contexts, length << 1);
            }
            this.contexts[length++] = context;
            final ChannelHandler handler = context.handler();
            if (handler.getClass() == SmallWriteCollector.class) {
                if (prependers != 1) {
                    break;
                }
                this.length = length;
                return true;
            }
            // the prepender creates the frame, either this is the way from it or it has to be on the way
            if (handler.getClass() == Varint21LengthFieldPrepender.class) {
                ++prependers;
            } else if (context != from && handler instanceof ChannelOutboundHandler && !PASS_ON.contains(handler.getClass())) {
                this.obstacle = context;
                return false;
            }
        }
        this.obstacle = from; // there is no way, for example without a collector
        return false;
    }
}

package io.canvasmc.canvas.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import org.jspecify.annotations.Nullable;

/**
 * Collects small outbound buffers until the next flush and passes them on as one buffer.
 * <p>
 * In a crowd every player gets hundreds of packets of 10 to 50 bytes per tick. Passed on one by one, each of them needs its
 * own entry in the outbound buffer, its own element in the vectored write, and keeps a pooled buffer busy until the flush, more
 * of them than the buffer cache of the thread holds. Copying these few bytes is far cheaper, and the small buffers can be
 * reused right away.
 * <p>
 * This must be the handler that is closest to the transport, so that it sees each flush that reaches the socket. The order
 * of the bytes and the time at which they are flushed do not change. Like any unflushed write, collected bytes are dropped
 * when the channel is closed before they were flushed.
 */
public final class SmallWriteCollector extends ChannelOutboundHandlerAdapter {

    // buffers above this size are passed on without copying them
    private static final int MAX_COLLECTED_SIZE = 1024;
    private static final int MIN_CAPACITY = 512;
    private static final int MAX_CAPACITY = 16 * 1024;

    private @Nullable ByteBuf collected;
    private int capacity = MIN_CAPACITY;

    @Override
    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
        // a real promise has to be completed for exactly this message
        if (promise.isVoid() && msg instanceof final ByteBuf buffer && buffer.readableBytes() <= MAX_COLLECTED_SIZE && ctx.channel().isActive()) {
            this.collect(ctx, buffer);
            return;
        }
        this.passOn(ctx);
        ctx.write(msg, promise);
    }

    private void collect(final ChannelHandlerContext ctx, final ByteBuf buffer) {
        try {
            final int size = buffer.readableBytes();
            ByteBuf collected = this.collected;
            if (collected != null && collected.writableBytes() < size) {
                this.capacity = Math.min(MAX_CAPACITY, this.capacity << 1);
                this.passOn(ctx);
                collected = null;
            }
            if (collected == null) {
                this.collected = collected = ctx.alloc().ioBuffer(Math.max(size, this.capacity));
            }
            collected.writeBytes(buffer, buffer.readerIndex(), size);
        } finally {
            buffer.release();
        }
    }

    private void passOn(final ChannelHandlerContext ctx) {
        final ByteBuf collected = this.collected;
        if (collected != null) {
            this.collected = null;
            ctx.write(collected, ctx.voidPromise());
        }
    }

    private void drop() {
        final ByteBuf collected = this.collected;
        if (collected != null) {
            this.collected = null;
            collected.release();
        }
    }

    @Override
    public void flush(final ChannelHandlerContext ctx) throws Exception {
        final ByteBuf collected = this.collected;
        if (collected != null) {
            if (collected.readableBytes() < this.capacity >> 2 && this.capacity > MIN_CAPACITY) {
                this.capacity >>= 1;
            }
            this.passOn(ctx);
        }
        ctx.flush();
    }

    @Override
    public void disconnect(final ChannelHandlerContext ctx, final ChannelPromise promise) throws Exception {
        this.drop();
        ctx.disconnect(promise);
    }

    @Override
    public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) throws Exception {
        this.drop();
        ctx.close(promise);
    }

    @Override
    public void deregister(final ChannelHandlerContext ctx, final ChannelPromise promise) throws Exception {
        this.passOn(ctx);
        ctx.deregister(promise);
    }

    @Override
    public void handlerRemoved(final ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isActive()) {
            this.passOn(ctx);
        } else {
            this.drop();
        }
    }
}

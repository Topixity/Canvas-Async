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

    /**
     * The message that has to follow the collected bytes which are being passed on right now. Passing on a buffer can change
     * the writability of the channel, and a handler may answer that event with another write.
     */
    private @Nullable Object next;
    private @Nullable ChannelPromise nextPromise;

    @Override
    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
        this.passOnNext(ctx);
        // a real promise has to be completed for exactly this message
        if (promise.isVoid() && msg instanceof final ByteBuf buffer && buffer.readableBytes() <= MAX_COLLECTED_SIZE && ctx.channel().isActive()) {
            this.collect(ctx, buffer);
            return;
        }
        if (this.collected != null) {
            this.next = msg;
            this.nextPromise = promise;
            this.passOn(ctx);
            this.passOnNext(ctx);
            return;
        }
        ctx.write(msg, promise);
    }

    private void collect(final ChannelHandlerContext ctx, final ByteBuf buffer) {
        ByteBuf full = null;
        try {
            final int size = buffer.readableBytes();
            ByteBuf collected = this.collected;
            if (collected == null || collected.writableBytes() < size) {
                final int capacity = collected == null ? this.capacity : Math.min(MAX_CAPACITY, this.capacity << 1);
                final ByteBuf replacement = ctx.alloc().ioBuffer(Math.max(size, capacity));
                full = collected;
                this.capacity = capacity;
                this.collected = collected = replacement;
            }
            collected.writeBytes(buffer, buffer.readerIndex(), size);
        } finally {
            buffer.release();
            if (full != null) {
                // last, the new bytes have to be in front of everything that is written in response to this
                ctx.write(full, ctx.voidPromise());
            }
        }
    }

    private void passOnNext(final ChannelHandlerContext ctx) {
        final Object next = this.next;
        if (next != null) {
            final ChannelPromise promise = this.nextPromise;
            this.next = null;
            this.nextPromise = null;
            ctx.write(next, promise);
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
        this.passOnNext(ctx);
        if (ctx.channel().isActive()) {
            this.passOn(ctx);
        } else {
            this.drop();
        }
    }
}

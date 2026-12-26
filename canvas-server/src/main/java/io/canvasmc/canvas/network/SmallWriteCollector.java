package io.canvasmc.canvas.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelProgressivePromise;
import io.netty.channel.ChannelPromise;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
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
 * <p>
 * Some plugins want to know when each of their buffers was written. Buffers that were collected together are written together, the
 * promises are completed in the order of the writes when that happened.
 */
public final class SmallWriteCollector extends ChannelOutboundHandlerAdapter {

    // buffers above this size are passed on without copying them
    private static final int MAX_COLLECTED_SIZE = 1024;
    private static final int MIN_CAPACITY = 512;
    private static final int MAX_CAPACITY = 16 * 1024;

    private @Nullable ByteBuf collected;
    private @Nullable List<ChannelPromise> promises; // of the buffers in collected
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
        if (msg instanceof final ByteBuf buffer && buffer.readableBytes() <= MAX_COLLECTED_SIZE
            && !(promise instanceof ChannelProgressivePromise) && ctx.channel().isActive()) {
            if (promise.isVoid()) {
                this.collect(ctx, buffer, null, PLAIN);
            } else if (promise.setUncancellable()) {
                this.collect(ctx, buffer, promise, PLAIN);
            } else {
                buffer.release();
            }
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

    /**
     * Same as writing a buffer with the frame of this body.
     *
     * @param body released if this returns true
     * @param zero whether there is a zero in front of the body
     * @return false if nothing was done because this does not collect such a frame
     */
    boolean writeFrame(final ChannelHandlerContext ctx, final ByteBuf body, final boolean zero, final ChannelPromise promise) {
        if (body.readableBytes() + 1 + Varint21LengthFieldPrepender.MAX_VARINT21_BYTES > MAX_COLLECTED_SIZE
            || promise instanceof ChannelProgressivePromise || !ctx.channel().isActive()) {
            return false;
        }
        this.passOnNext(ctx);
        if (promise.isVoid()) {
            this.collect(ctx, body, null, zero ? FRAME_WITH_ZERO : FRAME);
        } else if (promise.setUncancellable()) {
            this.collect(ctx, body, promise, zero ? FRAME_WITH_ZERO : FRAME);
        } else {
            body.release();
        }
        return true;
    }

    private static final int PLAIN = 0;
    private static final int FRAME = 1;
    private static final int FRAME_WITH_ZERO = 2;

    /**
     * @param kind what has to be in front of the bytes of the buffer
     */
    private void collect(final ChannelHandlerContext ctx, final ByteBuf buffer, final @Nullable ChannelPromise promise, final int kind) {
        final int bodySize = buffer.readableBytes();
        final int frameSize = kind == FRAME_WITH_ZERO ? bodySize + 1 : bodySize;
        final int size = kind == PLAIN ? bodySize : VarInt.getByteSize(frameSize) + frameSize;
        ByteBuf full = null;
        List<ChannelPromise> fullPromises = null;
        try {
            if (this.collected == null || this.collected.writableBytes() < size) {
                final int capacity = this.collected == null ? this.capacity : Math.min(MAX_CAPACITY, this.capacity << 1);
                final ByteBuf replacement = ctx.alloc().ioBuffer(Math.max(size, capacity));
                full = this.collected;
                fullPromises = this.promises;
                this.capacity = capacity;
                this.collected = replacement;
                this.promises = null;
            }
            if (kind != PLAIN) {
                VarInt.write(this.collected, frameSize);
                if (kind == FRAME_WITH_ZERO) {
                    this.collected.writeByte(0);
                }
            }
            this.collected.writeBytes(buffer, buffer.readerIndex(), bodySize);
            if (promise != null) {
                if (this.promises == null) {
                    this.promises = new ArrayList<>();
                }
                this.promises.add(promise);
            }
        } finally {
            buffer.release();
            if (full != null) {
                // last, the new bytes have to be in front of everything that is written in response to this
                ctx.write(full, promiseFor(ctx, fullPromises));
            }
        }
    }

    /**
     * Same as writing a buffer with these bytes and a void promise.
     */
    void write(final ChannelHandlerContext ctx, final byte[] bytes, final int length) {
        this.passOnNext(ctx);
        if (!ctx.channel().isActive()) {
            return;
        }
        ByteBuf full = null;
        List<ChannelPromise> fullPromises = null;
        int offset = 0;
        if (this.collected == null) {
            this.collected = ctx.alloc().ioBuffer(Math.max(length, this.capacity));
        } else if (this.collected.writableBytes() < length) {
            final int fits = this.collected.writableBytes();
            final int capacity = Math.min(MAX_CAPACITY, this.capacity << 1);
            final ByteBuf replacement = ctx.alloc().ioBuffer(Math.max(length - fits, capacity));
            this.collected.writeBytes(bytes, 0, fits);
            offset = fits;
            full = this.collected;
            fullPromises = this.promises;
            this.capacity = capacity;
            this.collected = replacement;
            this.promises = null;
        }
        this.collected.writeBytes(bytes, offset, length - offset);
        if (full != null) {
            ctx.write(full, promiseFor(ctx, fullPromises));
        }
    }

    private static ChannelPromise promiseFor(final ChannelHandlerContext ctx, final @Nullable List<ChannelPromise> promises) {
        if (promises == null) {
            return ctx.voidPromise();
        }
        final ChannelPromise written = ctx.newPromise();
        written.addListener(future -> {
            for (final ChannelPromise promise : promises) {
                if (future.isSuccess()) {
                    promise.trySuccess();
                } else {
                    promise.tryFailure(future.cause());
                }
            }
        });
        return written;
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
            final List<ChannelPromise> promises = this.promises;
            this.collected = null;
            this.promises = null;
            ctx.write(collected, promiseFor(ctx, promises));
        }
    }

    /**
     * Before the channel is closed.
     */
    private void drop(final ChannelHandlerContext ctx) {
        if (this.promises != null) {
            // the channel fails them, after the ones of earlier writes
            this.passOn(ctx);
            return;
        }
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
        this.drop(ctx);
        ctx.disconnect(promise);
    }

    @Override
    public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) throws Exception {
        this.drop(ctx);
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
            this.drop(ctx);
        }
    }
}

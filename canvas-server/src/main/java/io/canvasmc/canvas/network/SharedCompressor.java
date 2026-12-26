package io.canvasmc.canvas.network;

import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.util.BufferPreference;
import com.velocitypowered.natives.util.Natives;
import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.FastThreadLocal;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.DataFormatException;

/**
 * A compressor which uses one native context per event loop thread, instead of one per connection.
 * <p>
 * A libdeflate context keeps no state between calls, but its match finder tables are over 150 KiB and are written
 * by every call. Having one for each connection costs that much memory per player, and means that the tables are
 * almost never in the CPU cache. Netty handlers only ever run on the event loop of their channel, so the
 * contexts are never used concurrently.
 */
public final class SharedCompressor implements VelocityCompressor {

    private static final ConcurrentHashMap<Integer, SharedCompressor> BY_LEVEL = new ConcurrentHashMap<>();

    private final FastThreadLocal<VelocityCompressor> context;

    private SharedCompressor(final int level) {
        this.context = new FastThreadLocal<>() {
            @Override
            protected VelocityCompressor initialValue() {
                return Natives.compress.get().create(level);
            }

            @Override
            protected void onRemoval(final VelocityCompressor value) {
                value.close();
            }
        };
    }

    /**
     * Gets the shared compressor for the compression level
     *
     * @param level the compression level, or {@code -1} for the default
     * @return the compressor, which does not have to be closed
     */
    public static SharedCompressor forLevel(final int level) {
        return BY_LEVEL.computeIfAbsent(level, SharedCompressor::new);
    }

    @Override
    public void inflate(final ByteBuf source, final ByteBuf destination, final int uncompressedSize) throws DataFormatException {
        try {
            this.context.get().inflate(source, destination, uncompressedSize);
        } catch (final Throwable thr) {
            this.reset();
            throw thr;
        }
    }

    @Override
    public void deflate(final ByteBuf source, final ByteBuf destination) throws DataFormatException {
        try {
            this.context.get().deflate(source, destination);
        } catch (final Throwable thr) {
            this.reset();
            throw thr;
        }
    }

    // The Java fallback keeps a half processed stream after a failure, this must not leak into other connections
    private void reset() {
        this.context.remove();
    }

    @Override
    public BufferPreference preferredBufferType() {
        return this.context.get().preferredBufferType();
    }

    /**
     * Does nothing, the contexts are shared by all connections of the event loop and live as long as its thread
     */
    @Override
    public void close() {
    }
}

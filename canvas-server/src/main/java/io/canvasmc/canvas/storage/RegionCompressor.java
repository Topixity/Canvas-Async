package io.canvasmc.canvas.storage;

import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.util.Natives;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The zlib streams of region files. The format is the same as the one of {@link DeflaterOutputStream}, but the data is compressed at once by libdeflate, which the
 * server already uses for packets. That is several times faster at a similar size. Without the native library, and for unusually large data, zlib is used as before.
 */
public final class RegionCompressor {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionCompressor.class);
    private static final boolean VERIFY = Boolean.getBoolean("canvas.verify.regionCompress");
    private static final boolean NATIVE = !Boolean.getBoolean("canvas.disableNativeRegionCompression") && isNativeAvailable();

    // same as the default of zlib
    private static final int LEVEL = 6;
    // larger data goes through zlib, so that it does not have to be in memory twice
    private static final int MAX_BUFFERED = 8 * 1024 * 1024;
    // buffers larger than this are not kept
    private static final int MAX_KEPT = 512 * 1024;

    // Direct memory is shared with the network and can run out. Then zlib does the work, which does not need any, and nobody tries again for a while: a failed
    // allocation can take half a second and a full garbage collection.
    private static final long PAUSE_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(1L);
    private static volatile boolean paused;
    private static volatile long pausedSince;

    private static final ThreadLocal<ThreadState> STATE = ThreadLocal.withInitial(ThreadState::new);

    private RegionCompressor() {
    }

    private static boolean isNativeAvailable() {
        try {
            return Natives.compress.getLoadedVariant().toLowerCase(java.util.Locale.ROOT).contains("libdeflate");
        } catch (final Throwable thr) {
            return false;
        }
    }

    private static final class ThreadState {

        private byte @Nullable [] buffer; // null while a stream uses it
        private @Nullable Context context;
    }

    /**
     * The native context of one thread and its buffers
     */
    private static final class Context {

        private final VelocityCompressor compressor;
        private final ByteBuf input;
        private final ByteBuf output;

        private Context() {
            VelocityCompressor compressor = null;
            ByteBuf input = null;
            ByteBuf output = null;
            boolean complete = false;
            try {
                compressor = Natives.compress.get().create(LEVEL);
                input = UnpooledByteBufAllocator.DEFAULT.directBuffer(64 * 1024);
                output = UnpooledByteBufAllocator.DEFAULT.directBuffer(32 * 1024);
                register(this, compressor, input, output);
                complete = true;
            } finally {
                if (!complete) {
                    release(compressor, input, output);
                }
            }
            this.compressor = compressor;
            this.input = input;
            this.output = output;
        }

        // static, so that the action cannot hold a reference to the context
        private static void register(final Context context, final VelocityCompressor compressor, final ByteBuf input, final ByteBuf output) {
            CleanerHolder.CLEANER.register(context, () -> release(compressor, input, output));
        }

        private static void release(final @Nullable VelocityCompressor compressor, final @Nullable ByteBuf input, final @Nullable ByteBuf output) {
            if (compressor != null) {
                compressor.close();
            }
            if (input != null) {
                input.release();
            }
            if (output != null) {
                output.release();
            }
        }
    }

    /**
     * Compresses the data with the native library.
     *
     * @return false if that was not possible. Then nothing was written to {@code out}.
     */
    private static boolean compressNative(final ThreadState state, final byte[] data, final int length, final OutputStream out) throws IOException {
        if (paused) {
            if (System.nanoTime() - pausedSince < PAUSE_NANOS) {
                return false;
            }
            paused = false;
        }
        ByteBuf ownInput = null;
        ByteBuf ownOutput = null;
        try {
            final ByteBuf output;
            try {
                Context context = state.context;
                if (context == null) {
                    state.context = context = new Context();
                }
                final boolean own = length > MAX_KEPT;
                final ByteBuf input = own ? ownInput = UnpooledByteBufAllocator.DEFAULT.directBuffer(length) : context.input;
                output = own ? ownOutput = UnpooledByteBufAllocator.DEFAULT.directBuffer(length / 2) : context.output;
                input.clear().writeBytes(data, 0, length);
                output.clear();
                context.compressor.deflate(input, output);
                if (VERIFY) {
                    verify(data, length, output);
                }
            } catch (final Throwable thr) {
                pausedSince = System.nanoTime();
                paused = true;
                LOGGER.warn("Failed to compress chunk data with the native library, using zlib for a minute: {}", thr.toString());
                return false;
            }
            output.readBytes(out, output.readableBytes());
            return true;
        } finally {
            if (ownInput != null) {
                ownInput.release();
            }
            if (ownOutput != null) {
                ownOutput.release();
            }
        }
    }

    private static void compressZlib(final byte[] data, final int length, final OutputStream out) throws IOException {
        final Deflater deflater = new Deflater();
        try {
            final DeflaterOutputStream stream = new DeflaterOutputStream(out, deflater);
            stream.write(data, 0, length);
            stream.finish();
        } finally {
            deflater.end();
        }
    }

    private static final class CleanerHolder {
        private static final java.lang.ref.Cleaner CLEANER = java.lang.ref.Cleaner.create();
    }

    private static void verify(final byte[] data, final int length, final ByteBuf compressed) {
        final Inflater inflater = new Inflater();
        try {
            final byte[] in = new byte[compressed.readableBytes()];
            compressed.getBytes(compressed.readerIndex(), in);
            inflater.setInput(in);
            final byte[] out = new byte[length + 1];
            int read = 0;
            for (int n; read < out.length && (n = inflater.inflate(out, read, out.length - read)) > 0; ) {
                read += n;
            }
            if (!inflater.finished() || inflater.getRemaining() != 0 || read != length || !Arrays.equals(data, 0, length, out, 0, length)) {
                LOGGER.error("VERIFY regionCompress: {} bytes do not decompress to the same data", length);
            }
        } catch (final DataFormatException ex) {
            LOGGER.error("VERIFY regionCompress: the compressed data is damaged", ex);
        } finally {
            inflater.end();
        }
    }

    /**
     * Compresses everything that is written when it is closed. Like with zlib, nothing is complete without closing.
     */
    public static OutputStream deflate(final OutputStream out) {
        return NATIVE ? new BufferingOutputStream(out) : new java.io.BufferedOutputStream(new DeflaterOutputStream(out));
    }

    private static final class BufferingOutputStream extends OutputStream {

        private final OutputStream out;
        private byte[] buffer;
        private int length;
        private @Nullable OutputStream fallback;
        private boolean closed;

        private BufferingOutputStream(final OutputStream out) {
            this.out = out;
            final ThreadState state = STATE.get();
            this.buffer = state.buffer == null ? new byte[64 * 1024] : state.buffer;
            state.buffer = null; // for a second stream on this thread
        }

        private boolean ensure(final int additional) throws IOException {
            if (this.closed) {
                throw new IOException("Stream closed");
            }
            if (this.fallback != null) {
                return false;
            }
            final int needed = this.length + additional;
            if (needed <= this.buffer.length) {
                return true;
            }
            if (needed <= MAX_BUFFERED && needed >= 0) {
                try {
                    this.buffer = Arrays.copyOf(this.buffer, Math.max(needed, this.buffer.length * 2));
                    return true;
                } catch (final OutOfMemoryError ignored) {
                    // zlib does not need everything in memory
                }
            }
            this.fallback = new java.io.BufferedOutputStream(new DeflaterOutputStream(this.out));
            this.fallback.write(this.buffer, 0, this.length);
            this.buffer = new byte[0];
            return false;
        }

        @Override
        public void write(final int b) throws IOException {
            if (this.ensure(1)) {
                this.buffer[this.length++] = (byte)b;
            } else {
                this.fallback.write(b);
            }
        }

        @Override
        public void write(final byte[] data, final int offset, final int length) throws IOException {
            if (this.ensure(length)) {
                System.arraycopy(data, offset, this.buffer, this.length, length);
                this.length += length;
            } else {
                this.fallback.write(data, offset, length);
            }
        }

        @Override
        public void flush() {
            // nothing useful can be written before the end, like with DeflaterOutputStream
        }

        @Override
        public void close() throws IOException {
            if (this.closed) {
                return;
            }
            this.closed = true;
            try {
                if (this.fallback != null) {
                    this.fallback.close();
                    return;
                }
                final ThreadState state = STATE.get();
                if (!compressNative(state, this.buffer, this.length, this.out)) {
                    compressZlib(this.buffer, this.length, this.out);
                }
                if (this.buffer.length <= MAX_KEPT) {
                    state.buffer = this.buffer;
                }
                // not after a failure (too large for example): closing is what writes the data to the region file
                this.out.close();
            } finally {
                this.buffer = new byte[0];
            }
        }
    }
}

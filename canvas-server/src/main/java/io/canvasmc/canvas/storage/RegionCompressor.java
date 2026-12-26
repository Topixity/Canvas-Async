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

    private static final ThreadLocal<Context> CONTEXT = ThreadLocal.withInitial(Context::new);

    private RegionCompressor() {
    }

    private static boolean isNativeAvailable() {
        try {
            return Natives.compress.getLoadedVariant().toLowerCase(java.util.Locale.ROOT).contains("libdeflate");
        } catch (final Throwable thr) {
            return false;
        }
    }

    /**
     * The buffers and the native context of one thread, taken while a stream uses it
     */
    private static final class Context {

        private byte @Nullable [] buffer = new byte[64 * 1024];
        private final VelocityCompressor compressor = Natives.compress.get().create(LEVEL);
        private final ByteBuf input = UnpooledByteBufAllocator.DEFAULT.directBuffer(64 * 1024);
        private final ByteBuf output = UnpooledByteBufAllocator.DEFAULT.directBuffer(32 * 1024);

        private Context() {
            final VelocityCompressor compressor = this.compressor;
            final ByteBuf input = this.input;
            final ByteBuf output = this.output;
            CleanerHolder.CLEANER.register(this, () -> {
                compressor.close();
                input.release();
                output.release();
            });
        }

        private void compress(final byte[] data, final int length, final OutputStream out) throws IOException {
            final ByteBuf input = length <= MAX_KEPT ? this.input : UnpooledByteBufAllocator.DEFAULT.directBuffer(length);
            final ByteBuf output = length <= MAX_KEPT ? this.output : UnpooledByteBufAllocator.DEFAULT.directBuffer(length / 2);
            try {
                input.clear().writeBytes(data, 0, length);
                output.clear();
                this.compressor.deflate(input, output);
                if (VERIFY) {
                    verify(data, length, output);
                }
                output.readBytes(out, output.readableBytes());
            } catch (final DataFormatException ex) {
                throw new IOException("Failed to compress", ex);
            } finally {
                if (input != this.input) {
                    input.release();
                    output.release();
                }
            }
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
            final Context context = CONTEXT.get();
            this.buffer = context.buffer == null ? new byte[64 * 1024] : context.buffer;
            context.buffer = null; // for a second stream on this thread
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
            if (needed > MAX_BUFFERED || needed < 0) {
                this.fallback = new java.io.BufferedOutputStream(new DeflaterOutputStream(this.out));
                this.fallback.write(this.buffer, 0, this.length);
                this.buffer = new byte[0];
                return false;
            }
            this.buffer = Arrays.copyOf(this.buffer, Math.max(needed, this.buffer.length * 2));
            return true;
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
                final Context context = CONTEXT.get();
                context.compress(this.buffer, this.length, this.out);
                if (this.buffer.length <= MAX_KEPT) {
                    context.buffer = this.buffer;
                }
                // not after a failure (too large for example): closing is what writes the data to the region file
                this.out.close();
            } finally {
                this.buffer = new byte[0];
            }
        }
    }
}

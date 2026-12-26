package io.canvasmc.canvas.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;
import org.jspecify.annotations.Nullable;

/**
 * A copy of the chunk offsets of a region file, stored in two unused sectors of the same file.
 * <p>
 * The operating system writes the pages of a file in any order. When the power fails, the header can already point to chunk data that is
 * not on the storage device. The copy describes the state when the file was last synced: everything it points to is on the
 * device, and the region file does not reuse these sectors before there is a newer copy.
 * <p>
 * No header entry refers to the sectors, so other software sees them as free space.
 */
public final class RegionHeaderBackup {
    public static final int SECTORS = 2;
    private static final int SECTOR_BYTES = 4096;
    private static final int ENTRIES = 1024;
    // read as the length of a chunk this is negative, so a scan for chunks skips it
    private static final long MAGIC = 0xF3CA6E7661734842L;
    private static final int HEADER_BYTES = 8 + 8 + 4;

    /** Syncs region files, so that neither the tick threads nor the threads that load chunks wait for it. */
    public static final ThreadPoolExecutor SYNC_EXECUTOR = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
        final Thread thread = new Thread(task, "Region File Sync");
        thread.setDaemon(true);
        return thread;
    });

    static {
        SYNC_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private RegionHeaderBackup() {
    }

    /**
     * @param time has to be later than the one of every other copy in the file
     */
    public static ByteBuffer encode(final IntBuffer offsets, final long time) {
        final ByteBuffer buffer = ByteBuffer.allocate(SECTORS * SECTOR_BYTES);
        buffer.putLong(MAGIC).putLong(time).putInt(0);
        for (int i = 0; i < ENTRIES; ++i) {
            buffer.putInt(offsets.get(i));
        }
        buffer.putInt(16, checksum(buffer));
        return buffer.clear();
    }

    private static int checksum(final ByteBuffer buffer) {
        final CRC32C crc = new CRC32C();
        crc.update(buffer.array(), 8, 8);
        crc.update(buffer.array(), HEADER_BYTES, ENTRIES * 4);
        return (int)crc.getValue();
    }

    /**
     * Searches the whole file, only for files that are known to be damaged.
     *
     * @return the offsets in the newest valid copy
     */
    public static @Nullable IntBuffer findNewest(final FileChannel file) throws IOException {
        final long sectors = file.size() / SECTOR_BYTES;
        final ByteBuffer start = ByteBuffer.allocate(16);
        ByteBuffer newest = null;
        for (long sector = 2L; sector < sectors; ++sector) {
            start.clear();
            readFully(file, start, sector * SECTOR_BYTES);
            if (start.hasRemaining() || start.getLong(0) != MAGIC || (newest != null && newest.getLong(8) > start.getLong(8))) {
                continue;
            }
            final ByteBuffer candidate = ByteBuffer.allocate(HEADER_BYTES + ENTRIES * 4);
            readFully(file, candidate, sector * SECTOR_BYTES);
            if (!candidate.hasRemaining() && candidate.getInt(16) == checksum(candidate)) {
                newest = candidate;
            }
        }
        return newest == null ? null : newest.position(HEADER_BYTES).slice().asIntBuffer();
    }

    private static void readFully(final FileChannel file, final ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            final int read = file.read(buffer, position);
            if (read < 0) {
                return;
            }
            position += read;
        }
    }
}

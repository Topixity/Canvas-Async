package io.canvasmc.canvas.storage;

import com.mojang.logging.LogUtils;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.minecraft.util.FileUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Writes files on a separate thread, strictly in the order in which they were submitted. What is on disk is therefore always a
 * state the server had if the writes were done directly, just slightly older.
 * <p>
 * Writes that are not on disk yet are visible through {@link #read(Path)} and {@link #lastModified(Path)}, readers must use those.
 * No write is ever dropped or merged. Any thread that has to wait helps with the queue instead of idling.
 * <p>
 * When a write fails, for example because the disk is full, its content stays visible to readers and it is tried again until
 * there is newer content for the same file.
 */
public final class OrderedFileWriter {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final OpenOption[] REPLACE_OPTIONS = {StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};
    private static final OpenOption[] REPLACE_SYNC_OPTIONS = {StandardOpenOption.SYNC, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING};
    private static final long MAX_PENDING_BYTES = 32L * 1024L * 1024L;
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final Path NO_FILE = Path.of("");
    private static final byte[] NO_CONTENT = new byte[0];

    public static final OrderedFileWriter PLAYER_DATA = new OrderedFileWriter("Player Data IO");

    private final Queue<Write> queue = new ConcurrentLinkedQueue<>();
    private final Map<Path, Write> newest = new ConcurrentHashMap<>();
    private final AtomicLong pendingBytes = new AtomicLong();
    private final Queue<Write> failed = new ConcurrentLinkedQueue<>();
    private final ReentrantLock writeLock = new ReentrantLock(true); // waiting threads must not be overtaken by the writer thread
    private final Thread thread;

    private OrderedFileWriter(final String name) {
        this.thread = new Thread(this::run, name);
        this.thread.setDaemon(true);
        this.thread.start();
        // for exits that do not go through the regular server stop
        Runtime.getRuntime().addShutdownHook(new Thread(this::flush, name + " Shutdown"));
    }

    @FunctionalInterface
    public interface FileWrite {
        /**
         * May be repeated after an {@link IOException}.
         */
        void write(byte[] content) throws IOException;
    }

    private static final class Write {
        private final Path file;
        private final FileWrite action;
        private final long weight;
        private final long submittedAt = System.currentTimeMillis();
        private @Nullable Supplier<byte[]> encoder;
        private byte @Nullable [] content;
        private volatile boolean done;

        private Write(final Path file, final long weight, final Supplier<byte[]> encoder, final FileWrite action) {
            this.file = file;
            this.weight = weight;
            this.encoder = encoder;
            this.action = action;
        }

        // readers can be faster than the writer thread
        private synchronized byte[] content() {
            if (this.content == null) {
                this.content = this.encoder.get();
                this.encoder = null;
            }
            return this.content;
        }
    }

    /**
     * @param file    the file that has the new content when the action completed
     * @param weight  approximate number of bytes that are retained until then
     * @param encoder creates the content, called at most once successfully and on any thread, so it must only use a snapshot
     * @param action  writes the content to the file
     */
    public void submit(final Path file, final long weight, final Supplier<byte[]> encoder, final FileWrite action) {
        final Write write = new Write(file, weight, encoder, action);
        this.pendingBytes.addAndGet(weight);
        synchronized (this.queue) { // same order in both collections
            this.queue.add(write);
            this.newest.put(file, write);
        }
        LockSupport.unpark(this.thread);
        while (this.pendingBytes.get() > MAX_PENDING_BYTES && this.writeNext()) {
        }
    }

    /**
     * Does not wait. The task runs when everything that was submitted before is on disk, on a thread that writes, so it must be short.
     */
    public void whenWritten(final Runnable task) {
        final Write marker = new Write(NO_FILE, 0L, () -> NO_CONTENT, content -> task.run());
        synchronized (this.queue) {
            this.queue.add(marker);
        }
        LockSupport.unpark(this.thread);
    }

    /**
     * A {@link FileWrite} that replaces the file, so that it never contains a partial write.
     */
    public static void replace(final Path file, final byte[] content) throws IOException {
        replace(file, content, REPLACE_OPTIONS);
    }

    /**
     * Same as {@link #replace(Path, byte[])}, but the content is on the storage device before the old file is replaced.
     */
    public static void replaceSync(final Path file, final byte[] content) throws IOException {
        replace(file, content, REPLACE_SYNC_OPTIONS);
    }

    private static void replace(final Path file, final byte[] content, final OpenOption[] options) throws IOException {
        FileUtil.createDirectoriesSafe(file.getParent());
        final Path target = Files.isSymbolicLink(file) ? file.toRealPath() : file;
        final Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.write(temporary, content, options);
        } catch (final AccessDeniedException exception) {
            // the file can be writable in a directory that is not
            Files.write(target, content, options);
            return;
        } catch (final ClosedByInterruptException exception) {
            throw exception; // repeated
        } catch (final IOException exception) {
            Files.deleteIfExists(temporary);
            throw exception;
        }
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final FileSystemException exception) {
            // for example a single file mounted into a container, it can only be overwritten
            Files.write(target, content, options);
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Opens the current content of the file, whether it is on disk already or not.
     *
     * @return null if there is no such file
     */
    public @Nullable InputStream read(final Path file) throws IOException {
        final InputStream pending = this.readPending(file);
        if (pending != null) {
            return pending;
        }
        // finished writes are removed after they are on disk
        return Files.isRegularFile(file) ? Files.newInputStream(file) : null;
    }

    public @Nullable InputStream readPending(final Path file) {
        final Write write = this.newest.get(file);
        return write == null ? null : new ByteArrayInputStream(write.content());
    }

    public long lastModified(final Path file) {
        final Write write = this.newest.get(file);
        return write == null ? file.toFile().lastModified() : write.submittedAt;
    }

    /**
     * Identifies the current content of the file, equal results mean that it was not written in between.
     */
    public Object stamp(final Path file) {
        final Write write = this.newest.get(file);
        return write == null ? FileStamp.of(file) : write;
    }

    /**
     * Returns when everything that was submitted for this file is on disk, or could not be written.
     */
    public void await(final Path file) {
        final Write write = this.newest.get(file);
        while (write != null && !write.done && this.writeNext()) {
        }
    }

    /**
     * Returns when everything that was submitted is on disk, or could not be written.
     */
    public void flush() {
        this.retryFailed();
        while (this.writeNext()) {
        }
    }

    private void retryFailed() {
        for (int remaining = this.failed.size(); remaining > 0; --remaining) {
            final Write write = this.failed.poll();
            if (write == null) {
                return;
            }
            synchronized (this.queue) {
                if (this.newest.get(write.file) != write) {
                    continue; // there is newer content
                }
                write.done = false;
                this.pendingBytes.addAndGet(write.weight);
                this.queue.add(write);
            }
        }
    }

    private void run() {
        long nextRetry = 0L;
        while (true) {
            try {
                if (!this.writeNext()) {
                    if (this.failed.isEmpty()) {
                        LockSupport.park(this);
                        nextRetry = System.nanoTime() + RETRY_NANOS;
                    } else if (nextRetry - System.nanoTime() > 0L) {
                        LockSupport.parkNanos(this, nextRetry - System.nanoTime());
                    } else {
                        this.retryFailed();
                        nextRetry = System.nanoTime() + RETRY_NANOS;
                    }
                    Thread.interrupted(); // the next park would return at once
                }
            } catch (final Throwable thrown) {
                LOGGER.error("Unexpected exception while writing files", thrown);
            }
        }
    }

    /**
     * @return false if there is nothing left to write, a write that was in progress on another thread is finished then
     */
    private boolean writeNext() {
        this.writeLock.lock();
        try {
            final Write write = this.queue.poll();
            if (write == null) {
                return false;
            }
            try {
                writeUninterruptibly(write);
                this.newest.remove(write.file, write);
            } catch (final IOException exception) {
                LOGGER.error("Failed to write {}, trying again later", write.file, exception);
                this.failed.add(write);
            } catch (final Throwable thrown) {
                LOGGER.error("Failed to write {}", write.file, thrown);
                this.newest.remove(write.file, write);
            } finally {
                write.done = true;
                this.pendingBytes.addAndGet(-write.weight);
            }
            return true;
        } finally {
            this.writeLock.unlock();
        }
    }

    // an interrupted thread closes the file channel it writes to
    private static void writeUninterruptibly(final Write write) throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    write.action.write(write.content());
                    return;
                } catch (final ClosedByInterruptException exception) {
                    interrupted = true;
                    Thread.interrupted();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

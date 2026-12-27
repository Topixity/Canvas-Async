package io.canvasmc.canvas.storage;

import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedServer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Brings the region files of a world to the storage device on a thread of its own. Waiting for the disk can take seconds, and a
 * region that waits does not tick.
 * <p>
 * A flush covers everything that was queued before it began. Requests which arrive while one is running are completed by the next.
 */
public final class RegionFileFlusher {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final ServerLevel world;
    private List<Consumer<@Nullable Throwable>> requests = new ArrayList<>(); // guarded by this
    private boolean running; // guarded by this

    public RegionFileFlusher(final ServerLevel world) {
        this.world = world;
    }

    /**
     * @param onComplete called on the global tick thread when every chunk and player file that was queued before this call is on the storage device,
     *                   with the exception if that failed
     */
    public void flush(final Consumer<@Nullable Throwable> onComplete) {
        synchronized (this) {
            this.requests.add(onComplete);
            if (this.running) {
                return;
            }
            this.running = true;
        }
        try {
            final Thread thread = new Thread(this::run, "Region File Flush - " + WorldUtil.getWorldName(this.world));
            thread.setDaemon(true);
            thread.start();
        } catch (final Throwable thrown) {
            LOGGER.error("Failed to start a thread to flush the region files, flushing them on this one", thrown);
            this.run();
        }
    }

    private void run() {
        while (true) {
            final List<Consumer<@Nullable Throwable>> completed;
            synchronized (this) {
                if (this.requests.isEmpty()) {
                    this.running = false;
                    return;
                }
                completed = this.requests;
                this.requests = new ArrayList<>();
            }

            Throwable failure = null;
            try {
                MoonriseRegionFileIO.canvas$awaitQueuedWrites(this.world);
                final int unwritten = MoonriseRegionFileIO.canvas$retryFailedWrites(this.world, false);
                if (unwritten != 0) {
                    throw new IOException(unwritten + " chunks could not be written");
                }
                MoonriseRegionFileIO.flushRegionStorages(this.world);
                OrderedFileWriter.PLAYER_DATA.flush(); // the players were saved before the request
            } catch (final Throwable thrown) {
                LOGGER.error("Exception when flushing regions in world '{}'", WorldUtil.getWorldName(this.world), thrown);
                failure = thrown;
            }

            final Throwable result = failure;
            for (final Consumer<@Nullable Throwable> onComplete : completed) {
                RegionizedServer.getInstance().addTask(() -> onComplete.accept(result));
            }
        }
    }
}

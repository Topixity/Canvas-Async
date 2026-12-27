package io.canvasmc.canvas.chunk;

import ca.spottedleaf.moonrise.patches.chunk_gen.buffer_alloc.ThreadLocalFixedDensityBufferCache;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import com.mojang.logging.LogUtils;
import io.canvasmc.canvas.GlobalConfiguration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;

/**
 * Keeps blocks and light of chunk sections which are not in use packed in memory. That is most of the loaded data: everything below the surface, and
 * chunks nobody is close to. Single values are read from the packed form, see {@link SectionPacker}. Writes and frequent reads unpack it, see
 * {@link net.minecraft.util.SimpleBitStorage} and {@link SWMRNibbleArray}.
 * <p>
 * A single thread does all of the work. Blocks need two passes: the first one takes the array out of use, the second one packs it if it was not taken back
 * in between. Writers hold the monitor of the container, and so does the first step.
 */
public final class ChunkDataPacker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long PASS_INTERVAL_MILLIS = Math.max(1L, Long.getLong("canvas.coldchunks.intervalMillis", 5_000L));
    private static final long WORK_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);

    private static final long ERROR_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1L);
    private static final boolean VERIFY = Boolean.getBoolean("canvas.verify.coldchunks");

    private final SectionPacker packer = new SectionPacker();
    private int passes;
    private boolean failed;
    private long lastError;

    private ChunkDataPacker() {
    }

    /** To be called once, when the server is started. */
    public static void start(final MinecraftServer server) {
        final Thread thread = new Thread(() -> new ChunkDataPacker().run(server), "Canvas Chunk Data Packer");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private void run(final MinecraftServer server) {
        while (server.isRunning()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(PASS_INTERVAL_MILLIS));
            ThreadLocalFixedDensityBufferCache.canvas$releaseUnused();
            if (!GlobalConfiguration.getInstance().chunkSystem.compressUnusedChunkData) {
                continue;
            }
            try {
                this.pass(server);
                if (VERIFY && ++this.passes % 100 == 0) {
                    LOGGER.info("Chunk data packer: {} arrays packed in {} passes", this.packer.packed, this.passes);
                }
            } catch (final Throwable throwable) {
                this.logError(throwable);
            }
        }
    }

    private void logError(final Throwable throwable) {
        final long now = System.nanoTime();
        if (!this.failed || now - this.lastError >= ERROR_INTERVAL_NANOS) {
            this.failed = true;
            this.lastError = now;
            LOGGER.error("Failed to pack chunk data, further errors are not logged for a minute", throwable);
        }
    }

    private void pass(final MinecraftServer server) {
        long start = System.nanoTime();
        for (final ServerLevel level : server.getAllLevels()) {
            for (final NewChunkHolder holder : ((ChunkSystemServerLevel)level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolders()) {
                try {
                    this.processHolder(holder);
                } catch (final Throwable throwable) {
                    this.logError(throwable); // go on with the other chunks
                }
                if (System.nanoTime() - start > WORK_NANOS) {
                    if (!server.isRunning()) {
                        return;
                    }
                    LockSupport.parkNanos(3L * WORK_NANOS); // a quarter of a core at most
                    start = System.nanoTime();
                }
            }
        }
    }

    private void processHolder(final NewChunkHolder holder) {
        final NewChunkHolder.ChunkCompletion completion = holder.getLastChunkCompletion();
        // the terrain step writes without the lock of the containers
        if (completion == null || !completion.genStatus().isOrAfter(ChunkStatus.TERRAIN)) {
            holder.canvas$seenByPacker = false;
            return;
        }
        if (!holder.canvas$seenByPacker) {
            holder.canvas$seenByPacker = true; // it is just being lit and sent
            return;
        }

        final ChunkAccess chunk = completion.chunk();
        for (final LevelChunkSection section : chunk.getSections()) {
            if (section != null) {
                section.getStates().canvas$pack(this.packer);
                section.getStates().canvas$retire();
            }
        }
        this.packLight(chunk.starlight$getBlockNibbles());
        this.packLight(chunk.starlight$getSkyNibbles());
    }

    private void packLight(final SWMRNibbleArray[] nibbles) {
        if (nibbles != null) {
            for (final SWMRNibbleArray nibble : nibbles) {
                if (nibble != null) {
                    nibble.canvas$pack(this.packer);
                }
            }
        }
    }
}

package io.canvasmc.canvas.threadedregions.world;

import ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue;
import ca.spottedleaf.moonrise.common.util.TickThread;
import com.google.common.base.Preconditions;
import com.mojang.logging.LogUtils;
import io.canvasmc.canvas.WorldUnloadResult;
import io.canvasmc.canvas.util.ConfigLock;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.util.CraftNamespacedKey;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Creates and loads worlds without stalling the global tick.
 * <p>
 * Almost all the time of a world creation is spent reading data and configuration files and constructing the
 * {@link ServerLevel}. Nothing but this class can see the level at that point, so it is done on a thread of its own,
 * one world at a time. Searching a spawn point can take seconds as it generates chunks, it has another thread to not
 * hold up the worlds behind. Only the steps that publish the world or call plugins run on the global tick:
 * <ol>
 *     <li>global tick: check the name, look up the generators, reserve the name</li>
 *     <li>construction thread: read the world data and construct the level</li>
 *     <li>global tick: register the level, call the init event</li>
 *     <li>spawn thread: search for the spawn point, only if neither the creator nor the generator provides one</li>
 *     <li>global tick: start ticking the level, call the load event, complete the future</li>
 * </ol>
 * No step lets an exception escape into the tick loop, a world that fails is taken down again.
 */
@NullMarked
public final class AsyncWorldCreator {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final AsyncWorldCreator INSTANCE = new AsyncWorldCreator();

    // the global tick steps of queued up worlds are spread over multiple ticks once a tick used up this much time
    private static final long TICK_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);
    private static final long SHUTDOWN_WAIT_SECONDS = 30L;
    // how often a level is constructed again because the configuration was reloaded in the meantime
    private static final int MAX_CONFIG_RETRIES = 5;

    private final MultiThreadedQueue<Runnable> globalSteps = new MultiThreadedQueue<>();
    private final ThreadPoolExecutor constructor = createExecutor("World creation thread");
    private final ThreadPoolExecutor spawnSearcher = createExecutor("World spawn search thread");

    // guards all fields below, nothing blocking and no foreign code is called while holding it
    private final Object lock = new Object();
    private final Set<Creation> open = new LinkedHashSet<>();
    private final Map<String, Creation> byName = new HashMap<>();
    private final Map<ResourceKey<Level>, Creation> byKey = new HashMap<>();
    private boolean closed;

    private AsyncWorldCreator() {
    }

    private static ThreadPoolExecutor createExecutor(final String name) {
        final ThreadPoolExecutor ret = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (final Runnable run) -> {
            // must be a tick thread to be allowed to use the chunk system
            final TickThread thread = new TickThread(run, name);
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            thread.setUncaughtExceptionHandler((final Thread failed, final Throwable thrown) -> LOGGER.error("Uncaught exception in {}", failed.getName(), thrown));
            return thread;
        });
        ret.allowCoreThreadTimeOut(true);
        return ret;
    }

    public static AsyncWorldCreator getInstance() {
        return INSTANCE;
    }

    private static CraftServer craftServer() {
        return MinecraftServer.getServer().server;
    }

    private static final class Creation {
        final WorldCreator creator;
        final String name;
        final ResourceKey<Level> key;
        final List<CreationFuture<World>> futures = new ArrayList<>(1);
        @Nullable ChunkGenerator generator;
        @Nullable BiomeProvider biomeProvider;
        volatile @Nullable ServerLevel level;
        long configEpoch;
        int configRetries;

        Creation(final WorldCreator creator, final CreationFuture<World> future) {
            this.creator = creator;
            this.name = creator.name().toLowerCase(Locale.ROOT);
            this.key = CraftNamespacedKey.toResourceKey(Registries.DIMENSION, creator.key());
            this.futures.add(future);
        }
    }

    /**
     * Refuses to wait on tick threads: the global tick completes it, and might not find a thread to run on otherwise.
     */
    private static final class CreationFuture<T> extends CompletableFuture<T> {

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            return new CreationFuture<>();
        }

        private void ensureCanWait() {
            if (!this.isDone() && TickRegionScheduler.getCurrentTickingTask() != null) {
                throw new IllegalStateException("Cannot wait for a world to be created while ticking, use a callback instead");
            }
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            this.ensureCanWait();
            return super.get();
        }

        @Override
        public T get(final long timeout, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            this.ensureCanWait();
            return super.get(timeout, unit);
        }

        @Override
        public T join() {
            this.ensureCanWait();
            return super.join();
        }
    }

    // WorldCreator is mutable, and its own copy function leaves out the spawn position
    private static WorldCreator snapshot(final WorldCreator creator) {
        WorldCreator ret = new WorldCreator(creator.name());
        if (!ret.key().equals(creator.key())) {
            ret = WorldCreator.ofKey(creator.key()); // the name was derived from the key
        }
        ret.copy(creator);
        if (creator.forcedSpawnPosition() != null) {
            ret.forcedSpawnPosition(
                creator.forcedSpawnPosition(),
                creator.forcedSpawnYaw() == null ? 0.0F : creator.forcedSpawnYaw(),
                creator.forcedSpawnPitch() == null ? 0.0F : creator.forcedSpawnPitch()
            );
        }
        return ret;
    }

    /**
     * @see org.bukkit.Server#createWorldAsync(WorldCreator)
     */
    public CompletableFuture<World> create(final WorldCreator original) {
        Preconditions.checkArgument(original != null, "WorldCreator cannot be null");
        final CreationFuture<World> future = new CreationFuture<>();
        final WorldCreator creator = snapshot(original);

        if (!TickRegions.hasStarted() && Thread.currentThread() == MinecraftServer.getServer().getRunningThread()) {
            // nothing ticks during startup, neither can anything be stalled nor would the steps ever run while a
            // plugin waits for the world in its enable function
            try {
                final World world = craftServer().createWorld(creator);
                if (world == null) {
                    future.completeExceptionally(duplicateUid(creator.name()));
                } else {
                    future.complete(world);
                }
            } catch (final Throwable thrown) {
                future.completeExceptionally(thrown);
            }
            return future;
        }

        final Creation creation = new Creation(creator, future);
        synchronized (this.lock) {
            if (!this.closed) {
                this.open.add(creation);
                this.globalSteps.add(() -> this.begin(creation));
                return future;
            }
        }
        future.completeExceptionally(shuttingDown(creator.name()));
        return future;
    }

    /**
     * Whether the given world is still being created, and must not be unloaded or created a second time.
     */
    public boolean isCreating(final String name, final ResourceKey<Level> key) {
        synchronized (this.lock) {
            return this.byName.containsKey(name.toLowerCase(Locale.ROOT)) || this.byKey.containsKey(key);
        }
    }

    /**
     * Runs the queued global tick steps, called once per global tick.
     */
    public void tick() {
        Runnable step = this.globalSteps.poll();
        if (step == null) {
            return;
        }
        final long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
        do {
            try {
                step.run();
            } catch (final Throwable thrown) {
                // every step handles its own failures, this must never reach the scheduler as it would halt the server
                LOGGER.error("Failed to run a world creation step", thrown);
            }
        } while (System.nanoTime() < deadline && (step = this.globalSteps.poll()) != null);
    }

    // global tick
    private void begin(final Creation creation) {
        final Creation same;
        synchronized (this.lock) {
            if (this.closed || this.abandoned(creation)) {
                this.open.remove(creation);
                return;
            }
        }

        try {
            final World existing = craftServer().canvas$findExistingWorld(creation.creator);
            if (existing != null && !this.isCreating(creation.name, creation.key)) {
                if (((CraftWorld) existing).getHandle().canvas$unloadTicket.isPresent()) {
                    throw new IllegalStateException("Cannot create world " + creation.creator.name() + " while it is unloading");
                }
                this.succeed(creation, existing);
                return;
            }

            synchronized (this.lock) {
                final Creation sameName = this.byName.get(creation.name);
                final Creation sameKey = this.byKey.get(creation.key);
                if (sameName != sameKey) {
                    throw new IllegalArgumentException(
                        "Cannot create a world with key " + creation.creator.key() + " and name " + creation.creator.name() + " one (or both) already match a world that is being created"
                    );
                }
                same = sameName;
                if (same != null) {
                    // same as asking for a world that is loaded already
                    same.futures.addAll(creation.futures);
                    this.open.remove(creation);
                    return;
                }
                this.byName.put(creation.name, creation);
                this.byKey.put(creation.key, creation);
            }

            creation.generator = creation.creator.generator() != null ? creation.creator.generator() : craftServer().getGenerator(creation.creator.name());
            creation.biomeProvider = creation.creator.biomeProvider() != null ? creation.creator.biomeProvider() : craftServer().getBiomeProvider(creation.creator.name());
            this.constructor.execute(() -> this.construct(creation));
        } catch (final Throwable thrown) {
            this.fail(creation, thrown);
        }
    }

    // construction thread
    private void construct(final Creation creation) {
        synchronized (this.lock) {
            if (this.closed) {
                return; // failed by shutdown
            }
        }
        try {
            creation.configEpoch = ConfigLock.epoch();
            creation.level = craftServer().canvas$constructLevel(creation.creator, creation.generator, creation.biomeProvider);
        } catch (final Throwable thrown) {
            this.globalSteps.add(() -> this.fail(creation, thrown));
            return;
        }
        this.globalSteps.add(() -> this.register(creation));
    }

    // global tick
    private void register(final Creation creation) {
        final ServerLevel level = creation.level;
        final boolean abandoned;
        synchronized (this.lock) {
            abandoned = this.closed || this.abandoned(creation);
        }
        if (abandoned) {
            this.discard(level);
            this.fail(creation, new java.util.concurrent.CancellationException("Creation of world " + creation.creator.name() + " was cancelled"));
            return;
        }
        if (creation.configEpoch != ConfigLock.epoch() && creation.configRetries++ < MAX_CONFIG_RETRIES) {
            // a reload only updates registered worlds, this one was constructed with the previous configuration
            creation.level = null;
            this.discard(level);
            this.constructor.execute(() -> this.construct(creation));
            return;
        }

        final boolean searchSpawn;
        try {
            if (!craftServer().canvas$registerLevel(level)) {
                this.discard(level);
                this.fail(creation, duplicateUid(creation.creator.name()));
                return;
            }
            searchSpawn = MinecraftServer.getServer().canvas$initWorld(level, creation.creator);
        } catch (final Throwable thrown) {
            this.rollback(creation, level, thrown);
            return;
        }
        if (searchSpawn) {
            this.spawnSearcher.execute(() -> this.searchSpawn(creation, level));
        } else {
            this.finish(creation, level);
        }
    }

    // spawn thread
    private void searchSpawn(final Creation creation, final ServerLevel level) {
        synchronized (this.lock) {
            if (this.closed) {
                return; // failed by shutdown, which saves the level like any other
            }
        }
        try {
            MinecraftServer.getServer().canvas$searchInitialSpawn(level);
        } catch (final Throwable thrown) {
            this.globalSteps.add(() -> this.rollback(creation, level, thrown));
            return;
        }
        this.globalSteps.add(() -> this.finish(creation, level));
    }

    // global tick
    private void finish(final Creation creation, final ServerLevel level) {
        try {
            MinecraftServer.getServer().canvas$finishInitWorld(level);
            level.setSpawnSettings(true);
            // plugins are allowed to unload the world from here on
            this.release(creation);
            MinecraftServer.getServer().prepareLevel(level);
        } catch (final Throwable thrown) {
            this.rollback(creation, level, thrown);
            return;
        }
        this.succeed(creation, level.getWorld());
    }

    // global tick, the level is visible to others and might have chunks loaded: it has to be unloaded properly
    private void rollback(final Creation creation, final ServerLevel level, final Throwable thrown) {
        LOGGER.error("Failed to create world {}, unloading it", creation.creator.name(), thrown);
        AsyncWorldUnloader.getInstance().unloadFailed(level, (final WorldUnloadResult result) -> {
            if (!result.isSuccess()) {
                LOGGER.error("Failed to unload world {} after its creation failed: {}", creation.creator.name(), result);
            }
            this.fail(creation, thrown);
        });
    }

    // the level was never registered, nothing but its chunk system executors has to be released
    private void discard(final ServerLevel level) {
        this.constructor.execute(() -> {
            try {
                level.moonrise$getChunkTaskScheduler().chunkHolderManager.close(false, true, true, true, false);
            } catch (final Throwable thrown) {
                LOGGER.error("Failed to discard world {}", level.getWorld().getName(), thrown);
            }
        });
    }

    // callers hold the lock
    private boolean abandoned(final Creation creation) {
        for (final CreationFuture<World> future : creation.futures) {
            if (!future.isDone()) {
                return false;
            }
        }
        return true;
    }

    private void release(final Creation creation) {
        synchronized (this.lock) {
            this.byName.remove(creation.name, creation);
            this.byKey.remove(creation.key, creation);
        }
    }

    private List<CreationFuture<World>> close(final Creation creation) {
        this.release(creation);
        synchronized (this.lock) {
            this.open.remove(creation);
            return List.copyOf(creation.futures);
        }
    }

    private void succeed(final Creation creation, final World world) {
        for (final CreationFuture<World> future : this.close(creation)) {
            future.complete(world);
        }
    }

    private void fail(final Creation creation, final Throwable thrown) {
        for (final CreationFuture<World> future : this.close(creation)) {
            future.completeExceptionally(thrown);
        }
    }

    /**
     * Stops creating worlds. Called once the regions stopped ticking, before the worlds are saved.
     */
    public void shutdown() {
        final List<Creation> unfinished;
        synchronized (this.lock) {
            this.closed = true;
            unfinished = List.copyOf(this.open);
        }
        // the current worlds are not interrupted, they might be writing files
        this.constructor.shutdown();
        this.spawnSearcher.shutdown();
        try {
            if (!this.constructor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS) || !this.spawnSearcher.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.warn("World creation did not stop within {}s, proceeding with shutdown anyways", SHUTDOWN_WAIT_SECONDS);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!unfinished.isEmpty()) {
            LOGGER.info("Cancelled the creation of {} world(s)", unfinished.size());
        }
        for (final Creation creation : unfinished) {
            this.fail(creation, shuttingDown(creation.creator.name()));
        }
    }

    private static CancellationException shuttingDown(final String name) {
        return new CancellationException("Cannot create world " + name + ", the server is shutting down");
    }

    private static IllegalStateException duplicateUid(final String name) {
        return new IllegalStateException("World " + name + " is a duplicate of another world and has been prevented from loading");
    }
}

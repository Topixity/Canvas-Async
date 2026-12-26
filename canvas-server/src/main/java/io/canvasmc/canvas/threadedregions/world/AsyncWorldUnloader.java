package io.canvasmc.canvas.threadedregions.world;

import com.google.common.base.Preconditions;
import com.mojang.logging.LogUtils;
import io.canvasmc.canvas.WorldUnloadResult;
import io.canvasmc.canvas.event.world.WorldUnloadAsyncEvent;
import io.canvasmc.canvas.threadedregions.ticket.SaveAllTicket;
import io.canvasmc.canvas.threadedregions.ticket.UnloadTicket;
import io.canvasmc.canvas.util.Util;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.bukkit.event.world.WorldUnloadEvent;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Unloads worlds without stalling any region.
 * <p>
 * The global tick only decides whether a world may be unloaded, and forgets about it in the end. Everything in between
 * happens on a {@link WorldShutdownThread}, of which only a few run at the same time. Every request is answered exactly
 * once, also when the server is stopped in the meantime.
 */
@NullMarked
public final class AsyncWorldUnloader {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final AsyncWorldUnloader INSTANCE = new AsyncWorldUnloader();

    private static final int MAX_CONCURRENT_UNLOADS = 4;
    // the chunk system and its I/O are given 60s each to halt
    private static final long SHUTDOWN_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(130L);

    // guards all fields below, nothing blocking and no foreign code is called while holding it
    private final Object lock = new Object();
    private final Set<Request> requested = new LinkedHashSet<>();
    private final Queue<WorldShutdownThread> waiting = new ArrayDeque<>();
    private final Set<WorldShutdownThread> running = new LinkedHashSet<>();
    private boolean closed;

    private AsyncWorldUnloader() {
    }

    public static AsyncWorldUnloader getInstance() {
        return INSTANCE;
    }

    static final class Request {
        final ServerLevel level;
        final boolean save;
        final Consumer<WorldUnloadResult> callback;

        Request(final ServerLevel level, final boolean save, final Consumer<WorldUnloadResult> callback) {
            this.level = level;
            this.save = save;
            this.callback = callback;
        }

        void answer(final WorldUnloadResult result) {
            try {
                this.callback.accept(result);
            } catch (final Throwable thrown) {
                LOGGER.error("Failed to pass on the result of unloading {}: {}", Util.getLevelName(this.level), result, thrown);
            }
        }
    }

    /**
     * @see org.bukkit.Server#unloadWorldAsync(org.bukkit.World, boolean, Consumer)
     */
    public void unload(final ServerLevel level, final boolean save, final Consumer<WorldUnloadResult> callback) {
        Preconditions.checkArgument(callback != null, "Callback cannot be null");
        final Request request = new Request(level, save, callback);
        if (RegionizedServer.isGlobalTickThread()) {
            this.begin(request, false);
            return;
        }

        synchronized (this.lock) {
            if (!this.closed) {
                this.requested.add(request);
                this.runOnGlobalTick(() -> {
                    synchronized (this.lock) {
                        if (!this.requested.remove(request)) {
                            return; // answered by shutdown
                        }
                    }
                    this.begin(request, false);
                });
                return;
            }
        }
        request.answer(WorldUnloadResult.FAIL_IS_SHUTDOWN);
    }

    /**
     * Unloads a world whose creation failed, without asking anyone or saving it. Only called on the global tick.
     */
    void unloadFailed(final ServerLevel level, final Consumer<WorldUnloadResult> callback) {
        this.begin(new Request(level, false, callback), true);
    }

    private void runOnGlobalTick(final Runnable run) {
        if (TickRegions.hasStarted()) {
            RegionizedServer.getInstance().addTask(run);
        } else {
            RegionizedServer.getInstance().addTaskWithoutNotify(run);
        }
    }

    // global tick
    private void begin(final Request request, final boolean force) {
        final ServerLevel level = request.level;
        @Nullable WorldUnloadResult failure;
        level.canvas$obtainWorldStageLock();
        try {
            failure = this.checkUnload(level, force);
            if (failure == null) {
                // regions stop ticking from here on, and nothing is let into the world anymore
                level.canvas$unloadTicket.propagate(new UnloadTicket(request.callback, request.save));
            }
        } catch (final Throwable thrown) {
            LOGGER.error("Failed to prepare unload for world {}", Util.getLevelName(level), thrown);
            failure = WorldUnloadResult.FAIL_UNKNOWN;
        } finally {
            level.canvas$releaseWorldStageLock();
        }

        if (failure != null) {
            request.answer(failure);
            return;
        }

        synchronized (this.lock) {
            this.waiting.add(new WorldShutdownThread(request));
        }
        this.startWaiting();
    }

    private @Nullable WorldUnloadResult checkUnload(final ServerLevel level, final boolean force) {
        if (level.canvas$unloadTicket.isPresent()) {
            return WorldUnloadResult.FAIL_ALREADY_UNLOADING;
        }
        if (MinecraftServer.getServer().hasStartedShutdownThread.get()) {
            return WorldUnloadResult.FAIL_IS_SHUTDOWN;
        }
        if (force) {
            return null;
        }
        if (level.dimension() == Level.OVERWORLD) {
            return WorldUnloadResult.FAIL_IS_OVERWORLD;
        }
        if (AsyncWorldCreator.getInstance().isCreating(level.getWorld().getName(), level.dimension())) {
            return WorldUnloadResult.FAIL_LOADING;
        }

        final WorldUnloadResult occupied = checkPlayers(level);
        if (occupied != null) {
            return occupied;
        }

        // plugins only know they have to let go of the world by the second event
        if (!new WorldUnloadAsyncEvent(level.getWorld()).callEvent() || !new WorldUnloadEvent(level.getWorld()).callEvent()) {
            return WorldUnloadResult.FAIL_UNLOAD_EVENT;
        }

        if (level.canvas$unloadTicket.isPresent()) {
            return WorldUnloadResult.FAIL_ALREADY_UNLOADING; // by a listener
        }
        // listeners took their time, and regions went on ticking
        return checkPlayers(level);
    }

    private static @Nullable WorldUnloadResult checkPlayers(final ServerLevel level) {
        // we have to ensure no players are actively joining into this world, since they
        // can be stuck in limbo on login if they are joining an unloading world

        if (!level.canvas$joiningPlayers.isEmpty()) {
            return WorldUnloadResult.FAIL_PLAYERS_JOINING;
        }

        // we check every single player here, since if a player is cross-region teleporting
        // but in the same world, they get removed from ServerLevel#players, but we don't
        // change the level in ServerPlayer, so ServerPlayer is a safe place to check this

        for (final ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            if (player.level() == level) {
                return WorldUnloadResult.FAIL_PLAYERS_PRESENT;
            }
        }
        return null;
    }

    private void startWaiting() {
        for (;;) {
            final WorldShutdownThread next;
            synchronized (this.lock) {
                if (this.closed || this.running.size() >= MAX_CONCURRENT_UNLOADS || (next = this.waiting.poll()) == null) {
                    return;
                }
                this.running.add(next);
            }
            next.start();
        }
    }

    /**
     * Called by the shutdown thread once it is done with its world.
     */
    void finished(final WorldShutdownThread thread) {
        // run on the global tick so parallel unloads can't race on the world list
        this.runOnGlobalTick(() -> this.complete(thread));
    }

    // global tick, or the server shutdown thread
    private void complete(final WorldShutdownThread thread) {
        synchronized (this.lock) {
            if (!this.running.remove(thread)) {
                return; // completed by shutdown
            }
        }

        final ServerLevel level = thread.request.level;
        RegionizedServer.getInstance().worlds.remove(level);
        MinecraftServer.getServer().removeLevel(level);
        MinecraftServer.getServer().server.worlds.remove(level.getWorld().getName().toLowerCase(Locale.ROOT), level.getWorld());

        completePendingSaves(level);
        this.startWaiting();

        final WorldUnloadResult result = thread.hasFailures() ? WorldUnloadResult.UNLOADED_WITH_ERRORS : WorldUnloadResult.SUCCESS;
        LOGGER.info("Completed {} unload{}", Util.getLevelName(level), result == WorldUnloadResult.SUCCESS ? "" : " with errors");
        thread.request.answer(result);
    }

    // the regions stopped ticking before they came to these, and the unload saved the chunks. the save-all command asks the worlds on
    // the global tick as well, so there are no new ones after the world was removed
    private static void completePendingSaves(final ServerLevel level) {
        final List<SaveAllTicket> tickets = new ArrayList<>();
        level.regioniser.computeForAllRegions(region -> region.getData().canvas$saveAllTicket.consumeIfPresent(tickets::add));
        for (final SaveAllTicket ticket : tickets) {
            try {
                ticket.callback().run();
            } catch (final Throwable thrown) {
                LOGGER.error("Failed to complete a save of {}", Util.getLevelName(level), thrown);
            }
        }
    }

    /**
     * Stops unloading worlds. Called once the regions stopped ticking, before the worlds are saved.
     * <p>
     * Worlds that did not stop ticking yet are left to the server shutdown, which saves them like any other world.
     */
    public void shutdown() {
        final List<Request> unanswered;
        final List<WorldShutdownThread> notStarted;
        final List<WorldShutdownThread> started;
        synchronized (this.lock) {
            this.closed = true;
            unanswered = List.copyOf(this.requested);
            this.requested.clear();
            notStarted = List.copyOf(this.waiting);
            this.waiting.clear();
            started = List.copyOf(this.running);
        }

        for (final Request request : unanswered) {
            request.answer(WorldUnloadResult.FAIL_IS_SHUTDOWN);
        }
        for (final WorldShutdownThread thread : notStarted) {
            thread.request.answer(WorldUnloadResult.FAIL_IS_SHUTDOWN);
        }
        for (final WorldShutdownThread thread : started) {
            if (thread.abort()) {
                thread.request.answer(WorldUnloadResult.FAIL_IS_SHUTDOWN);
                continue;
            }

            try {
                thread.join(SHUTDOWN_WAIT_MILLIS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                LOGGER.warn("Unload of {} did not finish in time, proceeding with shutdown anyways", Util.getLevelName(thread.request.level));
                thread.addFailure();
            }
            // the world is closed already, the shutdown must not do it again
            this.complete(thread);
        }
    }
}

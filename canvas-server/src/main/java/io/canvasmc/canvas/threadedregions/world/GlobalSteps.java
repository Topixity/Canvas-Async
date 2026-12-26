package io.canvasmc.canvas.threadedregions.world;

import ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue;
import com.mojang.logging.LogUtils;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The steps of world creations and unloads that have to run on the global tick.
 * <p>
 * Each of them is short, but listeners of the world events are called in there and a lot of worlds can be asked for at
 * once. They are spread over multiple ticks once a tick used up its budget. Removing an unloaded world goes first: it
 * calls no listeners, and frees the name and the memory of the world.
 */
@NullMarked
final class GlobalSteps {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    static final GlobalSteps INSTANCE = new GlobalSteps();

    private static final long TICK_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);

    private final MultiThreadedQueue<Runnable> removals = new MultiThreadedQueue<>();
    private final MultiThreadedQueue<Runnable> steps = new MultiThreadedQueue<>();

    private GlobalSteps() {
    }

    void add(final Runnable step) {
        this.steps.add(step);
    }

    void addRemoval(final Runnable step) {
        this.removals.add(step);
    }

    private @Nullable Runnable next() {
        final Runnable removal = this.removals.poll();
        return removal != null ? removal : this.steps.poll();
    }

    /**
     * Runs the queued steps, called once per global tick. At least one step is run each time.
     */
    void tick() {
        Runnable step = this.next();
        if (step == null) {
            return;
        }
        final long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
        do {
            try {
                step.run();
            } catch (final Throwable thrown) {
                // every step handles its own failures, this must never reach the scheduler as it would halt the server
                LOGGER.error("Failed to run a world step", thrown);
            }
        } while (System.nanoTime() - deadline < 0L && (step = this.next()) != null);
    }
}

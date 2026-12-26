package io.canvasmc.canvas.util;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts every (re)binding of registry tags. Caches that are derived from tag contents read the counter before they are
 * computed and are discarded as soon as it moved on.
 */
public final class TagBindings {
    private static final AtomicInteger GENERATION = new AtomicInteger();

    private TagBindings() {
    }

    /**
     * Must be called after the new contents were published.
     */
    public static void changed() {
        GENERATION.getAndIncrement();
    }

    public static int generation() {
        return GENERATION.get();
    }
}

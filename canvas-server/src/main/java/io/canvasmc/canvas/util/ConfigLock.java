package io.canvasmc.canvas.util;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Guards the Spigot, Paper and Canvas configuration files and the parsers they share.
 * <p>
 * Every world reads all three of them, and worlds are created on another thread than the one reloads run on.
 */
public final class ConfigLock {

    private static final ReentrantLock LOCK = new ReentrantLock();
    private static final AtomicLong EPOCH = new AtomicLong();

    private ConfigLock() {
    }

    public static Held acquire() {
        LOCK.lock();
        return Held.INSTANCE;
    }

    /**
     * Changes with every reload: a world constructed under another epoch may have outdated settings.
     */
    public static long epoch() {
        return EPOCH.get();
    }

    public static void configurationReloaded() {
        EPOCH.incrementAndGet();
    }

    public static final class Held implements AutoCloseable {
        private static final Held INSTANCE = new Held();

        private Held() {
        }

        @Override
        public void close() {
            LOCK.unlock();
        }
    }
}

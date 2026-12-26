package io.canvasmc.canvas.util;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import javax.management.ObjectName;

/**
 * Hands native memory that the startup left behind back to the operating system.
 * <p>
 * The compiler threads, class loading and decompression allocate and free a lot of native memory while the server starts and warms up.
 * glibc keeps what was freed for later allocations, so about 200 MB stay part of the resident memory of the process although the server
 * hardly uses the allocator of the C library afterwards. The JVM has a command for this, the same one as
 * {@code jcmd <pid> System.trim_native_heap}. Nothing happens where it does not exist. {@code -Dcanvas.trimNativeHeap=false} turns this off.
 */
public final class NativeMemoryTrimmer {
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("canvas.trimNativeHeap"));
    /** Waiting times between the runs: most of the code is compiled in the first minutes. */
    private static final Duration[] DELAYS = {Duration.ofMinutes(1), Duration.ofMinutes(4), Duration.ofMinutes(10)};

    private NativeMemoryTrimmer() {
    }

    /** To be called once, when the server is started. */
    public static void schedule() {
        if (!ENABLED) {
            return;
        }

        Thread.ofVirtual().name("Native memory trimmer").start(() -> {
            try {
                for (final Duration delay : DELAYS) {
                    Thread.sleep(delay);
                    ManagementFactory.getPlatformMBeanServer()
                        .invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "systemTrimNativeHeap", null, null);
                }
            } catch (final Exception | LinkageError ignored) {
                // not available on this platform
            }
        });
    }
}

package io.canvasmc.canvas.util;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import javax.management.ObjectName;

/**
 * Hands native memory that is not used any more back to the operating system.
 * <p>
 * The compiler threads, class loading and decompression allocate and free a lot of native memory while the server starts and warms up.
 * glibc keeps what was freed for later allocations, so about 200 MB stay part of the resident memory of the process although the server
 * hardly uses the allocator of the C library afterwards. The compiler goes on for hours, so this is repeated. On a thread of its own it takes
 * a few milliseconds, and about one more for each megabyte that is given back. The JVM has a command for this, the same one as
 * {@code jcmd <pid> System.trim_native_heap}. Nothing happens where it does not exist. {@code -Dcanvas.trimNativeHeap=false} turns this off.
 */
public final class NativeMemoryTrimmer {
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("canvas.trimNativeHeap"));
    /** Waiting times between the runs: most of the code is compiled in the first minutes. The last one repeats. */
    private static final Duration[] DELAYS = {Duration.ofMinutes(1), Duration.ofMinutes(4), Duration.ofMinutes(10), Duration.ofMinutes(15)};

    private NativeMemoryTrimmer() {
    }

    /** To be called once, when the server is started. */
    public static void schedule() {
        if (!ENABLED) {
            return;
        }

        Thread.ofVirtual().name("Native memory trimmer").start(() -> {
            try {
                for (int i = 0; ; ++i) {
                    Thread.sleep(DELAYS[Math.min(i, DELAYS.length - 1)]);
                    ManagementFactory.getPlatformMBeanServer()
                        .invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "systemTrimNativeHeap", null, null);
                }
            } catch (final Exception | LinkageError ignored) {
                // not available on this platform
            }
        });
    }
}

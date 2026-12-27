package io.canvasmc.canvas.threadedregions;

import ca.spottedleaf.common.time.TickData;
import ca.spottedleaf.common.time.TickTime;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Compact replacement for the long {@link TickData} windows of a region. {@link TickData} retains one {@link TickTime}
 * object per tick, which is about 1.5MB per region after 15 minutes. This class stores the values that reports are
 * calculated from in 20 bytes per tick, and keeps running sums so that averages do not need to visit the data.
 * <p>
 * Two windows are kept over the same data. This class is not thread safe.
 * </p>
 */
@NullMarked
public final class TickHistory {

    private static final int CHUNK_SHIFT = 8;
    private static final int CHUNK_SIZE = 1 << CHUNK_SHIFT;
    private static final int CHUNK_MASK = CHUNK_SIZE - 1;

    // values per tick, durations are floats in nanoseconds (relative error below 1e-7)
    private static final int START = 0; // tick start in units of 2^START_SHIFT nanoseconds, wraps around
    private static final int DIFFERENCE = 1; // time since the start of the previous tick
    private static final int LENGTH = 2; // length of the tick itself
    private static final int TASKS = 3; // intermediate task execution time before the tick
    private static final int MISSING_CPU = 4; // wall time of tick and tasks which was not spent on the CPU
    private static final int VALUES = 5;

    private static final int START_SHIFT = 14; // ~16us, good for +-9 hours

    public final class Window {

        private final long interval;
        private long first; // index of the first tick in this window
        private long differenceSum;
        private long tickingSum;

        private Window(final long interval) {
            this.interval = interval;
        }

        private void add(final long difference, final long ticking) {
            this.differenceSum += difference;
            this.tickingSum += ticking;
        }

        // same condition as TickData#addDataFrom
        private void expire(final long newestStart) {
            while (this.first != TickHistory.this.next) {
                final int[] chunk = TickHistory.this.chunkFor(this.first);
                final int offset = offsetFor(this.first);
                final long length = duration(chunk, offset + LENGTH);
                final long end = startTime(chunk, offset, newestStart) + length;
                if (newestStart - end <= this.interval) {
                    return;
                }

                this.differenceSum -= duration(chunk, offset + DIFFERENCE);
                this.tickingSum -= length + duration(chunk, offset + TASKS);
                ++this.first;
            }
        }

        /**
         * Returns the average TPS, or {@code null} if there is no data
         */
        public @Nullable Double getTPSAverage(final @Nullable TickTime inProgress, final long tickInterval) {
            long ticks = TickHistory.this.next - this.first;
            long total = this.differenceSum;
            if (inProgress != null) {
                ++ticks;
                total += inProgress.differenceFromLastTick(tickInterval);
            }
            return ticks == 0L ? null : (double) ticks / ((double) total / 1.0E9);
        }

        /**
         * Returns the average time spent per tick in nanoseconds, or {@code null} if there is no data
         */
        public @Nullable Double getTickTimeAverage(final @Nullable TickTime inProgress) {
            long ticks = TickHistory.this.next - this.first;
            long total = this.tickingSum;
            if (inProgress != null) {
                ++ticks;
                total += inProgress.tickLength() + inProgress.intermediateTaskExecutionTime();
            }
            return ticks == 0L ? null : (double) total / (double) ticks;
        }

        /**
         * Creates the same report as {@link TickData#generateTickReport(TickTime, long, long)} for this window. This
         * visits and sorts all ticks, prefer the averages if possible.
         */
        public TickData.@Nullable TickReportData generateTickReport(
            final @Nullable TickTime inProgress, final long endTime, final long tickInterval
        ) {
            final TickData data = new TickData(this.interval);
            for (long index = this.first; index != TickHistory.this.next; ++index) {
                final int[] chunk = TickHistory.this.chunkFor(index);
                final int offset = offsetFor(index);

                final long start = startTime(chunk, offset, endTime);
                final long length = duration(chunk, offset + LENGTH);
                final long tasks = duration(chunk, offset + TASKS);
                data.addDataFrom(new TickTime(
                    start - duration(chunk, offset + DIFFERENCE), start, start, 0L,
                    start + length, length + tasks - duration(chunk, offset + MISSING_CPU),
                    tasks, 0L,
                    true
                ));
            }
            return data.generateTickReport(inProgress, endTime, tickInterval);
        }
    }

    public final Window shortWindow;
    public final Window longWindow;

    // circular, addressed by (index >>> CHUNK_SHIFT). the length is a power of two
    private int[]@Nullable [] chunks = new int[2][];
    private int @Nullable [] spareChunk;
    private long next;

    public TickHistory(final long shortInterval, final long longInterval) {
        if (shortInterval > longInterval) {
            throw new IllegalArgumentException("Short interval must not be greater than the long interval");
        }
        this.shortWindow = new Window(shortInterval);
        this.longWindow = new Window(longInterval);
    }

    private static int offsetFor(final long index) {
        return ((int) index & CHUNK_MASK) * VALUES;
    }

    private int[] chunkFor(final long index) {
        //noinspection DataFlowIssue - never null between the first and the next index
        return this.chunks[(int) (index >>> CHUNK_SHIFT) & (this.chunks.length - 1)];
    }

    private static long duration(final int[] chunk, final int offset) {
        return (long) Float.intBitsToFloat(chunk[offset]);
    }

    // the start of the tick, given any time within 9 hours of it
    private static long startTime(final int[] chunk, final int offset, final long reference) {
        final int units = (int) (reference >> START_SHIFT) - chunk[offset + START];
        return ((reference >> START_SHIFT) - (long) units) << START_SHIFT;
    }

    private static int pack(final long duration) {
        return Float.floatToRawIntBits((float) Math.max(0L, duration));
    }

    public void addDataFrom(final TickTime time, final long tickInterval) {
        final long start = time.tickStart();
        this.shortWindow.expire(start);
        this.longWindow.expire(start);

        final long index = this.next;
        if (offsetFor(index) == 0) {
            this.addChunk(index >>> CHUNK_SHIFT);
        }

        final long ticking = time.tickLength() + time.intermediateTaskExecutionTime();
        final int[] chunk = this.chunkFor(index);
        final int offset = offsetFor(index);

        chunk[offset + START] = (int) (start >> START_SHIFT);
        chunk[offset + DIFFERENCE] = pack(time.differenceFromLastTick(tickInterval));
        chunk[offset + LENGTH] = pack(time.tickLength());
        chunk[offset + TASKS] = pack(time.intermediateTaskExecutionTime());
        chunk[offset + MISSING_CPU] = pack(
            time.supportCPUTime() ? ticking - (time.tickCpuTime() + time.intermediateTaskExecutionTimeCPU()) : 0L
        );

        // sum what we stored and not what we got, so that the sums stay exact when the tick expires
        final long difference = duration(chunk, offset + DIFFERENCE);
        final long storedTicking = duration(chunk, offset + LENGTH) + duration(chunk, offset + TASKS);
        this.shortWindow.add(difference, storedTicking);
        this.longWindow.add(difference, storedTicking);
        this.next = index + 1L;
    }

    private void addChunk(final long chunkIndex) {
        final long firstChunk = this.longWindow.first >>> CHUNK_SHIFT;

        // release the chunks before the first tick
        int[]@Nullable [] chunks = this.chunks;
        for (long old = Math.max(0L, chunkIndex - chunks.length); old < firstChunk; ++old) {
            final int slot = (int) old & (chunks.length - 1);
            if (chunks[slot] != null) {
                this.spareChunk = chunks[slot];
                chunks[slot] = null;
            }
        }

        if (chunkIndex - firstChunk >= chunks.length) {
            final int[]@Nullable [] resized = new int[chunks.length * 2][];
            for (long curr = firstChunk; curr < chunkIndex; ++curr) {
                resized[(int) curr & (resized.length - 1)] = chunks[(int) curr & (chunks.length - 1)];
            }
            this.chunks = chunks = resized;
        }

        final int[] spare = this.spareChunk;
        this.spareChunk = null;
        chunks[(int) chunkIndex & (chunks.length - 1)] = spare != null ? spare : new int[CHUNK_SIZE * VALUES];
    }
}

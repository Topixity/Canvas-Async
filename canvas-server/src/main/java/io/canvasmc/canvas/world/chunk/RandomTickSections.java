package io.canvasmc.canvas.world.chunk;

import com.mojang.logging.LogUtils;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;

/**
 * Remembers how many randomly ticking blocks each section of a chunk has, so that a section is only touched when one of
 * its blocks was selected.
 * <p>
 * A section reports every change of its list of ticking blocks, and sections that were replaced (the array is public) are
 * found by comparing the references.
 */
public final class RandomTickSections {

    public static final int MAX_SECTIONS = Long.SIZE;

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final boolean VERIFY = Boolean.getBoolean("canvas.verify.randomtick");

    private final LevelChunkSection[] known;
    private final short[] counts;
    private long ticking;
    // volatile: the section might be changed by another thread while this is updated
    private volatile boolean valid;

    public RandomTickSections(final int sections) {
        this.known = new LevelChunkSection[sections];
        this.counts = new short[sections];
    }

    /**
     * Called by the sections
     */
    public void invalidate() {
        if (this.valid) {
            this.valid = false;
        }
    }

    /**
     * @return number of ticking blocks in a section as of the last call of {@link #get}
     */
    public int getCount(final int section) {
        return this.counts[section];
    }

    /**
     * @return bit set of the indices of the sections with ticking blocks
     */
    public long get(final LevelChunkSection[] sections) {
        if (!this.isUpToDate(sections)) {
            this.update(sections);
        }
        if (VERIFY) {
            this.verify(sections);
        }
        return this.ticking;
    }

    private boolean isUpToDate(final LevelChunkSection[] sections) {
        if (!this.valid) {
            return false;
        }
        final LevelChunkSection[] known = this.known;
        for (int i = 0; i < known.length; ++i) {
            if (known[i] != sections[i]) {
                return false;
            }
        }
        return true;
    }

    private void update(final LevelChunkSection[] sections) {
        this.valid = true; // before looking at the sections, so that a concurrent change is not lost
        boolean observed = true;
        long ticking = 0L;
        for (int i = 0; i < this.known.length; ++i) {
            final LevelChunkSection section = sections[i];
            this.known[i] = section;
            observed &= section.canvas$setRandomTickSections(this);
            final int count = section.isRandomlyTickingBlocks() ? section.canvas$getTickingBlocks().size() : 0;
            this.counts[i] = (short)count;
            if (count != 0) {
                ticking |= 1L << i;
            }
        }
        this.ticking = ticking;
        if (!observed) {
            this.valid = false;
        }
    }

    private void verify(final LevelChunkSection[] sections) {
        for (int i = 0; i < sections.length; ++i) {
            final int count = sections[i].isRandomlyTickingBlocks() ? sections[i].canvas$getTickingBlocks().size() : 0;
            if (count != this.counts[i] || (count != 0) != ((this.ticking & (1L << i)) != 0L)) {
                LOGGER.error("VERIFY randomtick: section {} has {} ticking blocks, expected {}", i, this.counts[i], count);
            }
        }
    }
}

package io.canvasmc.canvas.util;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import io.canvasmc.canvas.network.ConnectionSlots;
import it.unimi.dsi.fastutil.objects.AbstractReferenceSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.network.ServerPlayerConnection;

/**
 * The set of connections tracking an entity.
 * <p>
 * Every packet an entity broadcasts walks this set, so the elements are kept in a dense array instead of a hash table. A set that
 * was never used, which is the case for most entities, does not allocate any table at all.
 * <p>
 * Like the hash set it replaces, this is not thread safe and iteration does not detect concurrent modification. Iteration runs
 * from the last to the first element, so that removing the element being visited never skips another one.
 */
public final class TrackingPlayerSet extends AbstractReferenceSet<ServerPlayerConnection> {

    private static final ServerPlayerConnection[] EMPTY = new ServerPlayerConnection[0];

    private static final long[] NO_SLOTS = new long[0];
    private static final AtomicLong NEXT_VERSION = new AtomicLong(1L);

    private final ReferenceList<ServerPlayerConnection> list = new ReferenceList<>(EMPTY);
    private long version = NEXT_VERSION.getAndIncrement() << 32;
    // the same connections as a bit set, see ConnectionSlots
    private long[] slots = NO_SLOTS;
    private int membersWithoutSlot;

    /**
     * Changes with every modification. No two sets have the same value, and it is never zero or negative.
     */
    public long version() {
        return this.version;
    }

    /**
     * Returns the connections as a bit set of their slots. Must not be modified or retained.
     */
    public long[] slots() {
        return this.slots;
    }

    /**
     * Whether {@link #slots()} is incomplete.
     */
    public boolean hasMembersWithoutSlot() {
        return this.membersWithoutSlot != 0;
    }

    /**
     * Returns the backing array, only the first {@link #size()} elements are valid. Must not be modified or retained.
     */
    public ServerPlayerConnection[] raw() {
        return this.list.getRawDataUnchecked();
    }

    /**
     * Like {@link #contains(Object)}, but tries the expected index first.
     *
     * @return the index of the connection, or a negative value
     */
    public int indexOf(final ServerPlayerConnection connection, final int expected) {
        if (expected < this.list.size() && this.list.getUnchecked(expected) == connection) {
            return expected;
        }
        return this.list.canvas$indexOf(connection);
    }

    @Override
    public int size() {
        return this.list.size();
    }

    @Override
    public boolean isEmpty() {
        return this.list.size() == 0;
    }

    @Override
    public boolean contains(final Object obj) {
        return obj instanceof ServerPlayerConnection connection && this.list.contains(connection);
    }

    @Override
    public boolean add(final ServerPlayerConnection connection) {
        if (!this.list.add(connection)) {
            return false;
        }
        ++this.version;
        final int slot = ConnectionSlots.of(connection);
        if (slot == ConnectionSlots.NONE) {
            ++this.membersWithoutSlot;
            return true;
        }
        final int word = slot >> 6;
        if (word >= this.slots.length) {
            this.slots = Arrays.copyOf(this.slots, word + 1);
        }
        this.slots[word] |= 1L << slot;
        return true;
    }

    @Override
    public boolean remove(final Object obj) {
        if (!(obj instanceof final ServerPlayerConnection connection) || !this.list.remove(connection)) {
            return false;
        }
        ++this.version;
        final int slot = ConnectionSlots.of(connection);
        if (slot == ConnectionSlots.NONE) {
            --this.membersWithoutSlot;
        } else {
            this.slots[slot >> 6] &= ~(1L << slot);
        }
        return true;
    }

    @Override
    public void clear() {
        this.list.clear();
        ++this.version;
        this.slots = NO_SLOTS;
        this.membersWithoutSlot = 0;
    }

    @Override
    public ObjectIterator<ServerPlayerConnection> iterator() {
        return new ObjectIterator<>() {
            private int index = TrackingPlayerSet.this.list.size();
            private ServerPlayerConnection next;
            private ServerPlayerConnection last;

            @Override
            public boolean hasNext() {
                while (this.next == null) {
                    // the set may have shrunk since the last call, and async readers may see a slot that was just cleared
                    final int index = Math.min(this.index, TrackingPlayerSet.this.list.size()) - 1;
                    if (index < 0) {
                        return false;
                    }
                    this.index = index;
                    this.next = TrackingPlayerSet.this.list.getUnchecked(index);
                }
                return true;
            }

            @Override
            public ServerPlayerConnection next() {
                if (!this.hasNext()) {
                    throw new NoSuchElementException();
                }
                this.last = this.next;
                this.next = null;
                return this.last;
            }

            @Override
            public void remove() {
                if (this.last == null) {
                    throw new IllegalStateException();
                }
                TrackingPlayerSet.this.remove(this.last);
                this.last = null;
            }
        };
    }
}

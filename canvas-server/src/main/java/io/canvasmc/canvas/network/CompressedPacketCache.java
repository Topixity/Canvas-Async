package io.canvasmc.canvas.network;

import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.jspecify.annotations.Nullable;

/**
 * Remembers the compressed form of recently sent packet bodies, shared by all connections.
 * <p>
 * The same bytes are regularly compressed once for each receiver: chunks around a spawn, tags, registries and
 * recipes on join, and any packet over the compression threshold which is broadcast. Entries are found by the
 * <i>content</i> of the uncompressed body, so there is nothing to invalidate: a chunk that changed, or a packet
 * that was modified by a plugin for one receiver, simply is a different body. The content is identified by its
 * length and a 128-bit hash keyed with random per-process secrets.
 * <p>
 * All methods are thread safe and lock free. Bookkeeping such as {@link Entry#uses} is racy on purpose, it only
 * affects which entry is evicted first.
 */
public final class CompressedPacketCache {

    private static final int WAYS = 4;
    private static final int SLOTS = 1 << 13;
    private static final int MAX_USES = 3;
    private static final int ENTRY_OVERHEAD = 96;

    /**
     * The shared cache, {@code null} if disabled with {@code -Dcanvas.packetCompressionCacheMb=0}
     */
    public static final @Nullable CompressedPacketCache INSTANCE = create();

    private static final long SECRET_0;
    private static final long SECRET_1;
    private static final long SECRET_2;
    private static final long SECRET_3;

    static {
        final SecureRandom random = new SecureRandom();
        SECRET_0 = random.nextLong();
        SECRET_1 = random.nextLong();
        SECRET_2 = random.nextLong();
        SECRET_3 = random.nextLong();
    }

    private final AtomicReferenceArray<@Nullable Entry> entries = new AtomicReferenceArray<>(SLOTS);
    private final AtomicLong usedBytes = new AtomicLong();
    private final AtomicInteger evictionHand = new AtomicInteger();
    private final long maxBytes;

    CompressedPacketCache(final long maxBytes) {
        this.maxBytes = maxBytes;
    }

    private static @Nullable CompressedPacketCache create() {
        final long heapMb = Runtime.getRuntime().maxMemory() >> 20;
        final int sizeMb = Integer.getInteger("canvas.packetCompressionCacheMb", (int) Math.clamp(heapMb / 256L, 8L, 32L));
        return sizeMb <= 0 ? null : new CompressedPacketCache((long) sizeMb << 20);
    }

    /**
     * Creates the key for the readable bytes of the buffer
     *
     * @return the key, or {@code null} if the content is not suited for caching
     */
    public static @Nullable Key key(final ByteBuf body) {
        final int length = body.readableBytes();
        if (length < Long.BYTES * 2 || body.nioBufferCount() != 1) {
            return null;
        }

        final ByteBuffer data = body.nioBuffer().order(ByteOrder.LITTLE_ENDIAN);
        long hash0 = SECRET_2;
        long hash1 = SECRET_3;
        final int last = length - Long.BYTES * 2;
        for (int i = 0; i < last; i += Long.BYTES * 2) {
            final long a = data.getLong(i);
            final long b = data.getLong(i + Long.BYTES);
            hash0 = mix(a ^ SECRET_0, b ^ hash0);
            hash1 = mix(b ^ SECRET_1, a ^ hash1);
        }

        // may overlap with the previous block, the length is a part of the key
        final long a = data.getLong(last);
        final long b = data.getLong(last + Long.BYTES);
        hash0 = mix(a ^ SECRET_0, b ^ hash0);
        hash1 = mix(b ^ SECRET_1, a ^ hash1);
        return new Key(mix(hash0 ^ SECRET_1, length ^ SECRET_2), mix(hash1 ^ SECRET_0, length ^ SECRET_3), length);
    }

    private static long mix(final long a, final long b) {
        return (a * b) ^ Math.unsignedMultiplyHigh(a, b);
    }

    /**
     * Gets the compressed form of the body, which must not be modified
     */
    public byte @Nullable [] get(final Key key) {
        final int set = set(key);
        for (int i = 0; i < WAYS; i++) {
            final Entry entry = this.entries.getAcquire(set + i);
            if (entry != null && entry.key.equals(key)) {
                if (entry.uses < MAX_USES) {
                    entry.uses++;
                }
                return entry.compressed;
            }
        }

        return null;
    }

    /**
     * Stores the compressed form of the body
     *
     * @param compressed the compressed form, must not be modified after this call
     */
    public void put(final Key key, final byte[] compressed) {
        final Entry added = new Entry(key, compressed);
        if (added.size() > this.maxBytes / 16) {
            return;
        }

        final int set = set(key);
        int slot = -1;
        int leastUses = Integer.MAX_VALUE;
        for (int i = 0; i < WAYS; i++) {
            final Entry entry = this.entries.getAcquire(set + i);
            final int uses = entry == null ? -1 : entry.uses;
            if (entry != null && entry.key.equals(key)) {
                return; // another thread was faster
            }
            if (uses < leastUses) {
                leastUses = uses;
                slot = set + i;
            }
        }
        if (leastUses > 0) {
            // every entry of the set was used again, age them so that the ones no longer needed get replaced at some point
            for (int i = 0; i < WAYS; i++) {
                final Entry entry = this.entries.getAcquire(set + i);
                if (entry != null && entry.uses > 0) {
                    entry.uses--;
                }
            }
        }

        final Entry replaced = this.entries.getAndSet(slot, added);
        long used = this.usedBytes.addAndGet(added.size() - (replaced == null ? 0 : replaced.size()));

        // second chance eviction: each use of an entry lets it survive one more round
        for (int i = 0; used > this.maxBytes && i < SLOTS * (MAX_USES + 1); i++) {
            final int index = this.evictionHand.getAndIncrement() & (SLOTS - 1);
            final Entry entry = this.entries.getAcquire(index);
            if (entry == null || entry == added) {
                continue;
            }
            if (entry.uses > 0) {
                entry.uses--;
                continue;
            }
            if (this.entries.compareAndSet(index, entry, null)) {
                used = this.usedBytes.addAndGet(-entry.size());
            }
        }
    }

    private static int set(final Key key) {
        return (int) key.hash0 & (SLOTS - WAYS);
    }

    public record Key(long hash0, long hash1, int length) {
    }

    private static final class Entry {

        private final Key key;
        private final byte[] compressed;
        private int uses;

        private Entry(final Key key, final byte[] compressed) {
            this.key = key;
            this.compressed = compressed;
        }

        private long size() {
            return this.compressed.length + ENTRY_OVERHEAD;
        }
    }
}

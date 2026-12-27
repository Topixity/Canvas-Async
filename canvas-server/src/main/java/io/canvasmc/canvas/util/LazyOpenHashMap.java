package io.canvasmc.canvas.util;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;

/**
 * Hash map which only holds its table while it has entries. Intended for maps which exist once per chunk, but are empty for
 * nearly all of them: an empty {@link Object2ObjectOpenHashMap} takes about 360 bytes, an empty instance of this 24 bytes.
 * <br></br>
 * The iteration order is the one of a {@link Object2ObjectOpenHashMap} with the default initial capacity. Just as with
 * {@link Object2ObjectOpenHashMap}, this is not thread-safe.
 */
public final class LazyOpenHashMap<K, V> extends AbstractMap<K, V> {

    private @Nullable Object2ObjectOpenHashMap<K, V> delegate;

    private Object2ObjectOpenHashMap<K, V> getOrCreate() {
        Object2ObjectOpenHashMap<K, V> ret = this.delegate;
        if (ret == null) {
            this.delegate = ret = new Object2ObjectOpenHashMap<>();
        }
        return ret;
    }

    @Override
    public int size() {
        final Object2ObjectOpenHashMap<K, V> delegate = this.delegate;
        return delegate == null ? 0 : delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return this.size() == 0;
    }

    @Override
    public boolean containsKey(final Object key) {
        final Object2ObjectOpenHashMap<K, V> delegate = this.delegate;
        return delegate != null && delegate.containsKey(key);
    }

    @Override
    public @Nullable V get(final Object key) {
        final Object2ObjectOpenHashMap<K, V> delegate = this.delegate;
        return delegate == null ? null : delegate.get(key);
    }

    @Override
    public @Nullable V put(final K key, final V value) {
        return this.getOrCreate().put(key, value);
    }

    @Override
    public void putAll(final Map<? extends K, ? extends V> map) {
        if (!map.isEmpty()) {
            this.getOrCreate().putAll(map);
        }
    }

    @Override
    public @Nullable V remove(final Object key) {
        final Object2ObjectOpenHashMap<K, V> delegate = this.delegate;
        if (delegate == null) {
            return null;
        }
        final V ret = delegate.remove(key);
        if (delegate.isEmpty()) {
            this.delegate = null;
        }
        return ret;
    }

    @Override
    public void clear() {
        this.delegate = null;
    }

    @Override
    public void forEach(final BiConsumer<? super K, ? super V> action) {
        final Object2ObjectOpenHashMap<K, V> delegate = this.delegate;
        if (delegate != null) {
            delegate.forEach(action);
        }
    }

    // keySet() and values() of AbstractMap are backed by this
    @Override
    public Set<Entry<K, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<K, V>> iterator() {
                final Object2ObjectOpenHashMap<K, V> delegate = LazyOpenHashMap.this.delegate;
                return delegate == null ? Collections.emptyIterator() : delegate.entrySet().iterator();
            }

            @Override
            public int size() {
                return LazyOpenHashMap.this.size();
            }

            @Override
            public void clear() {
                LazyOpenHashMap.this.clear();
            }
        };
    }
}

package io.canvasmc.canvas.util;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Map with a stable iteration order that can be read from any thread while it is modified. Views are snapshots, and
 * every modification copies the map: meant for small maps that rarely change.
 */
public final class CopyOnWriteLinkedMap<K, V> extends AbstractMap<K, V> {

    private volatile Map<K, V> map = Collections.emptyMap();

    @Override
    public V get(final Object key) {
        return this.map.get(key);
    }

    @Override
    public boolean containsKey(final Object key) {
        return this.map.containsKey(key);
    }

    @Override
    public int size() {
        return this.map.size();
    }

    @Override
    public boolean isEmpty() {
        return this.map.isEmpty();
    }

    @Override
    public Set<K> keySet() {
        return this.map.keySet();
    }

    @Override
    public Collection<V> values() {
        return this.map.values();
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
        return this.map.entrySet();
    }

    @Override
    public synchronized V put(final K key, final V value) {
        final Map<K, V> copy = new LinkedHashMap<>(this.map);
        final V ret = copy.put(key, value);
        this.map = Collections.unmodifiableMap(copy);
        return ret;
    }

    @Override
    public synchronized V remove(final Object key) {
        if (!this.map.containsKey(key)) {
            return null;
        }
        final Map<K, V> copy = new LinkedHashMap<>(this.map);
        final V ret = copy.remove(key);
        this.map = Collections.unmodifiableMap(copy);
        return ret;
    }

    @Override
    public synchronized boolean remove(final Object key, final Object value) {
        final V current = this.map.get(key);
        if (current == null || !current.equals(value)) {
            return false;
        }
        this.remove(key);
        return true;
    }

    @Override
    public synchronized void clear() {
        this.map = Collections.emptyMap();
    }
}

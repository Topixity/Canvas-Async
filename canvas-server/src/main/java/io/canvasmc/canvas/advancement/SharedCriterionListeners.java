package io.canvasmc.canvas.advancement;

import io.canvasmc.canvas.util.TagBindings;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.CriterionTriggerInstance;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.server.PlayerAdvancements.TriggerInstanceKey;
import org.jspecify.annotations.Nullable;

/**
 * The criterion listeners of a player that did not make any progress yet. They only depend on the loaded advancements, so
 * they are built once per advancement set and shared by all players; a player only stores what differs, see {@link View}.
 * Immutable after construction, except for the thread safe candidate caches.
 */
public final class SharedCriterionListeners {
    private final AdvancementHolder[] source;
    private final List<AdvancementHolder> withoutCriteria;
    private final Map<CriterionTrigger<?>, Listeners<?>> byTrigger;

    public SharedCriterionListeners(final Collection<AdvancementHolder> advancements) {
        this.source = advancements.toArray(new AdvancementHolder[0]);
        final List<AdvancementHolder> withoutCriteria = new ArrayList<>();
        final Map<CriterionTrigger<?>, Map<TriggerInstanceKey, CriterionTriggerInstance>> collected = new IdentityHashMap<>();
        for (final AdvancementHolder holder : this.source) {
            final Map<String, Criterion<?>> criteria = holder.value().criteria();
            if (criteria.isEmpty()) {
                withoutCriteria.add(holder);
                continue;
            }
            // only criteria that are part of the requirements are tracked by AdvancementProgress
            final Set<String> tracked = holder.value().requirements().names();
            for (final Map.Entry<String, Criterion<?>> entry : criteria.entrySet()) {
                if (tracked.contains(entry.getKey())) {
                    // HashMap: keeps the iteration order the per player maps had
                    collected.computeIfAbsent(entry.getValue().trigger(), key -> new HashMap<>())
                        .put(new TriggerInstanceKey(holder, entry.getKey()), entry.getValue().triggerInstance());
                }
            }
        }
        this.withoutCriteria = List.copyOf(withoutCriteria);
        final Map<CriterionTrigger<?>, Listeners<?>> byTrigger = new IdentityHashMap<>(collected.size());
        collected.forEach((trigger, listeners) -> byTrigger.put(trigger, new Listeners<>(listeners)));
        this.byTrigger = byTrigger;
    }

    /**
     * The set of advancements can be replaced or modified by plugins at any time.
     */
    public boolean isFor(final Collection<AdvancementHolder> advancements) {
        if (advancements.size() != this.source.length) {
            return false;
        }
        int i = 0;
        for (final AdvancementHolder holder : advancements) {
            if (i == this.source.length || this.source[i++] != holder) {
                return false;
            }
        }
        return i == this.source.length;
    }

    public List<AdvancementHolder> withoutCriteria() {
        return this.withoutCriteria;
    }

    public void registerAll(final Map<CriterionTrigger<?>, Map<TriggerInstanceKey, ? extends CriterionTriggerInstance>> target) {
        this.byTrigger.forEach((trigger, listeners) -> target.put(trigger, new View<>(listeners)));
    }

    private static final class Listeners<T extends CriterionTriggerInstance> {
        private static final int MAX_CACHED_KEYS = 8192;

        private final Map.Entry<TriggerInstanceKey, T>[] entries;
        private final Object2IntOpenHashMap<TriggerInstanceKey> indices;
        private volatile Candidates candidates = new Candidates(TagBindings.generation());

        private record Candidates(int tagGeneration, ConcurrentHashMap<Object, int[]> byKey) {
            private Candidates(final int tagGeneration) {
                this(tagGeneration, new ConcurrentHashMap<>());
            }
        }

        @SuppressWarnings("unchecked")
        private Listeners(final Map<TriggerInstanceKey, T> listeners) {
            this.entries = new Map.Entry[listeners.size()];
            this.indices = new Object2IntOpenHashMap<>(listeners.size());
            this.indices.defaultReturnValue(-1);
            int i = 0;
            for (final Map.Entry<TriggerInstanceKey, T> entry : listeners.entrySet()) {
                this.entries[i] = Map.entry(entry.getKey(), entry.getValue());
                this.indices.put(entry.getKey(), i++);
            }
        }

        private int[] candidates(final Object key, final Predicate<? super T> couldMatch) {
            // read before anything is computed, a rebind in between makes the result obsolete
            final int generation = TagBindings.generation();
            Candidates candidates = this.candidates;
            if (candidates.tagGeneration != generation || candidates.byKey.size() > MAX_CACHED_KEYS) {
                this.candidates = candidates = new Candidates(generation);
            }
            final int[] cached = candidates.byKey.get(key);
            if (cached != null) {
                return cached;
            }
            final IntArrayList found = new IntArrayList();
            for (int i = 0; i < this.entries.length; i++) {
                if (couldMatch.test(this.entries[i].getValue())) {
                    found.add(i);
                }
            }
            final int[] computed = found.toIntArray();
            candidates.byKey.put(key, computed);
            return computed;
        }
    }

    /**
     * The active listeners of one player for one trigger: the shared ones without those that are completed.
     * Like the map it replaces, it is only accessed by the thread that owns the player.
     */
    public static final class View<T extends CriterionTriggerInstance> extends AbstractMap<TriggerInstanceKey, T> {
        private final Listeners<T> shared;
        private @Nullable BitSet removed;
        private int size;
        private @Nullable Map<TriggerInstanceKey, T> additional; // only used if the player still has an older advancement set

        private View(final Listeners<T> shared) {
            this.shared = shared;
            this.size = shared.entries.length;
        }

        private boolean isActive(final int index) {
            return this.removed == null || !this.removed.get(index);
        }

        @Override
        public int size() {
            return this.size + (this.additional == null ? 0 : this.additional.size());
        }

        @Override
        public boolean containsKey(final Object key) {
            return this.get(key) != null;
        }

        @Override
        public @Nullable T get(final Object key) {
            final int index = this.shared.indices.getInt(key);
            if (index >= 0 && this.isActive(index)) {
                return this.shared.entries[index].getValue();
            }
            return this.additional == null ? null : this.additional.get(key);
        }

        @Override
        public @Nullable T put(final TriggerInstanceKey key, final T value) {
            final int index = this.shared.indices.getInt(key);
            if (index >= 0 && this.shared.entries[index].getValue() == value && this.shared.entries[index].getKey().advancement() == key.advancement()) {
                final T previous = this.remove(key);
                if (this.removed != null) {
                    this.removed.clear(index);
                }
                this.size++;
                return previous;
            }
            final T previous = this.remove(key);
            if (this.additional == null) {
                this.additional = new HashMap<>();
            }
            this.additional.put(key, value);
            return previous;
        }

        @Override
        public @Nullable T remove(final Object key) {
            final int index = this.shared.indices.getInt(key);
            if (index >= 0 && this.isActive(index)) {
                if (this.removed == null) {
                    this.removed = new BitSet(this.shared.entries.length);
                }
                this.removed.set(index);
                this.size--;
                return this.shared.entries[index].getValue();
            }
            return this.additional == null ? null : this.additional.remove(key);
        }

        /**
         * The active listeners, in iteration order, without those for which {@code couldMatch} is false.
         *
         * @param key        identifies the triggering object, equal keys must yield equal results for couldMatch
         * @param couldMatch may only depend on the key, the listener and registry tags
         */
        public Collection<Map.Entry<TriggerInstanceKey, T>> candidates(final Object key, final Predicate<? super T> couldMatch) {
            final int[] candidates = this.shared.candidates(key, couldMatch);
            if (candidates.length == 0 && this.additional == null) {
                return List.of();
            }
            final List<Map.Entry<TriggerInstanceKey, T>> active = new ArrayList<>(candidates.length);
            for (final int index : candidates) {
                if (this.isActive(index)) {
                    active.add(this.shared.entries[index]);
                }
            }
            if (this.additional != null) {
                active.addAll(this.additional.entrySet());
            }
            return active;
        }

        /**
         * Whether {@link #candidates} would return any listener for the key.
         */
        public boolean hasCandidates(final Object key, final Predicate<? super T> couldMatch) {
            if (this.additional != null) {
                return true;
            }
            for (final int index : this.shared.candidates(key, couldMatch)) {
                if (this.isActive(index)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Set<Map.Entry<TriggerInstanceKey, T>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Map.Entry<TriggerInstanceKey, T>> iterator() {
                    return new EntryIterator();
                }

                @Override
                public int size() {
                    return View.this.size();
                }
            };
        }

        private final class EntryIterator implements Iterator<Map.Entry<TriggerInstanceKey, T>> {
            private int next = this.nextActive(0);
            private int last = -1;
            private @Nullable Iterator<Map.Entry<TriggerInstanceKey, T>> additionalIterator;

            private int nextActive(final int from) {
                return View.this.removed == null ? from : View.this.removed.nextClearBit(from);
            }

            @Override
            public boolean hasNext() {
                if (this.next < View.this.shared.entries.length) {
                    return true;
                }
                if (this.additionalIterator == null) {
                    if (View.this.additional == null) {
                        return false;
                    }
                    this.additionalIterator = View.this.additional.entrySet().iterator();
                }
                return this.additionalIterator.hasNext();
            }

            @Override
            public Map.Entry<TriggerInstanceKey, T> next() {
                if (!this.hasNext()) {
                    throw new NoSuchElementException();
                }
                if (this.additionalIterator != null) {
                    this.last = -1;
                    return this.additionalIterator.next();
                }
                this.last = this.next;
                this.next = this.nextActive(this.last + 1);
                return View.this.shared.entries[this.last];
            }

            @Override
            public void remove() {
                if (this.last >= 0) {
                    View.this.remove(View.this.shared.entries[this.last].getKey());
                    this.last = -1;
                } else if (this.additionalIterator != null) {
                    this.additionalIterator.remove();
                } else {
                    throw new IllegalStateException();
                }
            }
        }
    }
}

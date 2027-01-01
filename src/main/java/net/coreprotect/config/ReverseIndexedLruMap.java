package net.coreprotect.config;

import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/** Bounded access-order map. Mutations through map views must maintain the reverse index too. */
final class ReverseIndexedLruMap<K, V> implements Map<K, V> {

    private final LinkedHashMap<K, V> map;
    private final Map<V, Set<K>> reverseIndex = new HashMap<>();
    private transient Set<K> keySet;
    private transient Collection<V> values;
    private transient Set<Map.Entry<K, V>> entrySet;

    ReverseIndexedLruMap(int maxEntries) {
        this.map = new LinkedHashMap<K, V>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                if (size() > maxEntries) {
                    removeReverse(eldest.getValue(), eldest.getKey());
                    return true;
                }
                return false;
            }
        };
    }

    private void addReverse(V value, K key) {
        if (value != null) {
            reverseIndex.computeIfAbsent(value, ignored -> new HashSet<>()).add(key);
        }
    }

    private void removeReverse(Object value, Object key) {
        if (value == null) {
            return;
        }
        Set<K> keys = reverseIndex.get(value);
        if (keys != null) {
            keys.remove(key);
            if (keys.isEmpty()) {
                reverseIndex.remove(value);
            }
        }
    }

    synchronized List<K> keysForValue(V value) {
        if (value == null) {
            return Collections.emptyList();
        }
        Set<K> keys = reverseIndex.get(value);
        if (keys == null || keys.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(keys);
    }

    @Override
    public synchronized int size() {
        return map.size();
    }

    @Override
    public synchronized boolean isEmpty() {
        return map.isEmpty();
    }

    @Override
    public synchronized boolean containsKey(Object key) {
        return map.containsKey(key);
    }

    @Override
    public synchronized boolean containsValue(Object value) {
        return map.containsValue(value);
    }

    @Override
    public synchronized V get(Object key) {
        return map.get(key);
    }

    @Override
    public synchronized V getOrDefault(Object key, V defaultValue) {
        return map.getOrDefault(key, defaultValue);
    }

    @Override
    public synchronized V put(K key, V value) {
        V previous = map.put(key, value);
        if (!Objects.equals(previous, value)) {
            removeReverse(previous, key);
            addReverse(value, key);
        }
        return previous;
    }

    @Override
    public synchronized V remove(Object key) {
        V removed = map.remove(key);
        if (removed != null) {
            removeReverse(removed, key);
        }
        return removed;
    }

    @Override
    public synchronized boolean remove(Object key, Object value) {
        if (map.remove(key, value)) {
            removeReverse(value, key);
            return true;
        }
        return false;
    }

    @Override
    public synchronized void putAll(Map<? extends K, ? extends V> other) {
        for (Map.Entry<? extends K, ? extends V> entry : other.entrySet()) {
            put(entry.getKey(), entry.getValue());
        }
    }

    @Override
    public synchronized void clear() {
        map.clear();
        reverseIndex.clear();
    }

    @Override
    public synchronized V putIfAbsent(K key, V value) {
        V current = map.get(key);
        if (current == null && !map.containsKey(key)) {
            return put(key, value);
        }
        return current;
    }

    @Override
    public synchronized boolean replace(K key, V oldValue, V newValue) {
        if (map.replace(key, oldValue, newValue)) {
            if (!Objects.equals(oldValue, newValue)) {
                removeReverse(oldValue, key);
                addReverse(newValue, key);
            }
            return true;
        }
        return false;
    }

    @Override
    public synchronized V replace(K key, V value) {
        if (map.containsKey(key)) {
            return put(key, value);
        }
        return null;
    }

    @Override
    public synchronized V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        Objects.requireNonNull(mappingFunction);
        V current = map.get(key);
        if (current == null) {
            V newValue = mappingFunction.apply(key);
            if (newValue != null) {
                put(key, newValue);
                return newValue;
            }
        }
        return current;
    }

    @Override
    public synchronized V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        Objects.requireNonNull(remappingFunction);
        V oldValue = map.get(key);
        if (oldValue != null) {
            V newValue = remappingFunction.apply(key, oldValue);
            if (newValue != null) {
                put(key, newValue);
                return newValue;
            }
            remove(key);
            return null;
        }
        return null;
    }

    @Override
    public synchronized V compute(K key, BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        Objects.requireNonNull(remappingFunction);
        V oldValue = map.get(key);
        V newValue = remappingFunction.apply(key, oldValue);
        if (newValue == null) {
            if (oldValue != null || map.containsKey(key)) {
                remove(key);
            }
            return null;
        }
        put(key, newValue);
        return newValue;
    }

    @Override
    public synchronized V merge(K key, V value, BiFunction<? super V, ? super V, ? extends V> remappingFunction) {
        Objects.requireNonNull(remappingFunction);
        Objects.requireNonNull(value);
        V oldValue = map.get(key);
        V newValue = (oldValue == null) ? value : remappingFunction.apply(oldValue, value);
        if (newValue == null) {
            remove(key);
        }
        else {
            put(key, newValue);
        }
        return newValue;
    }

    @Override
    public synchronized void forEach(BiConsumer<? super K, ? super V> action) {
        map.forEach(action);
    }

    @Override
    public synchronized void replaceAll(BiFunction<? super K, ? super V, ? extends V> function) {
        Objects.requireNonNull(function);
        for (Map.Entry<K, V> entry : map.entrySet()) {
            V oldValue = entry.getValue();
            V newValue = function.apply(entry.getKey(), oldValue);
            entry.setValue(newValue);
            if (!Objects.equals(oldValue, newValue)) {
                removeReverse(oldValue, entry.getKey());
                addReverse(newValue, entry.getKey());
            }
        }
    }

    @Override
    public synchronized Set<K> keySet() {
        if (keySet == null) {
            keySet = new KeySet();
        }
        return keySet;
    }

    @Override
    public synchronized Collection<V> values() {
        if (values == null) {
            values = new Values();
        }
        return values;
    }

    @Override
    public synchronized Set<Map.Entry<K, V>> entrySet() {
        if (entrySet == null) {
            entrySet = new EntrySet();
        }
        return entrySet;
    }

    @Override
    public synchronized boolean equals(Object other) {
        return other == this || map.equals(other);
    }

    @Override
    public synchronized int hashCode() {
        return map.hashCode();
    }

    @Override
    public synchronized String toString() {
        return map.toString();
    }

    private final class KeySet extends AbstractSet<K> {

        @Override
        public int size() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.size();
            }
        }

        @Override
        public boolean isEmpty() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.isEmpty();
            }
        }

        @Override
        public boolean contains(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return map.containsKey(o);
            }
        }

        @Override
        public Iterator<K> iterator() {
            Iterator<Map.Entry<K, V>> delegate = map.entrySet().iterator();
            return new Iterator<K>() {
                private Map.Entry<K, V> last;

                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public K next() {
                    last = delegate.next();
                    return last.getKey();
                }

                @Override
                public void remove() {
                    if (last == null) {
                        throw new IllegalStateException();
                    }
                    synchronized (ReverseIndexedLruMap.this) {
                        delegate.remove();
                        removeReverse(last.getValue(), last.getKey());
                        last = null;
                    }
                }
            };
        }

        @Override
        public boolean remove(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                if (map.containsKey(o)) {
                    ReverseIndexedLruMap.this.remove(o);
                    return true;
                }
                return false;
            }
        }

        @Override
        public void clear() {
            ReverseIndexedLruMap.this.clear();
        }

        @Override
        public Object[] toArray() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.keySet().toArray();
            }
        }

        @Override
        public <T> T[] toArray(T[] a) {
            synchronized (ReverseIndexedLruMap.this) {
                return map.keySet().toArray(a);
            }
        }

        @Override
        public boolean removeIf(Predicate<? super K> filter) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeIf(filter);
            }
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeAll(c);
            }
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.retainAll(c);
            }
        }

        @Override
        public boolean equals(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.equals(o);
            }
        }

        @Override
        public int hashCode() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.keySet().hashCode();
            }
        }
    }

    private final class Values extends AbstractCollection<V> {

        @Override
        public int size() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.size();
            }
        }

        @Override
        public boolean isEmpty() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.isEmpty();
            }
        }

        @Override
        public boolean contains(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return map.containsValue(o);
            }
        }

        @Override
        public Iterator<V> iterator() {
            Iterator<Map.Entry<K, V>> delegate = map.entrySet().iterator();
            return new Iterator<V>() {
                private Map.Entry<K, V> last;

                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public V next() {
                    last = delegate.next();
                    return last.getValue();
                }

                @Override
                public void remove() {
                    if (last == null) {
                        throw new IllegalStateException();
                    }
                    synchronized (ReverseIndexedLruMap.this) {
                        delegate.remove();
                        removeReverse(last.getValue(), last.getKey());
                        last = null;
                    }
                }
            };
        }

        @Override
        public void clear() {
            ReverseIndexedLruMap.this.clear();
        }

        @Override
        public Object[] toArray() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.values().toArray();
            }
        }

        @Override
        public <T> T[] toArray(T[] a) {
            synchronized (ReverseIndexedLruMap.this) {
                return map.values().toArray(a);
            }
        }

        @Override
        public boolean remove(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.remove(o);
            }
        }

        @Override
        public boolean removeIf(Predicate<? super V> filter) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeIf(filter);
            }
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeAll(c);
            }
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.retainAll(c);
            }
        }
    }

    private final class EntrySet extends AbstractSet<Map.Entry<K, V>> {

        @Override
        public int size() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.size();
            }
        }

        @Override
        public boolean isEmpty() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.isEmpty();
            }
        }

        @Override
        public boolean contains(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return map.entrySet().contains(o);
            }
        }

        @Override
        public Iterator<Map.Entry<K, V>> iterator() {
            Iterator<Map.Entry<K, V>> delegate = map.entrySet().iterator();
            return new Iterator<Map.Entry<K, V>>() {
                private Map.Entry<K, V> last;

                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public Map.Entry<K, V> next() {
                    Map.Entry<K, V> entry = delegate.next();
                    last = entry;
                    return new TrackedEntry(entry);
                }

                @Override
                public void remove() {
                    if (last == null) {
                        throw new IllegalStateException();
                    }
                    synchronized (ReverseIndexedLruMap.this) {
                        delegate.remove();
                        removeReverse(last.getValue(), last.getKey());
                        last = null;
                    }
                }
            };
        }

        @Override
        public boolean remove(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                if (!(o instanceof Map.Entry<?, ?>)) {
                    return false;
                }
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) o;
                Object key = entry.getKey();
                Object value = entry.getValue();
                if (map.remove(key, value)) {
                    removeReverse(value, key);
                    return true;
                }
                return false;
            }
        }

        @Override
        public void clear() {
            ReverseIndexedLruMap.this.clear();
        }

        @Override
        public boolean removeIf(Predicate<? super Map.Entry<K, V>> filter) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeIf(filter);
            }
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.removeAll(c);
            }
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.retainAll(c);
            }
        }

        @Override
        public boolean equals(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return super.equals(o);
            }
        }

        @Override
        public int hashCode() {
            synchronized (ReverseIndexedLruMap.this) {
                return map.entrySet().hashCode();
            }
        }
    }

    private final class TrackedEntry implements Map.Entry<K, V> {

        private final Map.Entry<K, V> delegate;

        private TrackedEntry(Map.Entry<K, V> delegate) {
            this.delegate = delegate;
        }

        @Override
        public K getKey() {
            return delegate.getKey();
        }

        @Override
        public V getValue() {
            synchronized (ReverseIndexedLruMap.this) {
                return delegate.getValue();
            }
        }

        @Override
        public V setValue(V newValue) {
            synchronized (ReverseIndexedLruMap.this) {
                V oldValue = delegate.setValue(newValue);
                if (!Objects.equals(oldValue, newValue)) {
                    removeReverse(oldValue, delegate.getKey());
                    addReverse(newValue, delegate.getKey());
                }
                return oldValue;
            }
        }

        @Override
        public boolean equals(Object o) {
            synchronized (ReverseIndexedLruMap.this) {
                return delegate.equals(o);
            }
        }

        @Override
        public int hashCode() {
            synchronized (ReverseIndexedLruMap.this) {
                return delegate.hashCode();
            }
        }
    }
}

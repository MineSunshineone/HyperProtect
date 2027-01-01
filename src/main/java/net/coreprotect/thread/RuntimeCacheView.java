package net.coreprotect.thread;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

import net.coreprotect.services.CoreProtectRuntime;

/** Compatibility view: resolve the owner once per operation, including atomic updates and iteration. */
final class RuntimeCacheView<V> extends AbstractMap<String, V> implements ConcurrentMap<String, V> {
    private final Function<RuntimeCaches, ConcurrentMap<String, V>> select;

    RuntimeCacheView(Function<RuntimeCaches, ConcurrentMap<String, V>> select) {
        this.select = select;
    }

    private ConcurrentMap<String, V> map() {
        return select.apply(CoreProtectRuntime.active().caches());
    }

    @Override public int size() { return map().size(); }
    @Override public boolean isEmpty() { return map().isEmpty(); }
    @Override public boolean containsKey(Object key) { return map().containsKey(key); }
    @Override public boolean containsValue(Object value) { return map().containsValue(value); }
    @Override public V get(Object key) { return map().get(key); }
    @Override public V getOrDefault(Object key, V fallback) { return map().getOrDefault(key, fallback); }
    @Override public V put(String key, V value) { return map().put(key, value); }
    @Override public void putAll(Map<? extends String, ? extends V> values) { map().putAll(values); }
    @Override public V putIfAbsent(String key, V value) { return map().putIfAbsent(key, value); }
    @Override public V remove(Object key) { return map().remove(key); }
    @Override public boolean remove(Object key, Object value) { return map().remove(key, value); }
    @Override public V replace(String key, V value) { return map().replace(key, value); }
    @Override public boolean replace(String key, V oldValue, V newValue) { return map().replace(key, oldValue, newValue); }
    @Override public void clear() { map().clear(); }
    @Override public Set<String> keySet() { return map().keySet(); }
    @Override public Collection<V> values() { return map().values(); }
    @Override public Set<Entry<String, V>> entrySet() { return map().entrySet(); }
    @Override public void forEach(BiConsumer<? super String, ? super V> action) { map().forEach(action); }
    @Override public void replaceAll(BiFunction<? super String, ? super V, ? extends V> fn) { map().replaceAll(fn); }
    @Override public V compute(String key, BiFunction<? super String, ? super V, ? extends V> fn) { return map().compute(key, fn); }
    @Override public V computeIfAbsent(String key, Function<? super String, ? extends V> fn) { return map().computeIfAbsent(key, fn); }
    @Override public V computeIfPresent(String key, BiFunction<? super String, ? super V, ? extends V> fn) { return map().computeIfPresent(key, fn); }
    @Override public V merge(String key, V value, BiFunction<? super V, ? super V, ? extends V> fn) { return map().merge(key, value, fn); }
}

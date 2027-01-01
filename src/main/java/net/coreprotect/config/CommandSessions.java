package net.coreprotect.config;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.rollback.SavedRollbackStore;
import net.coreprotect.services.CoreProtectRuntime;

/** The typed stores and their compatibility mirrors have the same runtime lifetime. */
public final class CommandSessions {
    private final LookupSessionStore lookups = new LookupSessionStore();
    private final InspectSessionStore inspections = new InspectSessionStore();
    private final SavedRollbackStore rollbacks = new SavedRollbackStore();

    // Only accessed through the synchronized views exposed by ConfigHandler.
    final Map<String, Boolean> inspecting = new HashMap<>();
    final Map<String, Integer> lookupType = new HashMap<>();
    final Map<String, Object[]> lookupThrottle = new HashMap<>();
    final Map<String, Integer> lookupPage = new HashMap<>();
    final Map<String, String> lookupCommand = new HashMap<>();
    final Map<String, LookupSession> lookupSessions = new HashMap<>();
    final Map<String, Integer> lookupEntityContainer = new HashMap<>();
    final Map<String, Integer> lookupEntityInteraction = new HashMap<>();
    final Map<String, List<Object>> lastRollback = new HashMap<>();

    public LookupSessionStore lookups() { return lookups; }
    public InspectSessionStore inspections() { return inspections; }
    public SavedRollbackStore rollbacks() { return rollbacks; }

    static CommandSessions active() {
        return CoreProtectRuntime.active().commandState().sessions();
    }

    // Keep the legacy monitor identity stable (notably synchronized(lookupThrottle)). The
    // synchronized wrapper caches its views, so resolve the target when iteration starts.
    static <V> Map<String, V> view(Function<CommandSessions, Map<String, V>> select) {
        return runtimeView(() -> select.apply(active()));
    }

    static <V> Map<String, V> runtimeView(Supplier<Map<String, V>> backing) {
        return Collections.synchronizedMap(new AbstractMap<>() {
            private Map<String, V> current() { return backing.get(); }

            @Override public V get(Object key) { return current().get(key); }
            @Override public boolean containsKey(Object key) { return current().containsKey(key); }
            @Override public V put(String key, V value) { return current().put(key, value); }
            @Override public V remove(Object key) { return current().remove(key); }
            @Override public void clear() { current().clear(); }
            @Override public int size() { return current().size(); }
            @Override public V getOrDefault(Object key, V fallback) { return current().getOrDefault(key, fallback); }
            @Override public void putAll(Map<? extends String, ? extends V> values) { current().putAll(values); }
            @Override public V putIfAbsent(String key, V value) { return current().putIfAbsent(key, value); }
            @Override public boolean remove(Object key, Object value) { return current().remove(key, value); }
            @Override public V replace(String key, V value) { return current().replace(key, value); }
            @Override public boolean replace(String key, V old, V value) { return current().replace(key, old, value); }
            @Override public void forEach(BiConsumer<? super String, ? super V> fn) { current().forEach(fn); }
            @Override public void replaceAll(BiFunction<? super String, ? super V, ? extends V> fn) { current().replaceAll(fn); }
            @Override public V compute(String key, BiFunction<? super String, ? super V, ? extends V> fn) { return current().compute(key, fn); }
            @Override public V computeIfAbsent(String key, Function<? super String, ? extends V> fn) { return current().computeIfAbsent(key, fn); }
            @Override public V computeIfPresent(String key, BiFunction<? super String, ? super V, ? extends V> fn) { return current().computeIfPresent(key, fn); }
            @Override public V merge(String key, V value, BiFunction<? super V, ? super V, ? extends V> fn) { return current().merge(key, value, fn); }

            @Override
            public Set<Entry<String, V>> entrySet() {
                return new AbstractSet<>() {
                    @Override public int size() { return current().size(); }
                    @Override public void clear() { current().clear(); }
                    @Override public Iterator<Entry<String, V>> iterator() { return current().entrySet().iterator(); }
                };
            }
        });
    }
}

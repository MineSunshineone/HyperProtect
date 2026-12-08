package net.coreprotect.config;

import java.io.BufferedReader;
import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.rollback.SavedRollbackStore;
import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.command.CommandHandler;
import net.coreprotect.command.CommandThrottle;
import net.coreprotect.command.ui.UiTokenStore;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ContainerSnapshots;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.ConsumerWriteBatch.ReferenceKind;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseMappingCache;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.RelationalDatabaseLock;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import top.minesunshineone.hyperprotect.database.postgres.PostgresTuningGenerator;
import net.coreprotect.database.statement.UserStatement;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.language.LanguageService;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.ListenerHandler;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.services.UpdateCheckService;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.Throwables;
import net.coreprotect.utility.VersionUtils;

public class ConfigHandler {

    public enum CacheType {
        MATERIALS(
                ReferenceKind.MATERIAL
        ),
        BLOCKDATA(
                ReferenceKind.BLOCK_DATA
        ),
        ART(
                ReferenceKind.ART
        ),
        ENTITIES(
                ReferenceKind.ENTITY
        ),
        WORLDS(
                ReferenceKind.WORLD
        );

        private final ReferenceKind kind;

        CacheType(ReferenceKind kind) {
            this.kind = kind;
        }
    }

    public static int SERVER_VERSION = 0;
    public static final String EDITION_BRANCH = VersionUtils.getBranch();
    public static final String EDITION_NAME = VersionUtils.getPluginName();
    public static final String COMMUNITY_EDITION = "";
    public static final String JAVA_VERSION = "21.0";
    public static final String MINECRAFT_VERSION = "1.21";
    public static final String PATCH_VERSION = "26.12.6";
    public static final String LATEST_VERSION = "26.4";
    public static String path = "plugins/CoreProtect/";
    public static String host = "127.0.0.1";
    public static int port = 3306;
    public static String database = "database";
    public static String username = "root";
    private static String password = "";
    public static String postgresHost = "127.0.0.1";
    public static int postgresPort = 5432;
    public static String postgresDatabase = "hyperprotect";
    public static String postgresSchema = "public";
    public static String postgresUsername = "postgres";
    private static String postgresPassword = "";
    public static String postgresSslMode = "prefer";
    public static boolean postgresAsyncCommit = true;
    public static String prefix = "hp_";
    public static String prefixConfig = "hp_";
    public static int maximumPoolSize = 10;
    public static DatabaseType databaseType = DatabaseType.POSTGRESQL;

    public static String getMysqlPassword() {
        if (password != null && !password.isEmpty()) {
            return password;
        }
        String env = System.getenv("HYPERPROTECT_MYSQL_PASSWORD");
        if (env == null || env.isEmpty()) {
            env = System.getenv("COREPROTECT_MYSQL_PASSWORD");
        }
        return env != null ? env : "";
    }

    public static String getPostgresPassword() {
        if (postgresPassword != null && !postgresPassword.isEmpty()) {
            return postgresPassword;
        }
        String env = System.getenv("HYPERPROTECT_PG_PASSWORD");
        if (env == null || env.isEmpty()) {
            env = System.getenv("COREPROTECT_PG_PASSWORD");
        }
        return env != null ? env : "";
    }

    public static void setMysqlPassword(String value) {
        password = value == null ? "" : value;
    }

    public static void setPostgresPassword(String value) {
        postgresPassword = value == null ? "" : value;
    }

    public static PostgresTuningGenerator.PluginMemoryBudget pluginMemoryBudget() {
        return MemoryConfig.active().toPluginMemoryBudget();
    }

    public static String getDescendingEventOrder() {
        return "rowid DESC";
    }

    public static String getAscendingEventOrder() {
        return "rowid ASC";
    }

    public static final String BLACKLIST_COMMENT_SEPARATOR = ";";
    public static final String BLACKLIST_FILTER_SEPARATOR = "@";
    public static final String BLACKLIST_FILENAME = "blacklist.txt";

    public static HikariDataSource hikariDataSource = null;
    public static HikariDataSource readOnlyHikariDataSource = null;
    private static volatile DatabaseType postgresReadOnlyPoolMode = null;
    public static final boolean isSpigot = VersionUtils.isSpigot();
    public static final boolean isPaper = VersionUtils.isPaper();
    public static final boolean isFolia = VersionUtils.isFolia();
    public static volatile boolean serverRunning = false;
    public static volatile boolean shutdownDrainRunning = false;
    public static volatile boolean converterRunning = false;
    public static volatile boolean purgeRunning = false;
    public static volatile boolean migrationRunning = false;
    public static volatile boolean pauseConsumer = false;
    public static volatile boolean worldeditEnabled = false;
    public static volatile boolean databaseReachable = true;
    public static volatile int worldId = 0;
    public static volatile int materialId = 0;
    public static volatile int blockdataId = 0;
    public static volatile int entityId = 0;
    public static volatile int artId = 0;
    public static final AtomicLong autoPurgeRowsPurged = new AtomicLong(0);

    public static final int MAX_USER_CACHE_ENTRIES = 16_384;

    private static <K, V> Map<K, V> syncMap() {
        return Collections.synchronizedMap(new HashMap<>());
    }

    private static <K, V> Map<K, V> syncMap(Map<K, V> values) {
        return Collections.synchronizedMap(new HashMap<>(values));
    }

    private static <K, V> Map<K, V> syncLruMap(int maxEntries) {
        return Collections.synchronizedMap(new LinkedHashMap<K, V>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        });
    }

    private static <K, V> Map<K, V> syncTrackedLruMap(int maxEntries) {
        return new ReverseIndexedLruMap<>(maxEntries);
    }

    private static final class ReverseIndexedLruMap<K, V> implements Map<K, V> {

        private final LinkedHashMap<K, V> map;
        private final Map<V, Set<K>> reverseIndex = new HashMap<>();
        private transient Set<K> keySet;
        private transient Collection<V> values;
        private transient Set<Map.Entry<K, V>> entrySet;

        private ReverseIndexedLruMap(int maxEntries) {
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

        private synchronized List<K> keysForValue(V value) {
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

    private static IdentifierCache loadIdentifierCache(Statement statement, String table, String valueColumn, boolean boundedLru) throws SQLException {
        Map<String, Integer> values = boundedLru ? syncTrackedLruMap(DatabaseMappingCache.BLOCK_DATA_LIMIT) : new HashMap<>();
        Map<Integer, String> reversed = boundedLru ? syncTrackedLruMap(DatabaseMappingCache.BLOCK_DATA_LIMIT) : new HashMap<>();
        int maximumId = 0;
        try (ResultSet resultSet = statement.executeQuery("SELECT id," + valueColumn + " FROM " + ConfigHandler.prefix + table)) {
            while (resultSet.next()) {
                int id = resultSet.getInt("id");
                String value = resultSet.getString(valueColumn);
                if (value != null) {
                    values.put(value, id);
                    reversed.put(id, value);
                }
                maximumId = Math.max(maximumId, id);
            }
        }
        return new IdentifierCache(values, reversed, maximumId);
    }

    private static final class IdentifierCache {

        private final Map<String, Integer> values;
        private final Map<Integer, String> reversed;
        private int maximumId;

        private IdentifierCache(Map<String, Integer> values, Map<Integer, String> reversed, int maximumId) {
            this.values = values;
            this.reversed = reversed;
            this.maximumId = maximumId;
        }
    }

    private static final class IdentifierStore {
        private final ReferenceKind kind;
        private final String table;
        private final String valueColumn;
        private final Supplier<Map<String, Integer>> values;
        private final java.util.function.Consumer<Map<String, Integer>> valuesSetter;
        private final Supplier<Map<Integer, String>> reversed;
        private final java.util.function.Consumer<Map<Integer, String>> reversedSetter;
        private final IntSupplier maximum;
        private final IntConsumer maximumSetter;
        private volatile Map<String, Integer> ownedValues;
        private volatile Map<Integer, String> ownedReversed;
        private int committedMaximumSnapshot;
        private int reservedMaximum;
        private Map<String, Integer> observedValues;
        private Map<Integer, String> observedReversed;

        private IdentifierStore(ReferenceKind kind, String table, String valueColumn, Supplier<Map<String, Integer>> values, java.util.function.Consumer<Map<String, Integer>> valuesSetter, Supplier<Map<Integer, String>> reversed, java.util.function.Consumer<Map<Integer, String>> reversedSetter, IntSupplier maximum, IntConsumer maximumSetter) {
            this.kind = kind;
            this.table = table;
            this.valueColumn = valueColumn;
            this.values = values;
            this.valuesSetter = valuesSetter;
            this.reversed = reversed;
            this.reversedSetter = reversedSetter;
            this.maximum = maximum;
            this.maximumSetter = maximumSetter;
            this.ownedValues = values.get();
            this.ownedReversed = reversed.get();
            this.committedMaximumSnapshot = maximum.getAsInt();
            this.reservedMaximum = this.committedMaximumSnapshot;
            this.observedValues = this.ownedValues;
            this.observedReversed = this.ownedReversed;
        }

        private boolean ownsValuesMap() {
            return values.get() == ownedValues;
        }

        private boolean ownsReversedMap() {
            return reversed.get() == ownedReversed;
        }

        private boolean ownsCache() {
            return ownsValuesMap() && ownsReversedMap();
        }

        private void syncExternalResetIfNeeded() {
            int currentMax = maximum.getAsInt();
            Map<String, Integer> currentValues = values.get();
            Map<Integer, String> currentReversed = reversed.get();
            if (currentMax != committedMaximumSnapshot || currentValues != observedValues || currentReversed != observedReversed) {
                committedMaximumSnapshot = currentMax;
                reservedMaximum = Math.max(currentMax, maxOpenStagedMaximum(kind));
                observedValues = currentValues;
                observedReversed = currentReversed;
            }
        }

        private int reserveNextId(int minimumFloor) {
            syncExternalResetIfNeeded();
            int next = Math.max(Math.max(reservedMaximum, maximum.getAsInt()), minimumFloor) + 1;
            reservedMaximum = next;
            return next;
        }

        private int currentAllocationBase() {
            syncExternalResetIfNeeded();
            return Math.max(reservedMaximum, maximum.getAsInt());
        }

        private void observeReservedId(int id) {
            syncExternalResetIfNeeded();
            if (id > reservedMaximum) {
                reservedMaximum = id;
            }
        }

        private void advanceCommittedMaximum(int candidateMax) {
            syncExternalResetIfNeeded();
            int updated = Math.max(maximum.getAsInt(), candidateMax);
            maximumSetter.accept(updated);
            committedMaximumSnapshot = updated;
            if (updated > reservedMaximum) {
                reservedMaximum = updated;
            }
        }

        private void releaseTailReservation(int allocatedId, int fallbackFloor) {
            syncExternalResetIfNeeded();
            int committedMax = maximum.getAsInt();
            if (reservedMaximum == allocatedId && committedMax < allocatedId) {
                reservedMaximum = Math.max(committedMax, fallbackFloor);
            }
        }

        private void installMaps(Map<String, Integer> newValues, Map<Integer, String> newReversed, int maximumId, boolean preserveReserved) {
            valuesSetter.accept(newValues);
            reversedSetter.accept(newReversed);
            ownedValues = newValues;
            ownedReversed = newReversed;
            observedValues = newValues;
            observedReversed = newReversed;
            maximumSetter.accept(maximumId);
            committedMaximumSnapshot = maximumId;
            int openFloor = maxOpenStagedMaximum(kind);
            reservedMaximum = preserveReserved
                    ? Math.max(Math.max(reservedMaximum, maximumId), openFloor)
                    : Math.max(maximumId, openFloor);
        }

        private boolean store(int id, String value) {
            if (!canStore(id, value)) {
                return false;
            }
            Map<String, Integer> names = values.get();
            Map<Integer, String> identifiers = reversed.get();
            names.put(value, id);
            identifiers.put(id, value);
            advanceCommittedMaximum(id);
            if (names == ownedValues && identifiers == ownedReversed) {
                cacheInMappingCache(kind, table, id, value);
            }
            return true;
        }

        private boolean canStore(int id, String value) {
            if (id < 1) {
                return false;
            }
            if (kind == ReferenceKind.WORLD && databaseType != null && databaseType.isPostgreSQL() && id > Short.MAX_VALUE) {
                throw new IllegalStateException("PostgreSQL event world ID capacity exhausted (32767); refusing an unrepresentable mapping");
            }
            Map<String, Integer> names = values.get();
            Map<Integer, String> identifiers = reversed.get();
            Integer storedId = names.get(value);
            String storedValue = identifiers.get(id);
            if ((storedId != null && storedId != id) || (storedValue != null && !storedValue.equals(value))) {
                throw new IllegalStateException("HyperProtect " + kind.name().toLowerCase(Locale.ROOT) + " identifier " + id + "='" + value + "' conflicts with cached " + storedId + "='" + storedValue + "'");
            }
            return true;
        }

    }

    private static final DatabaseMappingCache MAPPING_CACHE = Database.mappingCache();
    private static final ThreadLocal<Deque<ActiveMappingTransaction>> ACTIVE_MAPPING_TRANSACTIONS = new ThreadLocal<>();
    private static final Set<ActiveMappingTransaction> OPEN_MAPPING_TRANSACTIONS = Collections.newSetFromMap(new IdentityHashMap<>());

    public static volatile Map<String, Integer> worlds = syncMap();
    public static volatile Map<Integer, String> worldsReversed = syncMap();
    public static volatile Map<String, Integer> materials = syncMap();
    public static volatile Map<Integer, String> materialsReversed = syncMap();
    public static volatile Map<String, Integer> blockdata = syncTrackedLruMap(DatabaseMappingCache.BLOCK_DATA_LIMIT);
    public static volatile Map<Integer, String> blockdataReversed = syncTrackedLruMap(DatabaseMappingCache.BLOCK_DATA_LIMIT);
    public static volatile Map<String, Integer> entities = syncMap();
    public static volatile Map<Integer, String> entitiesReversed = syncMap();
    public static volatile Map<String, Integer> art = syncMap();
    public static volatile Map<Integer, String> artReversed = syncMap();
    private static final Map<ReferenceKind, IdentifierStore> IDENTIFIER_STORES = identifierStores();
    public static Map<String, Boolean> inspecting = syncMap();
    private static final Object BLACKLIST_LOCK = new Object();
    public static volatile Map<String, Boolean> blacklist = new ConcurrentHashMap<>();
    public static volatile Map<String, Boolean> objectBlacklist = new ConcurrentHashMap<>();
    public static volatile Map<String, HashSet<String>> FilteredBlacklist = new ConcurrentHashMap<>();
    public static Map<String, Integer> loggingChest = new ConcurrentHashMap<>();
    public static Map<String, Integer> loggingItem = syncMap();
    public static ConcurrentHashMap<String, ContainerSnapshots> oldContainer = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsPickup = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsDrop = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsThrown = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsShot = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsBreak = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsDestroy = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsCreate = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsSell = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, List<ItemStack>> itemsBuy = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, Object[]> hopperAbort = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, Object[]> hopperSuccess = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> dispenserNoChange = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, Object[]> dispenserPending = new ConcurrentHashMap<>();
    public static Map<String, ContainerSnapshots> forceContainer = new ConcurrentHashMap<>();
    public static Map<String, Integer> lookupType = syncMap();
    public static Map<String, Object[]> lookupThrottle = syncMap();
    public static Map<String, Integer> lookupPage = syncMap();
    public static Map<String, String> lookupCommand = syncMap();
    public static Map<String, LookupSession> lookupSessions = syncMap();
    public static Map<String, Integer> lookupEntityContainer = syncMap();
    public static Map<String, Integer> lookupEntityInteraction = syncMap();
    private static LookupSessionStore lookupSessionStore = new LookupSessionStore();
    private static InspectSessionStore inspectSessionStore = new InspectSessionStore();
    public static Map<String, String> uuidCache = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, String> uuidCacheReversed = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, Integer> playerIdCache = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<Integer, String> playerIdCacheReversed = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, List<Object>> lastRollback = syncMap();
    private static SavedRollbackStore savedRollbackStore = new SavedRollbackStore();
    public static Map<String, Boolean> activeRollbacks = syncMap();
    public static Map<String, Object[]> entityBlockMapper = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<UUID, ConcurrentHashMap<Long, Long>> populatedChunks = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, String> language = new ConcurrentHashMap<>();
    public static List<String> databaseTables = new ArrayList<>();

    private static final class PlayerSnapshot {
        private final String name;
        private final String uuid;

        private PlayerSnapshot(String name, String uuid) {
            this.name = name;
            this.uuid = uuid;
        }
    }

    private static final class ServerStateSnapshot {
        private final List<PlayerSnapshot> onlinePlayers;
        private final List<String> worldNames;

        private ServerStateSnapshot(List<PlayerSnapshot> onlinePlayers, List<String> worldNames) {
            this.onlinePlayers = onlinePlayers;
            this.worldNames = worldNames;
        }
    }

    public static void checkPlayers(Connection connection) {
        checkPlayers(connection, supplyOnPrimaryThread(ConfigHandler::captureOnlinePlayers));
    }

    private static void checkPlayers(Connection connection, List<PlayerSnapshot> onlinePlayers) {
        ConfigHandler.playerIdCache.clear();
        ConfigHandler.playerIdCacheReversed.clear();
        for (PlayerSnapshot player : onlinePlayers) {
            if (ConfigHandler.playerIdCache.get(player.name.toLowerCase(Locale.ROOT)) == null) {
                UserStatement.loadId(connection, player.name, player.uuid);
            }
        }
    }

    private static List<PlayerSnapshot> captureOnlinePlayers() {
        List<PlayerSnapshot> players = new ArrayList<>();
        for (Player player : Bukkit.getServer().getOnlinePlayers()) {
            players.add(new PlayerSnapshot(player.getName(), player.getUniqueId().toString()));
        }
        return players;
    }

    private static List<String> captureWorldNames() {
        List<String> worldNames = new ArrayList<>();
        for (World world : Bukkit.getServer().getWorlds()) {
            worldNames.add(world.getName());
        }
        return worldNames;
    }

    private static ServerStateSnapshot captureServerStateSnapshot() {
        return new ServerStateSnapshot(captureOnlinePlayers(), captureWorldNames());
    }

    private static <T> T supplyOnPrimaryThread(Supplier<T> supplier) {
        if (Bukkit.isPrimaryThread()) {
            return supplier.get();
        }
        final CompletableFuture<T> complete = new CompletableFuture<>();
        final CompletableFuture<Void> shutdown = Consumer.databaseReloadShutdownSignal();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            if (shutdown.isDone()) {
                return;
            }
            try {
                complete.complete(supplier.get());
            }
            catch (Throwable throwable) {
                if (throwable instanceof ThreadDeath) {
                    throw (ThreadDeath) throwable;
                }
                complete.completeExceptionally(throwable);
            }
        });
        CompletableFuture.anyOf(complete, shutdown).join();
        if (!complete.isDone()) {
            complete.cancel(false);
            throw new CancellationException("Configuration reload cancelled for shutdown");
        }
        return complete.join();
    }

    private static void runOnPrimaryThread(Runnable task) {
        supplyOnPrimaryThread(() -> {
            task.run();
            return null;
        });
    }

    private static String stripWhitespaceAndBom(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\uFEFF' && !Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String normalizeBlacklistKey(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return stripWhitespaceAndBom(value).toLowerCase(Locale.ROOT);
    }

    private static String extractCommandToken(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        int length = message.length();
        int start = 0;
        while (start < length && (message.charAt(start) == '\uFEFF' || Character.isWhitespace(message.charAt(start)))) {
            start++;
        }
        if (start == length) {
            return "";
        }
        StringBuilder sb = new StringBuilder(length - start);
        for (int i = start; i < length; i++) {
            char c = message.charAt(i);
            if (Character.isWhitespace(c)) {
                break;
            }
            if (c != '\uFEFF') {
                sb.append(c);
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    public static boolean isBlacklisted(String user) {
        return isBlacklisted(blacklist, user);
    }

    private static boolean isBlacklisted(Map<String, Boolean> entries, String user) {
        String normalizedUser = normalizeBlacklistKey(user);
        return !normalizedUser.isEmpty() && entries.containsKey(normalizedUser);
    }

    public static boolean isBlacklisted(String user, String object) {
        Map<String, Boolean> direct;
        Map<String, Boolean> objects;
        Map<String, HashSet<String>> filtered;
        synchronized (BLACKLIST_LOCK) {
            direct = blacklist;
            objects = objectBlacklist;
            filtered = FilteredBlacklist;
        }
        String normalizedUser = normalizeBlacklistKey(user);
        if (!normalizedUser.isEmpty() && direct.containsKey(normalizedUser)) {
            return true;
        }
        String normalizedObject = normalizeBlacklistKey(object);
        if (normalizedObject.isEmpty()) {
            return false;
        }
        return isObjectBlacklisted(direct, objects, normalizedObject) || isNormalizedFilterBlacklisted(filtered, normalizedUser, normalizedObject);
    }

    private static boolean isObjectBlacklisted(Map<String, Boolean> direct, Map<String, Boolean> objects, String normalizedObject) {
        if (normalizedObject == null || normalizedObject.isEmpty() || normalizedObject.startsWith("/")) {
            return false;
        }
        int colon = normalizedObject.indexOf(':');
        if (colon >= 0) {
            if (colon == 0 || colon + 1 >= normalizedObject.length()) {
                return false;
            }
            return objects.containsKey(normalizedObject) || direct.containsKey(normalizedObject);
        }
        String qualified = objectAlias(normalizedObject);
        return qualified != null && (objects.containsKey(qualified) || direct.containsKey(qualified));
    }

    public static boolean isFilterBlacklisted(String user, String object) {
        Map<String, HashSet<String>> filtered;
        synchronized (BLACKLIST_LOCK) {
            filtered = FilteredBlacklist;
        }
        return isFilterBlacklisted(filtered, user, object);
    }

    private static boolean isFilterBlacklisted(Map<String, HashSet<String>> entries, String user, String object) {
        String normalizedUser = normalizeBlacklistKey(user);
        String normalizedObject = normalizeBlacklistKey(object);
        return isNormalizedFilterBlacklisted(entries, normalizedUser, normalizedObject);
    }

    private static boolean isNormalizedFilterBlacklisted(Map<String, HashSet<String>> entries, String normalizedUser, String normalizedObject) {
        if (normalizedUser.isEmpty() || normalizedObject.isEmpty()) {
            return false;
        }
        int colon = normalizedObject.indexOf(':');
        if (colon >= 0) {
            if (colon == 0 || colon + 1 >= normalizedObject.length()) {
                return false;
            }
            if (containsFilteredUser(entries, normalizedObject, normalizedUser)) {
                return true;
            }
            String stripped = stripMinecraftPrefix(normalizedObject);
            return stripped != null && containsFilteredUser(entries, stripped, normalizedUser);
        }
        if (containsFilteredUser(entries, normalizedObject, normalizedUser)) {
            return true;
        }
        String alias = objectAlias(normalizedObject);
        return alias != null && containsFilteredUser(entries, alias, normalizedUser);
    }

    private static boolean containsFilteredUser(Map<String, HashSet<String>> entries, String objectKey, String normalizedUser) {
        HashSet<String> blUserSet = entries.get(objectKey);
        return blUserSet != null && blUserSet.contains(normalizedUser);
    }

    private static String stripMinecraftPrefix(String normalizedObject) {
        if (normalizedObject.startsWith("minecraft:")) {
            String stripped = normalizedObject.substring("minecraft:".length());
            return stripped.isEmpty() ? null : stripped;
        }
        return null;
    }

    private static String objectAlias(String normalizedObject) {
        if (normalizedObject.startsWith("/") || normalizedObject.contains(":")) {
            return null;
        }
        return "minecraft:" + normalizedObject;
    }

    public static boolean isCommandBlacklisted(String message) {
        return isCommandBlacklisted(null, message);
    }

    public static boolean isCommandBlacklisted(String user, String message) {
        Map<String, Boolean> direct;
        Map<String, HashSet<String>> filtered;
        synchronized (BLACKLIST_LOCK) {
            direct = blacklist;
            filtered = FilteredBlacklist;
        }
        String normalizedUser = normalizeBlacklistKey(user);
        if (!normalizedUser.isEmpty() && direct.containsKey(normalizedUser)) {
            return true;
        }
        String token = extractCommandToken(message);
        if (token.isEmpty()) {
            return false;
        }
        if (isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, token)) {
            return true;
        }
        int slashEnd = 0;
        while (slashEnd < token.length() && token.charAt(slashEnd) == '/') {
            slashEnd++;
        }
        if (slashEnd == token.length()) {
            return false;
        }
        String bareWithNamespace = token.substring(slashEnd);
        if (slashEnd != 1 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "/" + bareWithNamespace)) {
            return true;
        }
        if (slashEnd > 0 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, bareWithNamespace)) {
            return true;
        }
        if (slashEnd == 0 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "/" + bareWithNamespace)) {
            return true;
        }
        int colon = bareWithNamespace.indexOf(':');
        if (colon >= 0 && colon + 1 < bareWithNamespace.length()) {
            String bareCommand = bareWithNamespace.substring(colon + 1);
            if (isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "/" + bareCommand)
                    || isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, bareCommand)
                    || (slashEnd >= 2 && (isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "//" + bareCommand)
                            || (slashEnd > 2 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, token.substring(0, slashEnd) + bareCommand))))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExactOrFilteredBlacklisted(Map<String, Boolean> direct, Map<String, HashSet<String>> filtered, String normalizedUser, String key) {
        if (direct.containsKey(key)) {
            return true;
        }
        if (normalizedUser.isEmpty()) {
            return false;
        }
        return containsFilteredUser(filtered, key, normalizedUser);
    }

    private static void loadBlacklist() {
        Map<String, Boolean> loadedBlacklist = new ConcurrentHashMap<>();
        Map<String, Boolean> loadedObjectBlacklist = new ConcurrentHashMap<>();
        Map<String, HashSet<String>> loadedFiltered = new ConcurrentHashMap<>();
        try {
            File file = new File(ConfigHandler.path, BLACKLIST_FILENAME);
            if (file.exists() && file.length() > 0) {
                try (BufferedReader blfile = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                    String blLine;
                    while ((blLine = blfile.readLine()) != null) {
                        int commentIndex = blLine.indexOf(BLACKLIST_COMMENT_SEPARATOR);
                        if (commentIndex >= 0) {
                            blLine = blLine.substring(0, commentIndex);
                        }
                        blLine = normalizeBlacklistKey(blLine);
                        if (blLine.isEmpty()) {
                            continue;
                        }
                        String[] blSplit = blLine.split(BLACKLIST_FILTER_SEPARATOR, 2);
                        if (blSplit.length == 1) {
                            if (blLine.startsWith("/")) {
                                loadedBlacklist.put(blLine, true);
                            }
                            else {
                                int colon = blLine.indexOf(':');
                                if (colon >= 0) {
                                    if (colon > 0 && colon + 1 < blLine.length()) {
                                        loadedObjectBlacklist.put(blLine, true);
                                    }
                                }
                                else {
                                    loadedBlacklist.put(blLine, true);
                                }
                            }
                        }
                        else if (blSplit.length == 2 && !blSplit[0].isEmpty() && !blSplit[1].isEmpty()) {
                            loadedFiltered.computeIfAbsent(blSplit[0], k -> new HashSet<>()).add(blSplit[1]);
                        }
                    }
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return;
        }
        synchronized (BLACKLIST_LOCK) {
            blacklist = loadedBlacklist;
            objectBlacklist = loadedObjectBlacklist;
            FilteredBlacklist = loadedFiltered;
        }
    }

    private static void loadConfig() throws Exception {
        prepareConfigForInitialization();
        applyLoadedConfig();
    }

    private static void prepareConfigForInitialization() throws Exception {
        Config.init();
    }

    private static void applyLoadedConfig() {
        Path languageDataDir = (ConfigHandler.path != null && !ConfigHandler.path.isBlank())
                ? Paths.get(ConfigHandler.path)
                : (CoreProtect.getInstance() != null && CoreProtect.getInstance().getDataFolder() != null
                        ? CoreProtect.getInstance().getDataFolder().toPath()
                        : Paths.get("."));
        LanguageService.loadLocal(languageDataDir, Config.getGlobal().LANGUAGE, null);

        Config global = Config.getGlobal();
        String validatedPrefix = global.validatedTablePrefix().raw();
        if (global.hasOption("database-type")) {
            String rawDatabaseType = global.getRawOption("database-type");
            String databaseTypeValue = (rawDatabaseType != null && rawDatabaseType.isBlank()) ? rawDatabaseType : global.DATABASE_TYPE;
            ConfigHandler.databaseType = DatabaseType.parse(databaseTypeValue, global.MYSQL);
            if (global.hasOption("use-mysql") && global.MYSQL != ConfigHandler.databaseType.isMySQL()) {
                Chat.sendConsoleMessage(Color.YELLOW + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_TYPE_OVERRIDE));
            }
        }
        else {
            ConfigHandler.databaseType = global.MYSQL ? DatabaseType.MYSQL : DatabaseType.POSTGRESQL;
        }
        global.MYSQL = ConfigHandler.databaseType.isMySQL();

        ConfigHandler.host = global.MYSQL_HOST;
        ConfigHandler.port = global.MYSQL_PORT;
        ConfigHandler.database = global.MYSQL_DATABASE;
        ConfigHandler.username = global.MYSQL_USERNAME;
        ConfigHandler.password = global.MYSQL_PASSWORD;
        ConfigHandler.postgresHost = global.POSTGRES_HOST;
        ConfigHandler.postgresPort = global.POSTGRES_PORT;
        ConfigHandler.postgresDatabase = global.POSTGRES_DATABASE;
        ConfigHandler.postgresSchema = global.POSTGRES_SCHEMA;
        ConfigHandler.postgresUsername = global.POSTGRES_USERNAME;
        ConfigHandler.postgresPassword = global.POSTGRES_PASSWORD;
        ConfigHandler.postgresSslMode = global.POSTGRES_SSL_MODE;
        ConfigHandler.postgresAsyncCommit = global.POSTGRES_ASYNC_COMMIT;
        ConfigHandler.maximumPoolSize = global.MAXIMUM_POOL_SIZE;
        QueryGuard.alignWithReadPoolSize(readPoolMaximumSize());
        String previousPrefix = ConfigHandler.prefix;
        ConfigHandler.prefixConfig = validatedPrefix;
        ConfigHandler.prefix = validatedPrefix;
        if (!Objects.equals(previousPrefix, ConfigHandler.prefix)) {
            invalidateMappingCache(previousPrefix);
        }

        ConfigHandler.loadBlacklist(); // Load the blacklist file if it exists.
        File configFile = languageDataDir.resolve(ConfigFile.CONFIG).toFile();
        MemoryConfig memoryConfig = MemoryConfig.loadFromFile(configFile);
        MemoryConfig.setActive(memoryConfig);
        CacheHandler.applyMemoryConfig(memoryConfig);
        Database.applyMemoryConfig(memoryConfig);
        Consumer.applyMemoryConfig(memoryConfig);
        FarmControlEngine.reload(FarmControlConfig.loadFromFile(configFile));
    }

    private static void applyReloadSnapshot(ReloadSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        String previousPrefix = ConfigHandler.prefix;
        ConfigHandler.databaseType = snapshot.databaseType();
        ConfigHandler.host = snapshot.mysqlHost();
        ConfigHandler.port = snapshot.mysqlPort();
        ConfigHandler.database = snapshot.mysqlDatabase();
        ConfigHandler.username = snapshot.mysqlUsername();
        ConfigHandler.password = snapshot.mysqlPassword();
        ConfigHandler.postgresHost = snapshot.postgresHost();
        ConfigHandler.postgresPort = snapshot.postgresPort();
        ConfigHandler.postgresDatabase = snapshot.postgresDatabase();
        ConfigHandler.postgresSchema = snapshot.postgresSchema();
        ConfigHandler.postgresUsername = snapshot.postgresUsername();
        ConfigHandler.postgresPassword = snapshot.postgresPassword();
        ConfigHandler.postgresSslMode = snapshot.postgresSslMode();
        ConfigHandler.maximumPoolSize = snapshot.maximumPoolSize();
        ConfigHandler.prefixConfig = snapshot.tablePrefix();
        ConfigHandler.prefix = snapshot.tablePrefix();
        if (!Objects.equals(previousPrefix, ConfigHandler.prefix)) {
            invalidateMappingCache(previousPrefix);
        }

        Config global = Config.getGlobal();
        if (global != null) {
            if (snapshot.databaseType() != null) {
                global.DATABASE_TYPE = snapshot.databaseType().getConfigKey();
                global.MYSQL = snapshot.databaseType().isMySQL();
            }
            global.MYSQL_HOST = snapshot.mysqlHost();
            global.MYSQL_PORT = snapshot.mysqlPort();
            global.MYSQL_DATABASE = snapshot.mysqlDatabase();
            global.MYSQL_USERNAME = snapshot.mysqlUsername();
            global.MYSQL_PASSWORD = snapshot.mysqlPassword();
            global.ENABLE_SSL = snapshot.mysqlUseSsl();
            global.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL = snapshot.mysqlAllowPublicKeyRetrieval();
            global.POSTGRES_HOST = snapshot.postgresHost();
            global.POSTGRES_PORT = snapshot.postgresPort();
            global.POSTGRES_DATABASE = snapshot.postgresDatabase();
            global.POSTGRES_SCHEMA = snapshot.postgresSchema();
            global.POSTGRES_USERNAME = snapshot.postgresUsername();
            global.POSTGRES_PASSWORD = snapshot.postgresPassword();
            global.POSTGRES_SSL_MODE = snapshot.postgresSslMode();
            global.MAXIMUM_POOL_SIZE = snapshot.maximumPoolSize();
            global.PREFIX = snapshot.tablePrefix();
            global.DATABASE_LOCK = snapshot.databaseLockEnabled();
        }
    }

    public static Path resolveDatabasePath(String file) {
        if (file == null || file.isBlank()) {
            throw new IllegalArgumentException("Database path cannot be null or empty");
        }
        Path candidate = Paths.get(file);
        if (candidate.isAbsolute()) {
            return candidate.toAbsolutePath().normalize();
        }
        if (ConfigHandler.path == null || ConfigHandler.path.isBlank()) {
            return candidate.toAbsolutePath().normalize();
        }
        return Paths.get(ConfigHandler.path).resolve(candidate).toAbsolutePath().normalize();
    }

    public static void loadDatabase() {
        loadDatabase(false, true);
    }

    private static boolean loadDatabase(boolean startup, boolean createIndexes) {
        if (Consumer.storageClosePending()) return false;
        ConfigHandler.databaseReachable = false;
        Database.closeConnection();
        try {
            if (!initializeDatabase(startup, createIndexes)) {
                ConfigHandler.databaseReachable = false;
                return false;
            }
            if (Database.hasIncompleteMigrationMarker()) {
                throw new IllegalStateException("Database contains an incomplete HyperProtect migration and cannot be activated");
            }
            ConfigHandler.databaseReachable = true;
            return true;
        }
        catch (Exception exception) {
            Database.closeConnection();
            ConfigHandler.databaseReachable = false;
            if (isIncompleteMigrationException(exception)) {
                throw new IllegalStateException("Database contains an incomplete HyperProtect migration and cannot be activated", exception);
            }
            if (exception instanceof RuntimeException) {
                throw (RuntimeException) exception;
            }
            throw new IllegalStateException("Failed to initialize database", exception);
        }
    }

    public static String mysqlJdbcUrl() {
        return mysqlJdbcUrl(host, port, database);
    }

    public static String mysqlJdbcUrl(String host, int port, String database) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("MySQL port must be between 1 and 65535");
        }
        if (database == null || database.isBlank() || database.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("MySQL database must be nonempty and cannot contain NUL characters");
        }
        String formattedHost = formatMysqlHost(host);
        String encodedDatabase = URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:mysql://" + formattedHost + ":" + port + "/" + encodedDatabase;
    }

    private static String formatMysqlHost(String host) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
            }
        }
        if (host.indexOf(':') >= 0 || host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
            String ipv6Literal;
            if (host.startsWith("[") && host.endsWith("]")) {
                ipv6Literal = host.substring(1, host.length() - 1);
            }
            else if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
                throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
            }
            else {
                ipv6Literal = host;
            }
            if (ipv6Literal.isEmpty() || ipv6Literal.indexOf(':') < 0) {
                throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
            }
            for (int i = 0; i < ipv6Literal.length(); i++) {
                char c = ipv6Literal.charAt(i);
                if (c == '[' || c == ']' || c == '?' || c == '#' || c == '/' || c == '\\' || c == '@' || c == ',' || c == '(' || c == ')') {
                    throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
                }
            }
            try {
                String bracketed = "[" + ipv6Literal + "]";
                URI endpoint = new URI("mysql", null, bracketed, 3306, null, null, null);
                if (!bracketed.equals(endpoint.getHost())) {
                    throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
                }
                return bracketed;
            }
            catch (URISyntaxException exception) {
                throw new IllegalArgumentException("MySQL host must be a hostname or IP address", exception);
            }
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '?' || c == '#' || c == '/' || c == '\\' || c == '@' || c == ':' || c == ',' || c == '(' || c == ')' || c == '[' || c == ']' || c == '%') {
                throw new IllegalArgumentException("MySQL host must be a hostname or IP address");
            }
        }
        return host;
    }

    public static Properties mysqlConnectionProperties() {
        Config global = Config.getGlobal();
        Properties properties = new Properties();
        properties.setProperty("characterEncoding", "UTF-8");
        properties.setProperty("connectionCollation", "utf8mb4_unicode_ci");
        properties.setProperty("allowLoadLocalInfile", "false");
        properties.setProperty("allowUrlInLocalInfile", "false");
        properties.setProperty("autoDeserialize", "false");
        properties.setProperty("connectTimeout", "10000");
        properties.setProperty("allowPublicKeyRetrieval",
                Boolean.toString(global != null && global.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL));
        if (global != null && global.ENABLE_SSL) {
            properties.setProperty("useSSL", "true");
        }
        else {
            properties.setProperty("sslMode", "PREFERRED");
        }
        return properties;
    }

    public static int mysqlHikariMaximumPoolSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        Config global = Config.getGlobal();
        boolean lockEnabled = global == null || global.DATABASE_LOCK;
        if (lockEnabled && configured >= 2) {
            return configured - 1;
        }
        return configured;
    }

    public static final long HIKARI_MAX_LIFETIME_MS = 1_200_000L; // 20 minutes (15-25 min optimal window)
    public static final long HIKARI_KEEPALIVE_MS = 300_000L; // 5 minutes
    /** Server-side read statement_timeout (35s): unblocks #summary (30s JDBC queryTimeout) while normal lookups enforce 15s via QueryGuard. */
    public static final int READ_STATEMENT_TIMEOUT_MS = 35_000;
    public static final int READ_LOCK_TIMEOUT_MS = 5_000;
    public static final int READ_IDLE_IN_TX_TIMEOUT_MS = 30_000;
    /** PG read socketTimeout (seconds): strictly greater than statement_timeout (+10s headroom) so PG aborts cleanly server-side. */
    public static final int READ_SOCKET_TIMEOUT_SECONDS = ((READ_STATEMENT_TIMEOUT_MS + 999) / 1000) + 10;
    public static final int WRITE_IDLE_IN_TX_TIMEOUT_MS = 60_000;
    public static final int PG_PREPARED_STATEMENT_CACHE_QUERIES = 512;
    public static final int PG_PREPARED_STATEMENT_CACHE_SIZE_MIB = 16;

    public static int writePoolMaximumSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        if (configured <= 2) {
            return configured;
        }
        return Math.max(2, Math.min(4, configured / 2));
    }

    public static int readPoolMaximumSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        int writeSize = writePoolMaximumSize();
        return Math.max(2, configured - writeSize);
    }

    public static HikariConfig createMysqlHikariConfig() {
        HikariConfig config = new HikariConfig();
        configureMysqlDriver(config);

        config.setPoolName("HyperProtect-MySQL-Write");
        config.setJdbcUrl(mysqlJdbcUrl());
        config.setUsername(ConfigHandler.username);
        config.setPassword(getMysqlPassword());
        config.setMaximumPoolSize(Math.max(1, mysqlHikariMaximumPoolSize() - mysqlReadPoolSize()));
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(HIKARI_KEEPALIVE_MS);
        config.setDataSourceProperties(mysqlConnectionProperties());
        applyMysqlPerformanceProperties(config);
        return config;
    }

    private static int mysqlReadPoolSize() {
        return Math.min(readPoolMaximumSize(), Math.max(0, mysqlHikariMaximumPoolSize() - 1));
    }

    public static HikariConfig createMysqlReadOnlyHikariConfig() {
        HikariConfig config = new HikariConfig();
        configureMysqlDriver(config);

        config.setPoolName("HyperProtect-MySQL-Read");
        config.setJdbcUrl(mysqlJdbcUrl());
        config.setUsername(ConfigHandler.username);
        config.setPassword(getMysqlPassword());
        config.setReadOnly(true);
        config.setMaximumPoolSize(Math.max(1, mysqlReadPoolSize()));
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(HIKARI_KEEPALIVE_MS);
        Properties props = mysqlConnectionProperties();
        props.setProperty("socketTimeout", Integer.toString(READ_STATEMENT_TIMEOUT_MS));
        props.setProperty("sessionVariables", "max_execution_time=" + READ_STATEMENT_TIMEOUT_MS + ",lock_wait_timeout=" + (READ_LOCK_TIMEOUT_MS / 1000));
        config.setDataSourceProperties(props);
        applyMysqlPerformanceProperties(config);
        return config;
    }

    private static void configureMysqlDriver(HikariConfig config) {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        }
        catch (Exception e) {
            config.setDriverClassName("com.mysql.jdbc.Driver");
        }
    }

    private static void applyMysqlPerformanceProperties(HikariConfig config) {
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        config.addDataSourceProperty("useServerPrepStmts", "true");
        config.addDataSourceProperty("useLocalSessionState", "true");
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        config.addDataSourceProperty("cacheServerConfiguration", "true");
        config.addDataSourceProperty("maintainTimeStats", "false");
    }

    public static String postgresJdbcUrl() {
        return postgresJdbcUrl(postgresHost, postgresPort, postgresDatabase);
    }

    public static String postgresJdbcUrl(String host, int port, String database) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("PostgreSQL port must be between 1 and 65535");
        }
        if (database == null || database.isBlank() || database.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("PostgreSQL database must be nonempty and cannot contain NUL characters");
        }
        String formattedHost = formatMysqlHost(host);
        String encodedDatabase = URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:postgresql://" + formattedHost + ":" + port + "/" + encodedDatabase;
    }

    public static Properties postgresConnectionProperties() {
        Properties properties = new Properties();
        if (postgresUsername != null) {
            properties.setProperty("user", postgresUsername);
        }
        String resolvedPassword = getPostgresPassword();
        if (resolvedPassword != null && !resolvedPassword.isEmpty()) {
            properties.setProperty("password", resolvedPassword);
        }
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("reWriteBatchedInserts", "true");
        properties.setProperty("preparedStatementCacheQueries", Integer.toString(PG_PREPARED_STATEMENT_CACHE_QUERIES));
        properties.setProperty("preparedStatementCacheSizeMiB", Integer.toString(PG_PREPARED_STATEMENT_CACHE_SIZE_MIB));
        properties.setProperty("ApplicationName", "HyperProtect");
        if (postgresSslMode != null && !postgresSslMode.isBlank()) {
            properties.setProperty("sslmode", postgresSslMode.strip());
        }
        if (postgresSchema != null && !postgresSchema.isBlank()) {
            properties.setProperty("currentSchema", postgresSchema.strip());
        }
        return properties;
    }

    public static String buildPostgresWriteOptions(boolean asyncCommit) {
        StringBuilder options = new StringBuilder();
        options.append("-c idle_in_transaction_session_timeout=").append(WRITE_IDLE_IN_TX_TIMEOUT_MS);
        if (asyncCommit) {
            options.append(" -c synchronous_commit=off");
        }
        return options.toString();
    }

    public static String buildPostgresReadOnlyOptions(DatabaseType mode) {
        StringBuilder options = new StringBuilder();
        options.append("-c jit=off")
                .append(" -c plan_cache_mode=force_custom_plan")
                .append(" -c statement_timeout=").append(READ_STATEMENT_TIMEOUT_MS)
                .append(" -c lock_timeout=").append(READ_LOCK_TIMEOUT_MS)
                .append(" -c idle_in_transaction_session_timeout=").append(READ_IDLE_IN_TX_TIMEOUT_MS);
        if (mode == DatabaseType.POSTGRESQL_TIMESCALEDB) {
            options.append(" -c timescaledb.enable_chunk_skipping=on");
        }
        return options.toString();
    }

    public static String buildPostgresMaintenanceOptions(DatabaseType mode) {
        StringBuilder options = new StringBuilder();
        options.append("-c jit=off")
                .append(" -c plan_cache_mode=force_custom_plan")
                .append(" -c statement_timeout=0");
        if (mode == DatabaseType.POSTGRESQL_TIMESCALEDB) {
            options.append(" -c timescaledb.enable_chunk_skipping=on");
        }
        return options.toString();
    }

    public static Properties postgresMaintenanceProperties() {
        return postgresMaintenanceProperties(ConfigHandler.databaseType);
    }

    public static Properties postgresMaintenanceProperties(DatabaseType mode) {
        Properties properties = postgresConnectionProperties();
        properties.setProperty("ApplicationName", "HyperProtect-Maintenance");
        properties.setProperty("socketTimeout", "0");
        properties.setProperty("options", buildPostgresMaintenanceOptions(mode));
        return properties;
    }

    public static boolean isUnrecognizedPostgresGucError(Throwable failure) {
        return Throwables.anyMatch(failure, current -> {
            if (current instanceof SQLException sqlException && "42704".equals(sqlException.getSQLState())) {
                return true;
            }
            String message = current.getMessage();
            return message != null && message.toLowerCase(Locale.ROOT).contains("unrecognized configuration parameter");
        });
    }

    public static HikariConfig createPostgresHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setDriverClassName(org.postgresql.Driver.class.getName());
        config.setPoolName("HyperProtect-PostgreSQL-Write");
        config.setJdbcUrl(postgresJdbcUrl());
        config.setUsername(ConfigHandler.postgresUsername);
        config.setPassword(getPostgresPassword());
        config.setMaximumPoolSize(writePoolMaximumSize());
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(HIKARI_KEEPALIVE_MS);
        Properties props = postgresConnectionProperties();
        props.remove("user");
        props.remove("password");
        props.setProperty("ApplicationName", "HyperProtect-Write");
        props.setProperty("options", buildPostgresWriteOptions(postgresAsyncCommit));
        config.setDataSourceProperties(props);
        return config;
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig() {
        return createPostgresReadOnlyHikariConfig(ConfigHandler.databaseType);
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig(DatabaseType mode) {
        HikariConfig config = new HikariConfig();
        config.setDriverClassName(org.postgresql.Driver.class.getName());
        config.setPoolName("HyperProtect-PostgreSQL-Read");
        config.setJdbcUrl(postgresJdbcUrl());
        config.setUsername(ConfigHandler.postgresUsername);
        config.setPassword(getPostgresPassword());
        config.setReadOnly(true);
        config.setMaximumPoolSize(readPoolMaximumSize());
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(HIKARI_KEEPALIVE_MS);
        Properties props = postgresConnectionProperties();
        props.remove("user");
        props.remove("password");
        props.setProperty("ApplicationName", "HyperProtect-Read");
        props.setProperty("socketTimeout", Integer.toString(READ_SOCKET_TIMEOUT_SECONDS));
        props.setProperty("cancelSignalTimeout", "5");
        props.setProperty("options", buildPostgresReadOnlyOptions(mode));
        config.setDataSourceProperties(props);
        return config;
    }

    public static void clearReadOnlyPoolMode() {
        postgresReadOnlyPoolMode = null;
    }

    /**
     * Reconfigures the PostgreSQL read-only Hikari pool after {@code PostgresSchema.initialize(...)} resolves
     * {@code effectiveMode}. Initial pool bootstrap uses native PG17-safe options so a missing TimescaleDB
     * extension never crashes startup; once TimescaleDB is confirmed, this swaps in a pool with
     * {@code timescaledb.enable_chunk_skipping=on} (falling back cleanly if the server runs TimescaleDB &lt; 2.17.1).
     */
    public static synchronized void reconfigurePostgresReadOnlyPoolIfNeeded(DatabaseType effectiveMode) {
        if (effectiveMode == null || !effectiveMode.isPostgreSQL()) {
            return;
        }
        HikariDataSource current = ConfigHandler.readOnlyHikariDataSource;
        if (current == null || current.isClosed()) {
            return;
        }
        if (postgresReadOnlyPoolMode == effectiveMode) {
            return;
        }
        HikariDataSource replacement;
        try {
            replacement = new HikariDataSource(createPostgresReadOnlyHikariConfig(effectiveMode));
        }
        catch (RuntimeException e) {
            if (effectiveMode == DatabaseType.POSTGRESQL_TIMESCALEDB && isUnrecognizedPostgresGucError(e)) {
                java.util.logging.Logger.getLogger("HyperProtect").warning(
                        "TimescaleDB server does not recognize timescaledb.enable_chunk_skipping; keeping standard PG read pool options.");
                postgresReadOnlyPoolMode = DatabaseType.POSTGRESQL;
                return;
            }
            throw e;
        }
        ConfigHandler.readOnlyHikariDataSource = replacement;
        postgresReadOnlyPoolMode = effectiveMode;
        try {
            current.close();
        }
        catch (Exception closeError) {
            ErrorReporter.report(closeError);
        }
    }

    private static boolean initializeDatabase(boolean startup) throws SQLException {
        return initializeDatabase(startup, true);
    }

    private static boolean initializeDatabase(boolean startup, boolean createIndexes) throws SQLException {
        QueryGuard.alignWithReadPoolSize(readPoolMaximumSize());
        if (ConfigHandler.databaseType.isMySQL()) {
            ConfigHandler.hikariDataSource = new HikariDataSource(createMysqlHikariConfig());
            ConfigHandler.readOnlyHikariDataSource = mysqlReadPoolSize() == 0 ? null : new HikariDataSource(createMysqlReadOnlyHikariConfig());
            postgresReadOnlyPoolMode = null;
        }
        else {
            ConfigHandler.hikariDataSource = new HikariDataSource(createPostgresHikariConfig());
            // Start with native PG17-safe read pool options until PostgresSchema.initialize confirms TimescaleDB.
            ConfigHandler.readOnlyHikariDataSource = new HikariDataSource(createPostgresReadOnlyHikariConfig(DatabaseType.POSTGRESQL));
            postgresReadOnlyPoolMode = DatabaseType.POSTGRESQL;
        }
        return initializeSchema(startup, createIndexes);
    }

    private static boolean initializeSchema(boolean startup) throws SQLException {
        return initializeSchema(startup, true);
    }

    private static boolean initializeSchema(boolean startup, boolean createIndexes) throws SQLException {
        boolean lockManagedByRelationalLease = !Database.isMigrationLeaseActive();
        boolean needsPostSchemaClaim = false;
        boolean lockEnabled = Config.getGlobal().DATABASE_LOCK;
        boolean fallbackToLegacyCheck = false;

        if (lockManagedByRelationalLease) {
            try {
                Database.LockClaimOutcome outcome = Database.claimRelationalDatabaseLock(lockEnabled, null, startup);
                if (outcome == null) {
                    fallbackToLegacyCheck = true;
                }
            }
            catch (RelationalDatabaseLock.DatabaseMigrationIncompleteException incompleteException) {
                throw incompleteException;
            }
            catch (RelationalDatabaseLock.DatabaseLockClaimException claimException) {
                if (startup) {
                    return false;
                }
                throw claimException;
            }
            catch (RelationalDatabaseLock.DatabaseLockMissingRowException missingRowException) {
                needsPostSchemaClaim = lockEnabled;
            }
            catch (SQLException exception) {
                if (isMissingDatabaseLockTable(exception)) {
                    needsPostSchemaClaim = lockEnabled;
                }
                else if (startup) {
                    ErrorReporter.report(exception);
                    return false;
                }
                else {
                    throw exception;
                }
            }
        }

        if (fallbackToLegacyCheck && startup && lockEnabled) {
            try (Connection connection = Database.getConnection(true, 0)) {
                if (connection == null) {
                    return false;
                }
                try (Statement statement = connection.createStatement()) {
                    if (!checkDatabaseLock(statement, true)) {
                        return false;
                    }
                }
            }
        }

        if (createIndexes) {
            Database.createDatabaseTables(ConfigHandler.prefix, false, null, ConfigHandler.databaseType, false);
        }
        else {
            Database.createDatabaseTables(ConfigHandler.prefix, false, null, ConfigHandler.databaseType, false, false);
        }

        if (needsPostSchemaClaim && !Database.isMigrationLeaseActive()) {
            try {
                Database.claimRelationalDatabaseLock(true, null, startup);
            }
            catch (RelationalDatabaseLock.DatabaseLockClaimException claimException) {
                if (startup) {
                    return false;
                }
                throw claimException;
            }
        }
        if (lockManagedByRelationalLease) {
            Database.revalidateRelationalDatabaseLock();
        }
        return true;
    }

    public static void acquireRelationalLockAfterMigration(Long retainedTime) throws SQLException {
        if (ConfigHandler.databaseType == null || !Config.getGlobal().DATABASE_LOCK) {
            return;
        }
        Database.claimRelationalDatabaseLock(true, retainedTime, false);
    }

    private static boolean isIncompleteMigrationException(Throwable failure) {
        return Throwables.anyMatch(failure, RelationalDatabaseLock.DatabaseMigrationIncompleteException.class);
    }

    private static boolean isMissingDatabaseLockTable(Throwable exception) {
        return Throwables.anyMatch(exception, current -> {
            if (!(current instanceof SQLException)) {
                return false;
            }
            SQLException sqlException = (SQLException) current;
            if ((sqlException.getErrorCode() == 1146 && "42S02".equals(sqlException.getSQLState()))
                    || "42P01".equals(sqlException.getSQLState())) {
                return true;
            }
            String message = sqlException.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("no such table") || lower.contains("does not exist")) {
                    return true;
                }
            }
            return false;
        });
    }

    public static boolean loadMaterials(Statement statement) {
        return loadIdentifierCache(statement, ReferenceKind.MATERIAL);
    }

    public static boolean loadBlockdata(Statement statement) {
        return loadIdentifierCache(statement, ReferenceKind.BLOCK_DATA);
    }

    public static boolean loadArt(Statement statement) {
        return loadIdentifierCache(statement, ReferenceKind.ART);
    }

    public static boolean loadEntities(Statement statement) {
        return loadIdentifierCache(statement, ReferenceKind.ENTITY);
    }

    public static boolean loadTypes(Statement statement) {
        boolean loaded = loadMaterials(statement);
        loaded &= loadBlockdata(statement);
        loaded &= loadArt(statement);
        loaded &= loadEntities(statement);
        return loaded;
    }

    /**
     * Reloads an identifier cache when multi-server cache refresh is permitted.
     *
     * @param type
     *            The type of cache to reload
     * @param name
     *            The name to look up after reload
     * @return The ID if found after reload, or -1 if not found
     */
    public static synchronized int reloadAndGetId(CacheType type, String name) {
        if (type == null || name == null || databaseType == null) {
            return -1;
        }
        if (Config.getGlobal().DATABASE_LOCK || !canAccessReadDatabase() || !reloadIdentifierCache(type.kind)) {
            return -1;
        }
        IdentifierStore store = identifierStore(type.kind);
        Integer id = store.values.get().get(name);
        if (id == null) {
            id = lookupMappingCacheId(store, name);
        }
        if (id != null) {
            return id;
        }
        if (type == CacheType.BLOCKDATA && Database.hasConnection()) {
            return findAndCacheRelationalBlockDataId(store, name);
        }
        return -1;
    }

    public static DatabaseMappingCache mappingCache() {
        return MAPPING_CACHE;
    }

    public static DatabaseMappingCache.TransactionStaging beginMappingTransaction() {
        return MAPPING_CACHE.beginTransaction();
    }

    public static void clearMappingCache() {
        MAPPING_CACHE.clear();
        BlockUtils.invalidateBlockDataCache();
    }

    public static void invalidateMappingCache(String targetPrefix) {
        MAPPING_CACHE.invalidate(targetPrefix);
        if (targetPrefix == null || Objects.equals(targetPrefix, ConfigHandler.prefix)) {
            BlockUtils.invalidateBlockDataCache();
        }
    }

    public static boolean isMappingTransactionActive() {
        Deque<ActiveMappingTransaction> stack = ACTIVE_MAPPING_TRANSACTIONS.get();
        return stack != null && !stack.isEmpty();
    }

    public static boolean hasStagedBlockDataOrMaterialInActiveTransaction() {
        ActiveMappingTransaction activeTx = currentMappingTransaction();
        if (activeTx == null) {
            return false;
        }
        return activeTx.hasStagedBlockDataOrMaterial();
    }

    public static synchronized ActiveMappingTransaction pushMappingTransaction(
            RelationalConsumerWriteBatch batch,
            DatabaseMappingCache.TransactionStaging staging,
            Connection connection,
            DatabaseType txDatabaseType,
            List<StagedMappingEntry> stagedEntries,
            EnumMap<ReferenceKind, Integer> stagedMaxima) {
        ActiveMappingTransaction tx = new ActiveMappingTransaction(batch, staging, connection, txDatabaseType, stagedEntries, stagedMaxima);
        Deque<ActiveMappingTransaction> stack = ACTIVE_MAPPING_TRANSACTIONS.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            ACTIVE_MAPPING_TRANSACTIONS.set(stack);
        }
        stack.push(tx);
        OPEN_MAPPING_TRANSACTIONS.add(tx);
        return tx;
    }

    public static synchronized void popMappingTransaction(ActiveMappingTransaction expected) {
        popMappingTransaction(expected, false);
    }

    public static synchronized void popMappingTransaction(ActiveMappingTransaction expected, boolean committed) {
        Deque<ActiveMappingTransaction> stack = ACTIVE_MAPPING_TRANSACTIONS.get();
        if (stack != null && !stack.isEmpty()) {
            if (expected == null || stack.peek() == expected) {
                stack.pop();
            }
            else {
                stack.remove(expected);
            }
            if (stack.isEmpty()) {
                ACTIVE_MAPPING_TRANSACTIONS.remove();
            }
        }
        if (expected != null) {
            OPEN_MAPPING_TRANSACTIONS.remove(expected);
            if (!committed) {
                for (Map.Entry<ReferenceKind, Integer> entry : expected.stagedMaxima.entrySet()) {
                    Integer allocated = entry.getValue();
                    if (allocated != null && allocated.intValue() > 0) {
                        int floor = maxOpenStagedMaximum(entry.getKey());
                        identifierStore(entry.getKey()).releaseTailReservation(allocated.intValue(), floor);
                    }
                }
            }
        }
    }

    public static synchronized void rollbackMappingSavepoint(
            ActiveMappingTransaction tx,
            EnumMap<ReferenceKind, Integer> previousStagedMaxima,
            EnumMap<ReferenceKind, Integer> currentStagedMaxima) {
        if (tx == null || currentStagedMaxima == null) {
            return;
        }
        tx.reservations.forEach((kind, byName) -> byName.entrySet().removeIf(entry ->
                !entry.getValue().equals(tx.stagedId(identifierStore(kind), entry.getKey()))));
        EnumMap<ReferenceKind, Integer> rolledBack = new EnumMap<>(currentStagedMaxima);
        currentStagedMaxima.clear();
        if (previousStagedMaxima != null) {
            currentStagedMaxima.putAll(previousStagedMaxima);
        }
        for (Map.Entry<ReferenceKind, Integer> entry : rolledBack.entrySet()) {
            ReferenceKind kind = entry.getKey();
            Integer allocated = entry.getValue();
            if (allocated == null || allocated.intValue() < 1) {
                continue;
            }
            int previous = previousStagedMaxima == null ? 0 : previousStagedMaxima.getOrDefault(kind, 0).intValue();
            if (allocated.intValue() > previous) {
                int floor = maxOpenStagedMaximum(kind);
                identifierStore(kind).releaseTailReservation(allocated.intValue(), floor);
            }
        }
    }

    private static int maxOpenStagedMaximum(ReferenceKind kind) {
        int max = 0;
        for (ActiveMappingTransaction tx : OPEN_MAPPING_TRANSACTIONS) {
            Integer staged = tx.stagedMaxima.get(kind);
            if (staged != null && staged.intValue() > max) {
                max = staged.intValue();
            }
        }
        return max;
    }

    private static ActiveMappingTransaction currentMappingTransaction() {
        Deque<ActiveMappingTransaction> stack = ACTIVE_MAPPING_TRANSACTIONS.get();
        return stack == null || stack.isEmpty() ? null : stack.peek();
    }

    public static synchronized void publishStagedReferences(List<StagedMappingEntry> stagedEntries, EnumMap<ReferenceKind, Integer> stagedMaxima) {
        if (stagedEntries != null) {
            for (StagedMappingEntry entry : stagedEntries) {
                if (entry.id < 1 || entry.value == null) {
                    continue;
                }
                IdentifierStore store = identifierStore(entry.kind);
                if (entry.kind == ReferenceKind.BLOCK_DATA) {
                    reconcileStagedBlockData(store, entry.id, entry.value, entry.reconciled);
                    continue;
                }
                Integer existingId = store.values.get().get(entry.value);
                String existingValue = store.reversed.get().get(entry.id);
                if ((existingId == null || existingId.intValue() == entry.id)
                        && (existingValue == null || entry.value.equals(existingValue))) {
                    store.store(entry.id, entry.value);
                }
            }
        }
        if (stagedMaxima != null) {
            for (Map.Entry<ReferenceKind, Integer> entry : stagedMaxima.entrySet()) {
                IdentifierStore store = identifierStore(entry.getKey());
                Integer maxId = entry.getValue();
                if (maxId != null) {
                    store.advanceCommittedMaximum(maxId.intValue());
                }
            }
        }
    }

    private static void reconcileStagedBlockData(IdentifierStore store, int id, String value, boolean reconciled) {
        Map<String, Integer> names = store.values.get();
        Map<Integer, String> identifiers = store.reversed.get();
        boolean ownsCache = store.ownsCache();
        String cachePrefix = ConfigHandler.prefix;
        Integer cachedPrevId = null;
        Integer cachedValuePrevId = null;
        String cachedExistingValue = null;
        if (ownsCache) {
            String dataHash = DatabaseMappingCache.sha256Hex(value);
            cachedPrevId = MAPPING_CACHE.dataId(cachePrefix, store.table, dataHash);
            cachedValuePrevId = MAPPING_CACHE.dataValueId(cachePrefix, store.table, value);
            cachedExistingValue = MAPPING_CACHE.dataValue(cachePrefix, store.table, id);
        }

        boolean invalidateEncodedCache = reconciled;
        Integer existingId = names.get(value);
        if ((existingId != null && existingId.intValue() != id)
                || (cachedPrevId != null && cachedPrevId.intValue() != id)
                || (cachedValuePrevId != null && cachedValuePrevId.intValue() != id)) {
            invalidateEncodedCache = true;
        }
        synchronized (identifiers) {
            invalidateEncodedCache |= removeStaleReverseBlockData(identifiers, existingId, id, value);
            invalidateEncodedCache |= removeStaleReverseBlockData(identifiers, cachedPrevId, id, value);
            invalidateEncodedCache |= removeStaleReverseBlockData(identifiers, cachedValuePrevId, id, value);
            if (identifiers instanceof ReverseIndexedLruMap) {
                @SuppressWarnings("unchecked")
                ReverseIndexedLruMap<Integer, String> trackedIdentifiers = (ReverseIndexedLruMap<Integer, String>) identifiers;
                for (Integer staleId : trackedIdentifiers.keysForValue(value)) {
                    invalidateEncodedCache |= removeStaleReverseBlockData(identifiers, staleId, id, value);
                }
            }

            String existingValue = identifiers.get(id);
            if (existingValue != null && !value.equals(existingValue)) {
                invalidateEncodedCache = true;
                if (Integer.valueOf(id).equals(names.get(existingValue))) {
                    names.remove(existingValue);
                }
            }
            if (cachedExistingValue != null && !value.equals(cachedExistingValue)) {
                invalidateEncodedCache = true;
                if (!cachedExistingValue.equals(existingValue) && Integer.valueOf(id).equals(names.get(cachedExistingValue))) {
                    names.remove(cachedExistingValue);
                }
            }
            if (names instanceof ReverseIndexedLruMap) {
                @SuppressWarnings("unchecked")
                ReverseIndexedLruMap<String, Integer> trackedNames = (ReverseIndexedLruMap<String, Integer>) names;
                Integer boxedId = Integer.valueOf(id);
                for (String staleValue : trackedNames.keysForValue(boxedId)) {
                    if (!value.equals(staleValue)) {
                        invalidateEncodedCache = true;
                        if (boxedId.equals(names.get(staleValue))) {
                            names.remove(staleValue);
                        }
                    }
                }
            }

            names.put(value, id);
            identifiers.put(id, value);
            store.advanceCommittedMaximum(id);
            if (ownsCache) {
                cacheInMappingCache(ReferenceKind.BLOCK_DATA, store.table, id, value);
            }
        }
        if (invalidateEncodedCache) {
            BlockUtils.invalidateBlockDataCache();
        }
    }

    private static boolean removeStaleReverseBlockData(Map<Integer, String> identifiers, Integer candidateId, int currentId, String value) {
        if (candidateId != null && candidateId.intValue() != currentId && value.equals(identifiers.get(candidateId))) {
            identifiers.remove(candidateId);
            return true;
        }
        return false;
    }

    private static void cacheInMappingCache(ReferenceKind kind, String table, int id, String value) {
        if (id <= 0 || value == null) {
            return;
        }
        if (kind == ReferenceKind.BLOCK_DATA) {
            MAPPING_CACHE.putData(ConfigHandler.prefix, table, id, value);
        }
        else {
            MAPPING_CACHE.put(ConfigHandler.prefix, table, value, id);
        }
    }

    private static Integer lookupMappingCacheId(IdentifierStore store, String value) {
        if (value == null || !store.ownsCache()) {
            return null;
        }
        if (store.kind == ReferenceKind.BLOCK_DATA) {
            String hash = DatabaseMappingCache.sha256Hex(value);
            Integer id = MAPPING_CACHE.dataId(ConfigHandler.prefix, store.table, hash);
            if (id != null) {
                String cachedValue = MAPPING_CACHE.dataValue(ConfigHandler.prefix, store.table, id.intValue());
                if (cachedValue == null || value.equals(cachedValue)) {
                    return id;
                }
            }
            return null;
        }
        return MAPPING_CACHE.id(ConfigHandler.prefix, store.table, value);
    }

    private static String lookupMappingCacheValue(IdentifierStore store, int id) {
        if (id < 1 || !store.ownsCache()) {
            return null;
        }
        if (store.kind == ReferenceKind.BLOCK_DATA) {
            return MAPPING_CACHE.dataValue(ConfigHandler.prefix, store.table, id);
        }
        return MAPPING_CACHE.name(ConfigHandler.prefix, store.table, id);
    }

    public static final class StagedMappingEntry {

        private final ReferenceKind kind;
        private final int id;
        private final String value;
        private final boolean reconciled;

        public StagedMappingEntry(ReferenceKind kind, int id, String value) {
            this(kind, id, value, false);
        }

        public StagedMappingEntry(ReferenceKind kind, int id, String value, boolean reconciled) {
            this.kind = kind;
            this.id = id;
            this.value = value;
            this.reconciled = reconciled;
        }
    }

    public static final class ActiveMappingTransaction {

        // Allocation identities, not committed cache entries. Access under ConfigHandler.class only.
        private final EnumMap<ReferenceKind, Map<String, Integer>> reservations = new EnumMap<>(ReferenceKind.class);
        private final RelationalConsumerWriteBatch batch;
        private final DatabaseMappingCache.TransactionStaging staging;
        private final Connection connection;
        private final DatabaseType databaseType;
        private final List<StagedMappingEntry> stagedEntries;
        private final EnumMap<ReferenceKind, Integer> stagedMaxima;

        private ActiveMappingTransaction(
                RelationalConsumerWriteBatch batch,
                DatabaseMappingCache.TransactionStaging staging,
                Connection connection,
                DatabaseType databaseType,
                List<StagedMappingEntry> stagedEntries,
                EnumMap<ReferenceKind, Integer> stagedMaxima) {
            this.batch = batch;
            this.staging = staging;
            this.connection = connection;
            this.databaseType = databaseType;
            this.stagedEntries = stagedEntries;
            this.stagedMaxima = stagedMaxima;
        }

        private int nextId(IdentifierStore store) {
            int stagedMax = stagedMaxima.getOrDefault(store.kind, 0).intValue();
            int next = store.reserveNextId(stagedMax);
            stagedMaxima.put(store.kind, next);
            return next;
        }

        private void observeId(ReferenceKind kind, int id) {
            if (id > 0) {
                stagedMaxima.merge(kind, id, Math::max);
            }
        }

        private Integer stagedId(IdentifierStore store, String value) {
            if (value == null) {
                return null;
            }
            if (!store.ownsCache()) {
                for (int index = stagedEntries.size() - 1; index >= 0; index--) {
                    StagedMappingEntry entry = stagedEntries.get(index);
                    if (entry.kind == store.kind && value.equals(entry.value)) {
                        return entry.id;
                    }
                }
                return null;
            }
            if (store.kind == ReferenceKind.BLOCK_DATA) {
                String hash = DatabaseMappingCache.sha256Hex(value);
                Integer id = staging.dataId(ConfigHandler.prefix, store.table, hash);
                if (id != null) {
                    String stagedValue = staging.dataValue(ConfigHandler.prefix, store.table, id.intValue());
                    if (stagedValue == null || value.equals(stagedValue)) {
                        return id;
                    }
                }
                return null;
            }
            return staging.id(ConfigHandler.prefix, store.table, value);
        }

        private String stagedValue(IdentifierStore store, int id) {
            if (id < 1) {
                return null;
            }
            if (!store.ownsCache()) {
                for (int index = stagedEntries.size() - 1; index >= 0; index--) {
                    StagedMappingEntry entry = stagedEntries.get(index);
                    if (entry.kind == store.kind && entry.id == id) {
                        return entry.value;
                    }
                }
                return null;
            }
            if (store.kind == ReferenceKind.BLOCK_DATA) {
                return staging.dataValue(ConfigHandler.prefix, store.table, id);
            }
            return staging.name(ConfigHandler.prefix, store.table, id);
        }

        private void stageData(String table, String dataHash, int id, String value) {
            staging.putData(ConfigHandler.prefix, table, dataHash, id, value);
            stagedEntries.add(new StagedMappingEntry(ReferenceKind.BLOCK_DATA, id, value));
        }

        private boolean hasStagedBlockDataOrMaterial() {
            return !stagedEntries.isEmpty()
                    || stagedMaxima.containsKey(ReferenceKind.BLOCK_DATA)
                    || stagedMaxima.containsKey(ReferenceKind.MATERIAL);
        }
    }

    public static int resolveIdentifierId(CacheType type, String value, boolean create) {
        IdentifierStore store = identifierStore(type.kind);
        ActiveMappingTransaction activeTx = currentMappingTransaction();
        if (activeTx != null) {
            Integer staged = activeTx.stagedId(store, value);
            if (staged != null) {
                return staged;
            }
        }
        Integer cached = store.values.get().get(value);
        if (cached == null) {
            cached = lookupMappingCacheId(store, value);
        }
        if (cached != null) {
            return cached;
        }
        if (databaseType == null) {
            return -1;
        }
        boolean scopedWrite = activeTx != null
                || Process.isConsumerWriteFailurePropagationActive()
                || Consumer.isConsumerThread()
                || Consumer.isWriteLockedByCurrentThread();
        if (create && !scopedWrite) {
            if (CoreProtectRuntime.hasBoundActiveRuntime() && !CoreProtectRuntime.active().canAllocateInMemoryIdentifier()) {
                return -1;
            }
            if (Consumer.isDatabaseReloadBlocked() || Consumer.isDatabaseReloadRunning() || Consumer.isDatabaseReloadPaused()) {
                return -1;
            }
        }
        return resolveMissingIdentifierId(store, value, create);
    }

    private static boolean isScopedIdentifierWriteContext() {
        return currentMappingTransaction() != null
                || Process.isConsumerWriteFailurePropagationActive()
                || Consumer.isConsumerThread()
                || Consumer.isWriteLockedByCurrentThread();
    }

    private static boolean canAccessReadDatabase() {
        return isScopedIdentifierWriteContext()
                || (!Consumer.isDatabaseReloadBlocked() && CoreProtectRuntime.canAcquireActiveUnscopedRead());
    }

    private static IdentifierReadSession openIdentifierReadConnection(boolean checkLock, int maxRetries) throws SQLException {
        boolean scopedWrite = isScopedIdentifierWriteContext();
        if (!scopedWrite && (Consumer.isDatabaseReloadBlocked() || !CoreProtectRuntime.canAcquireActiveUnscopedRead())) {
            return null;
        }
        boolean locked = false;
        if (!scopedWrite) {
            if (!Consumer.tryLockDatabaseAccess()) {
                return null;
            }
            locked = true;
        }
        boolean transferLock = false;
        try {
            Connection raw = maxRetries < 0
                    ? Database.getConnection(checkLock)
                    : Database.getConnection(checkLock, maxRetries);
            if (raw == null) {
                return null;
            }
            Connection connection = scopedWrite ? raw : CoreProtectRuntime.acquirePostOpenReadConnection(raw);
            if (connection == null) {
                return null;
            }
            transferLock = true;
            return new IdentifierReadSession(connection, locked);
        }
        finally {
            if (locked && !transferLock) {
                Consumer.unlockDatabaseAccess();
            }
        }
    }

    private static int findAndCacheRelationalBlockDataId(IdentifierStore store, String value) {
        try (IdentifierReadSession read = openIdentifierReadConnection(true, 0)) {
            if (read != null && read.connection != null) {
                Integer existingId = Database.findBlockDataId(
                        read.connection, ConfigHandler.prefix, DatabaseMappingCache.sha256Hex(value), value);
                if (existingId != null && existingId.intValue() > 0) {
                    store.store(existingId.intValue(), value);
                    return existingId.intValue();
                }
            }
        }
        catch (Exception exception) {
            if (!isMissingDatabaseLockTable(exception)) {
                ErrorReporter.report(exception);
            }
        }
        return -1;
    }

    private static final class IdentifierReadSession implements AutoCloseable {

        private final Connection connection;
        private final boolean unlockConsumerAccess;

        private IdentifierReadSession(Connection connection, boolean unlockConsumerAccess) {
            this.connection = connection;
            this.unlockConsumerAccess = unlockConsumerAccess;
        }

        @Override
        public void close() throws SQLException {
            try {
                if (connection != null) {
                    connection.close();
                }
            }
            finally {
                if (unlockConsumerAccess) {
                    Consumer.unlockDatabaseAccess();
                }
            }
        }
    }

    private static Integer pendingNameId(IdentifierStore store, String value) {
        for (ActiveMappingTransaction tx : OPEN_MAPPING_TRANSACTIONS) {
            Map<String, Integer> byName = tx.reservations.get(store.kind);
            if (byName != null && byName.containsKey(value)) return byName.get(value);
        }
        return null;
    }

    private static int resolveMissingIdentifierId(IdentifierStore store, String value, boolean create) {
        final int id;
        synchronized (ConfigHandler.class) {
            ActiveMappingTransaction activeTx = currentMappingTransaction();
            if (activeTx != null) {
                Integer staged = activeTx.stagedId(store, value);
                if (staged != null) {
                    return staged;
                }
            }
            Integer cached = store.values.get().get(value);
            if (cached == null) {
                cached = lookupMappingCacheId(store, value);
            }
            if (cached != null) {
                return cached;
            }

            if (databaseType == null) {
                return -1;
            }
            if (activeTx != null) {
                if (store.kind == ReferenceKind.BLOCK_DATA) {
                    try {
                        int resolvedId = Database.resolveOrInsertBlockDataId(
                                activeTx.connection,
                                activeTx.databaseType,
                                ConfigHandler.prefix,
                                value,
                                create,
                                () -> activeTx.nextId(store));
                        if (resolvedId < 1) {
                            return -1;
                        }
                        store.observeReservedId(resolvedId);
                        activeTx.observeId(ReferenceKind.BLOCK_DATA, resolvedId);
                        activeTx.stageData(store.table, DatabaseMappingCache.sha256Hex(value), resolvedId, value);
                        return resolvedId;
                    }
                    catch (Exception exception) {
                        throw new IllegalStateException("Unable to resolve staged blockdata identifier for " + value, exception);
                    }
                }
                if (!create) {
                    return -1;
                }
                Integer reserved = pendingNameId(store, value);
                int stagedId = reserved == null ? activeTx.nextId(store) : reserved;
                activeTx.observeId(store.kind, stagedId);
                if (stagedId < 1 || !store.canStore(stagedId, value)) {
                    return -1;
                }
                try {
                    activeTx.batch.addReference(store.kind, 0, stagedId, value);
                }
                catch (Exception exception) {
                    throw new IllegalStateException("Unable to stage " + store.kind.name().toLowerCase(Locale.ROOT) + " identifier for " + value, exception);
                }
                activeTx.reservations.computeIfAbsent(store.kind, unused -> new java.util.HashMap<>()).put(value, stagedId);
                return stagedId;
            }

            if (store.kind == ReferenceKind.BLOCK_DATA && Database.hasConnection()) {
                int existingId = findAndCacheRelationalBlockDataId(store, value);
                if (existingId > 0) {
                    return existingId;
                }
            }
            else if (create && !Config.getGlobal().DATABASE_LOCK && reloadIdentifierCache(store.kind)) {
                cached = store.values.get().get(value);
                if (cached == null) {
                    cached = lookupMappingCacheId(store, value);
                }
                if (cached != null) {
                    return cached;
                }
            }
            if (!create) {
                return -1;
            }

            Integer reserved = pendingNameId(store, value);
            id = reserved == null ? store.currentAllocationBase() + 1 : reserved;
            if (id == -1 || !store.canStore(id, value)) {
                return -1;
            }
            if (!queueIdentifier(store.kind, id, value)) return -1;
            store.store(id, value);
        }
        return id;
    }

    private static boolean queueIdentifier(ReferenceKind kind, int id, String value) {
        switch (kind) {
            case ART:
                return Queue.tryQueueIdentifierInsert(Process.ART_INSERT, id, value);
            case BLOCK_DATA:
                return Queue.tryQueueIdentifierInsert(Process.BLOCKDATA_INSERT, id, value);
            case ENTITY:
                return Queue.tryQueueIdentifierInsert(Process.ENTITY_INSERT, id, value);
            case MATERIAL:
                return Queue.tryQueueIdentifierInsert(Process.MATERIAL_INSERT, id, value);
            case WORLD:
                return Queue.tryQueueIdentifierInsert(Process.WORLD_INSERT, id, value);
            default:
                throw new IllegalArgumentException("Unsupported identifier cache: " + kind);
        }
    }

    public static synchronized void cachePublishedIdentifier(ReferenceKind kind, int id, String value) {
        IdentifierStore store = identifierStore(kind);
        if (store.canStore(id, value)) {
            store.store(id, value);
        }
    }

    public static void insertQueuedIdentifier(ConsumerWriteBatch batch, Statement statement, ReferenceKind kind, int index, Object candidate, int id) throws Exception {
        if (!(candidate instanceof String)) {
            return;
        }
        String value = (String) candidate;
        IdentifierStore store = identifierStore(kind);
        boolean exists;
        try (ResultSet rows = statement.executeQuery("SELECT id FROM " + prefix + store.table + " WHERE id=" + id + " LIMIT 1")) {
            exists = rows.next();
        }
        if (exists) {
            Chat.console(Phrase.build(Phrase.CACHE_ERROR, kind == ReferenceKind.BLOCK_DATA ? "blockdata" : store.valueColumn));
            Chat.console(Phrase.build(Phrase.CACHE_RELOAD, kind == ReferenceKind.WORLD ? Selector.SECOND : Selector.FIRST));
            loadIdentifierCache(statement, kind, true);
            return;
        }
        synchronized (ConfigHandler.class) {
            if (!store.canStore(id, value)) {
                throw new SQLException("Identifier mapping changed for " + store.table + " row " + id);
            }
            batch.addReference(kind, index, id, value);
            if (!(batch instanceof RelationalConsumerWriteBatch)) {
                store.store(id, value);
            }
        }
    }

    public static String getIdentifierValue(CacheType type, int id) {
        IdentifierStore store = identifierStore(type.kind);
        ActiveMappingTransaction activeTx = currentMappingTransaction();
        if (activeTx != null) {
            String staged = activeTx.stagedValue(store, id);
            if (staged != null) {
                return staged;
            }
        }
        String value = store.reversed.get().get(id);
        if (value == null && store.ownsCache()) {
            value = lookupMappingCacheValue(store, id);
        }
        if (value != null || id < 1 || databaseType == null) {
            return value;
        }
        if (type != CacheType.BLOCKDATA) {
            return null;
        }
        if (activeTx != null && activeTx.connection != null) {
            return loadMissingBlockDataValue(store, activeTx.connection, id, activeTx);
        }
        if (!Database.hasConnection() || !Consumer.tryLockDatabaseAccess()) {
            return null;
        }
        try {
            return loadMissingBlockDataValue(store, null, id, null);
        }
        finally {
            Consumer.unlockDatabaseAccess();
        }
    }

    private static synchronized String loadMissingBlockDataValue(IdentifierStore store, Connection txConnection, int id, ActiveMappingTransaction activeTx) {
        String value = store.reversed.get().get(id);
        if (value == null && store.ownsCache()) {
            value = lookupMappingCacheValue(store, id);
        }
        if (value != null) {
            return value;
        }
        if (databaseType == null) {
            return null;
        }
        if (txConnection != null) {
            value = queryBlockDataValue(txConnection, id);
            if (value != null && activeTx != null) {
                activeTx.stageData(store.table, DatabaseMappingCache.sha256Hex(value), id, value);
            }
            return value;
        }
        try (Connection connection = Database.getConnection(true, 0)) {
            if (connection == null) {
                return null;
            }
            value = queryBlockDataValue(connection, id);
            if (value != null) {
                store.store(id, value);
            }
            return value;
        }
        catch (Exception e) {
            if (!isMissingDatabaseLockTable(e)) {
                ErrorReporter.report(e);
            }
            return null;
        }
    }

    private static String queryBlockDataValue(Connection connection, int id) {
        String sql = "SELECT data FROM " + prefix + "blockdata_map WHERE id = ? LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet != null && resultSet.next()) {
                    return resultSet.getString(1);
                }
            }
        }
        catch (SQLException e) {
            if (!isMissingDatabaseLockTable(e)) {
                ErrorReporter.report(e);
            }
        }
        return null;
    }

    private static IdentifierStore identifierStore(ReferenceKind kind) {
        IdentifierStore store = IDENTIFIER_STORES.get(kind);
        if (store == null) {
            throw new IllegalArgumentException("Unsupported identifier cache: " + kind);
        }
        return store;
    }

    private static Map<ReferenceKind, IdentifierStore> identifierStores() {
        Map<ReferenceKind, IdentifierStore> stores = new EnumMap<>(ReferenceKind.class);
        stores.put(ReferenceKind.MATERIAL, new IdentifierStore(ReferenceKind.MATERIAL, "material_map", "material", () -> materials, map -> materials = map, () -> materialsReversed, map -> materialsReversed = map, () -> materialId, id -> materialId = id));
        stores.put(ReferenceKind.BLOCK_DATA, new IdentifierStore(ReferenceKind.BLOCK_DATA, "blockdata_map", "data", () -> blockdata, map -> blockdata = map, () -> blockdataReversed, map -> blockdataReversed = map, () -> blockdataId, id -> blockdataId = id));
        stores.put(ReferenceKind.ART, new IdentifierStore(ReferenceKind.ART, "art_map", "art", () -> art, map -> art = map, () -> artReversed, map -> artReversed = map, () -> artId, id -> artId = id));
        stores.put(ReferenceKind.ENTITY, new IdentifierStore(ReferenceKind.ENTITY, "entity_map", "entity", () -> entities, map -> entities = map, () -> entitiesReversed, map -> entitiesReversed = map, () -> entityId, id -> entityId = id));
        stores.put(ReferenceKind.WORLD, new IdentifierStore(ReferenceKind.WORLD, "world", "world", () -> worlds, map -> worlds = map, () -> worldsReversed, map -> worldsReversed = map, () -> worldId, id -> worldId = id));
        return stores;
    }

    private static boolean loadIdentifierCache(Statement statement, ReferenceKind kind) {
        return loadIdentifierCache(statement, kind, false);
    }

    private static synchronized boolean loadIdentifierCache(Statement statement, ReferenceKind kind, boolean preserveQueued) {
        IdentifierStore store = identifierStore(kind);
        store.syncExternalResetIfNeeded();
        boolean boundedLru = kind == ReferenceKind.BLOCK_DATA;
        try {
            IdentifierCache cache = loadIdentifierCache(statement, store.table, store.valueColumn, boundedLru);
            if (preserveQueued) {
                Map<Integer, String> existing = store.reversed.get();
                synchronized (existing) {
                    existing.forEach((id, value) -> {
                        if (value != null && !cache.reversed.containsKey(id) && !cache.values.containsKey(value)) {
                            cache.reversed.put(id, value);
                            cache.values.put(value, id);
                        }
                    });
                }
                cache.maximumId = Math.max(cache.maximumId, store.maximum.getAsInt());
            }
            MAPPING_CACHE.invalidate(ConfigHandler.prefix, store.table);
            if (boundedLru) {
                synchronized (cache.reversed) {
                    cache.reversed.forEach((id, value) -> {
                        if (id != null && id.intValue() > 0 && value != null) {
                            MAPPING_CACHE.putData(ConfigHandler.prefix, store.table, id.intValue(), value);
                        }
                    });
                }
                store.installMaps(cache.values, cache.reversed, cache.maximumId, preserveQueued);
            }
            else {
                cache.values.forEach((value, id) -> {
                    if (id != null && id.intValue() > 0 && value != null) {
                        MAPPING_CACHE.put(ConfigHandler.prefix, store.table, value, id.intValue());
                    }
                });
                store.installMaps(syncMap(cache.values), syncMap(cache.reversed), cache.maximumId, preserveQueued);
            }
            return true;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    private static boolean reloadIdentifierCache(ReferenceKind kind) {
        try (IdentifierReadSession read = openIdentifierReadConnection(true, -1)) {
            if (read == null || read.connection == null) {
                return false;
            }
            try (Statement statement = read.connection.createStatement()) {
                return loadIdentifierCache(statement, kind, true);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    private static boolean loadWorldsFromDatabase(Statement statement) {
        return loadIdentifierCache(statement, ReferenceKind.WORLD);
    }

    public static boolean loadWorlds(Statement statement) {
        if (Bukkit.isPrimaryThread()) {
            return loadWorlds(statement, captureWorldNames());
        }
        return loadWorldsFromDatabase(statement);
    }

    private static synchronized boolean loadWorlds(Statement statement, List<String> worldNames) {
        try {
            IdentifierCache cache = loadIdentifierCache(statement, "world", "world", false);
            Map<Integer, String> queuedWorlds = new HashMap<>();
            for (String worldname : worldNames) {
                if (!cache.values.containsKey(worldname)) {
                    int id = cache.maximumId + 1;
                    cache.maximumId = id;
                    cache.values.put(worldname, id);
                    cache.reversed.put(id, worldname);
                    queuedWorlds.put(id, worldname);
                }
            }
            MAPPING_CACHE.invalidate(ConfigHandler.prefix, "world");
            cache.values.forEach((value, id) -> {
                if (id != null && id.intValue() > 0 && value != null) {
                    MAPPING_CACHE.put(ConfigHandler.prefix, "world", value, id.intValue());
                }
            });
            identifierStore(ReferenceKind.WORLD).installMaps(syncMap(cache.values), syncMap(cache.reversed), cache.maximumId, false);
            queueIdentifiers(ReferenceKind.WORLD, queuedWorlds);
            return true;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    private static boolean queueIdentifiers(ReferenceKind kind, Map<Integer, String> identifiers) {
        for (Map.Entry<Integer, String> identifier : identifiers.entrySet()) {
            if (!queueIdentifier(kind, identifier.getKey(), identifier.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean checkDatabaseLock(Statement statement) {
        return checkDatabaseLock(statement, false);
    }

    private static boolean checkDatabaseLock(Statement statement, boolean allowMissingMySQLTable) {
        try {
            if (Config.getGlobal().DATABASE_LOCK) {
                boolean locked = true;
                boolean lockMessage = false;
                int unixtimestamp = (int) (System.currentTimeMillis() / 1000L);
                int waitTime = unixtimestamp + 15;
                while (locked) {
                    locked = false;
                    unixtimestamp = (int) (System.currentTimeMillis() / 1000L);
                    int checkTime = unixtimestamp - 15;
                    String query = "SELECT * FROM " + ConfigHandler.prefix + "database_lock WHERE rowid=1 AND (status=" + Database.DATABASE_LOCK_MIGRATION_INCOMPLETE + " OR (status=" + Database.DATABASE_LOCK_ACTIVE + " AND time >= " + checkTime + ")) LIMIT 1";
                    try (ResultSet rs = statement.executeQuery(query)) {
                        while (rs.next()) {
                            if (unixtimestamp < waitTime) {
                                if (!lockMessage) {
                                    Chat.sendConsoleMessage("[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_1));
                                    lockMessage = true;
                                }
                                Thread.sleep(1000);
                            }
                            else {
                                Chat.sendConsoleMessage(Color.RED + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_2));
                                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_3));
                                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_4));
                                return false;
                            }

                            locked = true;
                        }
                    }
                    catch (SQLException e) {
                        if (allowMissingMySQLTable && isMissingDatabaseLockTable(e)) {
                            return true;
                        }
                        throw e;
                    }
                }
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }

        return true;
    }

    private static void cleanupFailedInitialization(boolean startup) {
        if (startup) {
            ConfigHandler.serverRunning = false;
            ListenerHandler.unregisterNetworking();
        }
        Database.closeConnection();
    }

    private static ServerStateSnapshot captureServerStateSnapshotIfAvailable() {
        if (Bukkit.getServer() == null) {
            return new ServerStateSnapshot(Collections.emptyList(), Collections.emptyList());
        }
        return supplyOnPrimaryThread(ConfigHandler::captureServerStateSnapshot);
    }

    public static boolean performInitialization(boolean startup) {
        boolean databaseCutoverStarted = false;
        ServerStateSnapshot snapshot;
        ReloadSnapshot preReloadSnapshot = (!startup) ? captureReloadSnapshot() : null;
        try {
            boolean automaticRecovery = !startup && CoreProtectRuntime.isAutomaticRecoveryInitializationActive();
            if (automaticRecovery) {
                applyReloadSnapshot(CoreProtectRuntime.automaticRecoverySnapshot());
            }
            else {
                BukkitAdapter.loadAdapter();
                PaperAdapter.loadAdapter();
                BlockGroup.initialize();
                prepareConfigForInitialization();
            }

            snapshot = captureServerStateSnapshotIfAvailable();

            if (!automaticRecovery) {
                applyLoadedConfig();
            }

            // C10: On /hp reload, if database connection/pool/prefix/engine settings are unchanged
            // and existing HikariCP pools + advisory lock are healthy, reuse pools and skip ~190-RTT
            // schema initialization.
            boolean canReuseDatabase = !startup && !automaticRecovery
                    && preReloadSnapshot != null
                    && preReloadSnapshot.sameDatabaseConnection(captureReloadSnapshot())
                    && canReuseHealthyDatabasePools();
            if (canReuseDatabase) {
                if (databaseType.isTimescaleDB()) {
                    // Pool identity excludes compression policy. Reconcile idempotently even on retry
                    // after a failed reload, when the in-memory config already has the new value.
                    try (Connection connection = Database.getConnection(true, 0)) {
                        if (connection == null) {
                            throw new SQLException("Cannot reconcile TimescaleDB compression policy during reload");
                        }
                        PostgresSchema.refreshHotWindow(connection, prefix, Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS);
                    }
                }
            }
            else {
                databaseCutoverStarted = true;
                if (!startup) {
                    CoreProtectRuntime.active().markReloadDatabaseCutover();
                }
                if (!loadDatabase(startup, true)) {
                    cleanupFailedInitialization(startup);
                    return false;
                }
            }

            if (startup) {
                ListenerHandler.registerNetworking(); // Register channels for networking API
            }
        }
        catch (CancellationException e) {
            if (startup || databaseCutoverStarted) {
                cleanupFailedInitialization(startup);
            }
            throw e;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            if (startup || databaseCutoverStarted) {
                cleanupFailedInitialization(startup);
            }
            return false;
        }

        boolean initialized = false;
        try {
            if (!prepareDatabaseInitialization(startup, snapshot)) {
                return false;
            }
            if (startup) {
                ConfigHandler.serverRunning = true;
            }
            if (!Patch.versionCheck(startup)) {
                return false;
            }
            initialized = true;
            return true;
        }
        catch (CancellationException e) {
            throw e;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
        finally {
            if (!initialized) {
                cleanupFailedInitialization(startup);
            }
        }
    }

    private static boolean prepareDatabaseInitialization(boolean startup) throws SQLException {
        return prepareDatabaseInitialization(startup, captureServerStateSnapshotIfAvailable());
    }

    private static boolean prepareDatabaseInitialization(boolean startup, ServerStateSnapshot snapshot) throws SQLException {
        try (Connection connection = Database.getConnection(true, 0)) {
            if (connection == null) {
                return false;
            }
            try (Statement statement = connection.createStatement()) {
                ConfigHandler.checkPlayers(connection, snapshot.onlinePlayers);
                ConfigHandler.loadWorlds(statement, snapshot.worldNames); // Load world ID's into memory.
                ConfigHandler.loadTypes(statement); // Load material ID's into memory.

                // Initialize WorldEdit logging
                if (Bukkit.getServer() != null
                        && (startup || (!CoreProtectRuntime.isAutomaticRecoveryInitializationActive()
                                && !Consumer.databaseReloadShutdownSignal().isDone()
                                && !CoreProtectRuntime.active().isShuttingDown()))) {
                    try {
                        runOnPrimaryThread(() -> {
                            if (VersionUtils.checkWorldEdit()) {
                                PluginManager pluginManager = Bukkit.getServer().getPluginManager();
                                Plugin worldEditPlugin = pluginManager.getPlugin("WorldEdit");
                                if (worldEditPlugin != null && worldEditPlugin.isEnabled()) {
                                    VersionUtils.loadWorldEdit();
                                }
                            }
                            else if (ConfigHandler.worldeditEnabled) {
                                VersionUtils.unloadWorldEdit();
                            }
                        });
                    }
                    catch (CancellationException e) {
                        if (startup) {
                            throw e;
                        }
                    }
                }

                return !startup || Database.hasActiveRelationalLock() || checkDatabaseLock(statement);
            }
        }
    }

    public static LookupSessionStore lookupSessionStore() {
        LookupSessionStore store = lookupSessionStore;
        if (store == null) {
            store = new LookupSessionStore();
            lookupSessionStore = store;
        }
        return store;
    }

    public static InspectSessionStore inspectSessionStore() {
        InspectSessionStore store = inspectSessionStore;
        if (store == null) {
            store = new InspectSessionStore();
            inspectSessionStore = store;
        }
        return store;
    }

    public static SavedRollbackStore savedRollbackStore() {
        SavedRollbackStore store = savedRollbackStore;
        if (store == null) {
            store = new SavedRollbackStore();
            savedRollbackStore = store;
        }
        return store;
    }

    public static void clearRollbackSessions() {
        savedRollbackStore().clearAll(lastRollback);
    }

    public static void clearRollbackConnection(Player player) {
        savedRollbackStore().clearConnection(player, lastRollback);
    }

    public static String sessionIdentity(CommandSender sender) {
        return sender == null ? null : sender.getName();
    }

    public static long nextSessionTimestamp() {
        return LookupSession.nextTimestamp();
    }

    public static LookupSessionStore.Session resolveLookupSession(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        synchronized (lookupThrottle) {
            LookupSessionStore.Session storeSession = lookupSessionStore().get(name);
            LookupSession legacySession = lookupSessions != null ? lookupSessions.get(name) : null;
            if (storeSession != null && (legacySession == null || storeSession.updatedAt() >= legacySession.updatedAt())) {
                return storeSession;
            }
            if (legacySession != null) {
                Integer containerId = legacySession.entityContainerId() != null
                        ? legacySession.entityContainerId()
                        : (lookupEntityContainer != null ? lookupEntityContainer.get(name) : null);
                return new LookupSessionStore.Session(legacySession, legacySession.updatedAt(), containerId);
            }
            return null;
        }
    }

    public static InspectSessionStore.InspectSession resolveInspectSession(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        synchronized (lookupThrottle) {
            InspectSessionStore.InspectSession storeSession = inspectSessionStore().get(name);
            if (storeSession != null) {
                return storeSession;
            }
            Integer legacyType = lookupType != null ? lookupType.get(name) : null;
            if (legacyType == null || legacyType == LookupSession.STANDARD_LOOKUP) {
                return null;
            }
            String history = lookupCommand != null ? lookupCommand.get(name) : null;
            int page = lookupPage != null ? lookupPage.getOrDefault(name, 1) : 1;
            Integer entityId = null;
            if (legacyType == 1 && lookupEntityContainer != null) {
                entityId = lookupEntityContainer.get(name);
            }
            else if (legacyType == 9 && lookupEntityInteraction != null) {
                entityId = lookupEntityInteraction.get(name);
            }
            int x = 0;
            int y = 0;
            int z = 0;
            int worldId = 0;
            int x2 = 0;
            int y2 = 0;
            int z2 = 0;
            int rowsPerPage = 0;
            if (history != null) {
                String[] parts = history.split("\\.", -1);
                if (parts.length >= 4) {
                    x = parseLegacyInt(parts[0], 0);
                    y = parseLegacyInt(parts[1], 0);
                    z = parseLegacyInt(parts[2], 0);
                    worldId = parseLegacyInt(parts[3], 0);
                    if (legacyType == 1 && parts.length >= 8) {
                        x2 = parseLegacyInt(parts[4], x);
                        y2 = parseLegacyInt(parts[5], y);
                        z2 = parseLegacyInt(parts[6], z);
                        rowsPerPage = parseLegacyInt(parts[7], 0);
                    }
                    else if (parts.length >= 6) {
                        x2 = x;
                        y2 = y;
                        z2 = z;
                        rowsPerPage = parseLegacyInt(parts[5], 0);
                        if (legacyType == 2 && entityId == null && parts.length > 6) {
                            int parsedEntity = parseLegacyInt(parts[6], -1);
                            if (parsedEntity >= 0) {
                                entityId = parsedEntity;
                            }
                        }
                    }
                }
            }
            LookupSession legacyLookup = lookupSessions != null ? lookupSessions.get(name) : null;
            long fallbackUpdatedAt = legacyLookup != null ? legacyLookup.updatedAt() : 1L;
            return new InspectSessionStore.InspectSession(legacyType, x, y, z, worldId, x2, y2, z2, page, rowsPerPage, entityId, history, fallbackUpdatedAt);
        }
    }

    private static int parseLegacyInt(String value, int fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        }
        catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static void clearPlayerState(String playerName) {
        if (playerName == null || playerName.isEmpty()) {
            return;
        }
        synchronized (lookupThrottle) {
            lookupSessionStore().remove(playerName);
            inspectSessionStore().remove(playerName);
            inspecting.remove(playerName);
            lookupThrottle.remove(playerName);
            lookupType.remove(playerName);
            lookupPage.remove(playerName);
            lookupCommand.remove(playerName);
            lookupSessions.remove(playerName);
            lookupEntityContainer.remove(playerName);
            lookupEntityInteraction.remove(playerName);
        }
        CommandThrottle.forgetPlayer(playerName);
        UiTokenStore.clearPlayer(playerName);
        entityBlockMapper.remove(playerName);
    }

    public static void clearLookupSessions() {
        synchronized (lookupThrottle) {
            lookupSessionStore().clear();
            inspectSessionStore().clear();
            lookupType.clear();
            lookupPage.clear();
            lookupCommand.clear();
            lookupSessions.clear();
            lookupEntityContainer.clear();
            lookupEntityInteraction.clear();
        }
    }

    public static void clearLookupHistory() {
        clearLookupSessions();
        synchronized (lookupThrottle) {
            lookupThrottle.clear();
        }
        CommandThrottle.clearLookup();
    }

    public static void clearTransientPlayerState() {
        synchronized (lookupThrottle) {
            inspecting.clear();
            clearLookupHistory();
        }
        clearRollbackSessions();
        CommandThrottle.clear();
        UiTokenStore.clearAll();
        entityBlockMapper.clear();
        hopperAbort.clear();
        hopperSuccess.clear();
        dispenserNoChange.clear();
        dispenserPending.clear();
        populatedChunks.clear();
        CommandHandler.clearVersionAlerts();
    }

    public static final class ReloadSnapshot {

        private final DatabaseType databaseType;
        private final String mysqlHost;
        private final int mysqlPort;
        private final String mysqlDatabase;
        private final String mysqlUsername;
        private final String mysqlPassword;
        private final boolean mysqlUseSsl;
        private final boolean mysqlAllowPublicKeyRetrieval;
        private final String postgresHost;
        private final int postgresPort;
        private final String postgresDatabase;
        private final String postgresSchema;
        private final String postgresUsername;
        private final String postgresPassword;
        private final String postgresSslMode;
        private final boolean postgresAsyncCommit;
        private final int maximumPoolSize;
        private final String tablePrefix;
        private final boolean databaseLockEnabled;

        public ReloadSnapshot(DatabaseType databaseType,
                String mysqlHost, int mysqlPort, String mysqlDatabase, String mysqlUsername, String mysqlPassword,
                boolean mysqlUseSsl, boolean mysqlAllowPublicKeyRetrieval,
                String postgresHost, int postgresPort, String postgresDatabase, String postgresSchema,
                String postgresUsername, String postgresPassword, String postgresSslMode,
                int maximumPoolSize, String tablePrefix, boolean databaseLockEnabled) {
            this(databaseType, mysqlHost, mysqlPort, mysqlDatabase, mysqlUsername, mysqlPassword,
                    mysqlUseSsl, mysqlAllowPublicKeyRetrieval, postgresHost, postgresPort, postgresDatabase,
                    postgresSchema, postgresUsername, postgresPassword, postgresSslMode,
                    ConfigHandler.postgresAsyncCommit, maximumPoolSize, tablePrefix, databaseLockEnabled);
        }

        public ReloadSnapshot(DatabaseType databaseType,
                String mysqlHost, int mysqlPort, String mysqlDatabase, String mysqlUsername, String mysqlPassword,
                boolean mysqlUseSsl, boolean mysqlAllowPublicKeyRetrieval,
                String postgresHost, int postgresPort, String postgresDatabase, String postgresSchema,
                String postgresUsername, String postgresPassword, String postgresSslMode,
                boolean postgresAsyncCommit, int maximumPoolSize, String tablePrefix, boolean databaseLockEnabled) {
            this.databaseType = databaseType;
            this.mysqlHost = mysqlHost;
            this.mysqlPort = mysqlPort;
            this.mysqlDatabase = mysqlDatabase;
            this.mysqlUsername = mysqlUsername;
            this.mysqlPassword = mysqlPassword;
            this.mysqlUseSsl = mysqlUseSsl;
            this.mysqlAllowPublicKeyRetrieval = mysqlAllowPublicKeyRetrieval;
            this.postgresHost = postgresHost;
            this.postgresPort = postgresPort;
            this.postgresDatabase = postgresDatabase;
            this.postgresSchema = postgresSchema;
            this.postgresUsername = postgresUsername;
            this.postgresPassword = postgresPassword;
            this.postgresSslMode = postgresSslMode;
            this.postgresAsyncCommit = postgresAsyncCommit;
            this.maximumPoolSize = maximumPoolSize;
            this.tablePrefix = tablePrefix;
            this.databaseLockEnabled = databaseLockEnabled;
        }

        public boolean sameDatabaseConnection(ReloadSnapshot other) {
            if (other == null) {
                return false;
            }
            return databaseType == other.databaseType
                    && Objects.equals(mysqlHost, other.mysqlHost)
                    && mysqlPort == other.mysqlPort
                    && Objects.equals(mysqlDatabase, other.mysqlDatabase)
                    && Objects.equals(mysqlUsername, other.mysqlUsername)
                    && Objects.equals(mysqlPassword, other.mysqlPassword)
                    && mysqlUseSsl == other.mysqlUseSsl
                    && mysqlAllowPublicKeyRetrieval == other.mysqlAllowPublicKeyRetrieval
                    && Objects.equals(postgresHost, other.postgresHost)
                    && postgresPort == other.postgresPort
                    && Objects.equals(postgresDatabase, other.postgresDatabase)
                    && Objects.equals(postgresSchema, other.postgresSchema)
                    && Objects.equals(postgresUsername, other.postgresUsername)
                    && Objects.equals(postgresPassword, other.postgresPassword)
                    && Objects.equals(postgresSslMode, other.postgresSslMode)
                    && postgresAsyncCommit == other.postgresAsyncCommit
                    && maximumPoolSize == other.maximumPoolSize
                    && Objects.equals(tablePrefix, other.tablePrefix)
                    && databaseLockEnabled == other.databaseLockEnabled;
        }

        public DatabaseType databaseType() {
            return databaseType;
        }

        public String mysqlHost() {
            return mysqlHost;
        }

        public int mysqlPort() {
            return mysqlPort;
        }

        public String mysqlDatabase() {
            return mysqlDatabase;
        }

        public String mysqlUsername() {
            return mysqlUsername;
        }

        public String mysqlPassword() {
            return mysqlPassword;
        }

        public boolean mysqlUseSsl() {
            return mysqlUseSsl;
        }

        public boolean mysqlAllowPublicKeyRetrieval() {
            return mysqlAllowPublicKeyRetrieval;
        }

        public String postgresHost() {
            return postgresHost;
        }

        public int postgresPort() {
            return postgresPort;
        }

        public String postgresDatabase() {
            return postgresDatabase;
        }

        public String postgresSchema() {
            return postgresSchema;
        }

        public String postgresUsername() {
            return postgresUsername;
        }

        public String postgresPassword() {
            return postgresPassword;
        }

        public String postgresSslMode() {
            return postgresSslMode;
        }

        public int maximumPoolSize() {
            return maximumPoolSize;
        }

        public String tablePrefix() {
            return tablePrefix;
        }

        public boolean databaseLockEnabled() {
            return databaseLockEnabled;
        }
    }

    private static boolean canReuseHealthyDatabasePools() {
        if (!ConfigHandler.databaseReachable || ConfigHandler.databaseType == null) {
            return false;
        }
        HikariDataSource writePool = ConfigHandler.hikariDataSource;
        HikariDataSource readPool = ConfigHandler.readOnlyHikariDataSource;
        if (writePool == null || writePool.isClosed() || readPool == null || readPool.isClosed()) {
            return false;
        }
        try {
            if (Database.hasIncompleteMigrationMarker() || Database.isRelationalLockLost()) {
                return false;
            }
        }
        catch (SQLException ignored) {
            return false;
        }
        return true;
    }

    public static ReloadSnapshot captureReloadSnapshot() {
        Config global = Config.getGlobal();
        return new ReloadSnapshot(
                ConfigHandler.databaseType,
                ConfigHandler.host,
                ConfigHandler.port,
                ConfigHandler.database,
                ConfigHandler.username,
                ConfigHandler.password,
                global != null && global.ENABLE_SSL,
                global != null && global.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL,
                ConfigHandler.postgresHost,
                ConfigHandler.postgresPort,
                ConfigHandler.postgresDatabase,
                ConfigHandler.postgresSchema,
                ConfigHandler.postgresUsername,
                ConfigHandler.postgresPassword,
                ConfigHandler.postgresSslMode,
                ConfigHandler.postgresAsyncCommit,
                ConfigHandler.maximumPoolSize,
                ConfigHandler.prefix,
                global == null || global.DATABASE_LOCK);
    }

    public static List<String> configNotes(ReloadSnapshot previous, ReloadSnapshot next) {
        if (previous == null || next == null) {
            return Collections.emptyList();
        }
        List<String> notes = new ArrayList<>();
        if (previous.databaseType != null && next.databaseType != null && previous.databaseType != next.databaseType) {
            notes.add(Phrase.build(Phrase.RELOAD_NOTE_DATABASE_TYPE, previous.databaseType.getDisplayName(), next.databaseType.getDisplayName()));
        }
        if (previous.databaseType != null && next.databaseType != null && previous.databaseType.isPostgreSQL() && next.databaseType.isPostgreSQL()
                && (!Objects.equals(previous.postgresHost, next.postgresHost)
                        || previous.postgresPort != next.postgresPort
                        || !Objects.equals(previous.postgresDatabase, next.postgresDatabase)
                        || !Objects.equals(previous.postgresSchema, next.postgresSchema)
                        || !Objects.equals(previous.postgresSslMode, next.postgresSslMode))) {
            notes.add(Phrase.build(Phrase.RELOAD_NOTE_POSTGRES_ENDPOINT));
        }
        if (!Objects.equals(previous.tablePrefix, next.tablePrefix)) {
            notes.add(Phrase.build(Phrase.RELOAD_NOTE_TABLE_PREFIX, previous.tablePrefix, next.tablePrefix));
        }
        return notes.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(notes);
    }

    public static void performDisable() {
        try {
            clearTransientPlayerState();
            EntitySpawnTracking.clearSession();
            UpdateCheckService.reset();
            CommandExecutorPool.shutdown();
            Consumer.closeStorageAfterShutdown();
            ListenerHandler.unregisterNetworking(); // Unregister channels for networking API
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

}

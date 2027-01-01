package net.coreprotect.config;

import java.io.BufferedReader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.command.CommandHandler;
import net.coreprotect.command.CommandThrottle;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ContainerSnapshots;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.ConsumerWriteBatch.ReferenceKind;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseResources;
import net.coreprotect.database.DatabaseMappingCache;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.RelationalDatabaseLock;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LanguageService;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.ListenerHandler;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.rollback.SavedRollbackStore;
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

import top.minesunshineone.hyperprotect.config.ConnectionPoolSettings;
import top.minesunshineone.hyperprotect.config.MemoryDiagnostics;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import top.minesunshineone.hyperprotect.database.postgres.PostgresTuningGenerator;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.runtime.PrimaryThreadCall;
import top.minesunshineone.hyperprotect.status.StorageStatus;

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
    public static final String PATCH_VERSION = "26.12.11";
    public static final String LATEST_VERSION = "26.4.1";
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

    // Compatibility observations; internal readers take one immutable snapshot from the owning runtime.
    public static volatile HikariDataSource hikariDataSource = null;
    public static volatile HikariDataSource readOnlyHikariDataSource = null;
    public static volatile PostgresSchema.InitializationResult postgresInitResult = null;
    public static volatile DatabaseCapabilities databaseCapabilities = null;

    public static DatabaseResources.Snapshot databaseSnapshot() {
        return DatabaseResources.active().snapshot();
    }

    public static DatabaseCapabilities getDatabaseCapabilities() {
        DatabaseCapabilities current = databaseSnapshot().capabilities();
        return current != null ? current : DatabaseCapabilities.forFallback(databaseType);
    }

    /** Read-only diagnostics must not change the capability gates used by live connections. */
    public static DatabaseCapabilities probeDatabaseCapabilities(Connection connection) {
        DatabaseType currentType = databaseType;
        if (connection == null || currentType == null) return getDatabaseCapabilities();
        var snapshot = databaseSnapshot();
        PostgresSchema.InitializationResult init = snapshot.initialization();
        DatabaseCapabilities previous = snapshot.capabilities();
        if (currentType.isPostgreSQL()) {
            if (previous == null && init != null) previous = init.capabilities();
            DatabaseType requested = init != null && init.requestedMode() != null ? init.requestedMode() : currentType;
            return DatabaseCatalogProbe.probePostgres(connection, requested, currentType, previous);
        }
        DatabaseCapabilities probed = DatabaseCatalogProbe.probe(connection, currentType);
        if (previous != null && previous.vendor() == probed.vendor()) {
            var result = probed.toBuilder();
            if (!probed.serverVersion().isKnown()) result.serverVersion(previous.serverVersion());
            if (probed.mysqlSessionVariables() == null) result.mysqlSessionVariables(previous.mysqlSessionVariables());
            return result.build();
        }
        return probed;
    }

    /** Publish a fresh runtime snapshot only during a lifecycle-controlled reload. */
    public static DatabaseCapabilities refreshDatabaseCapabilities(Connection connection) {
        DatabaseType currentType = databaseType;
        if (connection == null || currentType == null) return getDatabaseCapabilities();
        var owner = DatabaseResources.active();
        PostgresSchema.InitializationResult prevInit = owner.snapshot().initialization();
        DatabaseCapabilities probed = probeDatabaseCapabilities(connection);
        if (prevInit != null && currentType.isPostgreSQL()) {
            PostgresSchema.TimescaleVersion tsVer = currentType.isTimescaleDB()
                    ? probed.timescaleVersion()
                    : prevInit.timescaleVersion();
            boolean tsAvail = currentType.isTimescaleDB()
                    ? probed.timescaleAvailable()
                    : prevInit.timescaleExtensionAvailable();
            prevInit = new PostgresSchema.InitializationResult(
                    prevInit.requestedMode(),
                    currentType,
                    tsAvail,
                    prevInit.hypercoreSecondaryIndexSupported(),
                    prevInit.statementsExecuted(),
                    tsVer,
                    probed.pgTrgmAvailable(),
                    prevInit.fallbackReason(),
                    prevInit.chunkSkippingEnabled(),
                    probed);
        }
        owner.setProfile(prevInit, probed);
        return probed;
    }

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
    public static Map<String, Boolean> inspecting = CommandSessions.view(state -> state.inspecting);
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
    public static Map<String, Integer> lookupType = CommandSessions.view(state -> state.lookupType);
    public static Map<String, Object[]> lookupThrottle = CommandSessions.view(state -> state.lookupThrottle);
    public static Map<String, Integer> lookupPage = CommandSessions.view(state -> state.lookupPage);
    public static Map<String, String> lookupCommand = CommandSessions.view(state -> state.lookupCommand);
    public static Map<String, LookupSession> lookupSessions = CommandSessions.view(state -> state.lookupSessions);
    public static Map<String, Integer> lookupEntityContainer = CommandSessions.view(state -> state.lookupEntityContainer);
    public static Map<String, Integer> lookupEntityInteraction = CommandSessions.view(state -> state.lookupEntityInteraction);
    public static Map<String, String> uuidCache = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, String> uuidCacheReversed = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, Integer> playerIdCache = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<Integer, String> playerIdCacheReversed = syncLruMap(MAX_USER_CACHE_ENTRIES);
    public static Map<String, List<Object>> lastRollback = CommandSessions.view(state -> state.lastRollback);
    public static Map<String, Boolean> activeRollbacks = CommandSessions.runtimeView(
            () -> CoreProtectRuntime.active().consumerState().activeRollbacks());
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

    private static final ThreadLocal<Boolean> ENABLE_THREAD = new ThreadLocal<>();

    public static boolean isGlobalPrimaryThread() {
        if (Bukkit.getServer() == null || Boolean.TRUE.equals(ENABLE_THREAD.get())) {
            return true;
        }
        if (!isFolia) {
            return Bukkit.isPrimaryThread();
        }
        try {
            return Bukkit.isGlobalTickThread();
        }
        catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return false;
        }
    }

    private static <T> T supplyOnPrimaryThread(Supplier<T> supplier) {
        return supplyOnPrimaryThread(supplier, ignored -> {});
    }

    static <T> T supplyOnPrimaryThread(Supplier<T> prepare, java.util.function.Consumer<T> publish) {
        if (isGlobalPrimaryThread()) {
            T value = prepare.get();
            publish.accept(value);
            return value;
        }
        var call = new PrimaryThreadCall<>(Consumer.databaseReloadShutdownSignal(), prepare, publish);
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), call, call::retire, null, 0);
        return call.await(15, java.util.concurrent.TimeUnit.SECONDS);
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
        int slashEnd = countLeadingSlashes(token);
        if (slashEnd == token.length()) {
            return false;
        }
        return isCommandVariantBlacklisted(direct, filtered, normalizedUser, token, slashEnd);
    }

    private static int countLeadingSlashes(String token) {
        int slashEnd = 0;
        while (slashEnd < token.length() && token.charAt(slashEnd) == '/') {
            slashEnd++;
        }
        return slashEnd;
    }

    private static boolean isCommandVariantBlacklisted(
            Map<String, Boolean> direct,
            Map<String, HashSet<String>> filtered,
            String normalizedUser,
            String token,
            int slashEnd) {
        String bareWithNamespace = token.substring(slashEnd);
        if (slashEnd != 1 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "/" + bareWithNamespace)) {
            return true;
        }
        if (slashEnd > 0 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, bareWithNamespace)) {
            return true;
        }
        return isNamespacedCommandBlacklisted(direct, filtered, normalizedUser, token, bareWithNamespace, slashEnd);
    }

    private static boolean isNamespacedCommandBlacklisted(
            Map<String, Boolean> direct,
            Map<String, HashSet<String>> filtered,
            String normalizedUser,
            String token,
            String bareWithNamespace,
            int slashEnd) {
        int colon = bareWithNamespace.indexOf(':');
        if (colon < 0 || colon + 1 >= bareWithNamespace.length()) {
            return false;
        }
        String bareCommand = bareWithNamespace.substring(colon + 1);
        if (isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "/" + bareCommand)
                || isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, bareCommand)) {
            return true;
        }
        if (slashEnd >= 2 && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, "//" + bareCommand)) {
            return true;
        }
        return slashEnd > 2
                && isExactOrFilteredBlacklisted(direct, filtered, normalizedUser, token.substring(0, slashEnd) + bareCommand);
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
                        parseBlacklistLine(blLine, loadedBlacklist, loadedObjectBlacklist, loadedFiltered);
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

    private static void parseBlacklistLine(
            String rawLine,
            Map<String, Boolean> loadedBlacklist,
            Map<String, Boolean> loadedObjectBlacklist,
            Map<String, HashSet<String>> loadedFiltered) {
        int commentIndex = rawLine.indexOf(BLACKLIST_COMMENT_SEPARATOR);
        String stripped = commentIndex >= 0 ? rawLine.substring(0, commentIndex) : rawLine;
        String blLine = normalizeBlacklistKey(stripped);
        if (blLine.isEmpty()) {
            return;
        }
        String[] blSplit = blLine.split(BLACKLIST_FILTER_SEPARATOR, 2);
        if (blSplit.length == 1) {
            recordUnfilteredBlacklistEntry(blLine, loadedBlacklist, loadedObjectBlacklist);
        }
        else if (blSplit.length == 2 && !blSplit[0].isEmpty() && !blSplit[1].isEmpty()) {
            loadedFiltered.computeIfAbsent(blSplit[0], ignored -> new HashSet<>()).add(blSplit[1]);
        }
    }

    private static void recordUnfilteredBlacklistEntry(
            String blLine,
            Map<String, Boolean> loadedBlacklist,
            Map<String, Boolean> loadedObjectBlacklist) {
        if (blLine.startsWith("/")) {
            loadedBlacklist.put(blLine, true);
            return;
        }
        int colon = blLine.indexOf(':');
        if (colon < 0) {
            loadedBlacklist.put(blLine, true);
        }
        else if (colon > 0 && colon + 1 < blLine.length()) {
            loadedObjectBlacklist.put(blLine, true);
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
        ConfigHandler.postgresAsyncCommit = snapshot.postgresAsyncCommit();
        ConfigHandler.maximumPoolSize = snapshot.maximumPoolSize();
        ConfigHandler.prefixConfig = snapshot.tablePrefix();
        ConfigHandler.prefix = snapshot.tablePrefix();
        if (!Objects.equals(previousPrefix, ConfigHandler.prefix)) {
            invalidateMappingCache(previousPrefix);
        }

        Config global = Config.getGlobal();
        if (global != null) {
            if (snapshot.databaseType() != null) {
                global.DATABASE_TYPE = (snapshot.databaseType().isMySQL() && snapshot.mariaDbConfigured())
                        ? "mariadb"
                        : snapshot.databaseType().getConfigKey();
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
            global.POSTGRES_ASYNC_COMMIT = snapshot.postgresAsyncCommit();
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
            if (!DatabaseBootstrap.initialize(startup, createIndexes)) {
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

    public static String mysqlJdbcUrl() {
        return ConnectionPoolSettings.mysqlJdbcUrl();
    }

    public static String mysqlJdbcUrl(String host, int port, String database) {
        return ConnectionPoolSettings.mysqlJdbcUrl(host, port, database);
    }

    public static Properties mysqlConnectionProperties() {
        return ConnectionPoolSettings.mysqlConnectionProperties();
    }

    public static int mysqlHikariMaximumPoolSize() {
        return ConnectionPoolSettings.mysqlHikariMaximumPoolSize();
    }

    public static int writePoolMaximumSize() {
        return ConnectionPoolSettings.writePoolMaximumSize();
    }

    public static int readPoolMaximumSize() {
        return ConnectionPoolSettings.readPoolMaximumSize();
    }

    public static HikariConfig createMysqlHikariConfig() {
        return ConnectionPoolSettings.createMysqlHikariConfig();
    }

    static int mysqlReadPoolSize() {
        return ConnectionPoolSettings.mysqlReadPoolSize();
    }

    public static HikariConfig createMysqlReadOnlyHikariConfig() {
        return ConnectionPoolSettings.createMysqlReadOnlyHikariConfig();
    }

    public static HikariConfig createMysqlReadOnlyHikariConfig(DatabaseVendor vendor) {
        return ConnectionPoolSettings.createMysqlReadOnlyHikariConfig(vendor);
    }

    public static String postgresJdbcUrl() {
        return ConnectionPoolSettings.postgresJdbcUrl();
    }

    public static String postgresJdbcUrl(String host, int port, String database) {
        return ConnectionPoolSettings.postgresJdbcUrl(host, port, database);
    }

    public static Properties postgresConnectionProperties() {
        return ConnectionPoolSettings.postgresConnectionProperties();
    }

    public static String buildPostgresWriteOptions(boolean asyncCommit) {
        return ConnectionPoolSettings.buildPostgresWriteOptions(asyncCommit);
    }

    public static String buildPostgresWriteOptions(boolean asyncCommit, DatabaseType mode) {
        return ConnectionPoolSettings.buildPostgresWriteOptions(asyncCommit, mode);
    }

    public static String buildPostgresReadOnlyOptions(DatabaseType mode) {
        return ConnectionPoolSettings.buildPostgresReadOnlyOptions(mode);
    }

    public static String buildPostgresMaintenanceOptions(DatabaseType mode) {
        return ConnectionPoolSettings.buildPostgresMaintenanceOptions(mode);
    }

    public static Properties postgresMaintenanceProperties() {
        return ConnectionPoolSettings.postgresMaintenanceProperties();
    }

    public static Properties postgresMaintenanceProperties(DatabaseType mode) {
        return ConnectionPoolSettings.postgresMaintenanceProperties(mode);
    }

    public static HikariConfig createPostgresHikariConfig() {
        return ConnectionPoolSettings.createPostgresHikariConfig();
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig() {
        return ConnectionPoolSettings.createPostgresReadOnlyHikariConfig();
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig(DatabaseType mode) {
        return ConnectionPoolSettings.createPostgresReadOnlyHikariConfig(mode);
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

    static boolean isMissingDatabaseLockTable(Throwable exception) {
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
        return DatabaseResources.active().mappings();
    }

    public static DatabaseMappingCache.TransactionStaging beginMappingTransaction() {
        return mappingCache().beginTransaction();
    }

    public static void clearMappingCache() {
        mappingCache().clear();
        BlockUtils.invalidateBlockDataCache();
    }

    public static void invalidateMappingCache(String targetPrefix) {
        mappingCache().invalidate(targetPrefix);
        if (targetPrefix == null || Objects.equals(targetPrefix, ConfigHandler.prefix)) {
            BlockUtils.invalidateBlockDataCache();
        }
    }

    public static boolean isMappingTransactionActive() {
        return currentMappingTransaction() != null;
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
        tx.owner.push(tx);
        return tx;
    }

    public static synchronized void popMappingTransaction(ActiveMappingTransaction expected) {
        popMappingTransaction(expected, false);
    }

    public static synchronized void popMappingTransaction(ActiveMappingTransaction expected, boolean committed) {
        MappingTransactions owner = expected == null ? mappingTransactions() : expected.owner;
        ActiveMappingTransaction removed = owner.pop(expected);
        if (removed == null || committed || owner != mappingTransactions()) return;
        for (Map.Entry<ReferenceKind, Integer> entry : removed.stagedMaxima.entrySet()) {
            Integer allocated = entry.getValue();
            if (allocated != null && allocated.intValue() > 0) {
                int floor = maxOpenStagedMaximum(entry.getKey());
                identifierStore(entry.getKey()).releaseTailReservation(allocated.intValue(), floor);
            }
        }
    }

    public static synchronized void rollbackMappingSavepoint(
            ActiveMappingTransaction tx,
            EnumMap<ReferenceKind, Integer> previousStagedMaxima,
            EnumMap<ReferenceKind, Integer> currentStagedMaxima) {
        if (tx == null || tx.owner != mappingTransactions() || currentStagedMaxima == null) {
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
        for (ActiveMappingTransaction tx : mappingTransactions().open()) {
            Integer staged = tx.stagedMaxima.get(kind);
            if (staged != null && staged.intValue() > max) {
                max = staged.intValue();
            }
        }
        return max;
    }

    private static MappingTransactions mappingTransactions() {
        return DatabaseResources.active().mappingTransactions();
    }

    private static ActiveMappingTransaction currentMappingTransaction() {
        return mappingTransactions().current();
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
        Integer cachedPrevId = ownsCache
                ? mappingCache().dataId(cachePrefix, store.table, DatabaseMappingCache.sha256Hex(value))
                : null;
        Integer cachedValuePrevId = ownsCache ? mappingCache().dataValueId(cachePrefix, store.table, value) : null;
        String cachedExistingValue = ownsCache ? mappingCache().dataValue(cachePrefix, store.table, id) : null;

        Integer existingId = names.get(value);
        boolean invalidateEncodedCache = reconciled
                || hasMismatchedId(existingId, id)
                || hasMismatchedId(cachedPrevId, id)
                || hasMismatchedId(cachedValuePrevId, id);
        synchronized (identifiers) {
            invalidateEncodedCache |= purgeStaleReverseBlockData(
                    identifiers, existingId, cachedPrevId, cachedValuePrevId, id, value);
            invalidateEncodedCache |= purgeStaleForwardBlockData(
                    names, identifiers.get(id), cachedExistingValue, id, value);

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

    private static boolean hasMismatchedId(Integer candidateId, int expectedId) {
        return candidateId != null && candidateId.intValue() != expectedId;
    }

    private static boolean purgeStaleReverseBlockData(
            Map<Integer, String> identifiers,
            Integer existingId,
            Integer cachedPrevId,
            Integer cachedValuePrevId,
            int id,
            String value) {
        boolean invalidated = removeStaleReverseBlockData(identifiers, existingId, id, value);
        invalidated |= removeStaleReverseBlockData(identifiers, cachedPrevId, id, value);
        invalidated |= removeStaleReverseBlockData(identifiers, cachedValuePrevId, id, value);
        if (identifiers instanceof ReverseIndexedLruMap) {
            @SuppressWarnings("unchecked")
            ReverseIndexedLruMap<Integer, String> trackedIdentifiers = (ReverseIndexedLruMap<Integer, String>) identifiers;
            for (Integer staleId : trackedIdentifiers.keysForValue(value)) {
                invalidated |= removeStaleReverseBlockData(identifiers, staleId, id, value);
            }
        }
        return invalidated;
    }

    private static boolean purgeStaleForwardBlockData(
            Map<String, Integer> names,
            String existingValue,
            String cachedExistingValue,
            int id,
            String value) {
        boolean invalidated = evictConflictingBlockDataName(names, existingValue, id, value);
        if (cachedExistingValue != null && !value.equals(cachedExistingValue)) {
            invalidated = true;
            if (!cachedExistingValue.equals(existingValue)) {
                evictConflictingBlockDataName(names, cachedExistingValue, id, value);
            }
        }
        if (names instanceof ReverseIndexedLruMap) {
            @SuppressWarnings("unchecked")
            ReverseIndexedLruMap<String, Integer> trackedNames = (ReverseIndexedLruMap<String, Integer>) names;
            for (String staleValue : trackedNames.keysForValue(Integer.valueOf(id))) {
                invalidated |= evictConflictingBlockDataName(names, staleValue, id, value);
            }
        }
        return invalidated;
    }

    private static boolean evictConflictingBlockDataName(Map<String, Integer> names, String candidateValue, int id, String currentValue) {
        if (candidateValue == null || currentValue.equals(candidateValue)) {
            return false;
        }
        if (Integer.valueOf(id).equals(names.get(candidateValue))) {
            names.remove(candidateValue);
        }
        return true;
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
            mappingCache().putData(ConfigHandler.prefix, table, id, value);
        }
        else {
            mappingCache().put(ConfigHandler.prefix, table, value, id);
        }
    }

    private static Integer lookupMappingCacheId(IdentifierStore store, String value) {
        if (value == null || !store.ownsCache()) {
            return null;
        }
        if (store.kind == ReferenceKind.BLOCK_DATA) {
            String hash = DatabaseMappingCache.sha256Hex(value);
            Integer id = mappingCache().dataId(ConfigHandler.prefix, store.table, hash);
            if (id != null) {
                String cachedValue = mappingCache().dataValue(ConfigHandler.prefix, store.table, id.intValue());
                if (cachedValue == null || value.equals(cachedValue)) {
                    return id;
                }
            }
            return null;
        }
        return mappingCache().id(ConfigHandler.prefix, store.table, value);
    }

    private static String lookupMappingCacheValue(IdentifierStore store, int id) {
        if (id < 1 || !store.ownsCache()) {
            return null;
        }
        if (store.kind == ReferenceKind.BLOCK_DATA) {
            return mappingCache().dataValue(ConfigHandler.prefix, store.table, id);
        }
        return mappingCache().name(ConfigHandler.prefix, store.table, id);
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
        private final MappingTransactions owner = mappingTransactions();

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
        Integer existing = lookupStagedOrCachedIdentifierId(store, activeTx, value);
        if (existing != null) {
            return existing;
        }
        if (databaseType == null || (create && !canAllocateUnscopedIdentifier(activeTx))) {
            return -1;
        }
        return resolveMissingIdentifierId(store, value, create);
    }

    private static Integer lookupStagedOrCachedIdentifierId(
            IdentifierStore store,
            ActiveMappingTransaction activeTx,
            String value) {
        if (activeTx != null) {
            Integer staged = activeTx.stagedId(store, value);
            if (staged != null) {
                return staged;
            }
        }
        Integer cached = store.values.get().get(value);
        return cached != null ? cached : lookupMappingCacheId(store, value);
    }

    private static boolean canAllocateUnscopedIdentifier(ActiveMappingTransaction activeTx) {
        if (activeTx != null || isScopedIdentifierWriteContext()) {
            return true;
        }
        if (CoreProtectRuntime.hasBoundActiveRuntime() && !CoreProtectRuntime.active().canAllocateInMemoryIdentifier()) {
            return false;
        }
        return !Consumer.isDatabaseReloadBlocked()
                && !Consumer.isDatabaseReloadRunning()
                && !Consumer.isDatabaseReloadPaused();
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
        for (ActiveMappingTransaction tx : mappingTransactions().open()) {
            Map<String, Integer> byName = tx.reservations.get(store.kind);
            if (byName != null && byName.containsKey(value)) return byName.get(value);
        }
        return null;
    }

    private static int resolveMissingIdentifierId(IdentifierStore store, String value, boolean create) {
        final int id;
        synchronized (ConfigHandler.class) {
            ActiveMappingTransaction activeTx = currentMappingTransaction();
            Integer existing = lookupStagedOrCachedIdentifierId(store, activeTx, value);
            if (existing != null) {
                return existing;
            }
            if (databaseType == null) {
                return -1;
            }
            if (activeTx != null) {
                return resolveStagedMissingIdentifierId(store, activeTx, value, create);
            }
            Integer reloaded = lookupDatabaseOrReloadedIdentifierId(store, value, create);
            if (reloaded != null) {
                return reloaded;
            }
            if (!create) {
                return -1;
            }

            Integer reserved = pendingNameId(store, value);
            id = reserved == null ? store.currentAllocationBase() + 1 : reserved;
            if (id == -1 || !store.canStore(id, value) || !queueIdentifier(store.kind, id, value)) {
                return -1;
            }
            store.store(id, value);
        }
        return id;
    }

    private static int resolveStagedMissingIdentifierId(
            IdentifierStore store,
            ActiveMappingTransaction activeTx,
            String value,
            boolean create) {
        if (store.kind == ReferenceKind.BLOCK_DATA) {
            return resolveStagedBlockDataIdentifierId(store, activeTx, value, create);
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
        activeTx.reservations.computeIfAbsent(store.kind, unused -> new HashMap<>()).put(value, stagedId);
        return stagedId;
    }

    private static int resolveStagedBlockDataIdentifierId(
            IdentifierStore store,
            ActiveMappingTransaction activeTx,
            String value,
            boolean create) {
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

    private static Integer lookupDatabaseOrReloadedIdentifierId(IdentifierStore store, String value, boolean create) {
        if (store.kind == ReferenceKind.BLOCK_DATA && Database.hasConnection()) {
            int existingId = findAndCacheRelationalBlockDataId(store, value);
            if (existingId > 0) {
                return existingId;
            }
        }
        else if (create && !Config.getGlobal().DATABASE_LOCK && reloadIdentifierCache(store.kind)) {
            Integer cached = store.values.get().get(value);
            return cached != null ? cached : lookupMappingCacheId(store, value);
        }
        return null;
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
            mappingCache().invalidate(ConfigHandler.prefix, store.table);
            if (boundedLru) {
                synchronized (cache.reversed) {
                    cache.reversed.forEach((id, value) -> {
                        if (id != null && id.intValue() > 0 && value != null) {
                            mappingCache().putData(ConfigHandler.prefix, store.table, id.intValue(), value);
                        }
                    });
                }
                store.installMaps(cache.values, cache.reversed, cache.maximumId, preserveQueued);
            }
            else {
                cache.values.forEach((value, id) -> {
                    if (id != null && id.intValue() > 0 && value != null) {
                        mappingCache().put(ConfigHandler.prefix, store.table, value, id.intValue());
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
        if (isGlobalPrimaryThread()) {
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
            mappingCache().invalidate(ConfigHandler.prefix, "world");
            cache.values.forEach((value, id) -> {
                if (id != null && id.intValue() > 0 && value != null) {
                    mappingCache().put(ConfigHandler.prefix, "world", value, id.intValue());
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

    static boolean checkDatabaseLock(Statement statement, boolean allowMissingMySQLTable) {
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
        if (!startup || !isFolia) return initializeStorage(startup);
        // During Folia onEnable the global scheduler has not started ticking. Only the
        // synchronous enable thread may initialize directly; reloads still use the scheduler.
        ENABLE_THREAD.set(true);
        try {
            return initializeStorage(true);
        }
        finally {
            ENABLE_THREAD.remove();
        }
    }

    private static boolean initializeStorage(boolean startup) {
        boolean databaseCutoverStarted = false;
        ServerStateSnapshot snapshot;

        try {
            boolean automaticRecovery = !startup && CoreProtectRuntime.isAutomaticRecoveryInitializationActive();
            snapshot = loadConfigAndPrepareSnapshot(automaticRecovery);

            // C10: On /hp reload, if database connection/pool/prefix/engine settings are unchanged
            // and existing HikariCP pools + advisory lock are healthy, reuse pools and skip ~190-RTT
            // schema initialization.
            if (shouldReuseDatabaseOnReload(startup, automaticRecovery)) {
                reconcileReusedDatabasePools();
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
            cleanupAfterCutoverFailure(startup, databaseCutoverStarted);
            throw e;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            cleanupAfterCutoverFailure(startup, databaseCutoverStarted);
            return false;
        }

        return completeDatabaseStartupAndPatch(startup, snapshot);
    }

    private static void cleanupAfterCutoverFailure(boolean startup, boolean databaseCutoverStarted) {
        if (startup || databaseCutoverStarted) {
            cleanupFailedInitialization(startup);
        }
    }

    private static ServerStateSnapshot loadConfigAndPrepareSnapshot(boolean automaticRecovery) throws Exception {
        if (automaticRecovery) {
            applyReloadSnapshot(CoreProtectRuntime.automaticRecoverySnapshot());
        }
        else {
            BukkitAdapter.loadAdapter();
            PaperAdapter.loadAdapter();
            BlockGroup.initialize();
            prepareConfigForInitialization();
        }

        ServerStateSnapshot snapshot = captureServerStateSnapshotIfAvailable();
        if (!automaticRecovery) {
            applyLoadedConfig();
        }
        return snapshot;
    }

    private static boolean shouldReuseDatabaseOnReload(boolean startup, boolean automaticRecovery) {
        return !startup && !automaticRecovery
                && DatabaseResources.active().matchesInstalledConfig(captureReloadSnapshot())
                && canReuseHealthyDatabasePools();
    }

    private static void reconcileReusedDatabasePools() throws SQLException {
        try (Connection connection = Database.getConnection(true, 0)) {
            if (connection == null) {
                if (databaseType.isTimescaleDB()) {
                    throw new SQLException("Cannot reconcile TimescaleDB compression policy during reload");
                }
            }
            else {
                if (databaseType.isTimescaleDB()) {
                    // Pool identity excludes compression policy. Reconcile idempotently even on retry
                    // after a failed reload, when the in-memory config already has the new value.
                    PostgresSchema.refreshHotWindow(connection, prefix, Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS);
                }
                refreshDatabaseCapabilities(connection);
            }
        }
        StorageStatus.invalidateCache();
    }

    private static boolean completeDatabaseStartupAndPatch(boolean startup, ServerStateSnapshot snapshot) {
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
                initializeWorldEditLoggingIfEligible(startup);
                return !startup || Database.hasActiveRelationalLock() || checkDatabaseLock(statement);
            }
        }
    }

    private static void initializeWorldEditLoggingIfEligible(boolean startup) {
        if (!shouldSyncWorldEditLogging(startup)) {
            return;
        }
        try {
            runOnPrimaryThread(ConfigHandler::syncWorldEditIntegration);
        }
        catch (CancellationException e) {
            if (startup) {
                throw e;
            }
        }
    }

    private static boolean shouldSyncWorldEditLogging(boolean startup) {
        if (Bukkit.getServer() == null) {
            return false;
        }
        if (startup) {
            return true;
        }
        return !CoreProtectRuntime.isAutomaticRecoveryInitializationActive()
                && !Consumer.databaseReloadShutdownSignal().isDone()
                && !CoreProtectRuntime.active().isShuttingDown();
    }

    private static void syncWorldEditIntegration() {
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
    }

    public static LookupSessionStore lookupSessionStore() {
        return CommandSessions.active().lookups();
    }

    public static InspectSessionStore inspectSessionStore() {
        return CommandSessions.active().inspections();
    }

    public static SavedRollbackStore savedRollbackStore() {
        return CommandSessions.active().rollbacks();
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
            Integer entityId = switch (legacyType) {
                case 1 -> lookupEntityContainer != null ? lookupEntityContainer.get(name) : null;
                case 9 -> lookupEntityInteraction != null ? lookupEntityInteraction.get(name) : null;
                default -> null;
            };
            LookupSession legacy = lookupSessions != null ? lookupSessions.get(name) : null;
            return LegacyInspectHistory.toSession(history, legacyType, page, entityId, legacy != null ? legacy.updatedAt() : 1L);
        }
    }

    public static void clearPlayerState(String playerName) {
        if (playerName == null || playerName.isEmpty()) {
            return;
        }
        synchronized (lookupThrottle) {
            CoreProtectRuntime.active().commandState().forgetLookup(playerName);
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
        entityBlockMapper.remove(playerName);
    }

    public static void clearLookupSessions() {
        synchronized (lookupThrottle) {
            CoreProtectRuntime.active().commandState().clearLookups();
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
        private final boolean mariaDbConfigured;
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
            this(databaseType, false, mysqlHost, mysqlPort, mysqlDatabase, mysqlUsername, mysqlPassword,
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
            this(databaseType, false, mysqlHost, mysqlPort, mysqlDatabase, mysqlUsername, mysqlPassword,
                    mysqlUseSsl, mysqlAllowPublicKeyRetrieval, postgresHost, postgresPort, postgresDatabase,
                    postgresSchema, postgresUsername, postgresPassword, postgresSslMode,
                    postgresAsyncCommit, maximumPoolSize, tablePrefix, databaseLockEnabled);
        }

        public ReloadSnapshot(DatabaseType databaseType, boolean mariaDbConfigured,
                String mysqlHost, int mysqlPort, String mysqlDatabase, String mysqlUsername, String mysqlPassword,
                boolean mysqlUseSsl, boolean mysqlAllowPublicKeyRetrieval,
                String postgresHost, int postgresPort, String postgresDatabase, String postgresSchema,
                String postgresUsername, String postgresPassword, String postgresSslMode,
                boolean postgresAsyncCommit, int maximumPoolSize, String tablePrefix, boolean databaseLockEnabled) {
            this.databaseType = databaseType;
            this.mariaDbConfigured = mariaDbConfigured;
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
            return other != null
                    && sameCommonPoolSettings(other)
                    && sameMysqlSettings(other)
                    && samePostgresSettings(other);
        }

        private boolean sameCommonPoolSettings(ReloadSnapshot other) {
            return databaseType == other.databaseType
                    && maximumPoolSize == other.maximumPoolSize
                    && Objects.equals(tablePrefix, other.tablePrefix)
                    && databaseLockEnabled == other.databaseLockEnabled;
        }

        private boolean sameMysqlSettings(ReloadSnapshot other) {
            return mariaDbConfigured == other.mariaDbConfigured
                    && Objects.equals(mysqlHost, other.mysqlHost)
                    && mysqlPort == other.mysqlPort
                    && Objects.equals(mysqlDatabase, other.mysqlDatabase)
                    && Objects.equals(mysqlUsername, other.mysqlUsername)
                    && Objects.equals(mysqlPassword, other.mysqlPassword)
                    && mysqlUseSsl == other.mysqlUseSsl
                    && mysqlAllowPublicKeyRetrieval == other.mysqlAllowPublicKeyRetrieval;
        }

        private boolean samePostgresSettings(ReloadSnapshot other) {
            return Objects.equals(postgresHost, other.postgresHost)
                    && postgresPort == other.postgresPort
                    && Objects.equals(postgresDatabase, other.postgresDatabase)
                    && Objects.equals(postgresSchema, other.postgresSchema)
                    && Objects.equals(postgresUsername, other.postgresUsername)
                    && Objects.equals(postgresPassword, other.postgresPassword)
                    && Objects.equals(postgresSslMode, other.postgresSslMode)
                    && postgresAsyncCommit == other.postgresAsyncCommit;
        }

        public DatabaseType databaseType() {
            return databaseType;
        }

        public boolean mariaDbConfigured() {
            return mariaDbConfigured;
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

        public boolean postgresAsyncCommit() {
            return postgresAsyncCommit;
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
        var pools = databaseSnapshot();
        HikariDataSource writePool = pools.write();
        HikariDataSource readPool = pools.read();
        if (writePool == null || writePool.isClosed()) return false;
        // MySQL can intentionally share the write pool when the configured read size is zero.
        boolean sharedMysqlPool = databaseType.isMySQL() && mysqlReadPoolSize() == 0;
        if (readPool == null ? !sharedMysqlPool : readPool.isClosed()) return false;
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
                ConnectionPoolSettings.isMariaDbConfigured(),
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
        if (hasPostgresEndpointChanged(previous, next)) {
            notes.add(Phrase.build(Phrase.RELOAD_NOTE_POSTGRES_ENDPOINT));
        }
        if (!Objects.equals(previous.tablePrefix, next.tablePrefix)) {
            notes.add(Phrase.build(Phrase.RELOAD_NOTE_TABLE_PREFIX, previous.tablePrefix, next.tablePrefix));
        }
        appendQueueRestartNote(notes);
        return notes.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(notes);
    }

    private static boolean hasPostgresEndpointChanged(ReloadSnapshot previous, ReloadSnapshot next) {
        if (previous.databaseType == null || next.databaseType == null) {
            return false;
        }
        if (!previous.databaseType.isPostgreSQL() || !next.databaseType.isPostgreSQL()) {
            return false;
        }
        return !Objects.equals(previous.postgresHost, next.postgresHost)
                || previous.postgresPort != next.postgresPort
                || !Objects.equals(previous.postgresDatabase, next.postgresDatabase)
                || !Objects.equals(previous.postgresSchema, next.postgresSchema)
                || !Objects.equals(previous.postgresSslMode, next.postgresSslMode);
    }

    private static void appendQueueRestartNote(List<String> notes) {
        if (!Consumer.isRunning()) {
            return;
        }
        var queue = Consumer.getIngestQueue();
        if (queue == null) {
            return;
        }
        String note = MemoryDiagnostics.restartNote(queue.maxInMemoryCapacity(), MemoryConfig.active());
        if (!note.isEmpty()) {
            notes.add(note);
        }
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

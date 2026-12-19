package net.coreprotect.database;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.ColdChunkMergePolicy;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MemoryConfig;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.language.Phrase;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.rollback.RollbackUpdateTargets;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.OperationTiming;
import net.coreprotect.utility.Throwables;

import top.minesunshineone.hyperprotect.database.PurgeLease;
import top.minesunshineone.hyperprotect.database.postgres.DeduplicationStore;
import top.minesunshineone.hyperprotect.database.postgres.PostgresAdvisoryLock;
import top.minesunshineone.hyperprotect.database.postgres.PostgresColdChunkMerge;
import top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

public class Database extends Queue {

    public static final int SIGN = 0;
    public static final int BLOCK = 1;
    public static final int SKULL = 2;
    public static final int CONTAINER = 3;
    public static final int WORLD = 4;
    public static final int CHAT = 5;
    public static final int COMMAND = 6;
    public static final int SESSION = 7;
    public static final int ENTITY = 8;
    public static final int MATERIAL = 9;
    public static final int ART = 10;
    public static final int ENTITY_MAP = 11;
    public static final int BLOCKDATA = 12;
    public static final int ITEM = 13;
    public static final int ENTITY_CONTAINER = 15;
    public static final int ENTITY_INTERACTION = 16;

    public static final int DATABASE_LOCK_INACTIVE = 0;
    public static final int DATABASE_LOCK_ACTIVE = 1;
    public static final int DATABASE_LOCK_MIGRATION_INCOMPLETE = 2;

    public enum LockClaimOutcome {
        CLAIMED,
        DISABLED
    }

    private static final int ROLLED_BACK_UPDATE_BATCH_SIZE = 1000;

    private static final Map<Integer, String> SQL_QUERIES = new HashMap<>();
    private static final Set<Connection> ACTIVE_CONNECTIONS = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final ThreadLocal<Boolean> TRANSACTION_ROLLBACK_ONLY = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> TRANSACTION_ROLLBACK_ACKNOWLEDGED = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Connection> BOUND_LOCK_CONNECTION = new ThreadLocal<>();
    private static final DatabaseMappingCache MAPPING_CACHE = new DatabaseMappingCache();
    private static final DeduplicationStore DEDUP_STORE = new DeduplicationStore();

    public static void applyMemoryConfig(MemoryConfig memoryConfig) {
        if (memoryConfig != null) {
            DEDUP_STORE.resize(memoryConfig.dedupCacheBytes());
        }
    }
    private static volatile RelationalDatabaseLock activeRelationalLock;
    private static volatile PostgresAdvisoryLock activePostgresAdvisoryLock;
    private static volatile boolean migrationLeaseActive;
    private static final AtomicBoolean AUTO_PURGE_RUNNING = new AtomicBoolean(false);
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    static {
        SQL_QUERIES.put(SIGN, "INSERT INTO %sprefix%sign (time, %user%, wid, x, y, z, action, color, color_secondary, data, waxed, face, line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(BLOCK, "INSERT INTO %sprefix%block (time, %user%, wid, x, y, z, type, data, meta, blockdata, action, rolled_back) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(SKULL, "INSERT INTO %sprefix%skull (time, owner, skin) VALUES (?, ?, ?)");
        SQL_QUERIES.put(CONTAINER, "INSERT INTO %sprefix%container (time, %user%, wid, x, y, z, type, data, amount, metadata, action, rolled_back) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(ITEM, "INSERT INTO %sprefix%item (time, %user%, wid, x, y, z, type, data, amount, action, rolled_back) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(WORLD, "INSERT INTO %sprefix%world (id, world) VALUES (?, ?)");
        SQL_QUERIES.put(CHAT, "INSERT INTO %sprefix%chat (time, %user%, wid, x, y, z, message) VALUES (?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(COMMAND, "INSERT INTO %sprefix%command (time, %user%, wid, x, y, z, message) VALUES (?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(SESSION, "INSERT INTO %sprefix%session (time, %user%, wid, x, y, z, action) VALUES (?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(ENTITY, "INSERT INTO %sprefix%entity (time, data) VALUES (?, ?)");
        SQL_QUERIES.put(MATERIAL, "INSERT INTO %sprefix%material_map (id, material) VALUES (?, ?)");
        SQL_QUERIES.put(ART, "INSERT INTO %sprefix%art_map (id, art) VALUES (?, ?)");
        SQL_QUERIES.put(ENTITY_MAP, "INSERT INTO %sprefix%entity_map (id, entity) VALUES (?, ?)");
        SQL_QUERIES.put(BLOCKDATA, "INSERT INTO %sprefix%blockdata_map (id, data_hash, data) VALUES (?, ?, ?)");
        SQL_QUERIES.put(ENTITY_CONTAINER, "INSERT INTO %sprefix%entity_container (time, %user%, entity_spawn_rowid, wid, x, y, z, type, data, amount, metadata, action, rolled_back) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        SQL_QUERIES.put(ENTITY_INTERACTION, "INSERT INTO %sprefix%entity_interaction (time, %user%, entity_spawn_rowid, wid, x, y, z, type, action, metadata, rolled_back) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    }

    public static void beginTransaction(Statement statement, DatabaseType databaseType) throws SQLException {
        Consumer.transacting = true;
        TRANSACTION_ROLLBACK_ONLY.set(false);
        TRANSACTION_ROLLBACK_ACKNOWLEDGED.set(false);
        boolean started = false;
        try {
            if (databaseType.isMySQL()) {
                statement.executeUpdate("START TRANSACTION");
            }
            else {
                statement.executeUpdate("BEGIN");
            }
            started = true;
        }
        finally {
            if (!started) {
                clearTransactionState();
            }
        }
    }

    public static void commitTransaction(Statement statement, DatabaseType databaseType) throws TransactionCommitException {
        boolean rollbackOnly = isTransactionRollbackOnly();
        Exception failure = null;
        try {
            if (commitTransactionChecked(statement, databaseType)) {
                return;
            }
        }
        catch (SQLException | InterruptedException exception) {
            failure = exception;
        }
        try {
            if (!rollbackOnly) {
                rollbackTransaction(statement, databaseType);
            }
        }
        finally {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        throw new TransactionCommitException(failure);
    }

    public static boolean commitTransactionChecked(Statement statement, DatabaseType databaseType) throws SQLException, InterruptedException {
        return commitTransactionChecked(statement, databaseType, null);
    }

    public static boolean commitTransactionChecked(Statement statement, DatabaseType databaseType, Runnable onCommitAttempt) throws SQLException, InterruptedException {
        return commitTransactionChecked(statement, databaseType, onCommitAttempt, null);
    }

    public static boolean commitTransactionChecked(Statement statement, DatabaseType databaseType, Runnable onCommitAttempt, AtomicReference<Exception> failureOut) throws SQLException, InterruptedException {
        if (failureOut != null) {
            failureOut.set(null);
        }
        if (TRANSACTION_ROLLBACK_ONLY.get()) {
            rollbackTransaction(statement, databaseType);
            return false;
        }

        try {
            if (onCommitAttempt != null) {
                onCommitAttempt.run();
            }
            statement.executeUpdate("COMMIT");
            return true;
        }
        catch (Exception e) {
            if (failureOut != null) {
                failureOut.set(e);
            }
            reportDatabaseFailure(e);
            return false;
        }
        finally {
            clearTransactionState();
        }
    }

    public static boolean rollbackTransaction(Statement statement, DatabaseType databaseType) {
        boolean rolledBack = false;
        try {
            statement.executeUpdate("ROLLBACK");
            rolledBack = true;
        }
        catch (Exception e) {
            reportDatabaseFailure(e);
        }
        finally {
            clearTransactionState();
        }
        return rolledBack;
    }

    private static void clearTransactionState() {
        Consumer.transacting = false;
        Consumer.interrupt = false;
        TRANSACTION_ROLLBACK_ONLY.remove();
        TRANSACTION_ROLLBACK_ACKNOWLEDGED.remove();
    }

    public static void acknowledgeRollbackOnlyTransaction() {
        if (TRANSACTION_ROLLBACK_ONLY.get()) {
            TRANSACTION_ROLLBACK_ACKNOWLEDGED.set(true);
        }
    }

    static boolean isTransactionRollbackOnly() {
        return TRANSACTION_ROLLBACK_ONLY.get();
    }

    static boolean isRollbackOnlyTransactionAcknowledged() {
        return TRANSACTION_ROLLBACK_ONLY.get() && TRANSACTION_ROLLBACK_ACKNOWLEDGED.get();
    }

    public static void executeSavepoint(Statement statement, String name, SavepointOperation operation) throws Exception {
        statement.execute("SAVEPOINT " + name);
        try {
            operation.execute();
            statement.execute("RELEASE SAVEPOINT " + name);
        }
        catch (Exception e) {
            try {
                statement.execute("ROLLBACK TO SAVEPOINT " + name);
            }
            catch (Exception rollbackException) {
                TRANSACTION_ROLLBACK_ONLY.set(true);
                e.addSuppressed(rollbackException);
            }
            try {
                statement.execute("RELEASE SAVEPOINT " + name);
            }
            catch (Exception releaseException) {
                TRANSACTION_ROLLBACK_ONLY.set(true);
                e.addSuppressed(releaseException);
            }
            throw e;
        }
    }

    public static void setMultiInt(PreparedStatement statement, int value, int count) {
        try {
            for (int i = 1; i <= count; i++) {
                statement.setInt(i, value);
            }
        }
        catch (Exception e) {
            reportDatabaseFailure(e);
        }
    }

    public static boolean hasReturningKeys() {
        return hasReturningKeys(ConfigHandler.databaseType);
    }

    static boolean hasReturningKeys(DatabaseType databaseType) {
        return databaseType != null && databaseType.isPostgreSQL();
    }

    static DatabaseType resolveDatabaseType(Connection connection) {
        if (connection != null) {
            try {
                DatabaseMetaData metadata = connection.getMetaData();
                if (metadata != null) {
                    DatabaseType matched = matchDatabaseType(metadata.getDatabaseProductName());
                    if (matched != null) {
                        return matched;
                    }
                    matched = matchDatabaseType(metadata.getURL());
                    if (matched != null) {
                        return matched;
                    }
                    matched = matchDatabaseType(metadata.getDriverName());
                    if (matched != null) {
                        return matched;
                    }
                }
            }
            catch (SQLException ignored) {
            }
        }
        return ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
    }

    private static DatabaseType matchDatabaseType(String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return null;
        }
        String lower = descriptor.toLowerCase(Locale.ROOT);
        if (lower.contains("postgresql") || lower.contains("postgres")) {
            return ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB
                    ? DatabaseType.POSTGRESQL_TIMESCALEDB
                    : DatabaseType.POSTGRESQL;
        }
        if (lower.contains("mysql") || lower.contains("mariadb")) {
            return DatabaseType.MYSQL;
        }
        return null;
    }

    public static void handleWriteFailure(Exception exception) {
        if (Process.isConsumerWriteFailurePropagationActive()) {
            if (exception instanceof DatabaseWriteException) {
                throw (DatabaseWriteException) exception;
            }
            throw new DatabaseWriteException(exception);
        }
        ErrorReporter.report(exception);
    }

    public static void reportDatabaseFailure(Throwable failure) {
        ErrorReporter.report(failure);
    }

    public static void containerBreakCheck(String user, Material type, Object container, ItemStack[] contents, Location location) {
        if (type != null && BlockGroup.CONTAINERS.contains(type) && location != null) {
            Config config = Config.getConfig(location.getWorld());
            boolean itemTransaction = type == Material.ARMOR_STAND || ItemUtils.isItemFrame(type);
            if (config != null && (itemTransaction ? config.ITEM_TRANSACTIONS : config.CONTAINER_TRANSACTIONS)) {
                try {
                    if (contents == null) {
                        contents = ItemUtils.getContainerContents(type, container, location);
                    }
                    if (contents != null) {
                        if (BlockGroup.SHULKER_BOXES.contains(type)) {
                            InventoryChangeListener.flushPendingContainer(location, contents);
                        }
                        else {
                            InventoryChangeListener.queueContainerBreak(user, location, type, contents);
                        }
                    }
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
    }

    public static Connection getConnection(boolean onlyCheckTransacting) {
        return getConnection(false, false, onlyCheckTransacting, 1000);
    }

    public static Connection getConnection(boolean force, int waitTime) {
        return getConnection(force, false, false, waitTime);
    }

    public static Connection getConnection(boolean force, boolean startup, boolean onlyCheckTransacting, int waitTime) {
        if (!databaseAccessAllowed(force)) {
            return null;
        }
        try {
            return openRegisteredConnection(force, true);
        }
        catch (Exception exception) {
            ConfigHandler.databaseReachable = false;
            DatabaseType databaseType = ConfigHandler.databaseType;
            if (databaseType != null && databaseType.isMySQL()) {
                Chat.sendConsoleMessage(Color.RED + "[" + ConfigHandler.EDITION_NAME + "] " + Phrase.build(Phrase.MYSQL_UNAVAILABLE));
            }
            else if (databaseType != null && databaseType.isPostgreSQL()) {
                Chat.sendConsoleMessage(Color.RED + "[" + ConfigHandler.EDITION_NAME + "] Unable to connect to " + databaseType.getDisplayName() + " server.");
            }
            ErrorReporter.report(exception);
        }
        return null;
    }

    private static boolean databaseAccessAllowed(boolean force) {
        return !Consumer.isDatabaseReloadBlocked() && (force || (!ConfigHandler.converterRunning && !ConfigHandler.purgeRunning));
    }

    private static Connection openRegisteredConnection(boolean force, boolean publishReachability) throws Exception {
        Consumer.lockDatabaseAccess();
        try {
            if (!databaseAccessAllowed(force)) {
                return null;
            }
            var dataSource = ConfigHandler.hikariDataSource;
            if (dataSource == null) {
                DatabaseType type = ConfigHandler.databaseType;
                String name = type != null ? type.getDisplayName() : "database";
                throw new SQLException("The HyperProtect " + name + " connection pool is unavailable");
            }
            Connection connection = dataSource.getConnection();
            if (connection != null) {
                registerConnection(connection);
                if (publishReachability) {
                    ConfigHandler.databaseReachable = true;
                }
            }
            return connection;
        }
        finally {
            Consumer.unlockDatabaseAccess();
        }
    }

    public static boolean awaitConnectionDrain(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (hasActiveConnections()) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(10L);
        }
        return true;
    }

    private static void registerConnection(Connection connection) {
        synchronized (ACTIVE_CONNECTIONS) {
            removeClosedConnections(false);
            ACTIVE_CONNECTIONS.add(connection);
        }
    }

    private static boolean hasActiveConnections() {
        synchronized (ACTIVE_CONNECTIONS) {
            removeClosedConnections(true);
            return !ACTIVE_CONNECTIONS.isEmpty();
        }
    }

    private static boolean hasActiveConnectionsForLock() {
        synchronized (ACTIVE_CONNECTIONS) {
            removeClosedConnections(false);
            return !ACTIVE_CONNECTIONS.isEmpty();
        }
    }

    private static void removeClosedConnections(boolean draining) {
        Iterator<Connection> iterator = ACTIVE_CONNECTIONS.iterator();
        while (iterator.hasNext()) {
            Connection connection = iterator.next();
            try {
                if (connection.isClosed()) {
                    iterator.remove();
                }
            }
            catch (SQLException exception) {
                if (draining) {
                    try {
                        connection.close();
                    }
                    catch (SQLException closeException) {
                        exception.addSuppressed(closeException);
                    }
                    iterator.remove();
                    reportDatabaseFailure(exception);
                }
            }
        }
    }

    public static Connection getReadOnlyConnection() {
        return getReadOnlyConnection(false);
    }

    public static Connection getReadOnlyConnection(boolean force) {
        if (!databaseAccessAllowed(force)) {
            return null;
        }
        CoreProtectRuntime.DatabaseReadLease preLease = null;
        if (!force && CoreProtectRuntime.isReadGated()) {
            preLease = CoreProtectRuntime.tryAcquireActiveReadLease();
            if (preLease == null) {
                return null;
            }
        }
        boolean wrapped = false;
        try {
            Consumer.lockDatabaseAccess();
            try {
                if (!databaseAccessAllowed(force)) {
                    return null;
                }
                var readPool = ConfigHandler.readOnlyHikariDataSource;
                var dataSource = (readPool != null && !readPool.isClosed()) ? readPool : ConfigHandler.hikariDataSource;
                if (dataSource == null) {
                    DatabaseType type = ConfigHandler.databaseType;
                    String name = type != null ? type.getDisplayName() : "database";
                    throw new SQLException("The HyperProtect " + name + " read-only connection pool is unavailable");
                }
                Connection connection = dataSource.getConnection();
                if (connection != null) {
                    registerConnection(connection);
                    ConfigHandler.databaseReachable = true;
                    if (preLease != null) {
                        wrapped = true;
                        return CoreProtectRuntime.wrapReadConnection(connection, preLease);
                    }
                }
                return connection;
            }
            finally {
                Consumer.unlockDatabaseAccess();
            }
        }
        catch (Exception exception) {
            ConfigHandler.databaseReachable = false;
            ErrorReporter.report(exception);
            return null;
        }
        finally {
            if (preLease != null && !wrapped) {
                preLease.close();
            }
        }
    }

    public static DeduplicationStore deduplicationStore() {
        return DEDUP_STORE;
    }

    public static DatabaseMappingCache mappingCache() {
        return MAPPING_CACHE;
    }

    public static boolean isActiveDatabaseOpen() {
        return ConfigHandler.hikariDataSource != null && !ConfigHandler.hikariDataSource.isClosed();
    }

    public static boolean hasConnection() {
        return ConfigHandler.databaseType != null
                && ConfigHandler.hikariDataSource != null
                && !ConfigHandler.hikariDataSource.isClosed();
    }

    public static Connection openMaintenanceConnection() {
        return openMaintenanceConnection(false);
    }

    /**
     * Opens a dedicated connection for long-running maintenance, purge, migration, or rollback reads.
     * On PostgreSQL / TimescaleDB this opens a direct JDBC connection outside the 4-connection Consumer
     * write pool with {@code socketTimeout=0}, {@code statement_timeout=0}, {@code jit=off},
     * {@code plan_cache_mode=force_custom_plan} and the same verified chunk-skipping setting as the pools.
     * On non-PostgreSQL backends, falls back cleanly to {@link #getConnection(boolean, int)}.
     */
    public static Connection openMaintenanceConnection(boolean force) {
        if (!databaseAccessAllowed(force)) {
            return null;
        }
        DatabaseType type = ConfigHandler.databaseType;
        if (type == null || !type.isPostgreSQL()) {
            return getConnection(force, 1000);
        }
        try {
            Consumer.lockDatabaseAccess();
            try {
                if (!databaseAccessAllowed(force)) {
                    return null;
                }
                Connection connection = openDirectPostgresMaintenanceConnection(type);
                if (connection != null) {
                    registerConnection(connection);
                    ConfigHandler.databaseReachable = true;
                }
                return connection;
            }
            finally {
                Consumer.unlockDatabaseAccess();
            }
        }
        catch (Exception exception) {
            ConfigHandler.databaseReachable = false;
            ErrorReporter.report(exception);
            return null;
        }
    }

    private static Connection openDirectPostgresMaintenanceConnection(DatabaseType type) throws SQLException {
        return DriverManager.getConnection(ConfigHandler.postgresJdbcUrl(), ConfigHandler.postgresMaintenanceProperties(type));
    }

    private static Connection openDirectMySQLConnection(int socketTimeoutMs) throws SQLException {
        Properties properties = ConfigHandler.mysqlConnectionProperties();
        if (ConfigHandler.username != null) {
            properties.setProperty("user", ConfigHandler.username);
        }
        String mysqlPassword = ConfigHandler.getMysqlPassword();
        if (mysqlPassword != null && !mysqlPassword.isEmpty()) {
            properties.setProperty("password", mysqlPassword);
        }
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", Integer.toString(socketTimeoutMs));
        properties.setProperty("sessionVariables", "innodb_lock_wait_timeout=4,lock_wait_timeout=4");
        return DriverManager.getConnection(ConfigHandler.mysqlJdbcUrl(), properties);
    }

    public static Connection openRelationalLockConnection() throws SQLException {
        DatabaseType type = ConfigHandler.databaseType;
        if (type == null) {
            return null;
        }
        if (type.isMySQL()) {
            return openDirectMySQLConnection(5000);
        }
        if (type.isPostgreSQL()) {
            Properties properties = ConfigHandler.postgresConnectionProperties();
            return DriverManager.getConnection(ConfigHandler.postgresJdbcUrl(), properties);
        }
        return null;
    }

    public static LockClaimOutcome claimRelationalDatabaseLock(boolean enabled, Long retainedTime, boolean wait) throws SQLException {
        if (ConfigHandler.databaseType == null) {
            return null;
        }
        releaseRelationalLock(retainedTime == null);

        if (ConfigHandler.databaseType.isPostgreSQL()) {
            if (!enabled) {
                return LockClaimOutcome.DISABLED;
            }
            PostgresAdvisoryLock advisoryLock = PostgresAdvisoryLock.acquire(
                    Database::openRelationalLockConnection,
                    ConfigHandler.postgresSchema,
                    ConfigHandler.prefix,
                    wait,
                    PostgresAdvisoryLock.DEFAULT_STARTUP_WAIT_MILLIS,
                    PostgresAdvisoryLock.DEFAULT_RETRY_MILLIS);
            activePostgresAdvisoryLock = advisoryLock;
            return LockClaimOutcome.CLAIMED;
        }

        int configuredPoolSize = Math.max(1, ConfigHandler.maximumPoolSize);
        boolean usePoolForClaim = (!enabled || configuredPoolSize <= 1) && ConfigHandler.hikariDataSource != null;
        RelationalDatabaseLock.ConnectionFactory factory = usePoolForClaim
                ? () -> ConfigHandler.hikariDataSource.getConnection()
                : Database::openRelationalLockConnection;
        boolean pooledConnection = usePoolForClaim && enabled;
        BooleanSupplier connectionBusyCheck = pooledConnection ? Database::hasActiveConnectionsForLock : null;

        RelationalDatabaseLock lock = RelationalDatabaseLock.claim(
                factory, ConfigHandler.prefix, enabled, retainedTime, wait, Consumer::haltPersistence,
                pooledConnection, connectionBusyCheck, null);
        if (!enabled) {
            return LockClaimOutcome.DISABLED;
        }
        if (lock == null) {
            return null;
        }
        activeRelationalLock = lock;
        return LockClaimOutcome.CLAIMED;
    }

    public static final class LockBinding implements AutoCloseable {

        private final Connection previous;

        private LockBinding(Connection previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                BOUND_LOCK_CONNECTION.remove();
            }
            else {
                BOUND_LOCK_CONNECTION.set(previous);
            }
        }
    }

    public static LockBinding bindLockConnection(Connection connection) {
        if (connection == null) {
            return null;
        }
        Connection previous = BOUND_LOCK_CONNECTION.get();
        BOUND_LOCK_CONNECTION.set(connection);
        return new LockBinding(previous);
    }

    public static RelationalDatabaseLock.LeaseScope beginInProcessLeaseWork() {
        RelationalDatabaseLock lock = activeRelationalLock;
        if (lock == null || !lock.isPooledConnection()) {
            return null;
        }
        return lock.beginInProcessWork();
    }

    public static void renewRelationalLockOnConnection(Connection connection) {
        RelationalDatabaseLock lock = activeRelationalLock;
        if (lock != null && lock.isPooledConnection()) {
            lock.renewOnConnection(connection);
        }
    }

    public static boolean hasActiveRelationalLock() {
        return activeRelationalLock != null || activePostgresAdvisoryLock != null;
    }

    public static boolean isRelationalLockLost() {
        if (!Config.getGlobal().DATABASE_LOCK) {
            return false;
        }
        PostgresAdvisoryLock pgLock = activePostgresAdvisoryLock;
        if (pgLock != null) {
            return !pgLock.isHeld();
        }
        RelationalDatabaseLock lock = activeRelationalLock;
        return lock != null && !lock.isOwned();
    }

    public static void revalidateRelationalDatabaseLock() {
        PostgresAdvisoryLock pgLock = activePostgresAdvisoryLock;
        if (pgLock != null) {
            if (!pgLock.verifyAlive(3)) {
                throw new RelationalDatabaseLock.DatabaseLockOwnershipException(
                        "PostgreSQL session advisory lock '" + pgLock.lockKey() + "' was lost");
            }
            return;
        }
        RelationalDatabaseLock lock = activeRelationalLock;
        if (lock != null) {
            Connection bound = BOUND_LOCK_CONNECTION.get();
            if (bound != null) {
                lock.renewOnConnection(bound);
            }
            else {
                lock.revalidate();
            }
        }
    }

    public static void runSchemaChange(Connection connection, SchemaChangeAction work) throws SQLException {
        Objects.requireNonNull(work, "work");
        work.execute(connection);
    }

    public static <T> T runSchemaChange(Connection connection, RelationalDatabaseLock.SchemaChangeWork<T> work) throws SQLException {
        Objects.requireNonNull(work, "work");
        return work.execute(connection);
    }

    public static void suspendRelationalLock() {
        releaseRelationalLock(false);
    }

    public static void setMigrationLeaseActive(boolean active) {
        migrationLeaseActive = active;
    }

    public static boolean isMigrationLeaseActive() {
        return migrationLeaseActive;
    }

    public static boolean isLockOwnershipFailure(Throwable failure) {
        return Throwables.anyMatch(failure, RelationalDatabaseLock.DatabaseLockOwnershipException.class);
    }

    private static void releaseRelationalLock(boolean releaseOwnership) {
        PostgresAdvisoryLock pgLock = activePostgresAdvisoryLock;
        activePostgresAdvisoryLock = null;
        if (pgLock != null) {
            try {
                pgLock.close();
            }
            catch (Exception e) {
                reportDatabaseFailure(e);
            }
        }
        RelationalDatabaseLock lock = activeRelationalLock;
        activeRelationalLock = null;
        if (lock != null) {
            try {
                lock.close(releaseOwnership);
            }
            catch (Exception e) {
                reportDatabaseFailure(e);
            }
        }
    }

    public static void closeConnection() {
        releaseRelationalLock(true);
        ConfigHandler.postgresInitResult = null;
        if (ConfigHandler.readOnlyHikariDataSource != null) {
            try {
                ConfigHandler.readOnlyHikariDataSource.close();
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                ConfigHandler.readOnlyHikariDataSource = null;
            }
        }
        if (ConfigHandler.hikariDataSource != null) {
            try {
                ConfigHandler.hikariDataSource.close();
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                ConfigHandler.hikariDataSource = null;
            }
        }
        MAPPING_CACHE.clear();
        DEDUP_STORE.clearCaches();
        PostgresCopyWriteBatch.sharedHiLo().reset();
    }

    public static boolean hasIncompleteMigrationMarker() throws SQLException {
        try (Connection connection = openRegisteredConnection(true, false)) {
            if (connection == null) {
                throw new SQLException("Unable to open the database to inspect its migration marker");
            }
            String sql = "SELECT 1 FROM " + ConfigHandler.prefix + "database_lock WHERE rowid=1 AND status=" + DATABASE_LOCK_MIGRATION_INCOMPLETE + " LIMIT 1";
            try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery(sql)) {
                return resultSet.next();
            }
        }
        catch (SQLException exception) {
            throw exception;
        }
        catch (Exception exception) {
            throw new SQLException("Unable to inspect the HyperProtect database migration marker", exception);
        }
    }

    public static ConsumerWriteBatch openConsumerWriteBatch(Connection connection) throws SQLException {
        if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL()) {
            return new PostgresCopyWriteBatch(connection, ConfigHandler.databaseType);
        }
        return new RelationalConsumerWriteBatch(connection, ConfigHandler.databaseType, activeRelationalLock);
    }

    public static void recordDatabaseVersion(Statement statement, String version) throws SQLException {
        int timestamp = (int) (System.currentTimeMillis() / 1000L);
        runSchemaChange(statement.getConnection(), connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO " + ConfigHandler.prefix + "version (time,version) VALUES (?,?)")) {
                insert.setInt(1, timestamp);
                insert.setString(2, version);
                insert.executeUpdate();
            }
        });
    }

    public static void performRolledBackUpdateChecked(Statement statement, int rolledBack, List<Long> rowIds, int table) throws SQLException {
        performRolledBackUpdateChecked(statement, rolledBack, rowIds, table, TablePrefix.current(), ConfigHandler.databaseType);
    }

    static void performRolledBackUpdateChecked(Statement statement, int rolledBack, List<Long> rowIds, int table,
            TablePrefix tables, DatabaseType databaseType) throws SQLException {
        if (databaseType != null && databaseType.isPostgreSQL()) {
            short tableId = PostgresRollbackState.tableIdForTarget(table);
            PostgresRollbackState.applyByRowIds(
                    statement.getConnection(),
                    tables.raw(),
                    tableId,
                    rolledBack,
                    rowIds,
                    System.currentTimeMillis() / 1000L);
            return;
        }
        String tableName = getRolledBackTableName(table);
        int listSize = rowIds.size();
        for (int startIndex = 0; startIndex < listSize; startIndex += ROLLED_BACK_UPDATE_BATCH_SIZE) {
            int endIndex = Math.min(startIndex + ROLLED_BACK_UPDATE_BATCH_SIZE, listSize);
            StringBuilder rowIdsSql = new StringBuilder();
            for (int index = startIndex; index < endIndex; index++) {
                if (index > startIndex) {
                    rowIdsSql.append(',');
                }
                rowIdsSql.append(rowIds.get(index).longValue());
            }

            String where = "rowid IN(" + rowIdsSql + ")";
            int expected = endIndex - startIndex;
            int updated = statement.executeUpdate("UPDATE " + tables.raw() + tableName + " SET rolled_back=" + rolledBack + " WHERE " + where);
            if (updated == expected) {
                continue;
            }

            try (ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + tables.raw() + tableName + " WHERE " + where + " AND rolled_back=" + rolledBack)) {
                if (resultSet.next() && resultSet.getInt(1) == expected) {
                    continue;
                }
            }
            throw new SQLException("Expected " + expected + " rolled-back row updates in " + tableName + ", updated " + updated);
        }
    }

    private static String getRolledBackTableName(int table) {
        if (table == RollbackUpdateTargets.SIGN) {
            return "sign";
        }
        if (table == RollbackUpdateTargets.ENTITY_CONTAINER) {
            return "entity_container";
        }
        if (RollbackUpdateTargets.updatesContainerTable(table)) {
            return "container";
        }
        if (RollbackUpdateTargets.updatesItemTable(table)) {
            return "item";
        }
        return "block";
    }

    public static PreparedStatement prepareStatement(Connection connection, int type, boolean keys) {
        try {
            return prepareStatement(connection, type, keys, TablePrefix.current(), resolveDatabaseType(connection));
        }
        catch (Exception e) {
            reportDatabaseFailure(e);
            return null;
        }
    }

    static PreparedStatement prepareStatement(Connection connection, int type, boolean keys, TablePrefix tables, DatabaseType dialect) throws SQLException {
        String template = SQL_QUERIES.get(type);
        if (template == null) {
            throw new SQLException("Unknown write statement: " + type);
        }
        String sql = template.replace("%sprefix%", tables.raw()).replace("%user%", dialect.getUserColumn());
        // A listener can publish the same immutable reservation while the writer is staging it.
        // Only an identical mapping is idempotent; never silently remap an existing PG ID.
        String column = switch (type) { case WORLD -> "world"; case MATERIAL -> "material"; case ART -> "art"; case ENTITY_MAP -> "entity"; default -> null; };
        if (column != null) {
            String table = tables.raw() + (type == WORLD ? "world" : column + "_map");
            if (dialect.isPostgreSQL()) {
                sql += " ON CONFLICT (id) DO UPDATE SET " + column + "=CASE WHEN " + table + "." + column
                        + "=excluded." + column + " THEN excluded." + column + " ELSE NULL END";
            }
            else {
                sql = "INSERT INTO " + table + " (id," + column + ") SELECT v.i,v.s FROM (SELECT ? AS i, ? AS s) v "
                        + "WHERE NOT EXISTS (SELECT 1 FROM " + table + " WHERE id=v.i AND BINARY " + column + "=BINARY v.s)";
            }
        }
        return prepareStatement(connection, sql, keys, dialect);
    }

    static PreparedStatement prepareStatement(Connection connection, String query, boolean keys) {
        try {
            return query == null ? null : prepareStatement(connection, query, keys, resolveDatabaseType(connection));
        }
        catch (Exception e) {
            reportDatabaseFailure(e);
            return null;
        }
    }

    private static PreparedStatement prepareStatement(Connection connection, String query, boolean keys, DatabaseType dialect) throws SQLException {
        String sql = DatabaseSqlDialect.rewrite(query, dialect);
        if (!keys) {
            return connection.prepareStatement(sql);
        }
        return hasReturningKeys(dialect) ? connection.prepareStatement(sql + " RETURNING rowid")
                : connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
    }

    public static Integer findBlockDataId(Connection connection, String prefix, String dataHash, String data) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (data == null) {
            return null;
        }
        String table = (prefix == null ? "" : prefix) + "blockdata_map";
        if (dataHash != null) {
            String hashedQuery = "SELECT id FROM " + table + " WHERE data_hash = ? AND data = ? ORDER BY id ASC LIMIT 1";
            try (PreparedStatement statement = connection.prepareStatement(hashedQuery)) {
                statement.setString(1, dataHash);
                statement.setString(2, data);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet != null && resultSet.next()) {
                        int id = resultSet.getInt(1);
                        if (!resultSet.wasNull() && id > 0) {
                            return id;
                        }
                    }
                }
            }
        }

        String legacyQuery = "SELECT id FROM " + table + " WHERE data_hash IS NULL AND data = ? ORDER BY id ASC LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(legacyQuery)) {
            statement.setString(1, data);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet != null && resultSet.next()) {
                    int id = resultSet.getInt(1);
                    if (!resultSet.wasNull() && id > 0) {
                        return id;
                    }
                }
            }
        }
        return null;
    }

    public static int insertBlockData(Connection connection, DatabaseType databaseType, String prefix, int id, String dataHash, String data) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(data, "data");
        if (id <= 0) {
            throw new IllegalArgumentException("blockdata_map id must be positive: " + id);
        }
        DatabaseType resolvedType = databaseType != null ? databaseType : resolveDatabaseType(connection);
        String resolvedPrefix = prefix == null ? "" : prefix;
        String table = resolvedPrefix + "blockdata_map";

        if (resolvedType.isPostgreSQL()) {
            String sql = "INSERT INTO " + table + " (id, data_hash, data) VALUES (?, ?, ?) ON CONFLICT (data_hash) DO NOTHING RETURNING rowid";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                statement.setString(2, dataHash);
                statement.setString(3, data);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet != null && resultSet.next()) {
                        return id;
                    }
                }
            }
        }
        else {
            String sql = "INSERT INTO " + table + " (id, data_hash, data) VALUES (?, ?, ?)";
            try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                statement.setInt(1, id);
                statement.setString(2, dataHash);
                statement.setString(3, data);
                if (statement.executeUpdate() > 0) {
                    try (ResultSet keys = statement.getGeneratedKeys()) {
                        if (keys != null) {
                            keys.next();
                        }
                    }
                    return id;
                }
            }
            catch (SQLException exception) {
                if (!isUniqueConstraintViolation(exception)) {
                    throw exception;
                }
            }
        }

        Integer existing = findBlockDataId(connection, resolvedPrefix, dataHash, data);
        if (existing != null) {
            return existing.intValue();
        }
        throw new SQLException("Unable to resolve or insert blockdata_map row for hash " + dataHash);
    }

    public static int resolveOrInsertBlockDataId(Connection connection, DatabaseType databaseType, String prefix, String data, boolean create, IntSupplier idAllocator) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(data, "data");
        DatabaseType resolvedType = databaseType != null ? databaseType : resolveDatabaseType(connection);
        String resolvedPrefix = prefix == null ? "" : prefix;
        String dataHash = DatabaseMappingCache.sha256Hex(data);
        Integer existing = findBlockDataId(connection, resolvedPrefix, dataHash, data);
        if (existing != null) {
            return existing.intValue();
        }
        if (!create) {
            return -1;
        }
        Objects.requireNonNull(idAllocator, "idAllocator");
        int candidateId = idAllocator.getAsInt();
        return insertBlockData(connection, resolvedType, resolvedPrefix, candidateId, dataHash, data);
    }

    public static boolean isUniqueConstraintViolation(Throwable failure) {
        return Throwables.anyMatch(failure, current -> {
            if (current instanceof SQLIntegrityConstraintViolationException) {
                return true;
            }
            if (!(current instanceof SQLException)) {
                return false;
            }
            SQLException sqlException = (SQLException) current;
            String sqlState = sqlException.getSQLState();
            if (sqlState != null && sqlState.startsWith("23")) {
                return true;
            }
            int errorCode = sqlException.getErrorCode();
            if (errorCode == 1062 || errorCode == 1586) {
                return true;
            }
            String message = sqlException.getMessage();
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            return lower.contains("violates unique constraint")
                    || lower.contains("unique constraint failed")
                    || lower.contains("duplicate key")
                    || lower.contains("duplicate entry");
        });
    }

    private static void ensureDatabaseLockRow(String prefix, Statement statement) throws SQLException {
        boolean lockInitialized = false;
        String query = "SELECT rowid as id FROM " + prefix + "database_lock WHERE rowid=1 LIMIT 1";
        try (ResultSet resultSet = statement.executeQuery(query)) {
            lockInitialized = resultSet.next();
        }

        if (!lockInitialized) {
            int unixtimestamp = (int) (System.currentTimeMillis() / 1000L);
            statement.executeUpdate("INSERT INTO " + prefix + "database_lock (rowid, status, time) VALUES (1, 0, " + unixtimestamp + ")");
            Process.lastLockUpdate = 0;
        }
    }

    static final List<String> DATABASE_TABLES = Arrays.asList("art_map", "block", "chat", "command", "container", "entity_container", "entity_interaction", "item", "database_lock", "entity", "entity_spawn", "entity_map", "material_map", "blockdata_map", "session", "sign", "skull", "user", "username_log", "version", "world");

    public static void createDatabaseTables(String prefix, boolean forcePrefix, Connection forceConnection, DatabaseType databaseType, boolean purge) {
        createDatabaseTablesInternal(prefix, forcePrefix, forceConnection, databaseType, purge, true);
    }

    public static void createDatabaseTables(String prefix, boolean forcePrefix, Connection forceConnection, DatabaseType databaseType, boolean purge, boolean createIndexes) {
        createDatabaseTablesInternal(prefix, forcePrefix, forceConnection, databaseType, purge, createIndexes);
    }

    private static void createDatabaseTablesInternal(String prefix, boolean forcePrefix, Connection forceConnection, DatabaseType databaseType, boolean purge, boolean createIndexes) {
        ConfigHandler.databaseTables.clear();
        ConfigHandler.databaseTables.addAll(DATABASE_TABLES);

        if (databaseType.isMySQL()) {
            createMySQLTables(prefix, forceConnection, purge);
        }
        else if (databaseType.isPostgreSQL()) {
            createPostgreSQLTables(prefix, forceConnection, databaseType, purge, createIndexes);
        }
    }

    public static void refreshAutoHotWindow() {
        if (ConfigHandler.databaseType != DatabaseType.POSTGRESQL_TIMESCALEDB || Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS != 0) return;
        try (Connection connection = getConnection(false)) {
            if (connection != null && ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB
                    && Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS == 0) {
                PostgresSchema.refreshAutoHotWindow(connection, ConfigHandler.prefix);
            }
        }
        catch (SQLException e) {
            ErrorReporter.report(e); // Keep the existing policy until the next sample.
        }
    }

    public static void ensureNativePartitions() {
        if (ConfigHandler.databaseType != DatabaseType.POSTGRESQL) {
            return;
        }
        try (Connection connection = getConnection(false)) {
            if (connection != null && ConfigHandler.databaseType == DatabaseType.POSTGRESQL) {
                ensureNativePartitions(connection, ConfigHandler.prefix, System.currentTimeMillis() / 1000L);
            }
        }
        catch (SQLException e) {
            ErrorReporter.report(e); // Retry on the next maintenance cycle; 7d precreate window provides ample buffer.
        }
    }

    static int ensureNativePartitions(Connection connection, String prefix, long nowEpochSeconds) throws SQLException {
        return PostgresSchema.ensureNativePartitions(
                connection,
                prefix,
                nowEpochSeconds,
                PostgresSchema.SchemaOptions.defaults(true));
    }

    /**
     * Executes scheduled online auto-purge when {@code auto-purge} is enabled on PostgreSQL / TimescaleDB.
     * Runs on a dedicated maintenance connection without pausing the Consumer write loop.
     */
    public static void runAutoPurgeIfEnabled() {
        Config global = Config.getGlobal();
        long retentionSeconds = global != null ? global.autoPurgeRetentionSeconds() : 0L;
        DatabaseType dbType = ConfigHandler.databaseType;
        if (retentionSeconds < Config.MIN_AUTO_PURGE_RETENTION_SECONDS
                || dbType == null || !dbType.isPostgreSQL()
                || !ConfigHandler.serverRunning
                || ConfigHandler.purgeRunning
                || ConfigHandler.converterRunning
                || ConfigHandler.migrationRunning
                || Consumer.isPersistenceHalted()
                || Consumer.isDatabaseReloadBlocked()) {
            return;
        }
        if (!AUTO_PURGE_RUNNING.compareAndSet(false, true)) {
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        PurgeFilter filter = new PurgeFilter(0, now - retentionSeconds, 0, null, List.of(), List.of(), List.of(), false);
        try (PurgeLease lease = PurgeLease.acquire(dbType, filter)) {
            if (!lease.acquired() || !lease.online() || dbType != ConfigHandler.databaseType
                    || global != Config.getGlobal() || !ConfigHandler.serverRunning) return;
            try (Connection connection = openMaintenanceConnection(false)) {
                if (connection == null) {
                    return;
                }
                long autoPurgeStart = System.nanoTime();
                PostgresPurgeExecutor.PurgeSummary summary = runAutoPurge(
                        connection,
                        dbType,
                        ConfigHandler.prefix,
                        retentionSeconds,
                        now,
                        () -> {
                            if (!ConfigHandler.serverRunning || Thread.currentThread().isInterrupted()) {
                                throw new InterruptedException("Scheduled auto-purge interrupted");
                            }
                        });
                if (summary != null) {
                    long purged = summary.rowsDeleted() + summary.rollbackStateRowsDeleted() + summary.chunksOrPartitionsDropped();
                    if (purged > 0L) {
                        ConfigHandler.autoPurgeRowsPurged.addAndGet(purged);
                        LOGGER.info("[HyperProtect] Auto-purge completed: dropped " + summary.chunksOrPartitionsDropped()
                                + " expired slices, deleted " + summary.rowsDeleted()
                                + " event/meta rows and " + summary.rollbackStateRowsDeleted() + " rollback_state rows.");
                    }
                    OperationTiming.reportConsole("auto-purge", autoPurgeStart);
                }
            }
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        finally {
            AUTO_PURGE_RUNNING.set(false);
        }
    }

    public static PostgresPurgeExecutor.PurgeSummary runAutoPurge(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            long retentionSeconds,
            long nowEpochSeconds,
            PostgresPurgeExecutor.CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        if (connection == null || databaseType == null || !databaseType.isPostgreSQL()
                || retentionSeconds < Config.MIN_AUTO_PURGE_RETENTION_SECONDS) {
            return null;
        }
        long cutoff = nowEpochSeconds - retentionSeconds;
        if (cutoff <= 0L) {
            return null;
        }
        PurgeFilter filter = new PurgeFilter(
                0L, cutoff, 0, null,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false);
        return PostgresPurgeExecutor.executeOnlinePurge(connection, databaseType, prefix, filter, cancellationCheck);
    }

    private static void createPostgreSQLTables(String prefix, Connection forceConnection, DatabaseType databaseType, boolean purge, boolean createIndexes) {
        try (Connection openedConnection = forceConnection == null ? openMaintenanceConnection(true) : null) {
            Connection connection = forceConnection == null ? openedConnection : forceConnection;
            if (connection == null) {
                throw new SQLException("Unable to connect to PostgreSQL while initializing the schema");
            }
            PostgresSchema.SchemaOptions options = PostgresSchema.SchemaOptions.defaults(createIndexes);
            top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.ensureImportComplete(connection, prefix);
            PostgresSchema.InitializationResult result = PostgresSchema.initialize(connection, prefix, databaseType, options, Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS);
            if (forceConnection == null) {
                ConfigHandler.postgresInitResult = result;
            }
            if (result.effectiveMode() != databaseType && forceConnection == null) {
                ConfigHandler.databaseType = result.effectiveMode();
            }
            if (!purge && forceConnection == null) {
                try (Statement statement = connection.createStatement()) {
                    ensureDatabaseLockRow(prefix, statement);
                }
            }
        }
        catch (Exception e) {
            throw new IllegalStateException("Failed to initialize the PostgreSQL schema (" + databaseType.getDisplayName() + ")", e);
        }
    }

    private record ColdMergeTarget(com.zaxxer.hikari.HikariDataSource pool, String schema, String prefix,
            ColdChunkMergePolicy policy, long retention) {}
    private static final AtomicLong LAST_COLD_MERGE_UTC_DAY = new AtomicLong(Long.MIN_VALUE);
    private static final AtomicBoolean COLD_MERGE_RUNNING = new AtomicBoolean();

    private static boolean coldMergeAllowed() {
        return ConfigHandler.serverRunning && ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB
                && !ConfigHandler.purgeRunning && !AUTO_PURGE_RUNNING.get() && !ConfigHandler.converterRunning
                && !ConfigHandler.migrationRunning && !isMigrationLeaseActive() && !indexWorkerRunning
                && !Consumer.isDatabaseReloadBlocked() && !Consumer.isPersistenceHalted();
    }

    /** Called by the expiry worker once a minute; database work is always asynchronous. */
    public static void dispatchColdMergeIfDue(long now, java.util.function.Consumer<Runnable> executor) {
        Config global = Config.getGlobal();
        ColdChunkMergePolicy policy = global == null ? null : global.TIMESCALE_COLD_MERGE;
        long day = Math.floorDiv(now, 86400L);
        long previousDay = LAST_COLD_MERGE_UTC_DAY.get();
        if (policy == null || !policy.inWindow(now) || day <= previousDay || !coldMergeAllowed()
                || ConfigHandler.hikariDataSource == null || !LAST_COLD_MERGE_UTC_DAY.compareAndSet(previousDay, day)) return;
        ColdMergeTarget target = new ColdMergeTarget(ConfigHandler.hikariDataSource, ConfigHandler.postgresSchema,
                ConfigHandler.prefix, policy, global.autoPurgeRetentionSeconds());
        try {
            executor.accept(() -> runColdMerge(target, day));
        }
        catch (RuntimeException e) {
            LAST_COLD_MERGE_UTC_DAY.compareAndSet(day, previousDay);
            throw e;
        }
    }

    private static void runColdMerge(ColdMergeTarget target, long scheduledDay) {
        if (!COLD_MERGE_RUNNING.compareAndSet(false, true)) return;
        try {
            Connection connection;
            Consumer.lockDatabaseAccess();
            try {
                Config global = Config.getGlobal();
                long now = System.currentTimeMillis() / 1000L;
                if (Math.floorDiv(now, 86400L) != scheduledDay || !coldMergeAllowed() || global == null || !target.policy().equals(global.TIMESCALE_COLD_MERGE)
                        || global.autoPurgeRetentionSeconds() != target.retention() || ConfigHandler.hikariDataSource != target.pool()
                        || !target.schema().equals(ConfigHandler.postgresSchema) || !target.prefix().equals(ConfigHandler.prefix)
                        || !target.policy().inWindow(now)) return;
                connection = openMaintenanceConnection(false);
            }
            finally { Consumer.unlockDatabaseAccess(); }
            long mergeStart = System.nanoTime();
            try (connection) {
                if (connection != null) {
                    LOGGER.info("TimescaleDB cold merge: " + PostgresColdChunkMerge.mergeOne(connection,
                            target.schema(), target.prefix(), target.policy(), System.currentTimeMillis() / 1000L, target.retention()));
                    OperationTiming.reportConsole("cold-merge", mergeStart);
                }
            }
        }
        catch (SQLException e) {
            LOGGER.warning("TimescaleDB cold merge did not complete (SQLSTATE " + e.getSQLState() + "): " + e.getMessage());
        }
        finally { COLD_MERGE_RUNNING.set(false); }
    }

    private record IndexMaintenanceTarget(com.zaxxer.hikari.HikariDataSource pool, String prefix, DatabaseType type, boolean mysqlDdl) {}
    private static final Object INDEX_WORKER_MONITOR = new Object();
    private static IndexMaintenanceTarget requestedIndexMaintenance;
    private static volatile boolean indexWorkerRunning;

    /** Re-inspect the activated target, not a process-global pending flag from a previous schema. */
    public static boolean scheduleDeferredIndexMaintenance() {
        synchronized (INDEX_WORKER_MONITOR) {
            if (!indexMaintenanceEnabled() || ConfigHandler.hikariDataSource == null) {
                requestedIndexMaintenance = null;
                return false;
            }
            requestedIndexMaintenance = new IndexMaintenanceTarget(ConfigHandler.hikariDataSource, ConfigHandler.prefix,
                    ConfigHandler.databaseType, Config.getGlobal().MYSQL_INDEX_MAINTENANCE);
            if (indexWorkerRunning) return true;
            Thread worker = new Thread(Database::drainIndexMaintenanceRequests, "HyperProtect-SchemaUpgrade");
            worker.setDaemon(true);
            worker.start();
            indexWorkerRunning = true;
            return true;
        }
    }

    private static boolean indexMaintenanceEnabled() {
        Config global = Config.getGlobal();
        return ConfigHandler.serverRunning && global != null && (ConfigHandler.databaseType == DatabaseType.MYSQL
                || (ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB && global.TIMESCALE_INDEX_MAINTENANCE));
    }

    private static void drainIndexMaintenanceRequests() {
        while (true) {
            IndexMaintenanceTarget target;
            synchronized (INDEX_WORKER_MONITOR) {
                target = requestedIndexMaintenance;
                if (target == null) {
                    indexWorkerRunning = false;
                    return;
                }
                requestedIndexMaintenance = null;
            }
            try (Connection connection = openIndexMaintenanceConnection(target)) {
                if (connection == null) continue;
                if (target.type().isMySQL()) {
                    ensureMySQLSpawnBlockIndex(target.prefix(), connection, target.mysqlDdl());
                    continue;
                }
                LOGGER.info(Phrase.build(Phrase.UPGRADE_INDEX_STARTED));
                long startNanos = System.nanoTime();
                int executed = PostgresSchema.runDeferredCompressedUpgrades(connection, target.prefix(),
                        DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));
                String seconds = String.format(java.util.Locale.ROOT, "%.1f", (System.nanoTime() - startNanos) / 1e9);
                LOGGER.info(Phrase.build(Phrase.UPGRADE_INDEX_COMPLETED, Integer.toString(executed), seconds));
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private static Connection openIndexMaintenanceConnection(IndexMaintenanceTarget target) throws SQLException {
        // Protect target validation + borrowing as a unit. Once registered, reload must drain this
        // connection before cutover. A queued request for a replaced pool must never open the new DB.
        Consumer.lockDatabaseAccess();
        try {
            if (!indexMaintenanceEnabled() || ConfigHandler.hikariDataSource != target.pool()
                    || !target.prefix().equals(ConfigHandler.prefix) || target.type() != ConfigHandler.databaseType) return null;
            if (target.type().isMySQL()) {
                if (!databaseAccessAllowed(false) || target.mysqlDdl() != Config.getGlobal().MYSQL_INDEX_MAINTENANCE) return null;
                // Disposable session: timeout settings cannot leak to pooled audit writers.
                Connection connection = openDirectMySQLConnection(70000);
                registerConnection(connection);
                return connection;
            }
            return openMaintenanceConnection(false);
        }
        finally {
            Consumer.unlockDatabaseAccess();
        }
    }

    private static void createMySQLTables(String prefix, Connection forceConnection, boolean purge) {
        try (Connection openedConnection = forceConnection == null ? Database.getConnection(true, true, true, 0) : null) {
            Connection connection = forceConnection == null ? openedConnection : forceConnection;
            if (connection == null) {
                throw new SQLException("Unable to connect to MySQL while initializing the schema");
            }
            boolean manageLock = forceConnection == null && !purge && activeRelationalLock != null;
            try (AutoCloseable boundLock = manageLock ? bindLockConnection(connection) : null;
                    RelationalDatabaseLock.LeaseScope leaseScope = manageLock ? beginInProcessLeaseWork() : null;
                    Statement statement = connection.createStatement()) {
                createMySQLTableStructures(prefix, statement);
                if (!purge && forceConnection == null) {
                    ensureDatabaseLockRow(prefix, statement);
                }
                if (manageLock) {
                    renewRelationalLockOnConnection(connection);
                }
            }
        }
        catch (Exception e) {
            throw new IllegalStateException("Failed to initialize the MySQL schema", e);
        }
    }

    static void ensureMySQLSpawnBlockIndex(String prefix, Connection connection, boolean allowDdl) throws SQLException {
        String table = prefix + "entity_spawn";
        String ddlSql = "ALTER TABLE `" + table.replace("`", "``") + "` ADD INDEX entity_spawn_block_rowid_index(block_rowid,removed), ALGORITHM=INPLACE, LOCK=NONE";
        String query = "SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=? "
                + "GROUP BY index_name HAVING MAX(CASE WHEN seq_in_index=1 AND column_name='block_rowid' THEN 1 ELSE 0 END)=1 "
                + "AND MAX(CASE WHEN seq_in_index=2 AND column_name='removed' THEN 1 ELSE 0 END)=1";
        try (PreparedStatement check = connection.prepareStatement(query)) {
            check.setQueryTimeout(5);
            check.setString(1, table);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
            if (!allowDdl) {
                LOGGER.warning("Missing MySQL entity lookup index. During maintenance, enable mysql-index-maintenance and /hp reload, or run: " + ddlSql);
                return;
            }
            try (Statement ddl = connection.createStatement()) {
                ddl.setQueryTimeout(60);
                ddl.executeUpdate(ddlSql);
            }
            catch (SQLException failure) {
                // Another server sharing this schema may have created the index concurrently.
                try (ResultSet rs = check.executeQuery()) {
                    if (!rs.next()) {
                        throw failure;
                    }
                }
            }
        }
        catch (SQLException e) {
            LOGGER.warning("MySQL index maintenance incomplete; check privileges and retry during maintenance with /hp reload. Manual SQL if the index is missing: " + ddlSql);
            throw e;
        }
    }

    private static void createMySQLTableStructures(String prefix, Statement statement) throws SQLException {
        String index;

        index = ", INDEX(id)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "art_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,art TEXT" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(time)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "block(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data int, meta mediumblob, blockdata blob, action tinyint, rolled_back tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(time), INDEX(user,time), INDEX(wid,x,z,y,time), INDEX message_prefix_index(message(16))";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "chat(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, message varchar(16000)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(time), INDEX(user,time), INDEX(wid,x,z,y,time), INDEX message_prefix_index(message(16))";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "command(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, message varchar(16000)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "container(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data int, amount int, metadata mediumblob, action tinyint, rolled_back tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(entity_spawn_rowid,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "entity_container(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, entity_spawn_rowid int NOT NULL, wid int, x int, y int, z int, type int, data int, amount int, metadata mediumblob, action tinyint, rolled_back tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(entity_spawn_rowid,time), INDEX(user,time), INDEX(type,time), INDEX(action,time)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "entity_interaction(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, entity_spawn_rowid int NOT NULL, wid int, x int, y int, z int, type int, action tinyint, metadata mediumblob, rolled_back tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "item(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data mediumblob, amount int, action tinyint, rolled_back tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "database_lock(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),status tinyint,time int) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "entity(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, data mediumblob) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", UNIQUE INDEX(uuid), UNIQUE INDEX entity_spawn_kill_rowid_index(kill_rowid), INDEX entity_spawn_block_rowid_index(block_rowid,removed), INDEX(time), INDEX(wid), INDEX(current_wid,x,z)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "entity_spawn(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,block_rowid bigint,kill_rowid int,uuid varchar(36),wid int,current_wid int,origin_x double,origin_y double,origin_z double,x double,y double,z double,yaw float,pitch float,data mediumblob NULL,removed tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(id)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "entity_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,entity varchar(255)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(id)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "material_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,material varchar(255)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(id), UNIQUE INDEX(data_hash)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "blockdata_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,data_hash char(64),data longtext" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,time), INDEX(action,time), INDEX(user,time), INDEX(time)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "session(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, action tinyint" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(time)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "sign(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, action tinyint, color int, color_secondary int, data tinyint, waxed tinyint, face tinyint, line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT, rolled_back tinyint DEFAULT 0" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "skull(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, owner varchar(255), skin text) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(user), INDEX(uuid)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "user(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,user varchar(100),uuid varchar(64)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(uuid,user)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "username_log(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,uuid varchar(64),user varchar(100)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "version(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,version varchar(64)) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");

        index = ", INDEX(id)";
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "world(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,world varchar(255)" + index + ") ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4");
    }

    @FunctionalInterface
    public interface SchemaChangeAction {
        void execute(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface SavepointOperation {
        void execute() throws Exception;
    }

    public static final class TransactionCommitException extends SQLException {

        private static final long serialVersionUID = 1L;

        private TransactionCommitException(Exception cause) {
            super("Unable to commit database transaction", cause);
        }
    }

    private static final class DatabaseWriteException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private DatabaseWriteException(Exception cause) {
            super("Unable to map or bind database write data", cause);
        }
    }

}

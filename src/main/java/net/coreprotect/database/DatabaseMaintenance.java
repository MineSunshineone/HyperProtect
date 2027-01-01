package net.coreprotect.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.config.ColdChunkMergePolicy;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.OperationTiming;

import top.minesunshineone.hyperprotect.database.PurgeLease;
import top.minesunshineone.hyperprotect.database.postgres.PostgresColdChunkMerge;
import top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

/** Serializes optional maintenance for one database owner. Retired workers never borrow from a replacement. */
public final class DatabaseMaintenance {
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    private final DatabaseResources owner;
    private final AtomicBoolean autoPurgeRunning = new AtomicBoolean();
    private final AtomicLong lastAutoPurgeDay = new AtomicLong(Long.MIN_VALUE);

    DatabaseMaintenance(DatabaseResources owner) {
        this.owner = owner;
    }

    private boolean isCurrent() {
        return CoreProtectRuntime.installed().databaseResources() == owner;
    }

    boolean shouldDeferSampling(HikariDataSource pool) {
        return manualMaintenance || indexWorkerRunning || maintenanceUnderPressure(pool);
    }

    private record ColdMergeTarget(HikariDataSource pool, String schema, String prefix,
            ColdChunkMergePolicy policy, long retention) {}
    private final AtomicLong lastColdMergeUtcDay = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean coldMergeRunning = new AtomicBoolean();

    private boolean coldMergeAllowed() {
        return isCurrent() && ConfigHandler.serverRunning && ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB
                && !ConfigHandler.purgeRunning && !autoPurgeRunning.get() && !ConfigHandler.converterRunning
                && !ConfigHandler.migrationRunning && !Database.isMigrationLeaseActive() && !indexWorkerRunning && !manualMaintenance
                && !Consumer.isDatabaseReloadBlocked() && !Consumer.isPersistenceHalted();
    }

    /** Called by the expiry worker once a minute; database work is always asynchronous. */
    public void dispatchColdMergeIfDue(long now, java.util.function.Consumer<Runnable> executor) {
        Config global = Config.getGlobal();
        ColdChunkMergePolicy policy = global == null ? null : global.TIMESCALE_COLD_MERGE;
        long day = Math.floorDiv(now, 86400L);
        var pool = owner.snapshot().write();
        long previousDay = lastColdMergeUtcDay.get();
        if (policy == null || !policy.inWindow(now) || day <= previousDay || !coldMergeAllowed()
                || pool == null || !lastColdMergeUtcDay.compareAndSet(previousDay, day)) return;
        ColdMergeTarget target = new ColdMergeTarget(pool, ConfigHandler.postgresSchema,
                ConfigHandler.prefix, policy, global.autoPurgeRetentionSeconds());
        try {
            executor.accept(() -> runColdMerge(target, day));
        }
        catch (RuntimeException e) {
            lastColdMergeUtcDay.compareAndSet(day, previousDay);
            throw e;
        }
    }

    private void runColdMerge(ColdMergeTarget target, long scheduledDay) {
        if (!isCurrent() || !coldMergeRunning.compareAndSet(false, true)) return;
        try {
            Connection connection;
            Consumer.lockDatabaseAccess();
            try {
                Config global = Config.getGlobal();
                long now = System.currentTimeMillis() / 1000L;
                if (Math.floorDiv(now, 86400L) != scheduledDay || !coldMergeAllowed() || global == null || !target.policy().equals(global.TIMESCALE_COLD_MERGE)
                        || global.autoPurgeRetentionSeconds() != target.retention() || owner.snapshot().write() != target.pool()
                        || !target.schema().equals(ConfigHandler.postgresSchema) || !target.prefix().equals(ConfigHandler.prefix)
                        || !target.policy().inWindow(now)) return;
                connection = Database.openMaintenanceConnection(owner, false);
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
        finally { coldMergeRunning.set(false); }
    }

    private record IndexMaintenanceTarget(HikariDataSource pool, String prefix, DatabaseType type, boolean mysqlDdl) {}
    private final Object indexWorkerMonitor = new Object();
    private IndexMaintenanceTarget requestedIndexMaintenance;
    private volatile boolean indexWorkerRunning;
    private volatile boolean manualMaintenance;

    /** Reserve the same maintenance window as the automatic index worker, without queuing DDL. */
    public boolean beginManualMaintenance() {
        synchronized (indexWorkerMonitor) {
            if (!isCurrent() || manualMaintenance || indexWorkerRunning || autoPurgeRunning.get() || coldMergeRunning.get()) return false;
            manualMaintenance = true;
            return true;
        }
    }

    public void endManualMaintenance() {
        synchronized (indexWorkerMonitor) {
            manualMaintenance = false;
        }
    }

    public boolean isIndexMaintenanceRunning() {
        return indexWorkerRunning;
    }

    public boolean maintenanceReady() {
        return isCurrent() && ConfigHandler.serverRunning && Database.databaseAccessAllowed(false) && !Database.isMigrationLeaseActive()
                && !Consumer.isBackgroundPurgeRunning() && !maintenanceUnderPressure(owner.snapshot().write());
    }

    /** Match only the configured local minute. Never catch up missed destructive jobs on startup. */
    public void dispatchDailyAutoPurge(LocalDateTime now, java.util.function.Consumer<Runnable> executor) {
        Config global = Config.getGlobal();
        if (!isCurrent() || global.autoPurgeRetentionSeconds() < Config.MIN_AUTO_PURGE_RETENTION_SECONDS
                || !now.toLocalTime().truncatedTo(ChronoUnit.MINUTES).equals(global.AUTO_PURGE_POLICY.dailyAt())) return;
        long day = now.toLocalDate().toEpochDay();
        long previous = lastAutoPurgeDay.get();
        if (day <= previous || !lastAutoPurgeDay.compareAndSet(previous, day)) return;
        try {
            executor.accept(() -> {
                if (global == Config.getGlobal()) runAutoPurgeIfEnabled();
            });
        }
        catch (RuntimeException rejected) {
            lastAutoPurgeDay.compareAndSet(day, previous);
            throw rejected;
        }
    }

    public void runAutoPurgeIfEnabled() {
        Config global = Config.getGlobal();
        long retentionSeconds = global != null ? global.autoPurgeRetentionSeconds() : 0L;
        DatabaseType dbType = ConfigHandler.databaseType;
        if (!isCurrent() || manualMaintenance || indexWorkerRunning || coldMergeRunning.get()
                || retentionSeconds < Config.MIN_AUTO_PURGE_RETENTION_SECONDS || dbType == null
                || Database.isMigrationLeaseActive()
                || !ConfigHandler.serverRunning
                || ConfigHandler.purgeRunning
                || ConfigHandler.converterRunning
                || ConfigHandler.migrationRunning
                || Consumer.isPersistenceHalted()
                || Consumer.isDatabaseReloadBlocked()) {
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        if (retentionSeconds >= now || !autoPurgeRunning.compareAndSet(false, true)) {
            return;
        }
        var pool = owner.snapshot().write();
        PurgeFilter filter = new PurgeFilter(0, now - retentionSeconds, 0, null, List.of(), List.of(), List.of(), false);
        try (PurgeLease lease = PurgeLease.acquire(dbType, filter)) {
            if (!lease.acquired() || !lease.online() || !isCurrent() || manualMaintenance || coldMergeRunning.get()
                    || dbType != ConfigHandler.databaseType || pool != owner.snapshot().write() || indexWorkerRunning
                    || global != Config.getGlobal() || !ConfigHandler.serverRunning) return;
            try (Connection connection = Database.openOnlinePurgeConnection(owner);
                    Database.LockBinding binding = Database.bindLockConnection(connection);
                    RelationalDatabaseLock.LeaseScope scope = connection == null ? null : Database.beginInProcessLeaseWork()) {
                if (connection == null) {
                    return;
                }
                long autoPurgeStart = System.nanoTime();
                PostgresPurgeExecutor.PurgeSummary summary = Database.runAutoPurge(
                        connection,
                        dbType,
                        ConfigHandler.prefix,
                        retentionSeconds,
                        now,
                        global.AUTO_PURGE_POLICY,
                        () -> {
                            if (!isCurrent() || !ConfigHandler.serverRunning || Consumer.isPersistenceHalted()
                                    || Thread.currentThread().isInterrupted()) {
                                throw new InterruptedException("Scheduled auto-purge interrupted");
                            }
                        });
                if (scope != null) scope.close(connection);
                if (summary != null) {
                    long rows = summary.rowsDeleted() + summary.rollbackStateRowsDeleted();
                    long slices = summary.chunksOrPartitionsDropped();
                    if (rows > 0 || slices > 0) {
                        ConfigHandler.autoPurgeRowsPurged.addAndGet(rows);
                        LOGGER.info("[HyperProtect] Auto-purge completed: dropped " + slices + " expired slices, deleted " + rows + " rows.");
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
            autoPurgeRunning.set(false);
        }
    }

    /** Re-inspect the activated target, not a process-global pending flag from a previous schema. */
    public boolean scheduleDeferredIndexMaintenance() {
        synchronized (indexWorkerMonitor) {
            var pool = owner.snapshot().write();
            if (manualMaintenance || !indexMaintenanceEnabled() || pool == null) {
                requestedIndexMaintenance = null;
                return false;
            }
            requestedIndexMaintenance = new IndexMaintenanceTarget(pool, ConfigHandler.prefix,
                    ConfigHandler.databaseType, Config.getGlobal().MYSQL_INDEX_MAINTENANCE);
            if (indexWorkerRunning) return true;
            Thread worker = CoreProtectRuntime.active().newPersistenceWorker(this::drainIndexMaintenanceRequests, "HyperProtect-SchemaUpgrade");
            worker.setDaemon(true);
            try {
                worker.start();
                indexWorkerRunning = true;
            }
            catch (RuntimeException | Error failure) {
                requestedIndexMaintenance = null;
                throw failure;
            }
            return true;
        }
    }

    private boolean indexMaintenanceEnabled() {
        Config global = Config.getGlobal();
        return isCurrent() && ConfigHandler.serverRunning && global != null && (ConfigHandler.databaseType == DatabaseType.MYSQL
                || (ConfigHandler.databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB && global.TIMESCALE_INDEX_MAINTENANCE));
    }

    // Never pause ingestion to make room for an optional maintenance pass. Check outside
    // the lifecycle lock: reading Consumer counters may acquire the queue monitor.
    boolean maintenanceUnderPressure(HikariDataSource pool) {
        if (pool == null || pool.isClosed() || Consumer.isPersistenceHalted()
                || Consumer.getSpilledQueueSize() > 0 || Consumer.getPendingRollbackUpdateCount() > 0
                || Consumer.getPendingQueueSize() >= PostgresCopyWriteBatch.DEFAULT_FLUSH_THRESHOLD
                || ConfigHandler.purgeRunning || ConfigHandler.migrationRunning || autoPurgeRunning.get()
                || coldMergeRunning.get()) return true;
        var metrics = pool.getHikariPoolMXBean();
        return metrics != null && (metrics.getThreadsAwaitingConnection() > 0
                || metrics.getActiveConnections() >= pool.getMaximumPoolSize());
    }

    private void drainIndexMaintenanceRequests() {
        while (true) {
            IndexMaintenanceTarget target;
            synchronized (indexWorkerMonitor) {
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
                    Database.ensureMySQLSpawnBlockIndex(target.prefix(), connection, target.mysqlDdl());
                    continue;
                }
                LOGGER.info(Phrase.build(Phrase.UPGRADE_INDEX_STARTED));
                long startNanos = System.nanoTime();
                int executed = PostgresSchema.runDeferredCompressedUpgrades(connection, target.prefix(),
                        DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));
                String seconds = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - startNanos) / 1e9);
                LOGGER.info(Phrase.build(Phrase.UPGRADE_INDEX_COMPLETED, Integer.toString(executed), seconds));
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private Connection openIndexMaintenanceConnection(IndexMaintenanceTarget target) throws SQLException {
        if ((!target.type().isMySQL() || target.mysqlDdl()) && maintenanceUnderPressure(target.pool())) {
            LOGGER.warning("Index maintenance deferred due to database or consumer load; retry off-peak with /hp reload.");
            return null;
        }
        // Protect target validation + borrowing as a unit. Once registered, reload must drain this
        // connection before cutover. A queued request for a replaced pool must never open the new DB.
        Consumer.lockDatabaseAccess();
        try {
            if (!indexMaintenanceEnabled() || owner.snapshot().write() != target.pool()
                    || !target.prefix().equals(ConfigHandler.prefix) || target.type() != ConfigHandler.databaseType) return null;
            if (target.type().isMySQL()) {
                if (!Database.databaseAccessAllowed(false) || target.mysqlDdl() != Config.getGlobal().MYSQL_INDEX_MAINTENANCE) return null;
                // Disposable session: timeout settings cannot leak to pooled audit writers.
                Connection connection = Database.openDirectMySQLConnection(70000);
                owner.register(connection);
                return connection;
            }
            return Database.openMaintenanceConnection(owner, false);
        }
        finally {
            Consumer.unlockDatabaseAccess();
        }
    }
}

package net.coreprotect.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MappingTransactions;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.postgres.DeduplicationStore;
import top.minesunshineone.hyperprotect.database.postgres.PostgresAdvisoryLock;
import top.minesunshineone.hyperprotect.database.postgres.PostgresHiLoSequence;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.InitializationResult;

/** JDBC resources belonging to one runtime. Pool installation/retirement is serialized by the lifecycle gate. */
public final class DatabaseResources implements AutoCloseable {
    public record Snapshot(HikariDataSource write, HikariDataSource read, InitializationResult initialization,
            DatabaseCapabilities capabilities) {
        private static final Snapshot EMPTY = new Snapshot(null, null, null, null);

        public HikariDataSource forRead() {
            return read != null && !read.isClosed() ? read : write;
        }
    }

    private final DatabaseMaintenance maintenance = new DatabaseMaintenance(this);
    private final boolean mirrorLegacy;
    private final boolean fallback;
    private volatile Snapshot current = Snapshot.EMPTY;
    private long generation;
    private volatile long leaseGeneration;
    private ConfigHandler.ReloadSnapshot installedConfig;
    private final Set<Connection> connections = Collections.newSetFromMap(new IdentityHashMap<>());
    private final MappingTransactions mappingTransactions = new MappingTransactions();
    private final DatabaseMappingCache mappings = new DatabaseMappingCache();
    private final DeduplicationStore dedup = new DeduplicationStore();
    private final PostgresHiLoSequence hiLo = new PostgresHiLoSequence();
    final TransactionState transactions = new TransactionState();
    final ThreadLocal<Connection> boundLockConnection = new ThreadLocal<>();
    volatile RelationalDatabaseLock relationalLock;
    volatile PostgresAdvisoryLock postgresLock;
    volatile boolean migrationLeaseActive;

    public DatabaseResources(boolean mirrorLegacy, boolean fallback) {
        this.mirrorLegacy = mirrorLegacy;
        this.fallback = fallback;
    }

    public static DatabaseResources active() {
        return CoreProtectRuntime.active().databaseResources();
    }

    public DatabaseMaintenance maintenance() { return maintenance; }
    public MappingTransactions mappingTransactions() { return mappingTransactions; }
    public DatabaseMappingCache mappings() { return mappings; }
    public DeduplicationStore deduplication() { return dedup; }
    public PostgresHiLoSequence hiLo() { return hiLo; }

    public Snapshot snapshot() {
        if (!fallback || CoreProtectRuntime.installed().databaseResources() != this) return current;
        // Only standalone legacy callers without a bound plugin can install their own field values.
        return new Snapshot(ConfigHandler.hikariDataSource, ConfigHandler.readOnlyHikariDataSource,
                ConfigHandler.postgresInitResult, ConfigHandler.databaseCapabilities);
    }

    private void publish(Snapshot next) {
        current = next;
        if (mirrorLegacy && CoreProtectRuntime.installed().databaseResources() == this) {
            ConfigHandler.postgresInitResult = next.initialization();
            ConfigHandler.databaseCapabilities = next.capabilities();
            ConfigHandler.readOnlyHikariDataSource = next.read();
            ConfigHandler.hikariDataSource = next.write();
        }
    }

    public synchronized void setProfile(InitializationResult initialization, DatabaseCapabilities capabilities) {
        Snapshot pools = snapshot();
        publish(new Snapshot(pools.write(), pools.read(), initialization, capabilities));
    }

    /** Finish both constructors before exposing either pool. Failure closes only the new resources. */
    public void openPools(HikariDataSource write, Supplier<HikariDataSource> createRead) {
        long opening;
        synchronized (this) {
            opening = generation;
        }
        HikariDataSource read = null;
        try {
            var config = ConfigHandler.captureReloadSnapshot();
            read = createRead.get();
            synchronized (this) {
                Snapshot previous = snapshot();
                if (generation != opening || previous.write() != null || previous.read() != null) {
                    throw new IllegalStateException("Database target changed while opening HyperProtect pools");
                }
                installedConfig = config;
                publish(new Snapshot(write, read, previous.initialization(), previous.capabilities()));
            }
        }
        catch (RuntimeException | Error failure) {
            Snapshot live = snapshot();
            if (read != write && read != live.read() && read != live.write()) closePool(read);
            if (write != live.write() && write != live.read()) closePool(write);
            throw failure;
        }
    }

    /** Compare against the actual installed pool, not configuration fields from a partially failed reload. */
    public synchronized boolean matchesInstalledConfig(ConfigHandler.ReloadSnapshot candidate) {
        return installedConfig != null && installedConfig.sameDatabaseConnection(candidate);
    }

    void register(Connection connection) {
        synchronized (connections) {
            prune(false);
            connections.add(connection);
        }
    }

    boolean busy() {
        synchronized (connections) {
            prune(false);
            return !connections.isEmpty();
        }
    }

    boolean awaitDrain(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (true) {
            synchronized (connections) {
                prune(true);
                if (connections.isEmpty()) return true;
            }
            if (System.nanoTime() >= deadline) return false;
            Thread.sleep(10L);
        }
    }

    private void prune(boolean draining) {
        Iterator<Connection> iterator = connections.iterator();
        while (iterator.hasNext()) {
            Connection connection = iterator.next();
            try {
                if (connection.isClosed()) iterator.remove();
            }
            catch (SQLException failure) {
                if (!draining) continue;
                try {
                    connection.close();
                }
                catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                iterator.remove();
                Database.reportDatabaseFailure(failure);
            }
        }
    }

    long leaseGeneration() { return leaseGeneration; }

    void installLocks(long expected, PostgresAdvisoryLock pg, RelationalDatabaseLock relational) throws SQLException {
        synchronized (this) {
            if (expected == leaseGeneration && postgresLock == null && relationalLock == null) {
                postgresLock = pg;
                relationalLock = relational;
                return;
            }
        }
        closeLocks(pg, relational, true);
        throw new SQLException("Database target changed while claiming its lock");
    }

    void releaseLocks(boolean releaseOwnership) {
        PostgresAdvisoryLock pg;
        RelationalDatabaseLock relational;
        synchronized (this) {
            leaseGeneration++;
            pg = postgresLock;
            relational = relationalLock;
            postgresLock = null;
            relationalLock = null;
        }
        closeLocks(pg, relational, releaseOwnership);
    }

    private static void closeLocks(PostgresAdvisoryLock pg, RelationalDatabaseLock relational, boolean releaseOwnership) {
        if (pg != null) {
            try { pg.close(); }
            catch (Exception failure) { Database.reportDatabaseFailure(failure); }
        }
        if (relational != null) {
            try { relational.close(releaseOwnership); }
            catch (Exception failure) { Database.reportDatabaseFailure(failure); }
        }
    }

    @Override
    public void close() {
        Snapshot retired;
        PostgresAdvisoryLock pg;
        RelationalDatabaseLock relational;
        synchronized (this) {
            generation++;
            leaseGeneration++;
            pg = postgresLock;
            relational = relationalLock;
            postgresLock = null;
            relationalLock = null;
            installedConfig = null;
            retired = snapshot();
            publish(Snapshot.EMPTY);
        }
        closeLocks(pg, relational, true);
        if (retired.read() != retired.write()) closePool(retired.read());
        closePool(retired.write());
        mappings.clear();
        dedup.clearCaches();
        hiLo.reset();
    }

    private static void closePool(HikariDataSource pool) {
        if (pool == null) return;
        try { pool.close(); }
        catch (Exception failure) { ErrorReporter.report(failure); }
    }
}

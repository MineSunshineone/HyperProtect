package top.minesunshineone.hyperprotect.status;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;

/** Per-runtime status probes, keyed by write pool identity, engine and prefix. */
public final class StorageStatusCache {
    private record Target(HikariDataSource pool, DatabaseType type, TablePrefix prefix) {}
    private final AtomicBoolean refreshing = new AtomicBoolean();
    // Both pages share the expensive database-size probe. Expiration never schedules background work.
    private final Cache<Target, StorageStatus> overviews = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(5, TimeUnit.MINUTES).build();
    private final Cache<Target, StorageStatus> compressions = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(30, TimeUnit.SECONDS).build();
    private final Cache<Target, DatabaseCapabilities> capabilities = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(30, TimeUnit.SECONDS).build();

    public void invalidate() {
        overviews.invalidateAll();
        invalidateCompression();
        capabilities.invalidateAll();
    }

    void invalidateCompression() {
        compressions.invalidateAll();
    }

    /** Display-only snapshot from the same pool and prefix as the storage probe. */
    DatabaseCapabilities displayCapabilities(DatabaseType type, String prefix) {
        Target key = target(type, prefix);
        if (key != null) {
            DatabaseCapabilities live = capabilities.getIfPresent(key);
            if (live != null) return live;
        }
        return ConfigHandler.getDatabaseCapabilities();
    }

    private static Target target(DatabaseType type, String prefix) {
        HikariDataSource pool = ConfigHandler.databaseSnapshot().write();
        return type == null || !TablePrefix.isValid(prefix) || pool == null || pool.isClosed()
                ? null : new Target(pool, type, TablePrefix.of(prefix));
    }

    /** Only the first requester waits briefly for fresh data. JDBC never runs on the status worker. */
    public StorageStatus forCommand(DatabaseType type, String prefix, boolean detail) {
        Target key = target(type, prefix);
        if (key == null) return StorageStatus.UNKNOWN;
        boolean compression = detail && type.isTimescaleDB();
        boolean missing = overviews.getIfPresent(key) == null || (compression && compressions.getIfPresent(key) == null);
        if ((missing || capabilities.getIfPresent(key) == null) && refreshing.compareAndSet(false, true)) {
            requestRefresh(key, compression, missing);
        }
        return key.pool == ConfigHandler.databaseSnapshot().write() ? cached(key, compression) : StorageStatus.UNKNOWN;
    }

    private void requestRefresh(Target key, boolean compression, boolean waitForData) {
        CountDownLatch ready = new CountDownLatch(1);
        if (!CommandExecutorPool.submitLookup(() -> {
            try {
                if (CoreProtectRuntime.installed().commandState().storageStatus() == this) {
                    refresh(key, compression);
                }
            }
            catch (RuntimeException failure) {
                ErrorReporter.report(failure, false);
            }
            finally {
                refreshing.set(false);
                ready.countDown();
            }
        })) {
            refreshing.set(false);
            return;
        }
        if (!waitForData) return;
        try {
            ready.await(200, TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    StorageStatus capture(DatabaseType type, String prefix, boolean detail) {
        Target key = target(type, prefix);
        if (key == null) return StorageStatus.UNKNOWN;
        boolean compression = detail && type.isTimescaleDB();
        refresh(key, compression);
        return cached(key, compression);
    }

    private StorageStatus cached(Target key, boolean compression) {
        StorageStatus base = overviews.getIfPresent(key);
        if (base == null) return StorageStatus.UNKNOWN;
        StorageStatus ts = compression ? compressions.getIfPresent(key) : null;
        return ts == null ? base : new StorageStatus(base.firstVersionTime(), base.databaseBytes(), ts.last(), ts.schedule());
    }

    private void refresh(Target key, boolean compression) {
        if (overviews.getIfPresent(key) == null) {
            StorageStatus base = load(key, false);
            if (base == null || (base.firstVersionTime() == null && base.databaseBytes() == null)) return;
            overviews.put(key, base);
        }
        else if (capabilities.getIfPresent(key) == null) {
            DatabaseCapabilities live = loadCapabilities(key);
            if (live != null) capabilities.put(key, live);
        }
        if (compression && compressions.getIfPresent(key) == null) {
            StorageStatus stats = load(key, true);
            if (stats != null) compressions.put(key, stats);
        }
    }

    // A null load is not cached: temporary pool pressure must not hide metrics for five minutes.
    private StorageStatus load(Target key, boolean compression) {
        return withConnection(key, connection -> {
            if (compression) {
                return StorageStatus.compressionStats(connection, key.prefix);
            }
            DatabaseCapabilities refreshed = ConfigHandler.probeDatabaseCapabilities(connection);
            if (refreshed != null) {
                capabilities.put(key, refreshed);
            }
            return StorageStatus.overview(connection, key.type, key.prefix);
        });
    }

    private DatabaseCapabilities loadCapabilities(Target key) {
        return withConnection(key, ConfigHandler::probeDatabaseCapabilities);
    }

    @FunctionalInterface
    private interface Probe<T> {
        T read(Connection connection) throws SQLException;
    }

    private static <T> T withConnection(Target key, Probe<T> probe) {
        var snapshot = ConfigHandler.databaseSnapshot();
        if (key.pool != snapshot.write()) return null;
        HikariDataSource pool = snapshot.read();
        if (pool == null || pool.isClosed()) pool = key.pool;
        var metrics = pool.getHikariPoolMXBean();
        // Optional diagnostics should not join a queue or read a different target after a reload.
        if (metrics != null && (metrics.getThreadsAwaitingConnection() > 0
                || metrics.getActiveConnections() >= pool.getMaximumPoolSize())) return null;
        try (Connection connection = Database.getStatusConnection()) {
            if (connection == null || key.pool != ConfigHandler.databaseSnapshot().write() || key.type != ConfigHandler.databaseType
                    || !key.prefix.raw().equals(ConfigHandler.prefix)) return null;
            return probe.read(connection);
        }
        catch (SQLException failure) {
            ErrorReporter.report(failure, false);
            return null;
        }
    }
}

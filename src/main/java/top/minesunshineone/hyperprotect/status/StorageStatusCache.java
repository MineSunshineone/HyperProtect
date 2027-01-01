package top.minesunshineone.hyperprotect.status;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;

/** Per-runtime status probes, keyed by write pool identity, engine and prefix. */
public final class StorageStatusCache {
    private record Target(HikariDataSource pool, DatabaseType type, TablePrefix prefix) {}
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
        HikariDataSource pool = ConfigHandler.databaseSnapshot().write();
        if (pool != null && !pool.isClosed() && type != null && TablePrefix.isValid(prefix)) {
            DatabaseCapabilities live = capabilities.getIfPresent(new Target(pool, type, TablePrefix.of(prefix)));
            if (live != null) return live;
        }
        return ConfigHandler.getDatabaseCapabilities();
    }

    StorageStatus capture(DatabaseType type, String prefix, boolean detail) {
        HikariDataSource pool = ConfigHandler.databaseSnapshot().write();
        if (type == null || !TablePrefix.isValid(prefix) || pool == null || pool.isClosed()) return StorageStatus.UNKNOWN;
        Target target = new Target(pool, type, TablePrefix.of(prefix));
        boolean overviewCached = overviews.getIfPresent(target) != null;
        StorageStatus base = overviews.get(target, key -> load(key, false));
        if (base == null) return StorageStatus.UNKNOWN;
        if (overviewCached) {
            capabilities.get(target, this::loadCapabilities);
        }
        if (!detail || !type.isTimescaleDB()) return base;
        StorageStatus ts = compressions.get(target, key -> load(key, true));
        return ts == null ? base : new StorageStatus(base.firstVersionTime(), base.databaseBytes(), ts.last(), ts.schedule());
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
        try (Connection connection = Database.getReadOnlyConnection()) {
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

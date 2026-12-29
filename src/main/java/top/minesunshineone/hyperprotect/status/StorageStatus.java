package top.minesunshineone.hyperprotect.status;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.postgres.TimescaleStorageSql;

/** Read-only, on-demand observations. Only called on the status worker, never on the tick thread. */
public record StorageStatus(Long firstVersionTime, Long databaseBytes, Compression last, Schedule schedule) {
    public record Compression(Long createdAt, Long beforeBytes, Long afterBytes) {}
    public record Schedule(int policies, int paused, int failed, Long nextCheck, Long firstCold,
            Long estimatedStart, Long inputBytes, Long estimatedBytes, Long shortestWindow, Long longestWindow) {}

    public static final StorageStatus UNKNOWN = new StorageStatus(null, null, null, null);
    private record Target(HikariDataSource pool, DatabaseType type, TablePrefix prefix) {}
    // Both pages share the expensive database-size probe. Expiration never schedules background work.
    private static final Cache<Target, StorageStatus> OVERVIEW = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(5, TimeUnit.MINUTES).build();
    private static final Cache<Target, StorageStatus> COMPRESSION = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(30, TimeUnit.SECONDS).build();
    private static final Cache<Target, DatabaseCapabilities> CAPABILITIES = Caffeine.newBuilder()
            .maximumSize(2).expireAfterWrite(30, TimeUnit.SECONDS).build();

    public static void invalidateCache() {
        OVERVIEW.invalidateAll();
        COMPRESSION.invalidateAll();
        CAPABILITIES.invalidateAll();
    }

    /** Display-only snapshot from the same pool and prefix as the storage probe. */
    public static DatabaseCapabilities displayCapabilities(DatabaseType type, String prefix) {
        HikariDataSource pool = ConfigHandler.hikariDataSource;
        if (pool != null && !pool.isClosed() && type != null && TablePrefix.isValid(prefix)) {
            DatabaseCapabilities live = CAPABILITIES.getIfPresent(new Target(pool, type, TablePrefix.of(prefix)));
            if (live != null) return live;
        }
        return ConfigHandler.getDatabaseCapabilities();
    }

    public static StorageStatus capture(DatabaseType type, String prefix, boolean detail) {
        HikariDataSource pool = ConfigHandler.hikariDataSource;
        if (type == null || !TablePrefix.isValid(prefix) || pool == null || pool.isClosed()) return UNKNOWN;
        Target target = new Target(pool, type, TablePrefix.of(prefix));
        boolean overviewCached = OVERVIEW.getIfPresent(target) != null;
        StorageStatus base = OVERVIEW.get(target, key -> load(key, false));
        if (overviewCached) {
            CAPABILITIES.get(target, StorageStatus::loadCapabilities);
        }
        if (base == null) return UNKNOWN;
        if (!detail || !type.isTimescaleDB()) return base;
        StorageStatus ts = COMPRESSION.get(target, key -> load(key, true));
        return ts == null ? base : new StorageStatus(base.firstVersionTime, base.databaseBytes, ts.last, ts.schedule);
    }

    // A null load is not cached: temporary pool pressure must not hide metrics for five minutes.
    private static StorageStatus load(Target key, boolean compression) {
        HikariDataSource pool = ConfigHandler.readOnlyHikariDataSource;
        if (pool == null || pool.isClosed()) pool = key.pool;
        var metrics = pool.getHikariPoolMXBean();
        // Diagnostics are optional. Don't join an existing queue for a busy pool.
        if (metrics != null && (metrics.getThreadsAwaitingConnection() > 0
                || metrics.getActiveConnections() >= pool.getMaximumPoolSize())) return null;
        try (Connection c = Database.getReadOnlyConnection()) {
            if (c == null || key.pool != ConfigHandler.hikariDataSource || key.type != ConfigHandler.databaseType
                    || !key.prefix.raw().equals(ConfigHandler.prefix)) return null;
            if (!compression) {
                DatabaseCapabilities refreshed = ConfigHandler.probeDatabaseCapabilities(c);
                if (refreshed != null) {
                    CAPABILITIES.put(key, refreshed);
                }
            }
            return compression ? compressionStats(c, key.prefix) : overview(c, key.type, key.prefix);
        }
        catch (SQLException failure) {
            ErrorReporter.report(failure, false);
            return null;
        }
    }

    private static DatabaseCapabilities loadCapabilities(Target key) {
        HikariDataSource pool = ConfigHandler.readOnlyHikariDataSource;
        if (pool == null || pool.isClosed()) pool = key.pool;
        var metrics = pool.getHikariPoolMXBean();
        if (metrics != null && (metrics.getThreadsAwaitingConnection() > 0
                || metrics.getActiveConnections() >= pool.getMaximumPoolSize())) return null;
        try (Connection c = Database.getReadOnlyConnection()) {
            if (c == null || key.pool != ConfigHandler.hikariDataSource || key.type != ConfigHandler.databaseType
                    || !key.prefix.raw().equals(ConfigHandler.prefix)) return null;
            return ConfigHandler.probeDatabaseCapabilities(c);
        }
        catch (SQLException failure) {
            ErrorReporter.report(failure, false);
            return null;
        }
    }

    static StorageStatus overview(Connection c, DatabaseType type, TablePrefix prefix) {
        // PostgreSQL does not store CREATE DATABASE time. The first HP version is an auditable
        // lower bound on installation age, including after event purges and server restarts.
        Long first = scalar(c, "SELECT min(time) FROM " + prefix.quotedTable("version", type) + " WHERE time > 0");
        Long database = scalar(c, type.isPostgreSQL() ? "SELECT pg_database_size(current_database())"
                : "SELECT sum(data_length + index_length) FROM information_schema.tables WHERE table_schema=database()");
        return new StorageStatus(first, database, null, null);
    }

    public static StorageStatus compressionStats(Connection c, TablePrefix prefix) {
        var profile = DatabaseCatalogProbe.probeTimescaleProfile(c);
        if (!profile.isAvailable()) return UNKNOWN;
        Compression latest = query(c, TimescaleStorageSql.latestCompression(prefix),
                rs -> new Compression(number(rs, 1), number(rs, 2), number(rs, 3)));
        Schedule schedule = query(c, TimescaleStorageSql.nextCompression(prefix, profile),
                rs -> new Schedule(rs.getInt(1), rs.getInt(2), rs.getInt(3), number(rs, 4), number(rs, 5),
                        number(rs, 6), number(rs, 7), number(rs, 8), number(rs, 9), number(rs, 10)));
        return new StorageStatus(null, null, latest, schedule);
    }

    private static Long number(ResultSet rs, int column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Long scalar(Connection c, String sql) {
        return query(c, sql, rs -> number(rs, 1));
    }

    @FunctionalInterface
    private interface Reader<T> { T read(ResultSet rs) throws SQLException; }

    private static <T> T query(Connection c, String sql, Reader<T> reader) {
        try {
            return JdbcSavepoints.runInSavepoint(c, "hp_status", () -> {
                try (Statement statement = c.createStatement()) {
                    statement.setQueryTimeout(2);
                    try (ResultSet rs = statement.executeQuery(sql)) {
                        return rs.next() ? reader.read(rs) : null;
                    }
                }
            });
        }
        catch (SQLException failure) {
            // Unsupported views or insufficient privileges must not hide the rest of /hp status.
            ErrorReporter.report(failure, false);
            return null;
        }
    }
}

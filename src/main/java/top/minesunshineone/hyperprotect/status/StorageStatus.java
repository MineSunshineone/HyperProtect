package top.minesunshineone.hyperprotect.status;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.ErrorReporter;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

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

    public static StorageStatus capture(DatabaseType type, String prefix, boolean detail) {
        HikariDataSource pool = ConfigHandler.hikariDataSource;
        if (type == null || !TablePrefix.isValid(prefix) || pool == null || pool.isClosed()) return UNKNOWN;
        Target target = new Target(pool, type, TablePrefix.of(prefix));
        StorageStatus base = OVERVIEW.get(target, key -> load(key, false));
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
            return compression ? compressionStats(c, key.prefix) : overview(c, key.type, key.prefix);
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

    static StorageStatus compressionStats(Connection c, TablePrefix prefix) {
        String events = PostgresSchema.ALL_EVENT_TABLES.stream().map(prefix::table)
                .map(name -> "'" + name + "'").collect(Collectors.joining(","));
        String ext = PostgresSchema.timescaleExtensionPrefix(c);
        return new StorageStatus(null, null, latestCompression(c, events), nextCompression(c, events, ext));
    }

    // A successful policy check may compress nothing. Use the newest surviving compressed
    // output, not the original chunk's event time, a scheduler timestamp or cumulative totals.
    private static Compression latestCompression(Connection c, String events) {
        return query(c, """
                SELECT extract(epoch FROM output.creation_time),
                       sizes.uncompressed_heap_size + sizes.uncompressed_index_size + sizes.uncompressed_toast_size,
                       sizes.compressed_heap_size + sizes.compressed_index_size + sizes.compressed_toast_size
                FROM _timescaledb_catalog.hypertable h
                JOIN _timescaledb_catalog.chunk src ON src.hypertable_id=h.id AND NOT src.dropped
                JOIN _timescaledb_catalog.chunk output ON output.id=src.compressed_chunk_id AND NOT output.dropped
                JOIN _timescaledb_catalog.compression_chunk_size sizes
                  ON sizes.chunk_id=src.id AND sizes.compressed_chunk_id=output.id
                WHERE h.schema_name=current_schema() AND h.table_name IN (%s) AND isfinite(output.creation_time)
                ORDER BY output.creation_time DESC, output.id DESC LIMIT 1
                """.formatted(events), rs -> new Compression(number(rs, 1), number(rs, 2), number(rs, 3)));
    }

    // Schedule each chunk against its own policy before picking the earliest batch. Only
    // measure at most 64 relations. On larger backlogs keep the ETA but omit the size,
    // rather than locking hundreds of chunks or presenting a partial sum as the total.
    private static Schedule nextCompression(Connection c, String events, String ext) {
        return query(c, """
                WITH policies AS (
                    SELECT j.job_id, j.hypertable_name, j.scheduled, js.last_run_status,
                           CASE WHEN j.scheduled AND isfinite(js.next_start) THEN extract(epoch FROM js.next_start) END AS check_at,
                           extract(epoch FROM j.schedule_interval) AS period_seconds,
                           CASE WHEN j.config->>'compress_after' ~ '^[0-9]+$'
                                THEN (j.config->>'compress_after')::numeric END AS age_seconds
                    FROM timescaledb_information.jobs j
                    LEFT JOIN timescaledb_information.job_stats js USING (job_id)
                    WHERE j.hypertable_schema=current_schema() AND j.hypertable_name IN (%s)
                      AND j.proc_name='policy_compression'
                ), candidates AS (
                    SELECT p.*, c.chunk_schema, c.chunk_name, c.range_end_integer + p.age_seconds AS cold_at
                    FROM policies p JOIN timescaledb_information.chunks c USING (hypertable_name)
                    WHERE c.hypertable_schema=current_schema() AND NOT c.is_compressed AND p.scheduled
                      AND c.range_end_integer IS NOT NULL AND p.age_seconds IS NOT NULL
                ), projected AS (
                    SELECT *, check_at + greatest(0, ceil((cold_at - check_at) / period_seconds)) * period_seconds AS due
                    FROM candidates WHERE period_seconds > 0 AND check_at >= extract(epoch FROM now())
                ), upcoming AS (
                    SELECT job_id, hypertable_name, due FROM projected ORDER BY due, job_id LIMIT 1
                ), limited AS (
                    SELECT p.hypertable_name, p.due, p.chunk_schema, p.chunk_name
                    FROM upcoming u JOIN projected p USING (job_id, due) LIMIT 65
                ), batch AS (
                    SELECT hypertable_name, due,
                           CASE WHEN count(*) <= 64 THEN array_agg(format('%%I.%%I', chunk_schema, chunk_name)) END AS names
                    FROM limited GROUP BY hypertable_name, due
                ), measured AS MATERIALIZED (
                    SELECT hypertable_name, due, current_setting('block_size')::numeric AS page_bytes,
                           (SELECT sum(pg_total_relation_size(name::regclass)) FROM unnest(names) AS name) AS bytes
                    FROM batch
                ), summary AS (
                    SELECT count(*) AS policies, count(*) FILTER (WHERE NOT scheduled) AS paused,
                           count(*) FILTER (WHERE last_run_status='Failed') AS failed, min(check_at) AS next_check,
                           (SELECT min(cold_at) FROM candidates) AS first_cold,
                           min(age_seconds) FILTER (WHERE scheduled) AS shortest_window,
                           max(age_seconds) FILTER (WHERE scheduled) AS longest_window FROM policies
                )
                SELECT s.policies, s.paused, s.failed, s.next_check, s.first_cold, b.due, b.bytes,
                       ceil(b.bytes * nullif(history.after_compression_total_bytes, 0)
                             / nullif(history.before_compression_total_bytes, 0) / b.page_bytes) * b.page_bytes,
                       s.shortest_window, s.longest_window
                FROM summary s LEFT JOIN measured b ON true
                LEFT JOIN LATERAL %shypertable_compression_stats(
                    CASE WHEN b.bytes IS NOT NULL THEN
                        (quote_ident(current_schema()) || '.' || quote_ident(b.hypertable_name))::regclass END) history ON true
                """.formatted(events, ext), rs -> new Schedule(rs.getInt(1), rs.getInt(2), rs.getInt(3),
                        number(rs, 4), number(rs, 5), number(rs, 6), number(rs, 7), number(rs, 8), number(rs, 9), number(rs, 10)));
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
        try (Statement statement = c.createStatement()) {
            statement.setQueryTimeout(2);
            try (ResultSet rs = statement.executeQuery(sql)) {
                return rs.next() ? reader.read(rs) : null;
            }
        }
        catch (SQLException failure) {
            // Unsupported views or insufficient privileges must not hide the rest of /hp status.
            ErrorReporter.report(failure, false);
            return null;
        }
    }
}

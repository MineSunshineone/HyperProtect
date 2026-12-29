package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.StringJoiner;

import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Age of a closed chunk before compression, not a chunk interval or deletion policy. */
record HotWindows(long large, long small) {
    static final String SUB_12H_SCHEDULE_INTERVAL = "1 hour";
    static final String DAY_SCHEDULE_INTERVAL = "2 hours";
    static final String MEDIUM_SCHEDULE_INTERVAL = "6 hours";
    static final String LONG_SCHEDULE_INTERVAL = "12 hours";
    static String scheduleInterval(long compressAfterSeconds) {
        if (compressAfterSeconds < 43_200L) return SUB_12H_SCHEDULE_INTERVAL;
        if (compressAfterSeconds <= 86_400L) return DAY_SCHEDULE_INTERVAL;
        if (compressAfterSeconds <= 3L * 86_400L) return MEDIUM_SCHEDULE_INTERVAL;
        return LONG_SCHEDULE_INTERVAL;
    }

    String largeSchedule() {
        return scheduleInterval(large);
    }

    String smallSchedule() {
        return scheduleInterval(small);
    }
    static HotWindows resolve(Connection connection, String prefix, int configured) throws SQLException {
        if (configured > 0) return new HotWindows(configured, configured);
        StringJoiner tables = new StringJoiner(",");
        String p = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT);
        for (String table : PostgresSchema.LARGE_EVENT_TABLES) tables.add("'" + p + table + "'");
        // Approximate 24h intake from physical sizes of recent rowstore chunks (including indexes).
        // Extrapolate per hypertable when earlier chunks in the last 24h are already compressed,
        // preventing oscillation between 12h and 24h+ hot windows while clamping short uptime >= 1h.
        String sql = """
                WITH clock AS (SELECT extract(epoch FROM now())::bigint AS t),
                per_table AS (
                    SELECT hypertable_name,
                           sum(pg_total_relation_size(format('%I.%I', chunk_schema, chunk_name)::regclass)::numeric
                               * (least(t, range_end_integer) - greatest(t - 86400, range_start_integer))
                               / greatest(1, least(t, range_end_integer) - range_start_integer)) AS window_bytes,
                           least(86400, sum(least(t, range_end_integer) - greatest(t - 86400, range_start_integer))) AS covered_sec
                    FROM timescaledb_information.chunks CROSS JOIN clock
                    WHERE hypertable_schema = current_schema() AND NOT is_compressed
                      AND range_end_integer > t - 86400 AND range_start_integer < t AND hypertable_name IN (
                """ + tables + """
                    )
                    GROUP BY hypertable_name
                )
                SELECT pg_size_bytes(current_setting('shared_buffers')),
                       COALESCE(sum(window_bytes * 86400 / greatest(3600, covered_sec)), 0)::bigint
                FROM per_table""";
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (rs == null || !rs.next()) {
                return new HotWindows(PostgresSchema.DEFAULT_COMPRESS_AFTER_SECONDS, PostgresSchema.DEFAULT_SMALL_CHUNK_SECONDS);
            }
            return new HotWindows(chooseLarge(rs.getLong(1), rs.getLong(2)), PostgresSchema.DEFAULT_SMALL_CHUNK_SECONDS);
        }
    }

    static long chooseLarge(long sharedBuffersBytes, long estimatedDailyBytes) {
        // Reserve half the DB cache for other working sets. Discrete tiers avoid tiny policy rewrites.
        // Minimum automatic hot window is 24h so UTC-aligned 00:00 chunks roll into columnstore during
        // early-morning off-peak hours instead of evening prime time.
        if (sharedBuffersBytes <= 0 || estimatedDailyBytes <= 0) return PostgresSchema.DEFAULT_COMPRESS_AFTER_SECONDS;
        long budget = sharedBuffersBytes / 2;
        if (estimatedDailyBytes <= budget / 7) return 7L * 86_400L;
        if (estimatedDailyBytes <= budget / 3) return 3L * 86_400L;
        return PostgresSchema.DEFAULT_COMPRESS_AFTER_SECONDS;
    }

    String reconcileSql(String prefix) {
        return reconcileSql(prefix, TimescaleVersionProfile.legacyDefault());
    }

    String reconcileSql(String prefix, String extPrefix) {
        return reconcileSql(prefix, TimescaleVersionProfile.legacyDefault(extPrefix));
    }

    String reconcileSql(String prefix, TimescaleVersionProfile profile) {
        String p = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT);
        TimescaleVersionProfile effectiveProfile = profile != null ? profile : TimescaleVersionProfile.legacyDefault();
        String alterJobFn = effectiveProfile.alterJobFunctionName();
        StringJoiner targets = new StringJoiner(",");
        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            long seconds = PostgresSchema.LARGE_EVENT_TABLES.contains(table) ? large : small;
            targets.add("('" + p + table + "'," + seconds + "::bigint,INTERVAL '" + scheduleInterval(seconds) + "')");
        }
        // A job with no receipt, a replaced job or a manually changed interval belongs
        // to the administrator. Keep updating its hot window, but not its schedule.
        return """
                WITH policies AS MATERIALIZED (
                    SELECT j.job_id, j.hypertable_name, j.scheduled, j.config, js.next_start,
                           j.schedule_interval, w.seconds, w.desired,
                           m.job_id IS NOT NULL AND m.last_interval = j.schedule_interval AS managed
                    FROM timescaledb_information.jobs j
                    LEFT JOIN timescaledb_information.job_stats js ON js.job_id=j.job_id
                    JOIN (VALUES %s) w(name,seconds,desired) ON j.hypertable_name=w.name
                    LEFT JOIN %scompression_schedule m ON m.table_name=j.hypertable_name AND m.job_id=j.job_id
                    WHERE j.hypertable_schema=current_schema() AND j.proc_name IN %s
                ), changed AS MATERIALIZED (
                    SELECT job_id, managed, desired, %s(job_id,
                        schedule_interval => CASE WHEN managed AND schedule_interval <> desired THEN desired END,
                        config => CASE
                            WHEN config ? 'compress_after' AND config->>'compress_after' IS DISTINCT FROM seconds::text
                                THEN jsonb_set(config, '{compress_after}', to_jsonb(seconds))
                            WHEN config ? 'after' AND config->>'after' IS DISTINCT FROM seconds::text
                                THEN jsonb_set(config, '{after}', to_jsonb(seconds)) END,
                        next_start => CASE WHEN scheduled AND managed AND schedule_interval > desired
                            AND next_start > CURRENT_TIMESTAMP + desired THEN CURRENT_TIMESTAMP + desired END) AS result
                    FROM policies
                    WHERE (config ? 'compress_after' AND config->>'compress_after' IS DISTINCT FROM seconds::text)
                       OR (config ? 'after' AND config->>'after' IS DISTINCT FROM seconds::text)
                       OR (managed AND schedule_interval <> desired)
                ), remember AS (
                    UPDATE %scompression_schedule m SET last_interval=c.desired FROM changed c
                    WHERE c.managed AND m.job_id=c.job_id AND m.last_interval <> c.desired
                ), release AS (
                    DELETE FROM %scompression_schedule m USING policies p
                    WHERE m.table_name=p.hypertable_name AND NOT p.managed
                ) SELECT job_id FROM changed
                """.formatted(targets, p, TimescaleVersionProfile.COMPRESSION_POLICY_JOB_PROCS_SQL, alterJobFn, p, p);
    }
}

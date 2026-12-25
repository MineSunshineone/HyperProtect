package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.logging.Logger;

import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Opt-in feedback for future block chunks only. Does not scan events or rewrite history. */
final class TimescaleBlockSizing {
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    private static final int DAY = 86_400;
    private static final int HALF_DAY = DAY / 2;
    private static final String DIMENSION = """
            SELECT integer_interval FROM timescaledb_information.dimensions
            WHERE hypertable_schema=current_schema() AND hypertable_name=?
              AND column_name='time' AND column_type='bigint'::regtype
            """;
    // Sample only the most recent closed chunk. Never infer intake from the size of
    // compressed data, the partial current chunk or a historical import from months ago.
    private static final String SAMPLE = """
            WITH latest AS MATERIALIZED (
                SELECT chunk_schema,chunk_name,range_end_integer-range_start_integer AS seconds,is_compressed
                FROM timescaledb_information.chunks
                WHERE hypertable_schema=current_schema() AND hypertable_name=?
                  AND range_end_integer BETWEEN extract(epoch FROM now())::bigint-86400 AND extract(epoch FROM now())::bigint
                ORDER BY range_end_integer DESC LIMIT 1
            )
            SELECT l.seconds,pg_total_relation_size(c.oid),c.reltuples,s.n_distinct
            FROM latest l JOIN pg_catalog.pg_namespace n ON n.nspname=l.chunk_schema
            JOIN pg_catalog.pg_class c ON c.relnamespace=n.oid AND c.relname=l.chunk_name
            JOIN pg_catalog.pg_stats s ON s.schemaname=l.chunk_schema AND s.tablename=l.chunk_name
            WHERE NOT l.is_compressed AND c.reltuples>0 AND NOT s.inherited
              AND s.attname IN ('wid','grid_x','grid_z') AND s.n_distinct<>0
            """;

    private TimescaleBlockSizing() {}

    static int choose(int current, long bytes, double rowsPerSegment, long target) {
        if (bytes <= 0 || target <= 0 || !Double.isFinite(rowsPerSegment) || rowsPerSegment <= 0) return current;
        // Hysteresis: halve only above 125% of budget, return to a day below 75% of
        // projected daily budget. Avoid splitting already thin spatial segments.
        if (current == DAY && bytes > target * 1.25 && rowsPerSegment >= 2000) return HALF_DAY;
        if (current == HALF_DAY && (bytes < target * 0.375 || rowsPerSegment < 500)) return DAY;
        return current;
    }

    static boolean adjust(Connection c, String prefix, TimescaleVersionProfile profile, int targetMiB) throws SQLException {
        if (targetMiB < 64 || targetMiB > 65536 || !profile.isAvailable() || !c.getAutoCommit() || c.isReadOnly()) return false;
        String table = PostgresSchema.validatePrefix(prefix) + "block";
        int width = 0, columns = 0;
        long bytes = 0;
        double rows = 0, segments = 1;
        try (var sample = c.prepareStatement(SAMPLE)) {
            sample.setQueryTimeout(3);
            sample.setString(1, table);
            try (var rs = sample.executeQuery()) {
                while (rs.next()) {
                    long seconds = rs.getLong(1);
                    if (seconds != DAY && seconds != HALF_DAY) return false;
                    width = (int) seconds;
                    bytes = rs.getLong(2);
                    rows = rs.getDouble(3);
                    double distinct = rs.getDouble(4);
                    segments *= Math.max(1, distinct < 0 ? -distinct * rows : distinct);
                    columns++;
                }
            }
        }
        if (columns != 3) return false;
        int next = choose(width, bytes, rows / segments, targetMiB * 1048576L);
        if (next == width || !PostgresMaintenance.relationIdle(c, table, false)) return false;
        // The active dimension must still match the sample: no repeated changes until
        // another full chunk closes, and no takeover of a custom interval.
        c.setAutoCommit(false);
        Throwable primaryFailure = null;
        try (var st = c.createStatement(); var dim = c.prepareStatement(DIMENSION)) {
            st.execute("SET LOCAL lock_timeout='500ms'");
            st.execute("SET LOCAL statement_timeout='3s'");
            st.execute("LOCK TABLE ONLY " + table + " IN SHARE UPDATE EXCLUSIVE MODE NOWAIT");
            dim.setString(1, table);
            try (var rs = dim.executeQuery()) {
                if (!rs.next() || rs.getLong(1) != width || rs.next()) return false;
            }
            st.execute(profile.setChunkTimeIntervalSql(table, next));
            try (var rs = dim.executeQuery()) {
                if (!rs.next() || rs.getLong(1) != next) throw new SQLException("Could not verify block chunk interval");
            }
            c.commit();
            LOGGER.info("TimescaleDB future " + table + " chunks: " + width + "s -> " + next + "s (target " + targetMiB + " MiB)");
            return true;
        }
        catch (SQLException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        }
        finally {
            JdbcSavepoints.rollbackAndRestoreAutoCommit(c, primaryFailure);
        }
    }
}

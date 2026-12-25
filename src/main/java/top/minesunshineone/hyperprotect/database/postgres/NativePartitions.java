package top.minesunshineone.hyperprotect.database.postgres;

import static top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseServerVersion;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.capability.PostgresVersionProfile;

/** Native PostgreSQL declarative range partition creation and overlap handling. */
final class NativePartitions {
    private NativePartitions() {}

    /**
     * Generates native PostgreSQL declarative range partition DDL covering {@code [now - 1 chunk, now + precreateDays]}
     * plus a {@code _default} catch-all partition per event table so writes never fail on partition boundaries.
     */
    static List<String> buildNativePartitionStatements(String prefix, long nowEpochSeconds, SchemaOptions options) {
        return buildNativePartitionStatements(prefix, nowEpochSeconds, options, null);
    }

    static List<String> buildNativePartitionStatements(
            String prefix,
            long nowEpochSeconds,
            SchemaOptions options,
            PostgresVersionProfile profile) {
        String p = validatePrefix(prefix);
        String storageParams = profile != null ? profile.appendOnlyStorageParams(true) : APPEND_ONLY_STORAGE_PARAMS;
        List<String> sql = new ArrayList<>();
        long horizonSeconds = options.nativePartitionPrecreateDays() * 86_400L;

        for (String table : ALL_EVENT_TABLES) {
            long step = chunkIntervalSecondsForTable(table, options);
            appendPartitionsForTable(sql, p + table, nowEpochSeconds, step, Math.max(horizonSeconds, step * 2L), storageParams);
        }
        return sql;
    }

    private static void appendPartitionsForTable(
            List<String> out,
            String fullTable,
            long nowSeconds,
            long stepSeconds,
            long horizonSeconds,
            String storageParams) {
        long start = Math.floorDiv(nowSeconds, stepSeconds) * stepSeconds - stepSeconds;
        long end = nowSeconds + horizonSeconds;
        for (long from = start; from < end; from += stepSeconds) {
            long to = from + stepSeconds;
            String partName = partitionName(fullTable, from);
            out.add("CREATE TABLE IF NOT EXISTS " + partName + " PARTITION OF " + fullTable
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ") WITH (" + storageParams + ")");
        }
        out.add("CREATE TABLE IF NOT EXISTS " + fullTable + "_default PARTITION OF " + fullTable
                + " DEFAULT WITH (" + storageParams + ")");
    }

    /**
     * Generates native PostgreSQL declarative range partition DDL covering {@code [minEpochSeconds, maxEpochSeconds]}
     * for a single event table using the same step interval and naming scheme as {@link #buildNativePartitionStatements}.
     */
    static List<String> buildNativePartitionStatementsForRange(
            String prefix, String table, long minEpochSeconds, long maxEpochSeconds, SchemaOptions options) {
        return buildNativePartitionStatementsForRange(prefix, table, minEpochSeconds, maxEpochSeconds, options, null);
    }

    static List<String> buildNativePartitionStatementsForRange(
            String prefix,
            String table,
            long minEpochSeconds,
            long maxEpochSeconds,
            SchemaOptions options,
            PostgresVersionProfile profile) {
        String p = validatePrefix(prefix);
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(options, "options");
        if (maxEpochSeconds < minEpochSeconds) {
            return List.of();
        }
        String storageParams = profile != null ? profile.appendOnlyStorageParams(true) : APPEND_ONLY_STORAGE_PARAMS;
        long stepSeconds = chunkIntervalSecondsForTable(table, options);
        long start = Math.floorDiv(minEpochSeconds, stepSeconds) * stepSeconds;
        long end = Math.floorDiv(maxEpochSeconds, stepSeconds) * stepSeconds;
        String fullTable = p + table;
        List<String> sql = new ArrayList<>();
        for (long from = start; from <= end; from += stepSeconds) {
            long to = from + stepSeconds;
            String partName = partitionName(fullTable, from);
            sql.add("CREATE TABLE IF NOT EXISTS " + partName + " PARTITION OF " + fullTable
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ") WITH (" + storageParams + ")");
        }
        return sql;
    }

    static String partitionName(String fullTable, long rangeStartEpochSeconds) {
        return fullTable + "_p_" + PARTITION_SUFFIX_FMT.format(Instant.ofEpochSecond(rangeStartEpochSeconds));
    }

    /**
     * Ensures upcoming native PostgreSQL partitions exist (safe to call periodically from maintenance tasks).
     * Gracefully guards against {@code _default} partition data conflicts ({@code SQLSTATE 23514}) and
     * legacy range-overlap errors ({@code SQLSTATE 42P17}, e.g. during 12h &rarr; 24h interval upgrades)
     * so remaining partitions still get created without aborting maintenance or startup.
     */
    static int ensureNativePartitions(Connection connection, String prefix, long nowEpochSeconds, SchemaOptions options) throws SQLException {
        DatabaseServerVersion serverVersion = DatabaseCatalogProbe.probeServerVersion(connection, DatabaseVendor.POSTGRESQL);
        PostgresVersionProfile profile = serverVersion.isKnown()
                ? PostgresVersionProfile.forVersion(serverVersion, true)
                : null;
        return ensureNativePartitions(connection, prefix, nowEpochSeconds, options, profile);
    }

    static int ensureNativePartitions(
            Connection connection,
            String prefix,
            long nowEpochSeconds,
            SchemaOptions options,
            PostgresVersionProfile profile) throws SQLException {
        List<String> statements = buildNativePartitionStatements(prefix, nowEpochSeconds, options, profile);
        try (Statement stmt = connection.createStatement()) {
            return executeNativePartitionStatements(connection, stmt, statements);
        }
    }

    static int executeNativePartitionStatements(Connection connection, Statement stmt, List<String> statements) throws SQLException {
        int executed = 0;
        for (String sql : statements) {
            try {
                JdbcSavepoints.runInSavepoint(connection, "hp_native_part", () -> {
                    stmt.execute(sql);
                    return Boolean.TRUE;
                });
                executed++;
            }
            catch (SQLException e) {
                if (isDefaultPartitionConflict(e)) {
                    LOGGER.warning("Skipped native partition creation because existing rows in a _default partition "
                            + "overlap the requested range (remaining partitions will still be created): "
                            + e.getMessage() + " | DDL: " + sql);
                }
                else if (isPartitionRangeOverlap(e)) {
                    LOGGER.info("Skipped native partition whose range overlaps an existing partition "
                            + "(expected during 12h -> 24h partition interval transition): " + e.getMessage());
                }
                else {
                    throw e;
                }
            }
        }
        return executed;
    }

    private static boolean isDefaultPartitionConflict(SQLException e) {
        if ("23514".equals(e.getSQLState())) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && msg.toLowerCase(Locale.ROOT).contains("default partition");
    }

    private static boolean isPartitionRangeOverlap(SQLException e) {
        if ("42P17".equals(e.getSQLState())) {
            return true;
        }
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("would overlap partition") || lower.contains("overlap");
    }
}

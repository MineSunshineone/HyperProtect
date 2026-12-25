package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Checks the registered columns, not the data ranges: even rowstore chunks need a full-range entry. */
final class PostgresChunkSkipping {
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    // 2.17 uses chunk_id=0 for registrations; newer releases use NULL. The dropped column
    // disappeared from newer chunk catalogs. Ignore tombstones, but never ignore a missing row.
    private static final String MISSING = """
            SELECT format('%I.%I', h.schema_name, h.table_name), r.column_name, count(*)
            FROM _timescaledb_catalog.hypertable h
            JOIN _timescaledb_catalog.chunk_column_stats r ON r.hypertable_id = h.id
                AND (r.chunk_id IS NULL OR r.chunk_id = 0)
            JOIN _timescaledb_catalog.chunk c ON c.hypertable_id = h.id
            WHERE h.schema_name = current_schema() AND h.table_name::text = ANY (?::text[])
              AND NOT coalesce((to_jsonb(c)->>'dropped')::boolean, false)
              AND NOT EXISTS (SELECT 1 FROM _timescaledb_catalog.chunk_column_stats s
                  WHERE s.hypertable_id = h.id AND s.chunk_id = c.id AND s.column_name = r.column_name)
            GROUP BY h.schema_name, h.table_name, r.column_name ORDER BY 1, 2
            """;

    record Gap(String table, String column, long missing) {}

    private PostgresChunkSkipping() {}

    static List<Gap> gaps(Connection connection, String prefix) throws SQLException {
        String safePrefix = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT);
        String[] tables = PostgresSchema.ALL_EVENT_TABLES.stream().map(t -> safePrefix + t).toArray(String[]::new);
        List<Gap> gaps = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(MISSING)) {
            if (query == null) {
                throw new SQLException("Unable to prepare chunk_column_stats verification query");
            }
            Array tableArray = connection.createArrayOf("text", tables);
            if (tableArray == null) {
                throw new SQLException("Unable to create PostgreSQL text[] parameter for chunk_column_stats verification");
            }
            try {
                query.setArray(1, tableArray);
                try (ResultSet rs = query.executeQuery()) {
                    if (rs == null) {
                        throw new SQLException("chunk_column_stats verification query returned no result set");
                    }
                    while (rs.next()) {
                        gaps.add(new Gap(rs.getString(1), rs.getString(2), rs.getLong(3)));
                    }
                }
            }
            finally {
                freeQuietly(tableArray);
            }
        }
        return gaps;
    }

    static boolean verifyOrRepair(Connection connection, String prefix) throws SQLException {
        boolean ownTransaction = connection.getAutoCommit();
        if (ownTransaction) connection.setAutoCommit(false);
        Savepoint savepoint = ownTransaction ? null : connection.setSavepoint();
        List<Gap> detectedGaps = List.of();
        try {
            // Bound the initial catalog scan as well as DDL and verification. Never leak
            // timeout changes into a caller-owned transaction.
            if (ownTransaction) {
                try (Statement limits = connection.createStatement()) {
                    limits.execute("SET LOCAL lock_timeout = '5s'");
                    limits.execute("SET LOCAL statement_timeout = '30s'");
                }
            }
            detectedGaps = gaps(connection, prefix);
            if (!detectedGaps.isEmpty()) {
                long missingCount = detectedGaps.stream().mapToLong(Gap::missing).sum();
                LOGGER.warning("Detected " + missingCount + " missing TimescaleDB chunk_column_stats entries across "
                        + detectedGaps.size() + " column(s): " + detectedGaps + "; repairing automatically.");
                rebuild(connection, detectedGaps);
                List<Gap> remaining = gaps(connection, prefix);
                if (!remaining.isEmpty()) {
                    detectedGaps = remaining;
                    throw new SQLException("Chunk statistics still missing after rebuild: " + remaining);
                }
            }
            if (ownTransaction) connection.commit();
            else if (savepoint != null) connection.releaseSavepoint(savepoint);
            if (!detectedGaps.isEmpty()) {
                LOGGER.info("Verified TimescaleDB chunk_column_stats after automatically repairing "
                        + detectedGaps.stream().mapToLong(Gap::missing).sum() + " missing entries.");
            }
            return true;
        }
        catch (SQLException | RuntimeException failure) {
            if (ownTransaction) {
                connection.rollback();
            }
            else if (savepoint != null) {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            }
            String manualHint = "";
            if (!detectedGaps.isEmpty()) {
                TimescaleVersionProfile repairProfile = TimescaleVersionProfile.forVersion(
                        null, DatabaseCatalogProbe.probeExtensionSchema(connection, "timescaledb"));
                manualHint = " Manual repair SQL: " + buildManualRepairSql(detectedGaps, repairProfile);
            }
            LOGGER.warning("Could not verify or repair TimescaleDB chunk statistics: " + failure.getMessage() + manualHint);
            return false;
        }
        finally {
            if (ownTransaction) connection.setAutoCommit(true);
        }
    }

    static String buildManualRepairSql(List<Gap> gaps) {
        return buildManualRepairSql(gaps, TimescaleVersionProfile.legacyDefault());
    }

    static String buildManualRepairSql(List<Gap> gaps, TimescaleVersionProfile profile) {
        if (gaps == null || gaps.isEmpty()) {
            return "";
        }
        TimescaleVersionProfile effectiveProfile = profile != null ? profile : TimescaleVersionProfile.legacyDefault();
        StringBuilder sql = new StringBuilder("BEGIN; SET LOCAL timescaledb.enable_chunk_skipping = on; ");
        sql.append(gaps.stream()
                .map(gap -> {
                    String tableLit = escapeLiteral(gap.table());
                    String colLit = escapeLiteral(gap.column());
                    return effectiveProfile.disableChunkSkippingSql(tableLit, colLit) + "; "
                            + effectiveProfile.enableChunkSkippingSql(tableLit, colLit) + ";";
                })
                .collect(Collectors.joining(" ")));
        return sql.append(" COMMIT;").toString();
    }

    private static void rebuild(Connection connection, List<Gap> gaps) throws SQLException {
        // Repeating enable(..., if_not_exists => true) is a no-op. Re-register only affected
        // columns via the public API; existing chunks get conservative [-inf, +inf] ranges.
        TimescaleVersionProfile profile = TimescaleVersionProfile.forVersion(
                null, DatabaseCatalogProbe.probeExtensionSchema(connection, "timescaledb"));
        String disableSql = profile.disableChunkSkippingPreparedSql();
        String enableSql = profile.enableChunkSkippingPreparedSql();
        try (PreparedStatement disable = connection.prepareStatement(disableSql);
                PreparedStatement enable = connection.prepareStatement(enableSql)) {
            if (connection.getAutoCommit()) throw new SQLException("Chunk repair requires a transaction");
            if (disable == null || enable == null) {
                throw new SQLException("Unable to prepare chunk skipping repair statements");
            }
            for (Gap gap : gaps) {
                for (PreparedStatement ddl : List.of(disable, enable)) {
                    ddl.setString(1, gap.table());
                    ddl.setString(2, gap.column());
                    ddl.execute();
                }
            }
        }
    }

    private static String escapeLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    private static void freeQuietly(Array array) {
        try {
            array.free();
        }
        catch (SQLException ignored) {
        }
    }
}

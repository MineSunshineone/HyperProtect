package top.minesunshineone.hyperprotect.database.postgres;

import static top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import net.coreprotect.database.DatabaseType;

/** Versioned upgrades and opt-in compressed index maintenance. */
final class PostgresMigrations {
    private PostgresMigrations() {}

    /** Opt-in maintenance on a dedicated disposable session; never use a pooled gameplay connection. */
    static int runDeferredCompressedUpgrades(
            Connection connection,
            String prefix,
            DatabaseType effectiveMode,
            SchemaOptions options) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(options, "options");
        if (effectiveMode == null || !effectiveMode.isTimescaleDB() || !options.createIndexes()) {
            return 0;
        }
        String safePrefix = validatePrefix(prefix);
        TimescaleVersion timescaleVersion = detectTimescaleVersion(connection);
        if (timescaleVersion == null || !timescaleVersion.isAtLeast(COMPRESSED_INDEX_MIN_VERSION)) {
            LOGGER.info("Skipping automatic background compressed-hypertable index upgrades: detected TimescaleDB "
                    + (timescaleVersion == null ? "unknown version" : timescaleVersion)
                    + " (requires >= " + COMPRESSED_INDEX_MIN_VERSION + ").");
            return 0;
        }
        PostgresMaintenance.LockCapacityDiagnostic lockDiag = PostgresMaintenance.checkTimescaleLockCapacity(connection);
        if (lockDiag == null || lockDiag.insufficient()) {
            LOGGER.warning("Skipping automatic background compressed-hypertable index upgrades because "
                    + "lock capacity is unknown or insufficient for the current chunk count; "
                    + "check catalog access and lock capacity, then retry during a maintenance window.");
            return 0;
        }

        Set<String> compressedHypertables = readCompressedHypertables(connection);
        compressedHypertables.retainAll(allEventTableNamesLower(safePrefix));
        if (compressedHypertables.isEmpty()) return 0;
        int executed = 0;
        // This worker owns a dedicated, short-lived session. Fail closed if either guard cannot be set.
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET lock_timeout = '5s'");
            statement.execute("SET statement_timeout = '60s'");
            String trgmOpClass = trgmOperatorClass(connection);
            Set<IndexTarget> legacy = findLegacyTimeIndexes(statement);
            List<String> ddlList = new ArrayList<>(buildCoreDdlStatements(safePrefix, effectiveMode, options));
            if (trgmOpClass != null) ddlList.addAll(PostgresDdl.buildOptionalTrgmIndexStatements(safePrefix, trgmOpClass));
            boolean allTimeIndexesAligned = true;
            for (String ddl : ddlList) {
                IndexTarget target = parseCreateIndexTarget(ddl);
                if (target == null || !compressedHypertables.contains(target.tableName())) continue;
                boolean timeRowId = ddl.endsWith("time DESC, rowid DESC)");
                IndexDefinitionLookup actual = queryIndexDefinition(connection, target.indexName());
                if (actual.status() == CatalogLookupStatus.FOUND && timeRowId && legacy.contains(target)) {
                    if (rebuildIndexSafely(connection, statement, target.tableName(), target.indexName(), ddl,
                            effectiveMode, timescaleVersion, compressedHypertables, true)) {
                        executed++;
                        actual = queryIndexDefinition(connection, target.indexName());
                    }
                }
                else if (actual.status() == CatalogLookupStatus.NOT_FOUND && optionalDdl(connection, statement, ddl)) {
                    executed++;
                    if (timeRowId) actual = queryIndexDefinition(connection, target.indexName());
                }
                if (timeRowId && (actual.status() != CatalogLookupStatus.FOUND || !actual.definition().replace("\"", "")
                        .toLowerCase(Locale.ROOT).endsWith("time desc, rowid desc)"))) {
                    allTimeIndexesAligned = false;
                    LOGGER.warning("Index " + target.indexName() + " not verified; maintenance remains pending.");
                }
            }
            // The ledger is a receipt, not a substitute for checking the active target's catalog.
            String timeIndexMigration = "pg_compressed_time_rowid_v1";
            if (allTimeIndexesAligned && !loadAppliedMigrations(connection, safePrefix).contains(timeIndexMigration)
                    && recordMigrationApplied(connection, statement, safePrefix, timeIndexMigration)) {
                executed++;
            }
            executed += runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                    timescaleVersion, compressedHypertables, trgmOpClass, true);
        }
        if (executed > 0) {
            LOGGER.info("Completed " + executed + " automatic background PostgreSQL/TimescaleDB schema upgrade statement(s).");
        }
        return executed;
    }

    static int runSchemaUpgradeMigrations(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            SchemaOptions options,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            boolean pgTrgmInstalled) throws SQLException {
        return runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                timescaleVersion, compressedHypertables, pgTrgmInstalled ? trgmOperatorClass(connection) : null, false);
    }

    static int runSchemaUpgradeMigrations(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            SchemaOptions options,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            String trgmOpClass,
            boolean allowCompressedOnlineDdl) throws SQLException {
        Set<String> applied = loadAppliedMigrations(connection, safePrefix);
        int executed = 0;

        // 1. TimescaleDB 24h block chunk interval migration (online; applies to future chunks without rewriting old chunks)
        if (effectiveMode.isTimescaleDB() && !applied.contains(MIGRATION_BLOCK_CHUNK_24H)) {
            String extPrefix = PostgresSchema.timescaleExtensionPrefix(connection);
            String sql = "SELECT " + extPrefix + "set_chunk_time_interval('" + safePrefix + "block', " + options.largeChunkSeconds() + ")";
            if (optionalDdl(connection, statement, sql)) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_BLOCK_CHUNK_24H)) {
                    executed++;
                }
            }
        }

        // 2. Drop obsolete per-event _rowid_idx on the 5 non-block event tables (block_rowid_idx is retained for
        //    untimed entity_spawn.block_rowid orphan-purge & fallback lookups; snapshots use (time, rowid) pairs).
        //    Defer drops on compressed TimescaleDB hypertables to async background upgrade so startup stays fast.
        if (options.createIndexes() && !applied.contains(MIGRATION_DROP_ROWID_IDX)) {
            boolean allDropped = true;
            String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
            for (String table : ROWID_INDEX_DROP_TABLES) {
                String indexName = safePrefix + table + "_rowid_idx";
                String dropSql = "DROP INDEX IF EXISTS " + indexName;
                boolean tableCompressed = effectiveMode.isTimescaleDB()
                        && compressedHypertables.contains(lowerPrefix + table);
                if (tableCompressed && !allowCompressedOnlineDdl) {
                    IndexDefinitionLookup existing = queryIndexDefinition(connection, indexName);
                    if (existing.status() == CatalogLookupStatus.ERROR) {
                        allDropped = false;
                    }
                    else if (existing.status() == CatalogLookupStatus.FOUND) {
                        LOGGER.info("Deferred dropping obsolete index " + indexName + " on compressed hypertable "
                                + safePrefix + table + " to an opt-in maintenance window. Manual fallback SQL: " + dropSql + ";");
                        allDropped = false;
                    }
                    // NOT_FOUND: already absent on this compressed hypertable; nothing to drop.
                }
                else if (optionalDdl(connection, statement, dropSql)) {
                    executed++;
                }
                else {
                    allDropped = false;
                }
            }
            if (allDropped && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_DROP_ROWID_IDX)) {
                executed++;
            }
        }

        // 2b. Ensure block_rowid_idx exists (restores it automatically on DBs that ran an earlier build where it was dropped).
        //     Never build block_rowid_idx on an already-compressed TimescaleDB hypertable during synchronous startup;
        //     execute in the async background upgrade worker when TimescaleDB >= 2.18.
        if (options.createIndexes() && !applied.contains(MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
            String blockTableLower = safePrefix.toLowerCase(Locale.ROOT) + "block";
            String blockRowidIdxName = safePrefix + "block_rowid_idx";
            String restoreDdl = buildBlockRowidIndexDdl(safePrefix);
            boolean blockCompressed = effectiveMode.isTimescaleDB() && compressedHypertables.contains(blockTableLower);
            if (blockCompressed) {
                IndexDefinitionLookup existing = queryIndexDefinition(connection, blockRowidIdxName);
                if (existing.status() == CatalogLookupStatus.FOUND) {
                    if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                        executed++;
                    }
                }
                else if (existing.status() == CatalogLookupStatus.NOT_FOUND) {
                    if (allowCompressedOnlineDdl && timescaleVersion != null && timescaleVersion.isAtLeast(COMPRESSED_INDEX_MIN_VERSION)) {
                        if (optionalDdl(connection, statement, restoreDdl)) {
                            executed++;
                            if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                                executed++;
                            }
                        }
                    }
                    else {
                        LOGGER.warning("Deferred restoring " + blockRowidIdxName + " on compressed hypertable "
                                + safePrefix + "block during startup (eligible for opt-in maintenance on TimescaleDB >= 2.18, "
                                + "or run manually: " + restoreDdl + ";)");
                    }
                }
            }
            else if (optionalDdl(connection, statement, restoreDdl)) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                    executed++;
                }
            }
        }

        // 3. Partial skull(profile_id) index accelerating #optimize orphan GC
        if (options.createIndexes() && !applied.contains(MIGRATION_SKULL_PROFILE_IDX)) {
            if (optionalDdl(connection, statement, buildSkullProfileIndexDdl(safePrefix))) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_SKULL_PROFILE_IDX)) {
                    executed++;
                }
            }
        }

        // 4. Upgrade existing non-covering _grid_idx -> covering (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)
        if (options.createIndexes() && !applied.contains(MIGRATION_GRID_COVERING_IDX)) {
            boolean allGridAligned = true;
            for (String table : LARGE_EVENT_TABLES) {
                String fullTable = safePrefix + table;
                String indexName = safePrefix + table + "_grid_idx";
                String createDdl = buildGridCoveringIndexDdl(safePrefix, table);
                IndexDefinitionLookup lookup = queryIndexDefinition(connection, indexName);
                if (lookup.status() == CatalogLookupStatus.ERROR) {
                    allGridAligned = false;
                }
                else if (lookup.status() == CatalogLookupStatus.FOUND) {
                    if (!isGridCoveringIndexUpToDate(lookup.definition())) {
                        if (rebuildIndexSafely(connection, statement, fullTable, indexName, createDdl,
                                effectiveMode, timescaleVersion, compressedHypertables, allowCompressedOnlineDdl)) {
                            executed++;
                        }
                        else {
                            allGridAligned = false;
                        }
                    }
                }
                else {
                    allGridAligned = false;
                }
            }
            if (allGridAligned && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_GRID_COVERING_IDX)) {
                executed++;
            }
        }

        // 5. Fix dead pg_trgm GIN index on LOWER(message) -> USING gin (message gin_trgm_ops)
        if (options.createIndexes() && trgmOpClass != null && !applied.contains(MIGRATION_TRGM_MESSAGE_IDX)) {
            boolean allTrgmAligned = true;
            for (String table : List.of("chat", "command")) {
                String fullTable = safePrefix + table;
                String indexName = safePrefix + table + "_msg_trgm_idx";
                String createDdl = PostgresDdl.buildTrgmMessageIndexDdl(safePrefix, table, trgmOpClass);
                IndexDefinitionLookup lookup = queryIndexDefinition(connection, indexName);
                if (lookup.status() == CatalogLookupStatus.ERROR) {
                    allTrgmAligned = false;
                }
                else if (lookup.status() == CatalogLookupStatus.FOUND) {
                    if (isLegacyLowerTrgmIndex(lookup.definition())) {
                        if (rebuildIndexSafely(connection, statement, fullTable, indexName, createDdl,
                                effectiveMode, timescaleVersion, compressedHypertables, allowCompressedOnlineDdl)) {
                            executed++;
                        }
                        else {
                            allTrgmAligned = false;
                        }
                    }
                }
                else {
                    allTrgmAligned = false;
                }
            }
            if (allTrgmAligned && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_TRGM_MESSAGE_IDX)) {
                executed++;
            }
        }

        // 6. Append-only storage params, hot OLTP table storage params, and entity_spawn extended statistics
        if (!applied.contains(MIGRATION_STORAGE_PARAMS_AND_STATS)) {
            boolean coreParamsSucceeded = true;
            List<String> paramStatements = buildStorageParamsAndStatsStatements(safePrefix);
            int eventTableCount = ALL_EVENT_TABLES.size();
            for (int i = 0; i < paramStatements.size(); i++) {
                String ddl = paramStatements.get(i);
                boolean isEventTableAlter = i < eventTableCount;
                // Native PG17 partitioned parents reject storage parameters (SQLSTATE 42809);
                // skip parent ALTER TABLE on PG17 and apply directly to existing child partitions below.
                if (isEventTableAlter && effectiveMode == DatabaseType.POSTGRESQL) {
                    continue;
                }
                if (optionalDdl(connection, statement, ddl)) {
                    executed++;
                }
                else {
                    coreParamsSucceeded = false;
                }
            }
            if (effectiveMode == DatabaseType.POSTGRESQL) {
                List<String> childPartitions = findExistingNativeChildPartitions(connection, safePrefix);
                if (childPartitions == null) {
                    coreParamsSucceeded = false;
                }
                else {
                    for (String childPartition : childPartitions) {
                        String childAlter = "ALTER TABLE " + childPartition + " SET (" + APPEND_ONLY_STORAGE_PARAMS + ")";
                        if (optionalDdl(connection, statement, childAlter)) {
                            executed++;
                        }
                        else {
                            coreParamsSucceeded = false;
                        }
                    }
                }
            }
            if (coreParamsSucceeded && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_STORAGE_PARAMS_AND_STATS)) {
                executed++;
            }
        }

        return executed;
    }

    static boolean isGridCoveringIndexUpToDate(String indexDef) {
        if (indexDef == null || indexDef.isBlank()) {
            return false;
        }
        String normalized = indexDef.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        int includePos = normalized.indexOf("include (");
        if (includePos < 0) {
            return false;
        }
        int closePos = normalized.indexOf(')', includePos);
        if (closePos < 0) {
            return false;
        }
        String keyPart = normalized.substring(0, includePos);
        if (!keyPart.contains("rowid desc")) {
            return false;
        }
        String includeCols = normalized.substring(includePos + "include (".length(), closePos);
        boolean hasX = false;
        boolean hasY = false;
        boolean hasZ = false;
        for (String col : includeCols.split(",")) {
            String trimmed = col.trim().replace("\"", "");
            if ("x".equals(trimmed)) {
                hasX = true;
            }
            else if ("y".equals(trimmed)) {
                hasY = true;
            }
            else if ("z".equals(trimmed)) {
                hasZ = true;
            }
        }
        return hasX && hasY && hasZ;
    }

    static boolean isLegacyLowerTrgmIndex(String indexDef) {
        if (indexDef == null || indexDef.isBlank()) {
            return false;
        }
        String lower = indexDef.toLowerCase(Locale.ROOT);
        return lower.contains("lower(") && lower.contains("gin_trgm_ops");
    }

    private static boolean rebuildIndexSafely(
            Connection connection,
            Statement statement,
            String fullTable,
            String indexName,
            String createDdl,
            DatabaseType effectiveMode,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            boolean allowCompressedOnlineDdl) throws SQLException {
        // Atomic DO block: if CREATE INDEX fails (e.g. lock exhaustion), PostgreSQL rolls back the DROP INDEX
        // too so the old index stays 100% intact. Never run heavy index rebuilds on compressed hypertables
        // synchronously during startup; defer to the async background upgrade worker instead.
        String delimiter = "$upgrade$";
        while (createDdl.contains(delimiter)) delimiter = "$x" + delimiter.substring(1);
        String atomicRebuild = "DO " + delimiter + " BEGIN DROP INDEX IF EXISTS " + indexName + "; " + createDdl + "; END " + delimiter;
        if (!allowCompressedOnlineDdl && effectiveMode.isTimescaleDB()
                && compressedHypertables.contains(fullTable.toLowerCase(Locale.ROOT))) {
            String versionNote = timescaleVersion != null ? " (TimescaleDB " + timescaleVersion + ")" : "";
            LOGGER.warning("Deferred rebuilding index " + indexName + " on compressed hypertable "
                    + fullTable + versionNote + " to an opt-in maintenance window (normal plugin functionality "
                    + "and data integrity are unaffected). Manual fallback SQL: " + atomicRebuild + ";");
            return false;
        }
        Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
        try {
            statement.execute(atomicRebuild);
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            LOGGER.info("Automatically upgraded index " + indexName + " on " + fullTable + ".");
            return true;
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored) {
                }
            }
            boolean compressed = effectiveMode.isTimescaleDB()
                    && (compressedHypertables.contains(fullTable.toLowerCase(Locale.ROOT))
                        || isCompressedChunkIndexError(failure));
            if (compressed) {
                String versionNote = timescaleVersion != null ? " (TimescaleDB " + timescaleVersion + ")" : "";
                LOGGER.warning("Skipped online rebuild of index " + indexName + " on compressed hypertable "
                        + fullTable + versionNote + "; existing index preserved and migration remains pending: "
                        + failure.getMessage() + ". Upgrade to TimescaleDB >= 2.18 or run in a maintenance window: "
                        + "SELECT decompress_chunk(c, if_compressed => true) FROM show_chunks('" + fullTable + "') c; "
                        + atomicRebuild + "; "
                        + "SELECT compress_chunk(c, if_not_compressed => true) FROM show_chunks('" + fullTable + "') c;");
            }
            else {
                LOGGER.warning("Failed to rebuild index " + indexName + " on " + fullTable
                        + "; existing index preserved and migration remains pending: " + failure.getMessage());
            }
            return false;
        }
    }

    private static boolean isCompressedChunkIndexError(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("compressed") || lower.contains("columnstore");
    }

    private static Set<String> loadAppliedMigrations(Connection connection, String safePrefix) {
        String sql = "SELECT name FROM " + safePrefix + "schema_migrations";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> applied = new HashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        applied.add(name.trim());
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return applied;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return Set.of();
        }
    }

    private static boolean recordMigrationApplied(
            Connection connection,
            Statement statement,
            String safePrefix,
            String migrationName) throws SQLException {
        String safeMigration = catalogName(migrationName);
        String sql = "INSERT INTO " + safePrefix + "schema_migrations (name) VALUES ('" + safeMigration + "') ON CONFLICT DO NOTHING";
        return optionalDdl(connection, statement, sql);
    }

    private enum CatalogLookupStatus {
        FOUND,
        NOT_FOUND,
        ERROR
    }

    private record IndexDefinitionLookup(CatalogLookupStatus status, String definition) {
        static IndexDefinitionLookup found(String definition) {
            return new IndexDefinitionLookup(CatalogLookupStatus.FOUND, definition);
        }

        static IndexDefinitionLookup notFound() {
            return new IndexDefinitionLookup(CatalogLookupStatus.NOT_FOUND, null);
        }

        static IndexDefinitionLookup error() {
            return new IndexDefinitionLookup(CatalogLookupStatus.ERROR, null);
        }
    }

    private static IndexDefinitionLookup queryIndexDefinition(Connection connection, String indexName) {
        String safeName = catalogName(indexName).toLowerCase(Locale.ROOT);
        String sql = "SELECT pg_get_indexdef(idx.oid) FROM pg_class idx "
                + "JOIN pg_namespace n ON n.oid = idx.relnamespace "
                + "WHERE n.nspname = current_schema() AND idx.relkind IN ('i', 'I') AND idx.relname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            String def = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null && rs.next()) {
                    def = rs.getString(1);
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return def != null ? IndexDefinitionLookup.found(def) : IndexDefinitionLookup.notFound();
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            LOGGER.warning("Failed to inspect index " + safeName + "; migration will retry on next startup: "
                    + failure.getMessage());
            return IndexDefinitionLookup.error();
        }
    }

    /**
     * Lists existing native PostgreSQL child partitions for all event tables in {@code current_schema()}.
     * Returns an empty list when truly zero child partitions exist, or {@code null} on {@link SQLException}
     * so callers can defer recording migration completion until a subsequent startup succeeds.
     */
    private static List<String> findExistingNativeChildPartitions(Connection connection, String safePrefix) {
        String p = safePrefix.toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT c.relname FROM pg_inherits i "
                + "JOIN pg_class c ON c.oid = i.inhrelid "
                + "JOIN pg_class parent ON parent.oid = i.inhparent "
                + "JOIN pg_namespace n ON n.oid = parent.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind = 'r' AND parent.relname IN (" + inList + ")";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            List<String> children = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        String trimmed = name.trim();
                        try {
                            children.add(PostgresSchema.quotePartitionIdentifier(trimmed));
                        }
                        catch (IllegalArgumentException invalidName) {
                            LOGGER.warning("Skipping custom child partition with non-standard identifier during storage-param migration: " + trimmed);
                        }
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return children;
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            LOGGER.warning("Failed to list native child partitions; storage parameter migration will retry on next startup: "
                    + failure.getMessage());
            return null;
        }
    }
}

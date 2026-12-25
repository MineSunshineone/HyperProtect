package top.minesunshineone.hyperprotect.database.postgres;

import static top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseServerVersion;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.capability.PostgresVersionProfile;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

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
        TimescaleVersionProfile tsProfile = DatabaseCatalogProbe.readTimescaleProfile(connection);
        TimescaleVersion timescaleVersion = tsProfile.version();
        if (!tsProfile.supportsCompressedIndexDdl()) {
            LOGGER.info("Skipping automatic background compressed-hypertable index upgrades: detected TimescaleDB "
                    + (timescaleVersion == null ? "unknown version" : timescaleVersion)
                    + " (requires >= " + COMPRESSED_INDEX_MIN_VERSION + ").");
            return 0;
        }
        DatabaseServerVersion serverVersion = DatabaseCatalogProbe.probeServerVersion(connection, DatabaseVendor.POSTGRESQL);
        PostgresVersionProfile versionProfile = serverVersion.isKnown()
                ? PostgresVersionProfile.forVersion(serverVersion, true)
                : null;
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
                            effectiveMode, tsProfile, compressedHypertables, true)) {
                        executed++;
                        actual = queryIndexDefinition(connection, target.indexName());
                    }
                }
                else if (actual.status() == CatalogLookupStatus.NOT_FOUND
                        && PostgresMaintenance.canStartIndexDdl(connection, target.tableName(), false)
                        && optionalDdl(connection, statement, ddl)) {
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
            Set<String> ledger = loadAppliedMigrations(connection, safePrefix);
            if (allTimeIndexesAligned && ledger != null && !ledger.contains(timeIndexMigration)
                    && recordMigrationApplied(connection, statement, safePrefix, timeIndexMigration)) {
                executed++;
            }
            executed += runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                    tsProfile, compressedHypertables, trgmOpClass, true, versionProfile);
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
        TimescaleVersionProfile profile = effectiveMode.isTimescaleDB()
                ? TimescaleVersionProfile.forExtensionPrefix(timescaleVersion, PostgresSchema.timescaleExtensionPrefix(connection))
                : TimescaleVersionProfile.legacyDefault();
        return runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                profile, compressedHypertables, trgmOpClass, allowCompressedOnlineDdl, null);
    }

    static int runSchemaUpgradeMigrations(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            SchemaOptions options,
            TimescaleVersionProfile tsProfile,
            Set<String> compressedHypertables,
            String trgmOpClass,
            boolean allowCompressedOnlineDdl,
            PostgresVersionProfile versionProfile) throws SQLException {
        Set<String> applied = loadAppliedMigrations(connection, safePrefix);
        if (applied == null) return 0;
        int executed = 0;

        // 1. TimescaleDB 24h block chunk interval migration (online; applies to future chunks without rewriting old chunks)
        if (effectiveMode.isTimescaleDB() && !applied.contains(MIGRATION_BLOCK_CHUNK_24H)) {
            String sql = tsProfile.setChunkTimeIntervalSql(safePrefix + "block", options.largeChunkSeconds());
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
                else if (tableCompressed && !PostgresMaintenance.canStartIndexDdl(connection, lowerPrefix + table, true)) {
                    allDropped = false;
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
                    if (allowCompressedOnlineDdl && tsProfile.supportsCompressedIndexDdl()) {
                        if (PostgresMaintenance.canStartIndexDdl(connection, blockTableLower, false)
                                && optionalDdl(connection, statement, restoreDdl)) {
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
                                effectiveMode, tsProfile, compressedHypertables, allowCompressedOnlineDdl)) {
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
                                effectiveMode, tsProfile, compressedHypertables, allowCompressedOnlineDdl)) {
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

        return executed + upgradeStorage(connection, statement, safePrefix, effectiveMode, versionProfile, applied);
    }

    /** Fresh installs include the vacuum options in v1. PG17 upgrades apply only the v2 delta.
     *  Discover leaf tables once and never mark either step complete after partial failure. */
    private static int upgradeStorage(Connection connection, Statement statement, String prefix, DatabaseType mode,
            PostgresVersionProfile profile, Set<String> applied) throws SQLException {
        boolean baseline = !applied.contains(MIGRATION_STORAGE_PARAMS_AND_STATS);
        boolean vacuum = profile != null && profile.vacuumTruncateSupported()
                && !applied.contains(MIGRATION_PG18_VACUUM_STORAGE_PARAMS);
        if (!baseline && !vacuum) return 0;

        List<String> ddl = new ArrayList<>();
        if (baseline) {
            ddl.addAll(PostgresDdl.buildStorageParamsAndStatsStatements(prefix, mode, profile));
        }
        else {
            for (String table : List.of("rollback_state", "entity_spawn")) {
                ddl.add("ALTER TABLE " + prefix + table + " SET (" + PostgresVersionProfile.MUTABLE_VACUUM_PARAMS + ")");
            }
        }
        // Partitioned parents have no heap reloptions. Hypertables receive the baseline above.
        if (mode == DatabaseType.POSTGRESQL || !baseline) {
            List<String> targets = mode == DatabaseType.POSTGRESQL
                    ? findExistingNativeChildPartitions(connection, prefix)
                    : ALL_EVENT_TABLES.stream().map(table -> prefix + table).toList();
            if (targets == null) return 0;
            String params = !baseline ? PostgresVersionProfile.APPEND_VACUUM_PARAMS
                    : profile == null ? APPEND_ONLY_STORAGE_PARAMS : profile.appendOnlyStorageParams(true);
            for (String table : targets) ddl.add("ALTER TABLE " + table + " SET (" + params + ")");
        }
        int executed = 0;
        for (String sql : ddl) {
            if (optionalDdl(connection, statement, sql)) executed++;
        }
        if (executed != ddl.size()) return executed;
        if (baseline) {
            if (!recordMigrationApplied(connection, statement, prefix, MIGRATION_STORAGE_PARAMS_AND_STATS)) return executed;
            executed++;
        }
        if (vacuum && recordMigrationApplied(connection, statement, prefix, MIGRATION_PG18_VACUUM_STORAGE_PARAMS)) executed++;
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
            TimescaleVersionProfile tsProfile,
            Set<String> compressedHypertables,
            boolean allowCompressedOnlineDdl) throws SQLException {
        // Atomic DO block: if CREATE INDEX fails (e.g. lock exhaustion), PostgreSQL rolls back the DROP INDEX
        // too so the old index stays 100% intact. Never run heavy index rebuilds on compressed hypertables
        // synchronously during startup; defer to the async background upgrade worker instead.
        TimescaleVersion timescaleVersion = tsProfile.version();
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
        if (allowCompressedOnlineDdl && effectiveMode.isTimescaleDB()
                && !PostgresMaintenance.canStartIndexDdl(connection, fullTable, true)) return false;
        try {
            JdbcSavepoints.runInSavepoint(connection, "hp_rebuild_idx", () -> {
                statement.execute(atomicRebuild);
                return Boolean.TRUE;
            });
            LOGGER.info("Automatically upgraded index " + indexName + " on " + fullTable + ".");
            return true;
        }
        catch (SQLException failure) {
            boolean compressed = effectiveMode.isTimescaleDB()
                    && (compressedHypertables.contains(fullTable.toLowerCase(Locale.ROOT))
                        || isCompressedChunkIndexError(failure));
            if (compressed) {
                String versionNote = timescaleVersion != null ? " (TimescaleDB " + timescaleVersion + ")" : "";
                String decompressHint = buildManualDecompressAllChunksSql(fullTable, tsProfile);
                String recompressHint = buildManualRecompressAllChunksSql(fullTable, tsProfile);
                LOGGER.warning("Skipped online rebuild of index " + indexName + " on compressed hypertable "
                        + fullTable + versionNote + "; existing index preserved and migration remains pending: "
                        + failure.getMessage() + ". Upgrade to TimescaleDB >= 2.18 or run in a maintenance window: "
                        + decompressHint + "; "
                        + atomicRebuild + "; "
                        + recompressHint + ";");
            }
            else {
                LOGGER.warning("Failed to rebuild index " + indexName + " on " + fullTable
                        + "; existing index preserved and migration remains pending: " + failure.getMessage());
            }
            return false;
        }
    }

    static String buildManualDecompressAllChunksSql(String fullTable, TimescaleVersionProfile tsProfile) {
        TimescaleVersionProfile effectiveProfile = tsProfile != null ? tsProfile : TimescaleVersionProfile.legacyDefault();
        String ext = effectiveProfile.extensionPrefix();
        if (effectiveProfile.supportsColumnstoreSyntax()) {
            return "DO $decompress$ DECLARE c regclass; BEGIN FOR c IN SELECT " + ext + "show_chunks('" + fullTable
                    + "') LOOP " + effectiveProfile.convertChunkToRowstoreSql("c") + "; END LOOP; END $decompress$";
        }
        return effectiveProfile.convertChunkToRowstoreSql("c") + " FROM " + ext + "show_chunks('" + fullTable + "') c";
    }

    static String buildManualRecompressAllChunksSql(String fullTable, TimescaleVersionProfile tsProfile) {
        TimescaleVersionProfile effectiveProfile = tsProfile != null ? tsProfile : TimescaleVersionProfile.legacyDefault();
        String ext = effectiveProfile.extensionPrefix();
        if (effectiveProfile.supportsColumnstoreSyntax()) {
            return "DO $recompress$ DECLARE c regclass; BEGIN FOR c IN SELECT " + ext + "show_chunks('" + fullTable
                    + "') LOOP " + effectiveProfile.convertChunkToColumnstoreSql("c") + "; END LOOP; END $recompress$";
        }
        return effectiveProfile.convertChunkToColumnstoreSql("c") + " FROM " + ext + "show_chunks('" + fullTable + "') c";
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
        return JdbcSavepoints.queryOptional(connection, "hp_mig_load", () -> {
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
            catch (SQLException failure) {
                LOGGER.warning("Cannot read migration ledger; deferring upgrades: " + failure.getMessage());
                throw failure;
            }
            return applied;
        }, null);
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
        return JdbcSavepoints.queryOptional(connection, "hp_mig_idxdef", () -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                String def = (rs != null && rs.next()) ? rs.getString(1) : null;
                return def != null ? IndexDefinitionLookup.found(def) : IndexDefinitionLookup.notFound();
            }
            catch (SQLException failure) {
                LOGGER.warning("Failed to inspect index " + safeName + "; migration will retry on next startup: "
                        + failure.getMessage());
                throw failure;
            }
        }, IndexDefinitionLookup.error());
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
                + "WHERE n.nspname = current_schema() AND c.relnamespace = parent.relnamespace "
                + "AND c.relkind = 'r' AND parent.relname IN (" + inList + ")";
        return JdbcSavepoints.queryOptional(connection, "hp_mig_children", () -> {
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
            catch (SQLException failure) {
                LOGGER.warning("Failed to list native child partitions; storage parameter migration will retry on next startup: "
                        + failure.getMessage());
                throw failure;
            }
            return children;
        }, null);
    }
}

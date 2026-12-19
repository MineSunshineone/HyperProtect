package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.language.Phrase;

/**
 * Complete PostgreSQL 17 and PostgreSQL 17 + TimescaleDB DDL schema builder, version-gated initializer,
 * and idempotent plugin-upgrade migrator.
 *
 * <p>Supports two modes:
 * <ul>
 *   <li>{@link DatabaseType#POSTGRESQL}: Native PG 17 declarative {@code PARTITION BY RANGE (time)}
 *       with 24h partitions for {@code block}, 3d partitions for {@code container}/{@code item},
 *       and 7d partitions for lower-volume event tables ({@code entity_container}, {@code chat}, {@code command},
 *       {@code session}, {@code sign}, {@code entity_interaction}).</li>
 *   <li>{@link DatabaseType#POSTGRESQL_TIMESCALEDB}: Automatically attempts best-effort enablement of
 *       {@code timescaledb} (parsing SemVer {@code extversion}) and {@code pg_trgm}, gracefully falling back
 *       with localized warnings to native PG 17 partitioning if {@code timescaledb} is unavailable or native
 *       PG 17 partitioned tables already exist, configures hypertables with {@code by_range('time', chunkSeconds)},
 *       128×128 spatial grid segmentation ({@code grid_x = x >> 7}, {@code grid_z = z >> 7}),
 *       version-gated chunk skipping (&ge; 2.17.1), Hypercore columnstore {@code sparse_index} (&ge; 2.22.0,
 *       with composite multi-column bloom on &ge; 2.26.0), and automatic compression policies.</li>
 * </ul>
 *
 * <p>All event tables are 100% Append-Only in PostgreSQL/TimescaleDB mode; rollback state mutations are stored in
 * {@code <prefix>rollback_state} ({@link PostgresRollbackState}).
 */
public final class PostgresSchema {

    static final Logger LOGGER = Logger.getLogger("HyperProtect");

    public static final long DEFAULT_LARGE_CHUNK_SECONDS = 86_400L; // 24 hours (block)
    public static final long DEFAULT_MEDIUM_CHUNK_SECONDS = 259_200L; // 3 days (container, item)
    public static final long DEFAULT_SMALL_CHUNK_SECONDS = 604_800L; // 7 days (entity_container & low-volume tables)
    public static final long DEFAULT_COMPRESS_AFTER_SECONDS = 43_200L; // 12 hours
    public static final int DEFAULT_PARTITION_PRECREATE_DAYS = 7;

    /** Minimum TimescaleDB SemVer supporting {@code enable_chunk_skipping}. */
    public static final TimescaleVersion CHUNK_SKIPPING_MIN_VERSION = new TimescaleVersion(2, 17, 1);
    /** Minimum TimescaleDB SemVer supporting online index creation on compressed hypertables. */
    public static final TimescaleVersion COMPRESSED_INDEX_MIN_VERSION = new TimescaleVersion(2, 18, 0);
    /** Minimum TimescaleDB SemVer supporting {@code timescaledb.sparse_index}. */
    public static final TimescaleVersion SPARSE_INDEX_MIN_VERSION = new TimescaleVersion(2, 22, 0);
    /** Minimum TimescaleDB SemVer supporting multi-column composite {@code bloom(col1, col2)} sparse indexes. */
    public static final TimescaleVersion COMPOSITE_BLOOM_MIN_VERSION = new TimescaleVersion(2, 26, 0);

    public static final String MIGRATION_BLOCK_CHUNK_24H = "pg_opt_v1_block_chunk_24h";
    public static final String MIGRATION_DROP_ROWID_IDX = "pg_opt_v1_drop_rowid_idx";
    public static final String MIGRATION_RESTORE_BLOCK_ROWID_IDX = "pg_opt_v1_restore_block_rowid_idx";
    public static final String MIGRATION_SKULL_PROFILE_IDX = "pg_opt_v1_skull_profile_idx";
    public static final String MIGRATION_GRID_COVERING_IDX = "pg_opt_v1_grid_covering_idx";
    public static final String MIGRATION_TRGM_MESSAGE_IDX = "pg_opt_v1_trgm_message_idx";
    public static final String MIGRATION_STORAGE_PARAMS_AND_STATS = "pg_opt_v1_storage_params_and_stats";

    public static final String APPEND_ONLY_STORAGE_PARAMS =
            "fillfactor = 100, autovacuum_vacuum_insert_scale_factor = 0.02, autovacuum_vacuum_insert_threshold = 10000";
    public static final String MUTABLE_OLTP_STORAGE_PARAMS =
            "fillfactor = 85, autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.02";

    public static final List<String> ROWID_INDEX_DROP_TABLES = List.of(
            "container", "entity_container", "item", "sign", "entity_interaction");

    public static final List<String> LARGE_EVENT_TABLES = List.of("block", "container", "item", "entity_container");
    public static final List<String> SMALL_EVENT_TABLES = List.of("chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> ALL_EVENT_TABLES = List.of(
            "block", "container", "item", "entity_container", "chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> DEDUP_TABLES = List.of("blockstate_map", "item_meta_map", "skull_profile_map");

    /**
     * Parsed TimescaleDB SemVer ({@code major.minor.patch}) read from {@code pg_extension.extversion}.
     */
    public record TimescaleVersion(int major, int minor, int patch) implements Comparable<TimescaleVersion> {

        @Override
        public int compareTo(TimescaleVersion other) {
            Objects.requireNonNull(other, "other");
            int cmp = Integer.compare(this.major, other.major);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(this.minor, other.minor);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(this.patch, other.patch);
        }

        public boolean isAtLeast(TimescaleVersion minimum) {
            return compareTo(minimum) >= 0;
        }

        public boolean isAtLeast(int minMajor, int minMinor, int minPatch) {
            return isAtLeast(new TimescaleVersion(minMajor, minMinor, minPatch));
        }

        /**
         * Parses a TimescaleDB {@code extversion} string (e.g. {@code "2.17.1"}, {@code "2.22.0"}, {@code "2.26.1-dev"}).
         * Returns {@code null} when null, blank, or unparseable.
         */
        public static TimescaleVersion parse(String raw) {
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            int suffixStart = trimmed.length();
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c == '-' || c == '+' || Character.isWhitespace(c)) {
                    suffixStart = i;
                    break;
                }
            }
            String core = trimmed.substring(0, suffixStart);
            String[] parts = core.split("\\.");
            if (parts.length < 1 || parts.length > 4) {
                return null;
            }
            try {
                int major = Integer.parseInt(parts[0]);
                int minor = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                int patch = parts.length >= 3 ? Integer.parseInt(parts[2]) : 0;
                if (major < 0 || minor < 0 || patch < 0) {
                    return null;
                }
                return new TimescaleVersion(major, minor, patch);
            }
            catch (NumberFormatException ignored) {
                return null;
            }
        }

        @Override
        public String toString() {
            return major + "." + minor + "." + patch;
        }
    }

    static final DateTimeFormatter PARTITION_SUFFIX_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    /**
     * Per-table runtime tracker for existing PostgreSQL / TimescaleDB tables whose {@code y} column
     * is still legacy {@code SMALLINT} (for example, compressed TimescaleDB hypertables awaiting offline
     * maintenance). Keyed by lowercase {@code <prefix><table>}; absent or {@code false} means {@code INTEGER}.
     */
    private static final ConcurrentHashMap<String, Boolean> LEGACY_SMALLINT_Y_TABLES = new ConcurrentHashMap<>();

    public static boolean usesLegacySmallIntY(String prefix, String table) {
        if (LEGACY_SMALLINT_Y_TABLES.isEmpty() || table == null || table.isEmpty()) {
            return false;
        }
        String key = (validatePrefix(prefix) + table).toLowerCase(Locale.ROOT);
        return Boolean.TRUE.equals(LEGACY_SMALLINT_Y_TABLES.get(key));
    }

    public static short clampSmallInt(int value) {
        if (value < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        if (value > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        return (short) value;
    }

    public static int adaptYCoordinate(String prefix, String table, int y) {
        return usesLegacySmallIntY(prefix, table) ? clampSmallInt(y) : y;
    }

    static void setLegacySmallIntYForTesting(String prefix, String table, boolean legacySmallInt) {
        String key = (validatePrefix(prefix) + table).toLowerCase(Locale.ROOT);
        if (legacySmallInt) {
            LEGACY_SMALLINT_Y_TABLES.put(key, Boolean.TRUE);
        }
        else {
            LEGACY_SMALLINT_Y_TABLES.remove(key);
        }
    }

    static void clearLegacySmallIntYCacheForTesting() {
        LEGACY_SMALLINT_Y_TABLES.clear();
    }

    static void refreshLegacySmallIntYTables(Connection connection, String prefix) {
        String safePrefix = validatePrefix(prefix);
        Set<String> legacy = findLegacySmallIntYTables(connection, safePrefix);
        if (legacy != null) {
            recordLegacySmallIntYTables(safePrefix, legacy);
        }
    }

    private static void recordLegacySmallIntYTables(String safePrefix, Set<String> remainingLegacyFullNames) {
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        for (String table : ALL_EVENT_TABLES) {
            String full = lowerPrefix + table;
            if (remainingLegacyFullNames.contains(full)) {
                LEGACY_SMALLINT_Y_TABLES.put(full, Boolean.TRUE);
            }
            else {
                LEGACY_SMALLINT_Y_TABLES.put(full, Boolean.FALSE);
            }
        }
    }

    public record SchemaOptions(
            long largeChunkSeconds,
            long smallChunkSeconds,
            long compressAfterSeconds,
            int nativePartitionPrecreateDays,
            boolean createIndexes) {

        public SchemaOptions {
            if (largeChunkSeconds < 3600L) {
                throw new IllegalArgumentException("largeChunkSeconds must be >= 3600 (1h)");
            }
            if (smallChunkSeconds < 86_400L) {
                throw new IllegalArgumentException("smallChunkSeconds must be >= 86400 (1d)");
            }
            if (compressAfterSeconds < 3600L) {
                throw new IllegalArgumentException("compressAfterSeconds must be >= 3600 (1h)");
            }
            if (nativePartitionPrecreateDays < 1 || nativePartitionPrecreateDays > 90) {
                throw new IllegalArgumentException("nativePartitionPrecreateDays must be between 1 and 90");
            }
        }

        public static SchemaOptions defaults(boolean createIndexes) {
            return new SchemaOptions(
                    DEFAULT_LARGE_CHUNK_SECONDS,
                    DEFAULT_SMALL_CHUNK_SECONDS,
                    DEFAULT_COMPRESS_AFTER_SECONDS,
                    DEFAULT_PARTITION_PRECREATE_DAYS,
                    createIndexes);
        }
    }

    public enum FallbackReason {
        NONE,
        EXISTING_NATIVE_PARTITIONS,
        TIMESCALEDB_UNAVAILABLE
    }

    public record InitializationResult(
            DatabaseType requestedMode,
            DatabaseType effectiveMode,
            boolean timescaleExtensionAvailable,
            boolean hypercoreSecondaryIndexSupported,
            int statementsExecuted,
            TimescaleVersion timescaleVersion,
            boolean trgmExtensionAvailable,
            FallbackReason fallbackReason,
            boolean chunkSkippingEnabled) {

        public InitializationResult(DatabaseType requestedMode, DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable, boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted, TimescaleVersion timescaleVersion, boolean trgmExtensionAvailable,
                FallbackReason fallbackReason) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, timescaleVersion, trgmExtensionAvailable, fallbackReason, false);
        }

        public InitializationResult(
                DatabaseType requestedMode,
                DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable,
                boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, null, false,
                    (requestedMode == DatabaseType.POSTGRESQL_TIMESCALEDB && effectiveMode == DatabaseType.POSTGRESQL)
                            ? FallbackReason.TIMESCALEDB_UNAVAILABLE
                            : FallbackReason.NONE);
        }

        public InitializationResult(
                DatabaseType requestedMode,
                DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable,
                boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted,
                TimescaleVersion timescaleVersion,
                boolean trgmExtensionAvailable) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, timescaleVersion, trgmExtensionAvailable,
                    (requestedMode == DatabaseType.POSTGRESQL_TIMESCALEDB && effectiveMode == DatabaseType.POSTGRESQL)
                            ? FallbackReason.EXISTING_NATIVE_PARTITIONS
                            : FallbackReason.NONE);
        }

        public boolean fellBackFromTimescale() {
            return fallbackReason != null && fallbackReason != FallbackReason.NONE;
        }
    }

    private PostgresSchema() {
        throw new IllegalStateException("Schema utility class");
    }

    /**
     * Initializes the complete PostgreSQL / TimescaleDB schema on the given connection.
     */
    public static InitializationResult initialize(Connection connection, String prefix, DatabaseType requestedMode, SchemaOptions options) throws SQLException {
        return initialize(connection, prefix, requestedMode, options, null);
    }

    public static InitializationResult initialize(Connection connection, String prefix, DatabaseType requestedMode,
            SchemaOptions options, Integer configuredHotSeconds) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(requestedMode, "requestedMode");
        Objects.requireNonNull(options, "options");
        if (!requestedMode.isPostgreSQL()) {
            throw new IllegalArgumentException("PostgresSchema only supports PostgreSQL backends, got " + requestedMode);
        }

        String safePrefix = validatePrefix(prefix);
        boolean timescaleAvailable = false;
        TimescaleVersion timescaleVersion = null;
        DatabaseType effectiveMode = requestedMode;
        FallbackReason fallbackReason = FallbackReason.NONE;

        if (requestedMode.isTimescaleDB()) {
            if (hasExistingNativePartitionedEventTables(connection, safePrefix)) {
                fallbackReason = FallbackReason.EXISTING_NATIVE_PARTITIONS;
                LOGGER.warning(Phrase.build(Phrase.STATUS_PG_FALLBACK_WARNING)
                        + " [prefix=" + safePrefix + "; scripts/migrate-pg17-to-timescaledb-step1-prepare.sql & step2-copy.sql; /hp status]");
                effectiveMode = DatabaseType.POSTGRESQL;
            }
            else {
                TimescaleExtensionProbe probe = probeAndEnsureTimescaleExtension(connection);
                timescaleAvailable = probe.available();
                timescaleVersion = probe.version();
                if (!timescaleAvailable) {
                    fallbackReason = FallbackReason.TIMESCALEDB_UNAVAILABLE;
                    LOGGER.warning(Phrase.build(Phrase.STATUS_PG_FALLBACK_MISSING_TS_WARNING)
                            + " Windows: https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/ | "
                            + "Linux: https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/ | "
                            + "SQL: CREATE EXTENSION IF NOT EXISTS timescaledb; CREATE EXTENSION IF NOT EXISTS pg_trgm;");
                    effectiveMode = DatabaseType.POSTGRESQL;
                }
                else if (timescaleVersion != null) {
                    LOGGER.info("Detected TimescaleDB extension version " + timescaleVersion);
                }
            }
        }

        int executed = 0;
        boolean hypercoreSupported = false;
        boolean chunkSkippingEnabled = false;
        Set<String> compressedHypertables = Set.of();
        if (effectiveMode.isTimescaleDB()) {
            // Check shared lock capacity BEFORE running hypertable DDL so admins always see
            // the Chinese warning even if max_locks_per_transaction is too low.
            PostgresMaintenance.checkTimescaleLockCapacity(connection);
            compressedHypertables = findCompressedHypertables(connection, safePrefix);
        }

        String trgmOpClass = null;
        boolean lockTimeoutApplied = false;
        // C10: Single catalog snapshot of existing relations/sequences/indexes in current_schema()
        // so warm startups skip no-op CREATE TABLE/SEQUENCE/INDEX IF NOT EXISTS round-trips and
        // avoid acquiring unnecessary ShareLocks across every native partition.
        Set<String> existingRelations = snapshotExistingRelations(connection);
        try (Statement statement = connection.createStatement()) {
            lockTimeoutApplied = optionalDdl(connection, statement, "SET lock_timeout = '5s'");
            Set<IndexTarget> legacyIndexes = options.createIndexes() ? findLegacyTimeIndexes(statement) : Set.of();
            boolean upgradedLegacyY = false;
            for (String ddl : buildCoreDdlStatements(safePrefix, effectiveMode, options)) {
                if (!upgradedLegacyY && ddl.startsWith("CREATE INDEX ")) {
                    executed += upgradeLegacySmallIntYColumns(connection, statement, safePrefix, effectiveMode, compressedHypertables);
                    upgradedLegacyY = true;
                }
                IndexTarget target = parseCreateIndexTarget(ddl);
                if (target != null && ddl.endsWith("time DESC, rowid DESC)") && legacyIndexes.contains(target)) {
                    // One statement: a failed rebuild cannot leave the table without its old index.
                    String upgrade = "DO $upgrade$ BEGIN DROP INDEX " + target.indexName() + "; " + ddl + "; END $upgrade$";
                    if (compressedHypertables.contains(target.tableName())) {
                        LOGGER.warning("Legacy index " + target.indexName() + " retained on compressed hypertable. "
                                + "Enable timescaledb-index-maintenance in a maintenance window or run: " + upgrade + ";");
                    }
                    else if (!effectiveMode.isTimescaleDB()) {
                        statement.execute(upgrade);
                        executed++;
                    }
                    else if (optionalDdl(connection, statement, upgrade)) {
                        executed++;
                    }
                    continue;
                }
                if (existingRelations != null && !existingRelations.isEmpty()) {
                    String existingTarget = parseCreateIfNotExistsTargetName(ddl);
                    if (existingTarget != null && existingRelations.contains(existingTarget)) {
                        continue;
                    }
                }
                if (effectiveMode.isTimescaleDB() && ddl.startsWith("CREATE INDEX ")) {
                    if (executeTimescaleSafeIndexDdl(connection, statement, ddl, compressedHypertables)) {
                        executed++;
                    }
                    continue;
                }
                statement.execute(ddl);
                executed++;
            }
            if (!upgradedLegacyY) {
                executed += upgradeLegacySmallIntYColumns(connection, statement, safePrefix, effectiveMode, compressedHypertables);
            }

            if (options.createIndexes() && trgmOpClass == null && ensureOptionalExtension(connection, statement, "pg_trgm")) {
                trgmOpClass = trgmOperatorClass(connection);
            }
            if (options.createIndexes() && trgmOpClass != null) {
                for (String trgmDdl : buildOptionalTrgmIndexStatements(safePrefix, trgmOpClass)) {
                    if (existingRelations != null && !existingRelations.isEmpty()) {
                        String existingTarget = parseCreateIfNotExistsTargetName(trgmDdl);
                        if (existingTarget != null && existingRelations.contains(existingTarget)) {
                            continue;
                        }
                    }
                    if (effectiveMode.isTimescaleDB()) {
                        if (executeTimescaleSafeIndexDdl(connection, statement, trgmDdl, compressedHypertables)) {
                            executed++;
                        }
                    }
                    else if (optionalDdl(connection, statement, trgmDdl)) {
                        executed++;
                    }
                }
            }

            if (effectiveMode.isTimescaleDB()) {
                String tsExtPrefix = timescaleExtensionPrefix(connection);
                for (String tsDdl : PostgresDdl.buildTimescaleHypertableStatements(safePrefix, options, tsExtPrefix)) {
                    statement.execute(tsDdl);
                    executed++;
                }
                if (options.createIndexes()) {
                    hypercoreSupported = applyHypercoreSecondaryIndexes(connection, statement, safePrefix, timescaleVersion);
                }
                // Existing registrations also affect upgrades that defer index creation.
                chunkSkippingEnabled = applyTimescaleChunkSkipping(connection, statement, safePrefix,
                        timescaleVersion, options.createIndexes(), tsExtPrefix);
                HotWindows windows = configuredHotSeconds == null ? new HotWindows(options.compressAfterSeconds(), options.smallChunkSeconds())
                        : HotWindows.resolve(connection, safePrefix, configuredHotSeconds);
                LOGGER.info("TimescaleDB hot window: large=" + windows.large() + "s (managed schedule=" + windows.largeSchedule()
                        + "), small=" + windows.small() + "s (managed schedule=" + windows.smallSchedule() + ")");
                for (String policyDdl : buildTimescaleCompressionPolicyStatements(safePrefix, windows, tsExtPrefix)) {
                    statement.execute(policyDdl);
                    executed++;
                }
            }
            else {
                long nowSeconds = System.currentTimeMillis() / 1000L;
                List<String> nativeStmts = buildNativePartitionStatements(safePrefix, nowSeconds, options);
                if (existingRelations != null && !existingRelations.isEmpty()) {
                    List<String> missing = new ArrayList<>(nativeStmts.size());
                    for (String partDdl : nativeStmts) {
                        String partTarget = parseCreateIfNotExistsTargetName(partDdl);
                        if (partTarget == null || !existingRelations.contains(partTarget)) {
                            missing.add(partDdl);
                        }
                    }
                    nativeStmts = missing;
                }
                executed += executeNativePartitionStatements(connection, statement, nativeStmts);
            }

            executed += runSchemaUpgradeMigrations(
                    connection, statement, safePrefix, effectiveMode, options,
                    timescaleVersion, compressedHypertables, trgmOpClass, false);
        }
        finally {
            if (lockTimeoutApplied) {
                try (Statement resetStmt = connection.createStatement()) {
                    if (resetStmt != null) {
                        optionalDdl(connection, resetStmt, "RESET lock_timeout");
                    }
                }
                catch (SQLException ignored) {
                }
            }
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute(legacyRollbackBackfill(safePrefix));
            executed++;
            for (String ddl : metadataReadViews(safePrefix)) {
                statement.execute(ddl);
                executed++;
            }
        }

        PostgresMaintenance.checkStartupTuningDiagnostics(connection, effectiveMode, LOGGER, chunkSkippingEnabled);

        boolean trgmAvailable = trgmOpClass != null;
        if (options.createIndexes() && requestedMode.isTimescaleDB() && !trgmAvailable) {
            LOGGER.warning(Phrase.build(Phrase.STATUS_PG_TRGM_MISSING_HINT));
        }

        return new InitializationResult(
                requestedMode,
                effectiveMode,
                timescaleAvailable,
                hypercoreSupported,
                executed,
                timescaleVersion,
                trgmAvailable,
                fallbackReason,
                chunkSkippingEnabled);
    }

    private record TimescaleExtensionProbe(boolean available, TimescaleVersion version) {
    }

    /**
     * Detects whether the {@code timescaledb} extension is installed (or can be enabled via {@code CREATE EXTENSION}).
     */
    public static boolean detectAndEnsureTimescaleExtension(Connection connection) {
        return probeAndEnsureTimescaleExtension(connection).available();
    }

    /**
     * Queries {@code pg_extension.extversion} for the installed {@code timescaledb} extension and parses SemVer.
     * Returns {@code null} if the extension is absent or its version string cannot be parsed.
     */
    public static TimescaleVersion detectTimescaleVersion(Connection connection) {
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            TimescaleVersion parsed = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")) {
                if (rs != null && rs.next()) {
                    parsed = TimescaleVersion.parse(rs.getString(1));
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return parsed;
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
            return null;
        }
    }

    private static boolean hasExistingNativePartitionedEventTables(Connection connection, String safePrefix) {
        String p = safePrefix.toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT 1 FROM pg_partitioned_table pt "
                + "JOIN pg_class c ON c.oid = pt.partrelid "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relname IN (" + inList + ") LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean partitioned = false;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                partitioned = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return partitioned;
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
            return false;
        }
    }

    private static TimescaleExtensionProbe probeAndEnsureTimescaleExtension(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")) {
                if (rs != null && rs.next()) {
                    return new TimescaleExtensionProbe(true, TimescaleVersion.parse(rs.getString(1)));
                }
            }
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM pg_available_extensions WHERE name = 'timescaledb' LIMIT 1")) {
                if (rs == null || !rs.next()) {
                    return new TimescaleExtensionProbe(false, null);
                }
            }
            if (!optionalDdl(connection, statement, "CREATE EXTENSION IF NOT EXISTS timescaledb")) {
                return new TimescaleExtensionProbe(false, null);
            }
            LOGGER.info("Automatically enabled PostgreSQL extension 'timescaledb'.");
            return new TimescaleExtensionProbe(true, detectTimescaleVersion(connection));
        }
        catch (SQLException exception) {
            LOGGER.warning("Unable to probe TimescaleDB extension availability: " + exception.getMessage());
            return new TimescaleExtensionProbe(false, null);
        }
    }

    /**
     * Generates TimescaleDB automatic background compression policy statements.
     */
    public static List<String> buildTimescaleCompressionPolicyStatements(String prefix, SchemaOptions options) {
        return buildTimescaleCompressionPolicyStatements(prefix, new HotWindows(options.compressAfterSeconds(), options.smallChunkSeconds()), "");
    }

    public static void refreshAutoHotWindow(Connection connection, String prefix) throws SQLException {
        refreshHotWindow(connection, prefix, 0);
    }

    public static void refreshHotWindow(Connection connection, String prefix, int configuredSeconds) throws SQLException {
        String tsExtPrefix = timescaleExtensionPrefix(connection);
        HotWindows windows = HotWindows.resolve(connection, prefix, configuredSeconds);
        try (Statement s = connection.createStatement(); ResultSet updates = s.executeQuery(windows.reconcileSql(prefix, tsExtPrefix))) {
            if (updates.next()) {
                LOGGER.info("TimescaleDB updated hot window: large=" + windows.large() + "s (managed schedule=" + windows.largeSchedule()
                        + "), small=" + windows.small() + "s (managed schedule=" + windows.smallSchedule() + ")");
            }
        }
    }

    private static List<String> buildTimescaleCompressionPolicyStatements(String prefix, HotWindows windows, String extPrefix) {
        String p = validatePrefix(prefix);
        String ext = extPrefix == null ? "" : extPrefix;
        List<String> sql = new ArrayList<>(1 + 2 * ALL_EVENT_TABLES.size());
        // Event time is BIGINT epoch seconds; policy creation can succeed without a clock,
        // but the background worker cannot determine which chunks are old enough.
        String clock = p + "epoch_seconds_now";
        sql.add("CREATE OR REPLACE FUNCTION " + clock + "() RETURNS BIGINT LANGUAGE SQL STABLE AS "
                + "$$ SELECT floor(extract(epoch FROM CURRENT_TIMESTAMP))::bigint $$");
        for (String table : ALL_EVENT_TABLES) {
            sql.add("SELECT " + ext + "set_integer_now_func('" + p + table + "', '" + clock + "', replace_if_exists => TRUE)");
        }
        // Only a positive return value identifies a policy we just created. Never claim
        // ownership of an existing job merely because its interval looks familiar.
        sql.add("CREATE TABLE IF NOT EXISTS " + p + "compression_schedule ("
                + "table_name name PRIMARY KEY, job_id integer NOT NULL, last_interval interval NOT NULL)");
        for (String table : ALL_EVENT_TABLES) {
            long seconds = LARGE_EVENT_TABLES.contains(table) ? windows.large() : windows.small();
            String interval = HotWindows.scheduleInterval(seconds);
            sql.add("WITH added AS (SELECT " + ext + "add_compression_policy('" + p + table + "', compress_after => BIGINT '"
                    + seconds + "', schedule_interval => INTERVAL '" + interval + "', if_not_exists => TRUE) AS id) "
                    + "INSERT INTO " + p + "compression_schedule (table_name,job_id,last_interval) "
                    + "SELECT '" + p + table + "',id,INTERVAL '" + interval + "' FROM added WHERE id > 0 "
                    + "ON CONFLICT (table_name) DO UPDATE SET job_id=excluded.job_id,last_interval=excluded.last_interval");
        }
        sql.add(windows.reconcileSql(p, ext));
        return sql;
    }

    /** Legacy inline rows and dictionary-backed rows have the same read contract. PostgreSQL
     * can inline these views, push event predicates down, and eliminate unused unique joins. */
    static List<String> metadataReadViews(String prefix) {
        String p = validatePrefix(prefix);
        List<String> ddl = new ArrayList<>();
        for (String table : LARGE_EVENT_TABLES) {
            ddl.add(eventReadView(p, table));
        }
        ddl.add(signReadView(p));
        ddl.add("CREATE OR REPLACE VIEW " + p + "skull_read AS SELECT e.rowid,e.time,e.profile_id,COALESCE(m.owner,e.owner) AS owner,"
                + "COALESCE(convert_from(m.skin_raw,'UTF8'),e.skin) AS skin FROM " + p + "skull e LEFT JOIN " + p
                + "skull_profile_map m ON m.id=e.profile_id");
        return ddl;
    }

    static String eventReadView(String p, String table) {
        String payload = switch (table) { case "block" -> "meta"; case "item" -> "data"; default -> "metadata"; };
        String extras = switch (table) {
            case "block" -> "e.state_id,e.data,e.blockdata,";
            case "entity_container" -> "e.entity_spawn_rowid,e.data,e.amount,";
            case "container" -> "e.data,e.amount,";
            default -> "e.amount,";
        };
        return "CREATE OR REPLACE VIEW " + p + table + "_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z,e.grid_x,e.grid_z,e.type,"
                + extras + "e.action,e.meta_id,COALESCE(m.data,e." + payload + ") AS " + payload
                + ",COALESCE(rs.rolled_back,0::smallint) AS rolled_back FROM " + p + table + " e LEFT JOIN " + p
                + "item_meta_map m ON m.id=e.meta_id LEFT JOIN " + p + "rollback_state rs ON rs.table_id="
                + PostgresRollbackState.tableIdForTableName(table) + " AND rs.event_rowid=e.rowid";
    }

    static String signReadView(String p) {
        return "CREATE OR REPLACE VIEW " + p + "sign_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z,e.action,"
                + "e.color,e.color_secondary,e.data,e.waxed,e.face,"
                + "e.line_1,e.line_2,e.line_3,e.line_4,e.line_5,e.line_6,e.line_7,e.line_8,"
                + "COALESCE(rs.rolled_back,0::smallint) AS rolled_back FROM " + p + "sign e LEFT JOIN " + p
                + "rollback_state rs ON rs.table_id=" + PostgresRollbackState.TABLE_SIGN
                + " AND rs.event_rowid=e.rowid";
    }

    static String readViewDdlForEventTable(String prefix, String table) {
        String p = validatePrefix(prefix);
        if (LARGE_EVENT_TABLES.contains(table)) {
            return eventReadView(p, table);
        }
        if ("sign".equals(table)) {
            return signReadView(p);
        }
        return null;
    }

    /**
     * Builds the atomic SQL statement to widen an existing table's {@code y} column from {@code SMALLINT} to
     * {@code INTEGER}, dropping and immediately recreating any dependent {@code *_read} view inside a single
     * {@code DO $upgrade$} block so a failed {@code ALTER TABLE} never leaves a view missing.
     */
    public static String buildLegacyYUpgradeSql(String prefix, String table) {
        String p = validatePrefix(prefix);
        String full = p + table;
        String viewDdl = readViewDdlForEventTable(p, table);
        if (viewDdl != null) {
            return "DO $upgrade$ BEGIN DROP VIEW IF EXISTS " + full + "_read; "
                    + "ALTER TABLE " + full + " ALTER COLUMN y TYPE INTEGER; "
                    + viewDdl + "; END $upgrade$";
        }
        return "ALTER TABLE " + full + " ALTER COLUMN y TYPE INTEGER";
    }

    private static int upgradeLegacySmallIntYColumns(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            Set<String> compressedHypertables) throws SQLException {
        Set<String> legacyTables = findLegacySmallIntYTables(connection, safePrefix);
        if (legacyTables == null) {
            return 0;
        }
        if (legacyTables.isEmpty()) {
            recordLegacySmallIntYTables(safePrefix, Set.of());
            return 0;
        }
        int executed = 0;
        Set<String> remainingLegacy = new HashSet<>(legacyTables);
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        for (String table : ALL_EVENT_TABLES) {
            String fullLower = lowerPrefix + table;
            if (!legacyTables.contains(fullLower)) {
                continue;
            }
            String full = safePrefix + table;
            String upgradeSql = buildLegacyYUpgradeSql(safePrefix, table);
            if (effectiveMode.isTimescaleDB() && compressedHypertables.contains(fullLower)) {
                logManualYUpgradeWarning(full, upgradeSql, true);
                continue;
            }
            if (optionalDdl(connection, statement, upgradeSql)) {
                remainingLegacy.remove(fullLower);
                executed++;
            }
            else {
                logManualYUpgradeWarning(full, upgradeSql, effectiveMode.isTimescaleDB());
            }
        }
        recordLegacySmallIntYTables(safePrefix, remainingLegacy);
        return executed;
    }

    private static void logManualYUpgradeWarning(String fullTable, String upgradeSql, boolean isTimescale) {
        if (isTimescale) {
            LOGGER.warning("Table " + fullTable + " still has legacy y SMALLINT (compressed hypertable or compression enabled); "
                    + "startup skipped online widening and will clamp y to [-32768, 32767] using SMALLINT binary format until upgraded. "
                    + "To widen y to INTEGER during a maintenance window, run: "
                    + "SELECT decompress_chunk(c, if_compressed => true) FROM show_chunks('" + fullTable + "') c; "
                    + "ALTER TABLE " + fullTable + " SET (timescaledb.compress = false); "
                    + upgradeSql + "; "
                    + "then restart HyperProtect (or re-enable compression and recompress chunks).");
        }
        else {
            LOGGER.warning("Table " + fullTable + " still has legacy y SMALLINT; startup could not alter column online "
                    + "and will clamp y to [-32768, 32767] using SMALLINT binary format until upgraded. "
                    + "Run during a maintenance window: " + upgradeSql);
        }
    }

    static Set<String> findLegacySmallIntYTables(Connection connection, String prefix) {
        String p = validatePrefix(prefix).toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT c.relname FROM pg_attribute a "
                + "JOIN pg_class c ON c.oid = a.attrelid "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_type t ON t.oid = a.atttypid "
                + "WHERE n.nspname = current_schema() AND a.attname = 'y' AND a.attnum > 0 "
                + "AND NOT a.attisdropped AND t.typname = 'int2' AND c.relname IN (" + inList + ")";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> legacy = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    legacy = new HashSet<>();
                    while (rs.next()) {
                        String relname = rs.getString(1);
                        if (relname != null && !relname.isBlank()) {
                            legacy.add(relname.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return legacy;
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
            return null;
        }
    }

    // Claim the migration in the SAME transaction as all six inserts. Rollbacks of an event
    // are later cleared by deleting its override; replaying this backfill would resurrect it.
    private static String legacyRollbackBackfill(String p) {
        StringBuilder sql = new StringBuilder("DO $upgrade$ BEGIN INSERT INTO ").append(p)
                .append("schema_migrations (name) VALUES ('legacy_event_rollback_v1') ON CONFLICT DO NOTHING; IF FOUND THEN ");
        for (String table : PostgresRollbackState.ROLLBACK_TABLES) {
            sql.append("INSERT INTO ").append(p).append("rollback_state (table_id,event_rowid,event_time,rolled_back) SELECT ")
                    .append(PostgresRollbackState.tableIdForTableName(table)).append(",rowid,time,rolled_back FROM ")
                    .append(p).append(table).append(" WHERE rolled_back IN (1,2,3) ON CONFLICT (table_id,event_rowid) DO NOTHING; ");
        }
        return sql.append("END IF; END $upgrade$").toString();
    }

    // Discover old parent indexes once, not once per partition. Match generated DDL by
    // BOTH index and table name before rebuilding a non-unique index whose last key is time.
    static Set<IndexTarget> findLegacyTimeIndexes(Statement statement) throws SQLException {
        Set<IndexTarget> indexes = new HashSet<>();
        String sql = "SELECT idx.relname,t.relname FROM pg_index i JOIN pg_class idx ON idx.oid=i.indexrelid "
                + "JOIN pg_class t ON t.oid=i.indrelid JOIN pg_namespace n ON n.oid=t.relnamespace "
                + "JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=i.indkey[i.indnkeyatts-1] "
                + "WHERE n.nspname=current_schema() AND NOT idx.relispartition AND NOT i.indisunique "
                + "AND i.indpred IS NULL AND i.indexprs IS NULL AND a.attname='time'";
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs != null && rs.next()) {
                indexes.add(new IndexTarget(rs.getString(1), rs.getString(2)));
            }
        }
        return indexes;
    }

    private static boolean executeTimescaleSafeIndexDdl(
            Connection connection,
            Statement statement,
            String ddl,
            Set<String> compressedHypertables) throws SQLException {
        if (!compressedHypertables.isEmpty()) {
            IndexTarget target = parseCreateIndexTarget(ddl);
            if (target != null && compressedHypertables.contains(target.tableName().toLowerCase(Locale.ROOT))) {
                if (!indexExistsInCurrentSchema(connection, target.indexName())) {
                    LOGGER.warning("Hypertable " + target.tableName()
                            + " already has compressed chunks; deferring creation of index " + target.indexName()
                            + " to an opt-in maintenance window (normal plugin functionality and data integrity are unaffected). "
                            + "Manual fallback SQL: " + ddl);
                }
                return false;
            }
        }
        return optionalDdl(connection, statement, ddl);
    }

    record IndexTarget(String indexName, String tableName) {
    }

    static IndexTarget parseCreateIndexTarget(String ddl) {
        if (ddl == null || !ddl.startsWith("CREATE INDEX ")) {
            return null;
        }
        String rest = ddl.startsWith("CREATE INDEX IF NOT EXISTS ")
                ? ddl.substring("CREATE INDEX IF NOT EXISTS ".length())
                : ddl.substring("CREATE INDEX ".length());
        int onPos = rest.indexOf(" ON ");
        if (onPos <= 0) {
            return null;
        }
        String indexName = rest.substring(0, onPos).trim();
        String afterOn = rest.substring(onPos + 4).trim();
        int parenPos = afterOn.indexOf('(');
        int spacePos = afterOn.indexOf(' ');
        int end = parenPos >= 0 && spacePos >= 0 ? Math.min(parenPos, spacePos) : Math.max(parenPos, spacePos);
        if (end <= 0) {
            return null;
        }
        String tableName = afterOn.substring(0, end).trim();
        return new IndexTarget(indexName.toLowerCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT));
    }

    private static Set<String> snapshotExistingRelations(Connection connection) {
        String sql = "SELECT c.relname FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'S', 'i', 'I')";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> names = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    names = new HashSet<>();
                    while (rs.next()) {
                        String name = rs.getString(1);
                        if (name != null && !name.isBlank()) {
                            names.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return names;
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
            return null;
        }
    }

    static String parseCreateIfNotExistsTargetName(String ddl) {
        if (ddl == null) {
            return null;
        }
        String rest = null;
        if (ddl.startsWith("CREATE TABLE IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE TABLE IF NOT EXISTS ".length());
        }
        else if (ddl.startsWith("CREATE SEQUENCE IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE SEQUENCE IF NOT EXISTS ".length());
        }
        else if (ddl.startsWith("CREATE INDEX IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE INDEX IF NOT EXISTS ".length());
        }
        if (rest == null) {
            return null;
        }
        rest = rest.trim();
        int end = 0;
        while (end < rest.length()) {
            char ch = rest.charAt(end);
            if (ch == ' ' || ch == '(' || ch == '\t' || ch == '\n') {
                break;
            }
            end++;
        }
        if (end <= 0) {
            return null;
        }
        return rest.substring(0, end).trim().toLowerCase(Locale.ROOT);
    }

    static Set<String> allEventTableNamesLower(String safePrefix) {
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        Set<String> all = new HashSet<>(ALL_EVENT_TABLES.size());
        for (String table : ALL_EVENT_TABLES) {
            all.add(lowerPrefix + table);
        }
        return all;
    }

    private static Set<String> findCompressedHypertables(Connection connection, String safePrefix) {
        try {
            return readCompressedHypertables(connection);
        }
        catch (SQLException failure) {
            LOGGER.warning("Unable to inspect compressed TimescaleDB hypertables (" + failure.getMessage()
                    + "); treating all event tables as compressed during startup.");
            return allEventTableNamesLower(safePrefix);
        }
    }

    static Set<String> readCompressedHypertables(Connection connection) throws SQLException {
        String sql = "SELECT DISTINCT hypertable_name FROM timescaledb_information.chunks "
                + "WHERE hypertable_schema = current_schema() AND is_compressed";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> compressed = new HashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        compressed.add(name.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return compressed;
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
            throw failure;
        }
    }

    private static boolean indexExistsInCurrentSchema(Connection connection, String indexName) {
        String safeName = catalogName(indexName).toLowerCase(Locale.ROOT);
        String sql = "SELECT 1 FROM pg_indexes WHERE schemaname = current_schema() AND indexname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean exists;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                exists = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return exists;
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
            return false;
        }
    }

    static boolean ensureOptionalExtension(Connection connection, Statement statement, String extensionName) throws SQLException {
        if (isExtensionInstalled(connection, extensionName)) {
            return true;
        }
        String safeName = catalogName(extensionName).toLowerCase(Locale.ROOT);
        Savepoint savepoint = null;
        boolean available = false;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            try (Statement checkStmt = connection.createStatement();
                 ResultSet rs = checkStmt.executeQuery(
                         "SELECT 1 FROM pg_available_extensions WHERE name = '" + safeName + "' LIMIT 1")) {
                available = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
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
            return false;
        }
        if (!available) {
            return false;
        }
        if (!optionalDdl(connection, statement, "CREATE EXTENSION IF NOT EXISTS " + safeName)) {
            return false;
        }
        LOGGER.info("Automatically enabled PostgreSQL extension '" + safeName + "'.");
        return true;
    }

    static boolean isExtensionInstalled(Connection connection, String extensionName) {
        String safeName = catalogName(extensionName).toLowerCase(Locale.ROOT);
        String sql = "SELECT 1 FROM pg_extension WHERE extname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean installed;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                installed = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return installed;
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
            return false;
        }
    }

    // Extensions belong to a database, not a plugin schema. Resolve exactly the extension's
    // namespace even when it is not on the active target's search_path, without changing that path.
    static String trgmOperatorClass(Connection connection) throws SQLException {
        Savepoint sp = connection.getAutoCommit() ? null : connection.setSavepoint();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_catalog.quote_ident(n.nspname) FROM pg_catalog.pg_extension e "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='pg_trgm'")) {
            String schema = rs != null && rs.next() ? rs.getString(1) : null;
            return schema == null ? null : schema + ".gin_trgm_ops";
        }
        catch (SQLException e) {
            if (sp != null) connection.rollback(sp);
            LOGGER.warning("Skipping optional text index: cannot resolve pg_trgm namespace: " + e.getMessage());
            return null;
        }
        finally {
            if (sp != null) connection.releaseSavepoint(sp);
        }
    }

    /**
     * Resolves the quoted schema prefix (e.g. {@code "public".}) where the {@code timescaledb} extension is installed
     * so function/procedure calls succeed even when {@code currentSchema} excludes {@code public}.
     */
    public static String timescaleExtensionPrefix(Connection connection) {
        if (connection == null) {
            return "";
        }
        Savepoint sp = null;
        try {
            if (!connection.getAutoCommit()) {
                sp = connection.setSavepoint();
            }
            try (Statement st = connection.createStatement()) {
                if (st != null) {
                    try (ResultSet rs = st.executeQuery(
                            "SELECT pg_catalog.quote_ident(n.nspname) FROM pg_catalog.pg_extension e "
                                    + "JOIN pg_catalog.pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='timescaledb'")) {
                        if (rs != null && rs.next()) {
                            String quotedSchema = rs.getString(1);
                            if (quotedSchema != null && !quotedSchema.isBlank()) {
                                if (sp != null) {
                                    connection.releaseSavepoint(sp);
                                    sp = null;
                                }
                                return quotedSchema + ".";
                            }
                        }
                    }
                }
            }
            if (sp != null) {
                connection.releaseSavepoint(sp);
                sp = null;
            }
        }
        catch (SQLException ignored) {
            if (sp != null) {
                try {
                    connection.rollback(sp);
                    connection.releaseSavepoint(sp);
                }
                catch (SQLException ignored2) {
                }
            }
        }
        return "";
    }

    static boolean optionalDdl(Connection connection, Statement statement, String ddl) throws SQLException {
        Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
        try {
            statement.execute(ddl);
        }
        catch (SQLException unsupported) {
            if (savepoint != null) {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            }
            LOGGER.warning("Skipped optional PostgreSQL/TimescaleDB DDL: " + unsupported.getMessage());
            return false;
        }
        if (savepoint != null) {
            connection.releaseSavepoint(savepoint);
        }
        return true;
    }

    static boolean applyHypercoreSecondaryIndexes(
            Connection connection,
            Statement statement,
            String prefix,
            TimescaleVersion timescaleVersion) throws SQLException {
        if (timescaleVersion == null || !timescaleVersion.isAtLeast(SPARSE_INDEX_MIN_VERSION)) {
            LOGGER.info("Skipping timescaledb.sparse_index: detected TimescaleDB "
                    + (timescaleVersion == null ? "unknown version" : timescaleVersion)
                    + " (requires >= " + SPARSE_INDEX_MIN_VERSION + ").");
            return false;
        }
        String p = validatePrefix(prefix);
        boolean compositeBloom = timescaleVersion.isAtLeast(COMPOSITE_BLOOM_MIN_VERSION);
        boolean any = false;
        for (String table : ALL_EVENT_TABLES) {
            String ddl = buildHypercoreSparseIndexDdl(p, table, compositeBloom);
            if (optionalDdl(connection, statement, ddl)) {
                any = true;
            }
            else if (compositeBloom) {
                // Defensive fallback to 2.22 single-column sparse_index if composite bloom is rejected.
                String fallback = buildHypercoreSparseIndexDdl(p, table, false);
                if (!fallback.equals(ddl) && optionalDdl(connection, statement, fallback)) {
                    any = true;
                }
            }
        }
        return any;
    }

    static boolean applyTimescaleChunkSkipping(Connection connection, Statement statement, String prefix,
            TimescaleVersion version, boolean registerColumns) throws SQLException {
        return applyTimescaleChunkSkipping(connection, statement, prefix, version, registerColumns, timescaleExtensionPrefix(connection));
    }

    static boolean applyTimescaleChunkSkipping(Connection connection, Statement statement, String prefix,
            TimescaleVersion version, boolean registerColumns, String extPrefix) throws SQLException {
        if (version == null || !version.isAtLeast(CHUNK_SKIPPING_MIN_VERSION)) {
            return false;
        }
        if (optionalDdl(connection, statement, "SET timescaledb.enable_chunk_skipping = on")) {
            if (registerColumns) {
                for (String ddl : PostgresDdl.buildTimescaleChunkSkippingStatements(prefix, version, extPrefix)) {
                    optionalDdl(connection, statement, ddl);
                }
            }
            if (PostgresChunkSkipping.verifyOrRepair(connection, prefix)) {
                return true;
            }
        }
        // Never let the backfill, migration or later pools inherit an unsafe server default.
        if (!optionalDdl(connection, statement, "SET timescaledb.enable_chunk_skipping = off")) {
            throw new SQLException("Cannot safely disable TimescaleDB chunk skipping after an unsuccessful catalog check");
        }
        LOGGER.warning("TimescaleDB chunk skipping disabled for HyperProtect until the next successful startup check.");
        return false;
    }

    static String catalogName(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException("Invalid catalog identifier");
        return value;
    }

    static String quotePartitionIdentifier(String identifier) {
        if (identifier == null || !identifier.matches("^[A-Za-z_][A-Za-z0-9_-]{0,62}$")) {
            throw new IllegalArgumentException("Invalid partition SQL identifier");
        }
        return "\"" + identifier + "\"";
    }

    static String validatePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        return net.coreprotect.database.TablePrefix.of(prefix).raw();
    }

    public static List<String> buildCoreDdlStatements(String prefix, DatabaseType effectiveMode, SchemaOptions options) {
        return PostgresDdl.buildCoreDdlStatements(prefix, effectiveMode, options);
    }

    public static List<String> buildStandardIndexStatements(String prefix) {
        return PostgresDdl.buildStandardIndexStatements(prefix);
    }

    public static String buildGridCoveringIndexDdl(String prefix, String table) {
        return PostgresDdl.buildGridCoveringIndexDdl(prefix, table);
    }

    public static String buildBlockRowidIndexDdl(String prefix) {
        return PostgresDdl.buildBlockRowidIndexDdl(prefix);
    }

    public static String buildSkullProfileIndexDdl(String prefix) {
        return PostgresDdl.buildSkullProfileIndexDdl(prefix);
    }

    public static String buildTrgmMessageIndexDdl(String prefix, String table) {
        return PostgresDdl.buildTrgmMessageIndexDdl(prefix, table);
    }

    private static String buildTrgmMessageIndexDdl(String prefix, String table, String opClass) {
        return PostgresDdl.buildTrgmMessageIndexDdl(prefix, table, opClass);
    }

    public static List<String> buildOptionalTrgmIndexStatements(String prefix) {
        return PostgresDdl.buildOptionalTrgmIndexStatements(prefix);
    }

    private static List<String> buildOptionalTrgmIndexStatements(String prefix, String opClass) {
        return PostgresDdl.buildOptionalTrgmIndexStatements(prefix, opClass);
    }

    public static List<String> buildStorageParamsAndStatsStatements(String prefix) {
        return PostgresDdl.buildStorageParamsAndStatsStatements(prefix);
    }

    public static long chunkIntervalSecondsForTable(String table, SchemaOptions options) {
        return PostgresDdl.chunkIntervalSecondsForTable(table, options);
    }

    public static List<String> buildTimescaleHypertableStatements(String prefix, SchemaOptions options) {
        return PostgresDdl.buildTimescaleHypertableStatements(prefix, options);
    }

    public static List<String> buildHypercoreSecondaryIndexStatements(String prefix) {
        return PostgresDdl.buildHypercoreSecondaryIndexStatements(prefix);
    }

    public static List<String> buildHypercoreSecondaryIndexStatements(String prefix, TimescaleVersion version) {
        return PostgresDdl.buildHypercoreSecondaryIndexStatements(prefix, version);
    }

    private static String buildHypercoreSparseIndexDdl(String safePrefix, String table, boolean compositeBloom) {
        return PostgresDdl.buildHypercoreSparseIndexDdl(safePrefix, table, compositeBloom);
    }

    public static List<String> buildTimescaleChunkSkippingStatements(String prefix) {
        return PostgresDdl.buildTimescaleChunkSkippingStatements(prefix);
    }

    public static List<String> buildTimescaleChunkSkippingStatements(String prefix, TimescaleVersion version) {
        return PostgresDdl.buildTimescaleChunkSkippingStatements(prefix, version);
    }


    public static int runDeferredCompressedUpgrades(
            Connection connection,
            String prefix,
            DatabaseType effectiveMode,
            SchemaOptions options) throws SQLException {
        return PostgresMigrations.runDeferredCompressedUpgrades(connection, prefix, effectiveMode, options);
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
        return PostgresMigrations.runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options, timescaleVersion, compressedHypertables, pgTrgmInstalled);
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
        return PostgresMigrations.runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options, timescaleVersion, compressedHypertables, trgmOpClass, allowCompressedOnlineDdl);
    }

    static boolean isGridCoveringIndexUpToDate(String indexDef) {
        return PostgresMigrations.isGridCoveringIndexUpToDate(indexDef);
    }

    static boolean isLegacyLowerTrgmIndex(String indexDef) {
        return PostgresMigrations.isLegacyLowerTrgmIndex(indexDef);
    }


    public static List<String> buildNativePartitionStatements(String prefix, long nowEpochSeconds, SchemaOptions options) {
        return NativePartitions.buildNativePartitionStatements(prefix, nowEpochSeconds, options);
    }

    public static List<String> buildNativePartitionStatementsForRange(
            String prefix, String table, long minEpochSeconds, long maxEpochSeconds, SchemaOptions options) {
        return NativePartitions.buildNativePartitionStatementsForRange(prefix, table, minEpochSeconds, maxEpochSeconds, options);
    }

    public static String partitionName(String fullTable, long rangeStartEpochSeconds) {
        return NativePartitions.partitionName(fullTable, rangeStartEpochSeconds);
    }

    public static int ensureNativePartitions(Connection connection, String prefix, long nowEpochSeconds, SchemaOptions options) throws SQLException {
        return NativePartitions.ensureNativePartitions(connection, prefix, nowEpochSeconds, options);
    }

    private static int executeNativePartitionStatements(Connection connection, Statement stmt, List<String> statements) throws SQLException {
        return NativePartitions.executeNativePartitionStatements(connection, stmt, statements);
    }

}

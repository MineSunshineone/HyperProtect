package top.minesunshineone.hyperprotect.database.capability;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.TimescaleVersion;

/**
 * Versioned TimescaleDB strategy/profile resolved from {@link DatabaseCapabilities} or a detected
 * {@link TimescaleVersion} and extension schema.
 *
 * <p>Encapsulates all TimescaleDB SemVer feature thresholds ({@code 2.17.1}, {@code 2.18.0},
 * {@code 2.22.0}, {@code 2.23.0}, {@code 2.26.0}, {@code 2.32.3}) and canonical SQL syntax dispatch
 * between TimescaleDB &ge; 2.18.0 Hypercore columnstore APIs and 2.17.x legacy compression aliases,
 * always respecting the installed extension schema prefix.
 *
 * <p>Hard invariants:
 * <ul>
 *   <li>NEVER emits deprecated/removed {@code SET ACCESS METHOD hypercore}.</li>
 *   <li>NEVER emits renamed {@code timescaledb.enable_columnarscan} or nonexistent
 *       {@code enable_columnstore_index_scan}.</li>
 *   <li>NEVER enables {@code direct_compress_copy} for live gameplay ingestion.</li>
 * </ul>
 */
public final class TimescaleVersionProfile {
    private static final TimescaleVersion COLUMNSTORE_MIN = new TimescaleVersion(2, 18, 0);
    private static final TimescaleVersion PG18_MIN = new TimescaleVersion(2, 23, 0);
    private static final TimescaleVersion COLD_MERGE_MIN = new TimescaleVersion(2, 26, 0);
    private static final TimescaleVersion COLUMNAR_INDEX_SCAN_DEFAULT_MIN = new TimescaleVersion(2, 26, 0);
    private static final TimescaleVersion PG18_RECOMMENDED = new TimescaleVersion(2, 32, 3);

    /** Modern TimescaleDB &ge; 2.18.0 chunk columnstore settings view. */
    public static final String CHUNK_COLUMNSTORE_SETTINGS_VIEW = "timescaledb_information.chunk_columnstore_settings";
    /** Legacy TimescaleDB chunk compression settings view (2.17.x and compatibility alias). */
    public static final String CHUNK_COMPRESSION_SETTINGS_VIEW = "timescaledb_information.chunk_compression_settings";
    /** SQL IN-list matching both legacy {@code policy_compression} and modern {@code policy_columnstore} jobs. */
    public static final String COMPRESSION_POLICY_JOB_PROCS_SQL = "('policy_compression', 'policy_columnstore')";

    private final boolean available;
    private final TimescaleVersion version;
    private final String extensionSchema;
    private final String extensionPrefix;

    private TimescaleVersionProfile(
            boolean available,
            TimescaleVersion version,
            String extensionSchema,
            String extensionPrefix) {
        this.available = available;
        this.version = version;
        this.extensionSchema = normalizeSchema(extensionSchema);
        this.extensionPrefix = extensionPrefix == null ? "" : extensionPrefix;
    }

    /**
     * Resolves a {@link TimescaleVersionProfile} from runtime {@link DatabaseCapabilities}.
     */
    public static TimescaleVersionProfile from(DatabaseCapabilities capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        boolean active = capabilities.isTimescaleActive();
        return new TimescaleVersionProfile(
                active,
                capabilities.timescaleVersion(),
                capabilities.timescaleSchema(),
                capabilities.timescaleExtensionPrefix());
    }

    /**
     * Keep extension presence distinct from an unreadable version.
     */
    static TimescaleVersionProfile installed(TimescaleVersion version, String schema) {
        return new TimescaleVersionProfile(true, version, schema, DatabaseCapabilities.extensionPrefix(schema));
    }

    /** A known incompatible ABI is not a reason to create native tables over a hypertable. */
    public void checkServerCompatibility(DatabaseServerVersion pg) throws SQLException {
        if (!available) return;
        if (version == null || extensionSchema == null) {
            throw new SQLException("Cannot verify installed TimescaleDB version and namespace; refusing schema changes.");
        }
        if (!version.isAtLeast(2, 17, 0)) {
            throw new SQLException("TimescaleDB 2.17 or newer required, detected " + version);
        }
        if ((pg.major() == 18 && !supportsPg18()) || (pg.major() >= 19 && version.major() == 2 && version.minor() <= 32)) {
            throw new SQLException(compatibilityWarning(pg, version));
        }
    }

    public static TimescaleVersionProfile forVersion(TimescaleVersion version) {
        return forVersion(version, null);
    }

    /**
     * Resolves a profile for the given TimescaleDB version and unquoted extension schema name
     * (e.g. {@code "public"} or {@code "ts_ext"}).
     */
    public static TimescaleVersionProfile forVersion(TimescaleVersion version, String extensionSchema) {
        return new TimescaleVersionProfile(
                version != null,
                version,
                extensionSchema,
                DatabaseCapabilities.extensionPrefix(extensionSchema));
    }

    /**
     * Resolves a profile using an already-formatted SQL schema prefix such as {@code "public."},
     * {@code "\"ts_ext\"."}, or {@code ""}.
     */
    public static TimescaleVersionProfile forExtensionPrefix(
            TimescaleVersion version,
            String formattedExtensionPrefix) {
        String prefix = formattedExtensionPrefix == null ? "" : formattedExtensionPrefix;
        return new TimescaleVersionProfile(
                version != null,
                version,
                extractSchemaFromPrefix(prefix),
                prefix);
    }

    /**
     * Conservative pre-2.18 legacy profile (emits portable 2.17.x compression aliases with no schema prefix).
     */
    public static TimescaleVersionProfile legacyDefault() {
        return new TimescaleVersionProfile(false, null, null, "");
    }

    /**
     * Conservative pre-2.18 legacy profile preserving a caller-provided formatted extension prefix.
     */
    public static TimescaleVersionProfile legacyDefault(String formattedExtensionPrefix) {
        String prefix = formattedExtensionPrefix == null ? "" : formattedExtensionPrefix;
        return new TimescaleVersionProfile(false, null, extractSchemaFromPrefix(prefix), prefix);
    }

    public boolean isAvailable() {
        return available;
    }

    public TimescaleVersion version() {
        return version;
    }

    public String extensionSchema() {
        return extensionSchema;
    }

    public String extensionPrefix() {
        return extensionPrefix;
    }

    // ---- SemVer feature gates ----

    public boolean supportsChunkSkipping() {
        return versionAtLeast(PostgresSchema.CHUNK_SKIPPING_MIN_VERSION);
    }

    public boolean supportsColumnstoreSyntax() {
        return versionAtLeast(COLUMNSTORE_MIN);
    }

    public boolean supportsCompressedIndexDdl() {
        return versionAtLeast(PostgresSchema.COMPRESSED_INDEX_MIN_VERSION);
    }

    public boolean supportsSparseIndex() {
        return versionAtLeast(PostgresSchema.SPARSE_INDEX_MIN_VERSION);
    }

    public boolean supportsPg18() {
        return versionAtLeast(PG18_MIN);
    }

    public boolean supportsColumnstoreRecompress() {
        return versionAtLeast(COLUMNSTORE_MIN);
    }

    public boolean supportsCompositeBloom() {
        return versionAtLeast(PostgresSchema.COMPOSITE_BLOOM_MIN_VERSION);
    }

    /** action is SMALLINT. Older Bloom metadata can produce false negatives (TimescaleDB #9579). */
    public boolean supportsSmallintBloom() {
        return available && version != null && version.isAtLeast(2, 27, 0);
    }

    public boolean supportsColdChunkMerge() {
        return versionAtLeast(COLD_MERGE_MIN);
    }

    public boolean supportsColumnarIndexScanDefault() {
        return versionAtLeast(COLUMNAR_INDEX_SCAN_DEFAULT_MIN);
    }

    public boolean hasRecommendedPg18Fixes() {
        return versionAtLeast(PG18_RECOMMENDED);
    }

    /**
     * Always {@code false}: live {@code COPY} writes must land in uncompressed hot rowstore chunks
     * so real-time lookups retain B-tree and {@code pg_trgm} GIN indexes, per-flush
     * {@code PostgresCopyWriteBatch} savepoints stay safe, and recent rollback markers do not
     * trigger columnstore decompression.
     */
    public boolean allowDirectCompressCopyForLiveWrites() {
        return false;
    }

    private boolean versionAtLeast(TimescaleVersion minimum) {
        return available && version != null && version.isAtLeast(minimum);
    }

    // The PG major ABI and the scheduler fix on specific PG minors are independent gates.
    // https://github.com/timescale/timescaledb/blob/2.32.3/CHANGELOG.md (2026-11 backports)
    static String compatibilityWarning(DatabaseServerVersion pg, TimescaleVersion ts) {
        if (!pg.isKnown() || ts == null) return null;
        String pair = "PostgreSQL " + pg + " with TimescaleDB " + ts;
        if (pg.major() >= 19) {
            return pair + ": verify that this extension build explicitly supports this PostgreSQL major; "
                    + "TimescaleDB 2.32.3 supports PostgreSQL through 18 only.";
        }
        if (pg.major() == 18 && !ts.isAtLeast(PG18_MIN)) {
            return "PostgreSQL 18 requires TimescaleDB >= " + PG18_MIN + " (detected " + ts + ").";
        }
        boolean changedWorkerAbi = switch (pg.major()) {
            case 18 -> pg.minor() >= 7;
            case 17 -> pg.minor() >= 12;
            case 16 -> pg.minor() >= 16;
            case 15 -> pg.minor() >= 20;
            default -> false;
        };
        if (changedWorkerAbi && !hasSchedulerFix(ts)) {
            return pair + ": scheduled jobs can fail, including compression. Upgrade TimescaleDB first "
                    + "to a patched branch (recommended " + PG18_RECOMMENDED + " or newer).";
        }
        if (pg.major() == 18 && !ts.isAtLeast(PG18_RECOMMENDED)) {
            return pair + ": TimescaleDB " + PG18_RECOMMENDED
                    + " or newer is recommended for COPY, chunk locking and columnstore fixes.";
        }
        return null;
    }

    private static boolean hasSchedulerFix(TimescaleVersion version) {
        if (version.isAtLeast(2, 32, 1)) return true;
        return version.major() == 2 && switch (version.minor()) {
            case 27, 29, 30 -> version.patch() >= 3;
            case 28 -> version.patch() >= 5;
            case 31 -> version.patch() >= 2;
            default -> false;
        };
    }

    public String chunkStatsFunction() {
        return extensionPrefix + (supportsColumnstoreSyntax() ? "chunk_columnstore_stats" : "chunk_compression_stats");
    }

    public String hypertableStatsFunction() {
        return extensionPrefix + (supportsColumnstoreSyntax() ? "hypertable_columnstore_stats" : "hypertable_compression_stats");
    }

    // ---- Canonical SQL builders ----

    // The nine event tables have PRIMARY KEY (time,rowid), which supports a backward
    // scan for newest-first pages. Do not create an extra time-only index on conversion.
    // if_not_exists never drops indexes on previously converted or admin-managed tables.
    public String createHypertableSql(String fullTable, String timeColumn, long chunkIntervalSeconds) {
        return "SELECT " + extensionPrefix + "create_hypertable('" + fullTable + "', "
                + extensionPrefix + "by_range('" + timeColumn + "', " + chunkIntervalSeconds
                + "), create_default_indexes => FALSE, if_not_exists => TRUE)";
    }

    /**
     * Generates {@code ALTER TABLE ... SET (...)} enabling columnstore/compression with
     * {@code segmentby} and {@code orderby}, dispatching to canonical 2.18+ columnstore parameters
     * when supported and 2.17.x compression aliases otherwise.
     */
    public String enableColumnstoreSql(String fullTable, String segmentBy, String orderBy) {
        if (supportsColumnstoreSyntax()) {
            return "ALTER TABLE " + fullTable + " SET ("
                    + "timescaledb.enable_columnstore = true, "
                    + "timescaledb.segmentby = '" + segmentBy + "', "
                    + "timescaledb.orderby = '" + orderBy + "'"
                    + ")";
        }
        return "ALTER TABLE " + fullTable + " SET ("
                + "timescaledb.compress, "
                + "timescaledb.compress_segmentby = '" + segmentBy + "', "
                + "timescaledb.compress_orderby = '" + orderBy + "'"
                + ")";
    }

    /**
     * Generates {@code ALTER TABLE ... SET (... = false)} disabling columnstore/compression.
     */
    public String disableColumnstoreSql(String fullTable) {
        if (supportsColumnstoreSyntax()) {
            return "ALTER TABLE " + fullTable + " SET (timescaledb.enable_columnstore = false)";
        }
        return "ALTER TABLE " + fullTable + " SET (timescaledb.compress = false)";
    }

    /**
     * Generates the canonical background policy creation statement:
     * {@code CALL <ext>add_columnstore_policy(..., after => BIGINT '...', schedule_interval => INTERVAL '...', if_not_exists => TRUE)}
     * on TimescaleDB &ge; 2.18.0, or {@code SELECT <ext>add_compression_policy(..., compress_after => BIGINT '...', ...)}
     * on TimescaleDB 2.17.x / unknown.
     */
    public String addColumnstorePolicySql(String fullTable, long afterSeconds, String scheduleInterval) {
        if (supportsColumnstoreSyntax()) {
            return "CALL " + extensionPrefix + "add_columnstore_policy('" + fullTable
                    + "', after => BIGINT '" + afterSeconds
                    + "', schedule_interval => INTERVAL '" + scheduleInterval
                    + "', if_not_exists => TRUE)";
        }
        return "SELECT " + extensionPrefix + "add_compression_policy('" + fullTable
                + "', compress_after => BIGINT '" + afterSeconds
                + "', schedule_interval => INTERVAL '" + scheduleInterval
                + "', if_not_exists => TRUE)";
    }

    /**
     * Generates the canonical policy removal statement:
     * {@code CALL <ext>remove_columnstore_policy(..., if_exists => TRUE)} on &ge; 2.18.0,
     * or {@code SELECT <ext>remove_compression_policy(..., if_exists => TRUE)} on 2.17.x.
     */
    public String removeColumnstorePolicySql(String fullTable) {
        if (supportsColumnstoreSyntax()) {
            return "CALL " + extensionPrefix + "remove_columnstore_policy('" + fullTable + "', if_exists => TRUE)";
        }
        return "SELECT " + extensionPrefix + "remove_compression_policy('" + fullTable + "', if_exists => TRUE)";
    }

    /**
     * Generates the canonical single-chunk conversion statement:
     * {@code CALL <ext>convert_to_columnstore(<chunkExpr>, if_not_columnstore => TRUE)} on &ge; 2.18.0,
     * or {@code SELECT <ext>compress_chunk(<chunkExpr>, if_not_compressed => TRUE)} on 2.17.x.
     */
    public String convertChunkToColumnstoreSql(String chunkExpr) {
        if (supportsColumnstoreSyntax()) {
            return "CALL " + extensionPrefix + "convert_to_columnstore(" + chunkExpr + ", if_not_columnstore => TRUE)";
        }
        return "SELECT " + extensionPrefix + "compress_chunk(" + chunkExpr + ", if_not_compressed => TRUE)";
    }

    /**
     * Generates the canonical single-chunk rowstore conversion (decompression) statement:
     * {@code CALL <ext>convert_to_rowstore(<chunkExpr>, if_columnstore => TRUE)} on &ge; 2.18.0,
     * or {@code SELECT <ext>decompress_chunk(<chunkExpr>, if_compressed => TRUE)} on 2.17.x.
     */
    public String convertChunkToRowstoreSql(String chunkExpr) {
        if (supportsColumnstoreSyntax()) {
            return "CALL " + extensionPrefix + "convert_to_rowstore(" + chunkExpr + ", if_columnstore => TRUE)";
        }
        return "SELECT " + extensionPrefix + "decompress_chunk(" + chunkExpr + ", if_compressed => TRUE)";
    }

    /** The recompress argument exists from 2.18; 2.24 changed its in-memory implementation. */
    public String reconvertChunkToColumnstoreSql(String chunkExpr) {
        return recompressChunkCandidatesSql(chunkExpr).getFirst();
    }

    public List<String> recompressChunkCandidatesSql(String chunkExpr) {
        String modern = "CALL " + extensionPrefix + "convert_to_columnstore(" + chunkExpr + ", recompress => true)";
        String legacy = "CALL " + extensionPrefix + "recompress_chunk(" + chunkExpr + ", true)";
        if (!supportsColumnstoreRecompress()) {
            return List.of(legacy, modern);
        }
        return List.of(modern, legacy);
    }

    public String enableChunkSkippingSql(String fullTable, String column) {
        return "SELECT " + extensionPrefix + "enable_chunk_skipping('" + fullTable + "', '" + column + "', if_not_exists => TRUE)";
    }

    public String disableChunkSkippingSql(String fullTable, String column) {
        return "SELECT " + extensionPrefix + "disable_chunk_skipping('" + fullTable + "', '" + column + "', if_not_exists => TRUE)";
    }

    public String enableChunkSkippingPreparedSql() {
        return "SELECT " + extensionPrefix + "enable_chunk_skipping(?::regclass, ?::name, if_not_exists => TRUE)";
    }

    public String disableChunkSkippingPreparedSql() {
        return "SELECT " + extensionPrefix + "disable_chunk_skipping(?::regclass, ?::name, if_not_exists => TRUE)";
    }

    public String setChunkTimeIntervalSql(String fullTable, long intervalSeconds) {
        return "SELECT " + extensionPrefix + "set_chunk_time_interval('" + fullTable + "', " + intervalSeconds + ")";
    }

    public String setIntegerNowFuncSql(String fullTable, String clockFunctionName) {
        return "SELECT " + extensionPrefix + "set_integer_now_func('" + fullTable + "', '" + clockFunctionName + "', replace_if_exists => TRUE)";
    }

    public String alterJobFunctionName() {
        return extensionPrefix + "alter_job";
    }

    public String mergeChunksPreparedSql() {
        return "CALL " + extensionPrefix + "merge_chunks(?::bigint[]::oid[]::regclass[])";
    }

    public String dropChunksOlderThanSql() {
        return "SELECT " + extensionPrefix + "drop_chunks(?::regclass, older_than => ?)";
    }

    public String dropChunksWindowSql() {
        return "SELECT " + extensionPrefix + "drop_chunks(?::regclass, older_than => ?, newer_than => ?)";
    }

    // ---- Catalog metadata & job helpers ----

    /**
     * Returns {@value #CHUNK_COLUMNSTORE_SETTINGS_VIEW} on TimescaleDB &ge; 2.18.0, or {@code null} on 2.17.x.
     *
     * <p>Note: {@code chunk_columnstore_settings} exposes per-chunk rows
     * ({@code hypertable, chunk, segmentby, orderby, index}), which differs from the per-column schema of
     * {@code chunk_compression_settings} ({@code hypertable_schema, hypertable_name, chunk_schema, chunk_name,
     * attname, segmentby_column_index, orderby_column_index, ...}). Callers must pair view choice with the
     * matching column projection.
     */
    public String chunkColumnstoreSettingsView() {
        return supportsColumnstoreSyntax() ? CHUNK_COLUMNSTORE_SETTINGS_VIEW : null;
    }

    /**
     * Returns the preferred chunk compression/columnstore settings view for this version:
     * {@value #CHUNK_COLUMNSTORE_SETTINGS_VIEW} on TimescaleDB &ge; 2.18.0, or
     * {@value #CHUNK_COMPRESSION_SETTINGS_VIEW} on 2.17.x / unknown.
     *
     * <p>Warning: the two views do NOT share identical column names/granularity; callers must dispatch
     * their column projections according to which view name is returned.
     */
    public String chunkCompressionSettingsView() {
        return supportsColumnstoreSyntax() ? CHUNK_COLUMNSTORE_SETTINGS_VIEW : CHUNK_COMPRESSION_SETTINGS_VIEW;
    }

    /**
     * Resolves the chunk compression/columnstore settings view against a live connection,
     * preferring {@value #CHUNK_COLUMNSTORE_SETTINGS_VIEW} on TimescaleDB &ge; 2.18.0 only when verified
     * present in the catalog, and failing safe to {@value #CHUNK_COMPRESSION_SETTINGS_VIEW} when absent or
     * unreadable.
     *
     * <p>Warning: the two views do NOT share identical column names/granularity; callers must dispatch
     * their column projections according to which view name is returned.
     */
    public String chunkCompressionSettingsView(Connection connection) {
        if (!supportsColumnstoreSyntax()) {
            return CHUNK_COMPRESSION_SETTINGS_VIEW;
        }
        if (connection == null) {
            return CHUNK_COLUMNSTORE_SETTINGS_VIEW;
        }
        Boolean exists = JdbcSavepoints.queryOptional(connection, "hp_ts_cs_view", () -> {
            try (Statement stmt = connection.createStatement()) {
                if (stmt == null) {
                    return null;
                }
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT to_regclass('" + CHUNK_COLUMNSTORE_SETTINGS_VIEW + "') IS NOT NULL")) {
                    if (rs != null && rs.next()) {
                        return Boolean.valueOf(rs.getBoolean(1));
                    }
                }
            }
            return null;
        }, null);
        return Boolean.TRUE.equals(exists) ? CHUNK_COLUMNSTORE_SETTINGS_VIEW : CHUNK_COMPRESSION_SETTINGS_VIEW;
    }

    /**
     * Returns {@code true} when {@code procName} identifies a TimescaleDB background
     * compression/columnstore policy job ({@code policy_compression} or {@code policy_columnstore}).
     */
    public static boolean isCompressionPolicyJobProc(String procName) {
        if (procName == null) {
            return false;
        }
        String normalized = procName.trim().toLowerCase(Locale.ROOT);
        return "policy_compression".equals(normalized) || "policy_columnstore".equals(normalized);
    }

    private static String normalizeSchema(String schema) {
        if (schema == null) {
            return null;
        }
        String trimmed = schema.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String extractSchemaFromPrefix(String formattedPrefix) {
        if (formattedPrefix == null || formattedPrefix.isBlank()) {
            return null;
        }
        String s = formattedPrefix.trim();
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        return s.isEmpty() ? null : s;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TimescaleVersionProfile that)) {
            return false;
        }
        return available == that.available
                && Objects.equals(version, that.version)
                && Objects.equals(extensionSchema, that.extensionSchema)
                && Objects.equals(extensionPrefix, that.extensionPrefix);
    }

    @Override
    public int hashCode() {
        return Objects.hash(available, version, extensionSchema, extensionPrefix);
    }

    @Override
    public String toString() {
        return "TimescaleVersionProfile{"
                + "available=" + available
                + ", version=" + version
                + ", extensionPrefix='" + extensionPrefix + '\''
                + '}';
    }
}

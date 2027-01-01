package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;

/**
 * Runtime diagnostics and maintenance helpers for PostgreSQL 17/18/19+ and TimescaleDB deployments.
 *
 * <p>On startup, inspects {@code max_locks_per_transaction}, {@code max_connections},
 * TimescaleDB chunk count, {@code jit}, {@code shared_buffers}, {@code timescaledb.enable_chunk_skipping},
 * and (on PostgreSQL 18+) {@code io_method}/{@code io_workers} to log concise, actionable tuning hints
 * derived from {@link PostgresTuningGenerator}.
 */
public final class PostgresMaintenance {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    /** Absolute minimum safe {@code max_locks_per_transaction} on TimescaleDB hypertables. */
    public static final int MIN_SAFE_MAX_LOCKS_PER_TRANSACTION = 512;

    /** Default production recommendation for TimescaleDB deployments (<= 1024 chunks). */
    public static final int DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION = 4096;

    /**
     * Conservative shared memory bytes per lock slot in PostgreSQL (64-bit):
     * {@code LOCK} (~136 B) + 2×{@code PROCLOCK} (~128 B) + hash entries &amp; overhead (~86 B) ≈ 350 B.
     */
    public static final long ESTIMATED_BYTES_PER_LOCK_SLOT = 350L;

    /** Minimum recommended {@code shared_buffers} before logging a startup tuning hint (256 MiB). */
    public static final long MIN_RECOMMENDED_SHARED_BUFFERS_BYTES = 256L * PostgresTuningGenerator.MIB;

    /**
     * Version-safe aggregate I/O statistics read from {@code pg_catalog.pg_stat_io}.
     * Uses PostgreSQL 18+ {@code read_bytes}/{@code write_bytes}/{@code extend_bytes} columns
     * on PG &ge; 18 and {@code op_bytes}-scaled counts on PG 17.
     */
    public record PgStatIoSummary(
            long reads,
            long writes,
            long extendsCount,
            long hits,
            long evictions,
            long readBytes,
            long writeBytes,
            long extendBytes,
            boolean usesPg18ByteColumns) {
    }

    /**
     * Snapshot of live PostgreSQL / TimescaleDB startup settings and actionable tuning hints
     * produced via {@link PostgresTuningGenerator}.
     */
    public record StartupTuningDiagnostics(
            DatabaseType effectiveMode,
            String jitSetting,
            String chunkSkippingSetting,
            Integer maxLocksPerTransaction,
            Long sharedBuffersBytes,
            PostgresTuningGenerator.TuningRecommendation recommendation,
            List<String> hints) {

        public boolean hasHints() {
            return hints != null && !hints.isEmpty();
        }
    }

    /**
     * Diagnostic snapshot of PostgreSQL's shared lock table capacity relative to TimescaleDB chunks.
     */
    public record LockCapacityDiagnostic(
            int maxLocksPerTransaction,
            int maxConnections,
            long chunkCount,
            int requiredMinimum,
            int recommendedMaxLocks,
            long estimatedRecommendedShmemMiB,
            boolean insufficient) {

        public String toWarningMessage() {
            return String.format(
                    "WARNING: PostgreSQL max_locks_per_transaction = %d is too low "
                            + "(TimescaleDB currently has %d chunks; safe minimum is at least %d). "
                            + "Queries spanning many chunks (such as /hp near or /hp l) may fail with "
                            + "'out of shared memory: You might need to increase max_locks_per_transaction'. "
                            + "Set max_locks_per_transaction = %d in postgresql.conf (or conf.d/99-hyperprotect.conf) "
                            + "(~%d MiB estimated shared memory for max_connections = %d) and restart PostgreSQL.",
                    maxLocksPerTransaction,
                    chunkCount,
                    requiredMinimum,
                    recommendedMaxLocks,
                    estimatedRecommendedShmemMiB,
                    maxConnections);
        }

        /**
         * @deprecated Use {@link #toWarningMessage()} instead.
         */
        @Deprecated
        public String toChineseWarning() {
            return toWarningMessage();
        }
    }

    private PostgresMaintenance() {
        throw new IllegalStateException("Maintenance utility class");
    }

    /**
     * Evaluates whether {@code max_locks_per_transaction} is sufficient for the given chunk count.
     *
     * <p>Triggers a warning if {@code maxLocksPerTransaction < 512} or
     * {@code maxLocksPerTransaction < 2 * chunkCount}.
     */
    public static LockCapacityDiagnostic evaluateLockCapacity(
            int maxLocksPerTransaction,
            int maxConnections,
            long chunkCount) {
        long safeChunks = Math.max(0L, chunkCount);
        int safeConnections = Math.max(1, maxConnections);
        int requiredMin = (int) Math.min(
                Integer.MAX_VALUE,
                Math.max(MIN_SAFE_MAX_LOCKS_PER_TRANSACTION, safeChunks * 2L));
        int recommended = recommendedMaxLocksPerTransaction(safeChunks);
        long shmemMiB = estimateLockTableShmemMiB(recommended, safeConnections);
        boolean insufficient = maxLocksPerTransaction < requiredMin;
        return new LockCapacityDiagnostic(
                maxLocksPerTransaction,
                safeConnections,
                safeChunks,
                requiredMin,
                recommended,
                shmemMiB,
                insufficient);
    }

    /**
     * Returns the recommended {@code max_locks_per_transaction} setting for a TimescaleDB server
     * holding {@code chunkCount} hypertable chunks (minimum {@value #DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION};
     * steps up to 8192+ once {@code chunkCount > 2048}).
     */
    public static int recommendedMaxLocksPerTransaction(long chunkCount) {
        long safeChunks = Math.max(0L, chunkCount);
        long target = Math.max(DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION, safeChunks * 2L);
        int tier = DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION;
        while (tier < target && tier < 65_536) {
            tier <<= 1;
        }
        return tier;
    }

    /**
     * Estimates PostgreSQL shared lock table memory footprint in MiB using nominal
     * {@code max_locks_per_transaction * max_connections} slots (plus typical ~38 background worker slots).
     */
    public static long estimateLockTableShmemMiB(int maxLocksPerTransaction, int maxConnections) {
        long effectiveBackends = Math.max(1L, maxConnections) + 38L;
        long totalBytes = (long) Math.max(1, maxLocksPerTransaction) * effectiveBackends * ESTIMATED_BYTES_PER_LOCK_SLOT;
        return Math.max(1L, (totalBytes + (1024L * 1024L - 1L)) / (1024L * 1024L));
    }

    // A queued DDL lock can make new writers wait behind an older writer.
    // Check the target and its chunks, not unrelated tables or databases.
    // There is still a race after the snapshot, so the worker keeps both timeouts.
    static boolean canStartIndexDdl(Connection connection, String table, boolean exclusive) {
        if (relationIdle(connection, table, exclusive)) return true;
        LOGGER.warning("Deferred index maintenance on " + table
                + ": relation busy or unverifiable; retry off-peak with /hp reload.");
        return false;
    }

    static boolean relationIdle(Connection connection, String table, boolean exclusive) {
        String sql = """
                WITH target AS (
                    SELECT c.oid FROM pg_catalog.pg_class c
                    JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
                    WHERE n.nspname=current_schema() AND c.relname=?
                ), relations AS (
                    SELECT oid FROM target UNION ALL
                    SELECT inhrelid FROM pg_catalog.pg_inherits JOIN target ON inhparent=target.oid
                )
                SELECT EXISTS (SELECT FROM target) AND NOT EXISTS (
                    SELECT FROM pg_catalog.pg_locks l JOIN relations r ON r.oid=l.relation
                    WHERE l.locktype='relation' AND l.pid IS DISTINCT FROM pg_backend_pid()
                      AND l.database=(SELECT oid FROM pg_catalog.pg_database WHERE datname=current_database())
                      AND (? OR NOT l.granted OR l.mode NOT IN ('AccessShareLock','RowShareLock','ShareLock')))
                """;
        Boolean idle = JdbcSavepoints.queryOptional(connection, "hp_index_pressure", () -> {
            try (var check = connection.prepareStatement(sql)) {
                check.setQueryTimeout(2);
                check.setString(1, table);
                check.setBoolean(2, exclusive);
                try (ResultSet rs = check.executeQuery()) {
                    return rs.next() && rs.getBoolean(1);
                }
            }
        }, null);
        return Boolean.TRUE.equals(idle);
    }

    /**
     * Queries the live PostgreSQL/TimescaleDB server for {@code max_locks_per_transaction},
     * {@code max_connections}, and total chunks in {@code current_schema()}, logging a clear
     * warning if lock capacity is insufficient.
     *
     * <p>Never throws on missing permissions or mocked connections; uses a {@code SAVEPOINT}
     * when {@code autoCommit == false} so diagnostic errors never poison an active transaction.
     *
     * @return the diagnostic result, or {@code null} if {@code SHOW max_locks_per_transaction} could not be read
     */
    public static LockCapacityDiagnostic checkTimescaleLockCapacity(Connection connection) {
        return checkTimescaleLockCapacity(connection, LOGGER);
    }

    static LockCapacityDiagnostic checkTimescaleLockCapacity(Connection connection, Logger logger) {
        Objects.requireNonNull(connection, "connection");
        Logger targetLogger = logger != null ? logger : LOGGER;

        Integer maxLocks = queryIntSetting(connection, "SHOW max_locks_per_transaction");
        if (maxLocks == null || maxLocks <= 0) {
            return null;
        }
        Integer maxConnections = queryIntSetting(connection, "SHOW max_connections");
        if (maxConnections == null || maxConnections <= 0) return null;
        Long chunkCount = queryChunkCount(connection);
        if (chunkCount == null) return null; // No reliable capacity estimate; never authorize maintenance.

        LockCapacityDiagnostic diagnostic = evaluateLockCapacity(maxLocks, maxConnections, chunkCount);
        if (diagnostic.insufficient()) {
            targetLogger.warning(diagnostic.toWarningMessage());
        }
        return diagnostic;
    }

    /**
     * Inspects key live PostgreSQL / TimescaleDB settings at startup ({@code jit}, {@code shared_buffers},
     * {@code max_locks_per_transaction}, and {@code timescaledb.enable_chunk_skipping} in TimescaleDB mode)
     * and logs concise actionable tuning hints using {@link PostgresTuningGenerator}.
     *
     * <p>Never throws on missing permissions or mocked connections; uses {@code SAVEPOINT} protection
     * whenever {@code autoCommit == false}.
     */
    public static StartupTuningDiagnostics checkStartupTuningDiagnostics(Connection connection, DatabaseType effectiveMode) {
        return checkStartupTuningDiagnostics(connection, effectiveMode, LOGGER);
    }

    static StartupTuningDiagnostics checkStartupTuningDiagnostics(
            Connection connection,
            DatabaseType effectiveMode,
            Logger logger) {
        return checkStartupTuningDiagnostics(connection, effectiveMode, logger, false);
    }

    static StartupTuningDiagnostics checkStartupTuningDiagnostics(Connection connection, DatabaseType effectiveMode,
            Logger logger, boolean chunkSkippingVerified) {
        return checkStartupTuningDiagnostics(connection, effectiveMode, logger, chunkSkippingVerified, null);
    }

    private record LiveTuningSettings(
            String jit,
            String rawSharedBuffers,
            Long sharedBuffersBytes,
            Integer maxLocks,
            String chunkSkipping,
            String ioMethod,
            String passwordEncryption) {
    }

    static StartupTuningDiagnostics checkStartupTuningDiagnostics(Connection connection, DatabaseType effectiveMode,
            Logger logger, boolean chunkSkippingVerified, DatabaseCapabilities capabilities) {
        Objects.requireNonNull(connection, "connection");
        DatabaseType resolvedMode = (effectiveMode != null && effectiveMode.isPostgreSQL())
                ? effectiveMode
                : DatabaseType.POSTGRESQL;
        Logger targetLogger = logger != null ? logger : LOGGER;

        LiveTuningSettings live = readLiveTuningSettings(connection, resolvedMode);
        PostgresTuningGenerator.TuningRecommendation rec = computeStartupRecommendation(
                live.sharedBuffersBytes(), resolvedMode, capabilities);
        logTimescaleCompatibilityWarning(capabilities, targetLogger);

        List<String> immutableHints = collectStartupTuningHints(resolvedMode, live, rec, capabilities);
        if (!immutableHints.isEmpty()) {
            targetLogger.warning("PostgreSQL startup tuning hints: " + String.join("; ", immutableHints)
                    + ". " + rec.toConciseStartupHint(chunkSkippingVerified));
        }
        return new StartupTuningDiagnostics(
                resolvedMode,
                live.jit(),
                live.chunkSkipping(),
                live.maxLocks(),
                live.sharedBuffersBytes(),
                rec,
                immutableHints);
    }

    private static LiveTuningSettings readLiveTuningSettings(Connection connection, DatabaseType resolvedMode) {
        // Include PG 18+ AIO/vacuum/auth GUCs in the same pg_settings lookup:
        // PG 17 cleanly omits unknown names with zero extra round-trips and zero errors.
        String names = "'jit','shared_buffers','max_locks_per_transaction','io_method','password_encryption'";
        if (resolvedMode.isTimescaleDB()) {
            names += ",'timescaledb.enable_chunk_skipping'";
        }
        Map<String, String> settings = querySettingsBatch(connection, names);
        String jit = resolveStringSetting(connection, settings, "jit", "SHOW jit");
        String rawSharedBuffers = resolveStringSetting(connection, settings, "shared_buffers", "SHOW shared_buffers");
        Long sharedBuffersBytes = PostgresTuningGenerator.parsePostgresSizeBytes(rawSharedBuffers);
        Integer maxLocks = resolveIntSetting(
                connection, settings, "max_locks_per_transaction", "SHOW max_locks_per_transaction");
        String chunkSkipping = resolvedMode.isTimescaleDB()
                ? resolveStringSetting(
                        connection, settings, "timescaledb.enable_chunk_skipping", "SHOW timescaledb.enable_chunk_skipping")
                : null;
        String ioMethod = settings != null ? settings.get("io_method") : null;
        String passwordEncryption = settings != null ? settings.get("password_encryption") : null;
        return new LiveTuningSettings(
                jit, rawSharedBuffers, sharedBuffersBytes, maxLocks, chunkSkipping, ioMethod, passwordEncryption);
    }

    private static String resolveStringSetting(
            Connection connection,
            Map<String, String> settings,
            String key,
            String fallbackShowSql) {
        return settings != null ? settings.get(key) : queryStringSetting(connection, fallbackShowSql);
    }

    private static Integer resolveIntSetting(
            Connection connection,
            Map<String, String> settings,
            String key,
            String fallbackShowSql) {
        return settings != null ? parseOptionalInt(settings.get(key)) : queryIntSetting(connection, fallbackShowSql);
    }

    private static PostgresTuningGenerator.TuningRecommendation computeStartupRecommendation(
            Long sharedBuffersBytes,
            DatabaseType resolvedMode,
            DatabaseCapabilities capabilities) {
        long estimatedBudgetBytes = (sharedBuffersBytes != null && sharedBuffersBytes >= 512L * PostgresTuningGenerator.MIB)
                ? Math.max(4L * PostgresTuningGenerator.GIB, sharedBuffersBytes * 3L)
                : 4L * PostgresTuningGenerator.GIB;
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        return capabilities != null
                ? PostgresTuningGenerator.compute(estimatedBudgetBytes, cores, capabilities)
                : PostgresTuningGenerator.compute(estimatedBudgetBytes, cores, resolvedMode);
    }

    private static void logTimescaleCompatibilityWarning(DatabaseCapabilities capabilities, Logger targetLogger) {
        if (capabilities == null) {
            return;
        }
        String tsCompatWarning = capabilities.postgresProfile().timescaleCompatibilityWarning();
        if (tsCompatWarning != null && !tsCompatWarning.isBlank()) {
            targetLogger.warning(tsCompatWarning);
        }
    }

    private static List<String> collectStartupTuningHints(
            DatabaseType resolvedMode,
            LiveTuningSettings live,
            PostgresTuningGenerator.TuningRecommendation rec,
            DatabaseCapabilities capabilities) {
        List<String> hints = new ArrayList<>(5);
        if (matchesSettingValue(live.jit(), "on")) {
            hints.add("jit = on for this session (HyperProtect lookup connections already set jit = off)");
        }
        if (resolvedMode.isTimescaleDB() && matchesSettingValue(live.chunkSkipping(), "off")) {
            hints.add("timescaledb.enable_chunk_skipping = off by default (plugin sessions use the startup verification result; check missing statistics before enabling it for other clients)");
        }
        if (live.sharedBuffersBytes() != null && live.sharedBuffersBytes() < MIN_RECOMMENDED_SHARED_BUFFERS_BYTES) {
            hints.add("shared_buffers = " + live.rawSharedBuffers().trim()
                    + " is low (recommended >= " + PostgresTuningGenerator.formatPostgresSize(rec.sharedBuffersBytes()) + ")");
        }
        if (live.maxLocks() != null && live.maxLocks() > 0 && live.maxLocks() < MIN_SAFE_MAX_LOCKS_PER_TRANSACTION) {
            hints.add("max_locks_per_transaction = " + live.maxLocks()
                    + " (recommended >= " + rec.recommendedMaxLocksPerTransaction() + ")");
        }
        addPg18AsyncIoAndAuthHints(hints, live, capabilities);
        return List.copyOf(hints);
    }

    private static void addPg18AsyncIoAndAuthHints(
            List<String> hints,
            LiveTuningSettings live,
            DatabaseCapabilities capabilities) {
        if (capabilities == null || !capabilities.supportsAsyncIo()) {
            return;
        }
        if (matchesSettingValue(live.ioMethod(), "sync")) {
            hints.add("io_method = sync disables PostgreSQL 18+ asynchronous I/O (recommended io_method = 'worker' or 'io_uring' on Linux in postgresql.conf)");
        }
        if (matchesSettingValue(live.passwordEncryption(), "md5")) {
            hints.add("password_encryption = md5 is deprecated in PostgreSQL 18 (migrate to scram-sha-256)");
        }
    }

    private static boolean matchesSettingValue(String rawValue, String expected) {
        return rawValue != null && expected.equalsIgnoreCase(rawValue.trim());
    }

    /**
     * Builds a version-safe {@code pg_catalog.pg_stat_io} aggregate query:
     * uses {@code read_bytes}, {@code write_bytes}, and {@code extend_bytes} on PostgreSQL &ge; 18
     * (where {@code op_bytes} was removed), and {@code op_bytes}-scaled counts on PostgreSQL &le; 17.
     */
    public static String buildPgStatIoQuery(DatabaseCapabilities capabilities) {
        boolean bytes = capabilities != null && capabilities.usesPgStatIoByteColumns();
        String sizes = bytes
                ? "COALESCE(SUM(read_bytes), 0)::bigint, COALESCE(SUM(write_bytes), 0)::bigint, COALESCE(SUM(extend_bytes), 0)::bigint "
                : "COALESCE(SUM(reads * op_bytes), 0)::bigint, COALESCE(SUM(writes * op_bytes), 0)::bigint, COALESCE(SUM(extends * op_bytes), 0)::bigint ";
        return "SELECT COALESCE(SUM(reads), 0)::bigint, COALESCE(SUM(writes), 0)::bigint, "
                + "COALESCE(SUM(extends), 0)::bigint, COALESCE(SUM(hits), 0)::bigint, COALESCE(SUM(evictions), 0)::bigint, "
                + sizes + "FROM pg_catalog.pg_stat_io";
    }

    /**
     * Reads a version-safe aggregate I/O snapshot from {@code pg_catalog.pg_stat_io}.
     * Savepoint-protected and never throws on missing privileges, older PG versions, or mock connections.
     *
     * @return aggregate I/O statistics, or {@code null} when unreadable
     */
    public static PgStatIoSummary readPgStatIoSummary(Connection connection, DatabaseCapabilities capabilities) {
        if (connection == null) {
            return null;
        }
        boolean usesByteCols = capabilities != null && capabilities.usesPgStatIoByteColumns();
        String sql = buildPgStatIoQuery(capabilities);
        return JdbcSavepoints.queryOptional(connection, "hp_pg_stat_io", () -> {
            try (Statement statement = connection.createStatement()) {
                if (statement == null) {
                    return null;
                }
                try (ResultSet rs = statement.executeQuery(sql)) {
                    if (rs != null && rs.next()) {
                        return new PgStatIoSummary(
                                rs.getLong(1),
                                rs.getLong(2),
                                rs.getLong(3),
                                rs.getLong(4),
                                rs.getLong(5),
                                rs.getLong(6),
                                rs.getLong(7),
                                rs.getLong(8),
                                usesByteCols);
                    }
                }
            }
            return null;
        }, null);
    }

    /**
     * Best-effort read-only check for tables in {@code current_schema()} still using the deprecated
     * {@code hypercore} table access method (deprecated in TimescaleDB 2.21, removed in 2.22).
     * Logs an actionable advisory warning before upgrading to TimescaleDB &ge; 2.22; never emits
     * {@code SET ACCESS METHOD hypercore} and never throws on restricted permissions.
     */
    static List<String> checkDeprecatedHypercoreAccessMethod(Connection connection, String prefix, Logger logger) {
        if (connection == null) {
            return List.of();
        }
        Logger targetLogger = logger != null ? logger : LOGGER;
        String sql = "SELECT c.relname FROM pg_catalog.pg_class c "
                + "JOIN pg_catalog.pg_am a ON a.oid = c.relam "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND a.amname = 'hypercore'";
        List<String> affected = JdbcSavepoints.queryOptional(connection, "hp_check_hypercore_am", () -> {
            List<String> names = new ArrayList<>();
            try (Statement statement = connection.createStatement()) {
                if (statement == null) {
                    return names;
                }
                try (ResultSet rs = statement.executeQuery(sql)) {
                    while (rs != null && rs.next()) {
                        String relname = rs.getString(1);
                        if (relname != null && !relname.isBlank()) {
                            names.add(relname.trim());
                        }
                    }
                }
            }
            return names;
        }, List.of());
        if (!affected.isEmpty()) {
            targetLogger.warning("Detected table(s) using the deprecated 'hypercore' table access method ("
                    + String.join(", ", affected)
                    + "). TimescaleDB >= 2.22 removes the 'hypercore' access method and blocks upgrades until migrated. "
                    + "Before upgrading TimescaleDB, run: ALTER TABLE <table_name> SET ACCESS METHOD heap;");
        }
        return List.copyOf(affected);
    }

    private static Integer parseOptionalInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Map<String, String> querySettingsBatch(Connection connection, String quotedNameList) {
        // For timescaledb.enable_chunk_skipping, prefer reset_val from pg_settings so session-level
        // SET timescaledb.enable_chunk_skipping = on during schema init does not mask a server default of off.
        String valueExpression = quotedNameList.contains("'timescaledb.enable_chunk_skipping'")
                ? "CASE WHEN name = 'timescaledb.enable_chunk_skipping' THEN COALESCE(NULLIF(reset_val, ''), setting) "
                        + "ELSE current_setting(name, true) END"
                : "current_setting(name, true)";
        String sql = "SELECT name, " + valueExpression + " FROM pg_settings WHERE name = ANY (ARRAY[" + quotedNameList + "])";
        return JdbcSavepoints.queryOptional(connection, "hp_pg_settings", () -> {
            Map<String, String> result = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    result = new HashMap<>();
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String value = rs.getString(2);
                        if (name != null && value != null && !value.isBlank()) {
                            result.put(name.trim(), value.trim());
                        }
                    }
                }
            }
            return (result != null && !result.isEmpty()) ? result : null;
        }, null);
    }

    private static String queryStringSetting(Connection connection, String sql) {
        return JdbcSavepoints.queryOptional(connection, "hp_pg_show", () -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null && rs.next()) {
                    String raw = rs.getString(1);
                    if (raw != null && !raw.isBlank()) {
                        return raw.trim();
                    }
                }
            }
            return null;
        }, null);
    }

    private static Integer queryIntSetting(Connection connection, String sql) {
        String raw = queryStringSetting(connection, sql);
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw);
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long queryChunkCount(Connection connection) {
        String sql = "SELECT COUNT(*) FROM timescaledb_information.chunks WHERE hypertable_schema = current_schema()";
        return JdbcSavepoints.queryOptional(connection, "hp_ts_chunks", () -> {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                Long count = rs != null && rs.next() ? rs.getLong(1) : null;
                if (count != null && (rs.wasNull() || count < 0)) {
                    return null;
                }
                return count;
            }
        }, null);
    }
}

package top.minesunshineone.hyperprotect.database.capability;

import java.util.Objects;

import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

/**
 * Versioned PostgreSQL strategy/profile resolved from {@link DatabaseCapabilities}.
 *
 * <p>Supports PostgreSQL 17, 18, 19, 20+ without hardcoded version ceilings, encapsulating
 * DDL clause gating (such as LZ4 TOAST compression), storage parameters, AIO tuning defaults,
 * and TimescaleDB compatibility advisories.
 */
public final class PostgresVersionProfile {
    public static final String APPEND_VACUUM_PARAMS = "vacuum_truncate = false";
    public static final String MUTABLE_VACUUM_PARAMS = "vacuum_max_eager_freeze_failure_rate = 0.0";


    private final DatabaseServerVersion serverVersion;
    private final boolean lz4ToastSupported;
    private final boolean timescaleActive;
    private final PostgresSchema.TimescaleVersion timescaleVersion;

    private PostgresVersionProfile(
            DatabaseServerVersion serverVersion,
            boolean lz4ToastSupported,
            boolean timescaleActive,
            PostgresSchema.TimescaleVersion timescaleVersion) {
        this.serverVersion = serverVersion != null ? serverVersion : DatabaseServerVersion.UNKNOWN;
        this.lz4ToastSupported = lz4ToastSupported;
        this.timescaleActive = timescaleActive;
        this.timescaleVersion = timescaleVersion;
    }

    public static PostgresVersionProfile from(DatabaseCapabilities capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        return new PostgresVersionProfile(
                capabilities.serverVersion(),
                capabilities.lz4ToastSupported(),
                capabilities.isTimescaleActive(),
                capabilities.timescaleVersion());
    }

    public static PostgresVersionProfile forVersion(DatabaseServerVersion serverVersion, boolean lz4ToastSupported) {
        return new PostgresVersionProfile(serverVersion, lz4ToastSupported, false, null);
    }

    public DatabaseServerVersion serverVersion() {
        return serverVersion;
    }

    public boolean lz4ToastSupported() {
        return lz4ToastSupported;
    }

    public boolean isPg18OrNewer() {
        return serverVersion.isAtLeast(18);
    }

    public boolean isPg19OrNewer() {
        return serverVersion.isAtLeast(19);
    }

    public boolean supportsAsyncIo() {
        return isPg18OrNewer();
    }

    public boolean supportsAutoScalingIoWorkers() {
        return isPg19OrNewer();
    }

    public boolean supportsBtreeSkipScan() {
        return isPg18OrNewer();
    }

    public boolean supportsAutovacuumWorkerSlots() {
        return isPg18OrNewer();
    }

    public boolean supportsParallelAutovacuum() {
        return isPg19OrNewer();
    }

    public boolean supportsNativeRepack() {
        return isPg19OrNewer();
    }

    /**
     * Always {@code false}: native {@code ALTER TABLE ... MERGE/SPLIT PARTITIONS} was reverted
     * before PostgreSQL 19.0 GA and is not assumed on PG 19+.
     */
    public boolean supportsNativePartitionMergeSplit() {
        return false;
    }

    public boolean vacuumTruncateSupported() {
        return isPg18OrNewer();
    }

    public boolean supportsEagerFreezeRate() {
        return isPg18OrNewer();
    }

    /**
     * Returns the {@code BYTEA} column type clause for this server build.
     */
    public String byteaColumnType() {
        return byteaColumnType(lz4ToastSupported);
    }

    /**
     * Returns {@code "BYTEA COMPRESSION lz4"} when the server supports LZ4 TOAST compression,
     * otherwise portable {@code "BYTEA"} (falling back to default {@code pglz}).
     */
    public static String byteaColumnType(boolean lz4ToastSupported) {
        return lz4ToastSupported ? "BYTEA COMPRESSION lz4" : "BYTEA";
    }

    /**
     * Returns append-only event table storage parameters.
     *
     * <p>Preserves {@link PostgresSchema#APPEND_ONLY_STORAGE_PARAMS} on PostgreSQL &lt;= 17
     * and unknown versions; callers wanting PG 18+ {@code vacuum_truncate = false} can pass
     * {@code true} to {@link #appendOnlyStorageParams(boolean)}.
     */
    public String appendOnlyStorageParams() {
        return appendOnlyStorageParams(false);
    }

    public String appendOnlyStorageParams(boolean includePg18VacuumTruncate) {
        if (includePg18VacuumTruncate && vacuumTruncateSupported()) {
            return PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ", " + APPEND_VACUUM_PARAMS;
        }
        return PostgresSchema.APPEND_ONLY_STORAGE_PARAMS;
    }

    /**
     * Returns storage parameters for mutable OLTP tables ({@code rollback_state}, {@code entity_spawn}).
     */
    public String mutableOltpStorageParams() {
        return mutableOltpStorageParams(false);
    }

    /**
     * Returns storage parameters for mutable OLTP tables, optionally adding PostgreSQL 18+
     * {@code vacuum_max_eager_freeze_failure_rate = 0.0} to avoid wasted eager-freeze scans on
     * high-churn mutable rows.
     */
    public String mutableOltpStorageParams(boolean includePg18EagerFreeze) {
        if (includePg18EagerFreeze && supportsEagerFreezeRate()) {
            return PostgresSchema.MUTABLE_OLTP_STORAGE_PARAMS + ", " + MUTABLE_VACUUM_PARAMS;
        }
        return PostgresSchema.MUTABLE_OLTP_STORAGE_PARAMS;
    }

    /**
     * Returns the recommended advisory {@code autovacuum_max_parallel_workers} setting on
     * PostgreSQL 19+, or {@code 0} on PostgreSQL &lt;= 18.
     */
    public int recommendedAutovacuumParallelWorkers(int dbCores) {
        if (!supportsParallelAutovacuum()) {
            return 0;
        }
        int safeCores = Math.max(1, dbCores);
        return Math.max(2, Math.min(8, safeCores / 2));
    }

    public int defaultEffectiveIoConcurrency() {
        return isPg18OrNewer() ? 16 : 1;
    }

    public int defaultMaintenanceIoConcurrency() {
        return isPg18OrNewer() ? 16 : 10;
    }

    /**
     * Returns the recommended advisory {@code io_workers} setting for PostgreSQL 18's
     * {@code io_method = worker} ({@code clamp(dbCores / 2, 3, 16)}).
     *
     * <p>Returns {@code 0} on PostgreSQL &lt;= 17 (not applicable) and on PostgreSQL 19+
     * (where the worker pool scales between {@code io_min_workers} and {@code io_max_workers}).
     */
    public int recommendedIoWorkers(int dbCores) {
        if (!isPg18OrNewer() || isPg19OrNewer()) {
            return 0;
        }
        int safeCores = Math.max(1, dbCores);
        return Math.max(3, Math.min(16, safeCores / 2));
    }

    /**
     * Returns the advisory {@code io_method} value for PG 18+ ({@code "worker"}), or {@code null} on PG &lt;= 17.
     */
    public String recommendedIoMethod() {
        return isPg18OrNewer() ? "worker" : null;
    }

    public String timescaleCompatibilityWarning() {
        return timescaleActive ? TimescaleVersionProfile.compatibilityWarning(serverVersion, timescaleVersion) : null;
    }

    public String displayLabel() {
        return serverVersion.isKnown() ? ("PostgreSQL " + serverVersion.major()) : "PostgreSQL";
    }
}

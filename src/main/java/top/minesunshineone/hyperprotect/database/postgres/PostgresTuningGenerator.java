package top.minesunshineone.hyperprotect.database.postgres;

import java.util.Locale;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.config.MemoryPolicy;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseServerVersion;
import top.minesunshineone.hyperprotect.database.capability.PostgresVersionProfile;

/**
 * Proportional, self-adapting memory and concurrency configuration generator for PostgreSQL 17/18/19+,
 * TimescaleDB 2.17–2.32+, and HyperProtect's JVM-side caches/queues.
 *
 * <p>All values are derived via percentage/ratio formulas with explicit {@code clamp(val, min, max)}
 * guardrails — never hardcoded to a single machine size. All cluster-level parameters (including
 * PostgreSQL 18+ AIO GUCs) are advisory hints only and are never auto-executed via {@code ALTER SYSTEM}.
 */
public final class PostgresTuningGenerator {

    public static final long MIB = 1024L * 1024L;
    public static final long GIB = 1024L * MIB;

    public static final int DEFAULT_WRITE_POOL_SIZE = 4;
    public static final int DEFAULT_READ_POOL_SIZE = 16;
    public static final int DEFAULT_CONNECTION_RESERVE = 15;

    private static final long MIN_WORK_MEM = 8L * MIB;
    private static final long MAX_WORK_MEM = 64L * MIB;
    private static final long MIN_MAINTENANCE_WORK_MEM = 256L * MIB;
    private static final long MAX_MAINTENANCE_WORK_MEM = 2L * GIB;
    private static final long MIN_MAX_WAL_SIZE = 2L * GIB;
    private static final long MAX_MAX_WAL_SIZE = 16L * GIB;
    private static final int MIN_CACHED_CHUNKS = 32;
    private static final int MAX_CACHED_CHUNKS = 512;
    private static final int MAX_OPEN_CHUNKS_CAP = 16;

    public record TuningRecommendation(
            long memoryBudgetBytes,
            int dbCores,
            DatabaseType backendMode,
            long sharedBuffersBytes,
            long effectiveCacheSizeBytes,
            long workMemBytes,
            long maintenanceWorkMemBytes,
            int maxConnections,
            int maxCachedChunksPerHypertable,
            int maxOpenChunksPerInsert,
            int maxParallelWorkersPerGather,
            long recommendedHotWindowSeconds,
            String recommendedHotWindowLabel,
            PostgresVersionProfile versionProfile) {

        public TuningRecommendation {
            versionProfile = versionProfile != null
                    ? versionProfile
                    : PostgresVersionProfile.forVersion(DatabaseServerVersion.UNKNOWN, true);
        }

        public TuningRecommendation(
                long memoryBudgetBytes,
                int dbCores,
                DatabaseType backendMode,
                long sharedBuffersBytes,
                long effectiveCacheSizeBytes,
                long workMemBytes,
                long maintenanceWorkMemBytes,
                int maxConnections,
                int maxCachedChunksPerHypertable,
                int maxOpenChunksPerInsert,
                int maxParallelWorkersPerGather,
                long recommendedHotWindowSeconds,
                String recommendedHotWindowLabel) {
            this(memoryBudgetBytes, dbCores, backendMode, sharedBuffersBytes, effectiveCacheSizeBytes,
                    workMemBytes, maintenanceWorkMemBytes, maxConnections, maxCachedChunksPerHypertable,
                    maxOpenChunksPerInsert, maxParallelWorkersPerGather, recommendedHotWindowSeconds,
                    recommendedHotWindowLabel, PostgresVersionProfile.forVersion(DatabaseServerVersion.UNKNOWN, true));
        }

        public int recommendedMaxLocksPerTransaction() {
            return backendMode.isTimescaleDB()
                    ? PostgresMaintenance.DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION
                    : PostgresMaintenance.MIN_SAFE_MAX_LOCKS_PER_TRANSACTION;
        }

        public long recommendedMaxWalSizeBytes() {
            return roundToMiB(clampLong(memoryBudgetBytes / 4L, MIN_MAX_WAL_SIZE, MAX_MAX_WAL_SIZE));
        }

        public int recommendedAutovacuumWorkerSlots() {
            return clampInt(Math.max(16, dbCores), 16, 32);
        }

        public int recommendedIoWorkers() {
            return versionProfile.recommendedIoWorkers(dbCores);
        }

        private String modeDisplayLabel() {
            String pgLabel = versionProfile.displayLabel();
            if (backendMode.isTimescaleDB()) {
                return pgLabel + " + TimescaleDB";
            }
            return versionProfile.serverVersion().isKnown() ? pgLabel : backendMode.getDisplayName();
        }

        public String toConciseStartupHint() {
            return toConciseStartupHint(true);
        }

        String toConciseStartupHint(boolean chunkSkippingVerified) {
            StringBuilder hint = new StringBuilder(256);
            hint.append("Recommended postgresql.conf baseline (")
                    .append(modeDisplayLabel()).append("): ")
                    .append("shared_buffers=").append(formatPostgresSize(sharedBuffersBytes))
                    .append(", max_locks_per_transaction=").append(recommendedMaxLocksPerTransaction())
                    .append(", max_wal_size=").append(formatPostgresSize(recommendedMaxWalSizeBytes()))
                    .append(", autovacuum_vacuum_insert_scale_factor=0.02");
            if (versionProfile.isPg18OrNewer()) {
                hint.append(", io_method=worker");
                int ioWorkers = recommendedIoWorkers();
                if (ioWorkers > 0) {
                    hint.append(", io_workers=").append(ioWorkers);
                }
            }
            if (backendMode.isTimescaleDB() && chunkSkippingVerified) {
                hint.append(", timescaledb.enable_chunk_skipping=on");
            }
            return hint.toString();
        }

        public String toPostgresqlConfSnippet() {
            StringBuilder conf = new StringBuilder(1600);
            conf.append("# HyperProtect Auto-Generated PostgreSQL Configuration\n");
            conf.append("# Mode: ").append(modeDisplayLabel())
                    .append(" | Budget: ").append(formatPostgresSize(memoryBudgetBytes))
                    .append(" | CPU Cores: ").append(dbCores).append('\n');
            conf.append("shared_buffers = ").append(formatPostgresSize(sharedBuffersBytes)).append('\n');
            conf.append("effective_cache_size = ").append(formatPostgresSize(effectiveCacheSizeBytes)).append('\n');
            conf.append("work_mem = ").append(formatPostgresSize(workMemBytes)).append('\n');
            conf.append("maintenance_work_mem = ").append(formatPostgresSize(maintenanceWorkMemBytes)).append('\n');
            conf.append("max_connections = ").append(maxConnections).append('\n');
            conf.append("max_locks_per_transaction = ").append(recommendedMaxLocksPerTransaction()).append('\n');
            conf.append("max_parallel_workers_per_gather = ").append(maxParallelWorkersPerGather).append('\n');
            conf.append("# HyperProtect sets jit = off and plan_cache_mode = 'force_custom_plan' on lookup connections.\n");
            conf.append("max_wal_size = ").append(formatPostgresSize(recommendedMaxWalSizeBytes())).append('\n');
            conf.append("autovacuum_vacuum_insert_scale_factor = 0.02\n");
            conf.append("autovacuum_vacuum_insert_threshold = 10000\n");
            conf.append("# default_toast_compression = 'lz4'  # only for LZ4-enabled server builds\n");
            conf.append("wal_compression = on  # portable pglz; lz4 requires an LZ4-enabled server build\n");
            conf.append("# random_page_cost = 1.1  # only for measured low random I/O cost\n");
            conf.append("# effective_io_concurrency = 200  # benchmark SSD latency and concurrency before increasing the server default\n");
            conf.append("checkpoint_completion_target = 0.9\n");
            if (versionProfile.isPg18OrNewer()) {
                conf.append("# PostgreSQL 18+ Asynchronous I/O & Vacuum tuning (advisory; restart required for postmaster GUCs)\n");
                conf.append("io_method = 'worker'  # portable default; consider 'io_uring' on modern Linux built with --with-liburing\n");
                if (versionProfile.supportsAutoScalingIoWorkers()) {
                    conf.append("# PostgreSQL 19+ auto-scales between io_min_workers and io_max_workers; omit the old io_workers setting\n");
                }
                else {
                    conf.append("io_workers = ").append(recommendedIoWorkers()).append('\n');
                }
                conf.append("io_max_combine_limit = '256kB'\n");
                conf.append("maintenance_io_concurrency = 32  # PG 18+ default is 16\n");
                conf.append("autovacuum_worker_slots = ").append(recommendedAutovacuumWorkerSlots()).append('\n');
                conf.append("# vacuum_truncate = off  # PG 18+ avoids ACCESS EXCLUSIVE tail-truncation locks on busy tables\n");
                conf.append("# Auth note: MD5 passwords are deprecated in PG 18+ (warned on login in PG 19); use scram-sha-256.\n");
                conf.append("# Upgrade note: REINDEX affected pg_trgm indexes after collation changes or pg_upgrade to 19 with differing non-libc character classification.\n");
            }
            if (versionProfile.isPg19OrNewer()) {
                conf.append("# PostgreSQL 19+ Maintenance & Autovacuum notes (advisory)\n");
                conf.append("# autovacuum_max_parallel_workers = ")
                        .append(versionProfile.recommendedAutovacuumParallelWorkers(dbCores))
                        .append("  # PG 19+ parallel autovacuum on large tables/indexes\n");
                conf.append("# Online bloat compaction (PG 19+): REPACK (CONCURRENTLY) <table>; is available for mutable heap tables.\n");
                conf.append("# Partition note (PG 19+): native MERGE/SPLIT PARTITIONS was reverted before PG 19.0 GA; continue using standard range partitions or TimescaleDB merge_chunks.\n");
            }
            conf.append("# HyperProtect write connections already use asynchronous commit by default.\n");
            conf.append("# Set postgres-async-commit: false in HyperProtect to inherit the server commit policy.\n");
            if (backendMode.isTimescaleDB()) {
                conf.append("# shared_preload_libraries = 'timescaledb'  # append to existing libraries; do not replace them\n");
                conf.append("# timescaledb.enable_chunk_skipping = on  # only after verifying all writers and existing chunk statistics\n");
                conf.append("timescaledb.max_cached_chunks_per_hypertable = ").append(maxCachedChunksPerHypertable).append('\n');
                conf.append("timescaledb.max_open_chunks_per_insert = ").append(maxOpenChunksPerInsert).append('\n');
                conf.append("# timescaledb.max_background_workers = 16  # ensure >= 1 + num_dbs + concurrent jobs (restart required)\n");
            }
            conf.append("# Recommended uncompressed hot window: ").append(recommendedHotWindowLabel)
                    .append(" (compress_after => ").append(recommendedHotWindowSeconds).append("s)\n");
            return conf.toString();
        }
    }

    public record PluginMemoryBudget(
            long jvmMaxHeapBytes,
            long queueMemoryBytes,
            long cacheMemoryBytes,
            long dedupCacheBytes,
            int rollbackMaxInflightRows) {
    }

    private PostgresTuningGenerator() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Derives a PostgreSQL memory budget as a fraction of host RAM (clamped to >= 512 MB).
     */
    public static long deriveMemoryBudgetBytes(long totalHostMemoryBytes, double budgetFraction) {
        if (totalHostMemoryBytes <= 0L) {
            throw new IllegalArgumentException("totalHostMemoryBytes must be positive");
        }
        if (budgetFraction <= 0.0d || budgetFraction > 1.0d) {
            throw new IllegalArgumentException("budgetFraction must be in (0, 1]");
        }
        return Math.max(512L * MIB, (long) (totalHostMemoryBytes * budgetFraction));
    }

    /**
     * Computes a proportional PostgreSQL / TimescaleDB tuning profile for the given memory budget {@code M}
     * (in bytes) and CPU core count.
     */
    public static TuningRecommendation compute(long memoryBudgetBytes, int dbCores, DatabaseType backendMode) {
        return compute(memoryBudgetBytes, dbCores, DEFAULT_WRITE_POOL_SIZE, DEFAULT_READ_POOL_SIZE, backendMode, null);
    }

    public static TuningRecommendation compute(long memoryBudgetBytes, int dbCores, DatabaseCapabilities capabilities) {
        DatabaseType mode = capabilities != null ? capabilities.effectiveType() : DatabaseType.POSTGRESQL_TIMESCALEDB;
        PostgresVersionProfile profile = capabilities != null ? capabilities.postgresProfile() : null;
        return compute(memoryBudgetBytes, dbCores, DEFAULT_WRITE_POOL_SIZE, DEFAULT_READ_POOL_SIZE, mode, profile);
    }

    public static TuningRecommendation compute(
            long memoryBudgetBytes,
            int dbCores,
            int writePoolSize,
            int readPoolSize,
            DatabaseType backendMode) {
        return compute(memoryBudgetBytes, dbCores, writePoolSize, readPoolSize, backendMode, null);
    }

    public static TuningRecommendation compute(
            long memoryBudgetBytes,
            int dbCores,
            int writePoolSize,
            int readPoolSize,
            DatabaseCapabilities capabilities) {
        DatabaseType mode = capabilities != null ? capabilities.effectiveType() : DatabaseType.POSTGRESQL_TIMESCALEDB;
        PostgresVersionProfile profile = capabilities != null ? capabilities.postgresProfile() : null;
        return compute(memoryBudgetBytes, dbCores, writePoolSize, readPoolSize, mode, profile);
    }

    public static TuningRecommendation compute(
            long memoryBudgetBytes,
            int dbCores,
            int writePoolSize,
            int readPoolSize,
            DatabaseType backendMode,
            PostgresVersionProfile versionProfile) {
        if (memoryBudgetBytes < 256L * MIB) {
            throw new IllegalArgumentException("memoryBudgetBytes must be at least 256MB");
        }
        int safeCores = Math.max(1, dbCores);
        int safeWritePool = Math.max(1, writePoolSize);
        int safeReadPool = Math.max(1, readPoolSize);
        DatabaseType resolvedMode = (backendMode != null && backendMode.isPostgreSQL())
                ? backendMode
                : DatabaseType.POSTGRESQL_TIMESCALEDB;
        PostgresVersionProfile resolvedProfile = versionProfile != null
                ? versionProfile
                : PostgresVersionProfile.forVersion(DatabaseServerVersion.UNKNOWN, true);

        long sharedBuffers = roundToMiB((long) (memoryBudgetBytes * 0.32d));
        long effectiveCacheSize = roundToMiB((long) (memoryBudgetBytes * 0.78d));
        long workMem = roundToMiB(clampLong(memoryBudgetBytes / 512L, MIN_WORK_MEM, MAX_WORK_MEM));
        long minMaintenanceWorkMem = Math.min(MIN_MAINTENANCE_WORK_MEM, Math.max(32L * MIB, memoryBudgetBytes / 4L));
        long maintenanceWorkMem = roundToMiB(clampLong(memoryBudgetBytes / 16L, minMaintenanceWorkMem, MAX_MAINTENANCE_WORK_MEM));

        int maxConnections = safeWritePool + safeReadPool + DEFAULT_CONNECTION_RESERVE;

        double memoryGiB = (double) memoryBudgetBytes / (double) GIB;
        int cachedChunks = clampInt((int) Math.round(memoryGiB * 8.0d), MIN_CACHED_CHUNKS, MAX_CACHED_CHUNKS);
        int openChunks = Math.max(1, Math.min(MAX_OPEN_CHUNKS_CAP, cachedChunks / 4));
        int parallelWorkersPerGather = clampInt(safeCores / 4, 1, 4);

        long hotWindowSeconds;
        String hotWindowLabel;
        if (memoryBudgetBytes >= 16L * GIB) {
            hotWindowSeconds = 86_400L; // 24h
            hotWindowLabel = "24h";
        }
        else if (memoryBudgetBytes >= 12L * GIB) {
            hotWindowSeconds = 64_800L; // 18h (12h-24h range)
            hotWindowLabel = "12h-24h";
        }
        else {
            hotWindowSeconds = 43_200L; // 12h
            hotWindowLabel = "12h";
        }

        return new TuningRecommendation(
                memoryBudgetBytes,
                safeCores,
                resolvedMode,
                sharedBuffers,
                effectiveCacheSize,
                workMem,
                maintenanceWorkMem,
                maxConnections,
                cachedChunks,
                openChunks,
                parallelWorkersPerGather,
                hotWindowSeconds,
                hotWindowLabel,
                resolvedProfile);
    }

    /**
     * Computes proportional JVM-side plugin memory budgets based on {@code jvmMaxHeapBytes}
     * ({@code Runtime.getRuntime().maxMemory()}).
     */
    public static PluginMemoryBudget computePluginMemoryBudget(long jvmMaxHeapBytes) {
        long heap = Math.max(256L * MIB, jvmMaxHeapBytes);
        MemoryPolicy policy = MemoryPolicy.AUTO;
        return new PluginMemoryBudget(heap, policy.queue().bytes(heap), policy.cache().bytes(heap),
                policy.dedup().bytes(heap), 10_000);
    }

    public static PluginMemoryBudget computePluginMemoryBudget(
            long jvmMaxHeapBytes,
            double queuePercent,
            long queueMinMb,
            long queueMaxMb,
            double cachePercent,
            long cacheMinMb,
            long cacheMaxMb,
            int rollbackMaxInflightRows) {
        long safeHeap = Math.max(256L * MIB, jvmMaxHeapBytes);
        long queueBytes = clampLong((long) (safeHeap * (queuePercent / 100.0d)), queueMinMb * MIB, queueMaxMb * MIB);
        long cacheBytes = clampLong((long) (safeHeap * (cachePercent / 100.0d)), cacheMinMb * MIB, cacheMaxMb * MIB);
        long dedupBytes = DeduplicationStore.computeProportionalCacheBytes(safeHeap);
        return new PluginMemoryBudget(safeHeap, queueBytes, cacheBytes, dedupBytes, Math.max(1000, rollbackMaxInflightRows));
    }

    /**
     * Formats byte sizes in PostgreSQL {@code postgresql.conf} unit syntax ({@code MB} or {@code GB}).
     */
    public static String formatPostgresSize(long bytes) {
        long mib = Math.max(1L, bytes / MIB);
        if (mib >= 1024L && mib % 1024L == 0L) {
            return (mib / 1024L) + "GB";
        }
        return String.format(Locale.ROOT, "%dMB", mib);
    }

    /**
     * Parses PostgreSQL {@code SHOW} memory size values (e.g. {@code "128MB"}, {@code "4GB"}, {@code "16384kB"},
     * {@code "1TB"}, {@code "8192B"}) into bytes. Returns {@code null} when null, blank, or unparseable.
     */
    public static Long parsePostgresSizeBytes(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int split = 0;
        while (split < trimmed.length() && (Character.isDigit(trimmed.charAt(split)) || trimmed.charAt(split) == '.')) {
            split++;
        }
        if (split == 0) {
            return null;
        }
        try {
            double value = Double.parseDouble(trimmed.substring(0, split));
            if (value < 0.0d || Double.isNaN(value) || Double.isInfinite(value)) {
                return null;
            }
            String unit = trimmed.substring(split).trim().toLowerCase(Locale.ROOT);
            long multiplier = switch (unit) {
                case "", "b" -> 1L;
                case "kb", "k" -> 1024L;
                case "mb", "m" -> MIB;
                case "gb", "g" -> GIB;
                case "tb", "t" -> 1024L * GIB;
                default -> -1L;
            };
            if (multiplier < 0L) {
                return null;
            }
            return (long) (value * multiplier);
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static long roundToMiB(long bytes) {
        return Math.max(MIB, ((bytes + (MIB / 2L)) / MIB) * MIB);
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}

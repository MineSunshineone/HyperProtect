package top.minesunshineone.hyperprotect.database.capability;

import java.util.Set;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

/**
 * Immutable snapshot of detected runtime database engine, server version, extensions,
 * and version-gated feature capabilities.
 *
 * <p>Acts as the single source of truth for PostgreSQL (17/18/19/20+), TimescaleDB
 * (2.17–2.32+), MySQL (8.0/8.4/9.x+), and MariaDB (10.x/11.x+) feature gating.
 */
public record DatabaseCapabilities(
        DatabaseType configuredType, DatabaseType effectiveType, DatabaseVendor vendor,
        DatabaseServerVersion serverVersion, boolean lz4ToastSupported,
        boolean pgTrgmAvailable, String pgTrgmSchema, boolean timescaleAvailable,
        PostgresSchema.TimescaleVersion timescaleVersion, String timescaleSchema, Set<String> mysqlSessionVariables) {

    public DatabaseCapabilities {
        if (effectiveType == null) effectiveType = configuredType;
        if (vendor == null) vendor = DatabaseVendor.fromDatabaseType(effectiveType);
        if (serverVersion == null) serverVersion = DatabaseServerVersion.UNKNOWN;
        pgTrgmSchema = normalizeSchema(pgTrgmSchema);
        timescaleSchema = normalizeSchema(timescaleSchema);
        if (mysqlSessionVariables != null) mysqlSessionVariables = Set.copyOf(mysqlSessionVariables);
    }

    public static Builder builder(DatabaseType configuredType) {
        return new Builder(configuredType);
    }

    public Builder toBuilder() {
        return new Builder(configuredType)
                .effectiveType(effectiveType)
                .vendor(vendor)
                .serverVersion(serverVersion)
                .lz4ToastSupported(lz4ToastSupported)
                .pgTrgmAvailable(pgTrgmAvailable)
                .pgTrgmSchema(pgTrgmSchema)
                .timescaleAvailable(timescaleAvailable)
                .timescaleVersion(timescaleVersion)
                .timescaleSchema(timescaleSchema)
                .mysqlSessionVariables(mysqlSessionVariables);
    }

    /**
     * Conservative fallback capability snapshot when a live database connection cannot be probed.
     */
    public static DatabaseCapabilities forFallback(DatabaseType type) {
        return builder(type).build();
    }

    public boolean isPostgreSQL() {
        return vendor == DatabaseVendor.POSTGRESQL;
    }

    public boolean isTimescaleActive() {
        return isPostgreSQL()
                && effectiveType == DatabaseType.POSTGRESQL_TIMESCALEDB
                && timescaleAvailable;
    }

    // ---- PostgreSQL 18+ capabilities ----

    public boolean supportsAsyncIo() {
        return isPostgreSQL() && postgresProfile().supportsAsyncIo();
    }

    public boolean supportsBtreeSkipScan() {
        return isPostgreSQL() && postgresProfile().supportsBtreeSkipScan();
    }

    public boolean supportsVirtualGeneratedColumns() {
        return isPostgreSQL() && postgresProfile().isPg18OrNewer();
    }

    public boolean supportsReturningOldNew() {
        return isPostgreSQL() && postgresProfile().isPg18OrNewer();
    }

    public boolean supportsVacuumTruncateGuc() {
        return isPostgreSQL() && postgresProfile().vacuumTruncateSupported();
    }

    public boolean supportsAutovacuumWorkerSlots() {
        return isPostgreSQL() && postgresProfile().supportsAutovacuumWorkerSlots();
    }

    public boolean supportsEagerFreezeRate() {
        return isPostgreSQL() && postgresProfile().supportsEagerFreezeRate();
    }

    public boolean usesPgStatIoByteColumns() {
        return isPostgreSQL() && postgresProfile().isPg18OrNewer();
    }

    // ---- PostgreSQL 19+ capabilities ----

    public boolean supportsNativeRepack() {
        return isPostgreSQL() && postgresProfile().supportsNativeRepack();
    }

    public boolean supportsAutoScalingIoWorkers() {
        return isPostgreSQL() && postgresProfile().supportsAutoScalingIoWorkers();
    }

    public boolean supportsParallelAutovacuum() {
        return isPostgreSQL() && postgresProfile().supportsParallelAutovacuum();
    }

    // ---- TimescaleDB SemVer-gated capabilities ----

    public boolean supportsChunkSkipping() {
        return timescaleProfile().supportsChunkSkipping();
    }

    public boolean supportsCompressedIndexDdl() {
        return timescaleProfile().supportsCompressedIndexDdl();
    }

    public boolean supportsColumnstoreSyntax() {
        return timescaleProfile().supportsColumnstoreSyntax();
    }

    public boolean supportsSparseIndex() {
        return timescaleProfile().supportsSparseIndex();
    }

    public boolean supportsPg18Timescale() {
        return timescaleProfile().supportsPg18();
    }

    public boolean supportsColumnstoreRecompress() {
        return timescaleProfile().supportsColumnstoreRecompress();
    }

    public boolean supportsCompositeBloom() {
        return timescaleProfile().supportsCompositeBloom();
    }

    public boolean supportsColdChunkMerge() {
        return timescaleProfile().supportsColdChunkMerge();
    }

    public boolean supportsColumnarIndexScanDefault() {
        return timescaleProfile().supportsColumnarIndexScanDefault();
    }

    public boolean hasRecommendedPg18TimescaleFixes() {
        return timescaleProfile().hasRecommendedPg18Fixes();
    }

    // ---- MySQL / MariaDB capabilities ----

    public boolean isMariaDb() {
        return vendor == DatabaseVendor.MARIADB;
    }

    public boolean supportsMaxExecutionTime() {
        return vendor == DatabaseVendor.MYSQL
                && (mysqlSessionVariables != null ? mysqlSessionVariables.contains("max_execution_time")
                    : !serverVersion.isKnown() || serverVersion.isAtLeast(5, 7, 8));
    }

    public boolean supportsMaxStatementTime() {
        return vendor == DatabaseVendor.MARIADB
                && (mysqlSessionVariables != null ? mysqlSessionVariables.contains("max_statement_time")
                    : !serverVersion.isKnown() || serverVersion.isAtLeast(10, 1, 1));
    }

    public boolean supportsWindowFunctions() {
        if (isPostgreSQL()) {
            return true;
        }
        return MysqlDialectProfile.supportsWindowFunctions(vendor, serverVersion);
    }

    // ---- Display & schema-qualification helpers ----

    /**
     * Returns a concise engine label including detected major (PG) or major.minor (MySQL/MariaDB)
     * version when known, e.g. {@code "PostgreSQL 18"}, {@code "PostgreSQL 19"}, {@code "MySQL 8.4"},
     * {@code "MariaDB 11.8"}, or {@code "PostgreSQL"} / {@code "MySQL"} when unknown.
     */
    public String engineDisplayName() {
        if (vendor == DatabaseVendor.POSTGRESQL) {
            return serverVersion.isKnown() ? ("PostgreSQL " + serverVersion.major()) : "PostgreSQL";
        }
        if (vendor == DatabaseVendor.MARIADB) {
            return serverVersion.isKnown() ? ("MariaDB " + serverVersion.majorMinorString()) : "MariaDB";
        }
        if (vendor == DatabaseVendor.MYSQL) {
            return serverVersion.isKnown() ? ("MySQL " + serverVersion.majorMinorString()) : "MySQL";
        }
        return effectiveType != null ? effectiveType.getDisplayName() : "Unknown";
    }

    /**
     * Returns the full engine summary including the TimescaleDB SemVer when TimescaleDB mode is active.
     */
    public String fullEngineSummary() {
        String base = engineDisplayName();
        if (isTimescaleActive()) {
            String tsVer = timescaleVersion != null ? (" " + timescaleVersion) : "";
            return base + " + TimescaleDB" + tsVer;
        }
        return base;
    }

    /**
     * Formats a safely quoted schema prefix such as {@code "public".}, or {@code ""} when schema is null/blank.
     */
    public static String extensionPrefix(String schema) {
        if (schema == null) {
            return "";
        }
        String trimmed = schema.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return "\"" + trimmed.replace("\"", "\"\"") + "\".";
    }

    public String timescaleExtensionPrefix() {
        return extensionPrefix(timescaleSchema);
    }

    public String pgTrgmOperatorClass() {
        if (!pgTrgmAvailable) {
            return null;
        }
        return extensionPrefix(pgTrgmSchema) + "gin_trgm_ops";
    }

    public PostgresVersionProfile postgresProfile() {
        return PostgresVersionProfile.from(this);
    }

    public TimescaleVersionProfile timescaleProfile() {
        return TimescaleVersionProfile.from(this);
    }

    private static String normalizeSchema(String schema) {
        if (schema == null) {
            return null;
        }
        String trimmed = schema.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Override
    public String toString() {
        return "DatabaseCapabilities{"
                + "engine=" + fullEngineSummary()
                + ", vendor=" + vendor
                + ", version=" + serverVersion
                + ", lz4=" + lz4ToastSupported
                + ", pgTrgm=" + pgTrgmAvailable
                + ", timescale=" + timescaleAvailable
                + '}';
    }

    public static final class Builder {
        private final DatabaseType configuredType;
        private DatabaseType effectiveType;
        private DatabaseVendor vendor;
        private DatabaseServerVersion serverVersion = DatabaseServerVersion.UNKNOWN;
        private boolean lz4ToastSupported;
        private boolean pgTrgmAvailable;
        private String pgTrgmSchema;
        private boolean timescaleAvailable;
        private PostgresSchema.TimescaleVersion timescaleVersion;
        private String timescaleSchema;
        private Set<String> mysqlSessionVariables;

        private Builder(DatabaseType configuredType) {
            this.configuredType = configuredType;
            this.effectiveType = configuredType;
        }

        public Builder effectiveType(DatabaseType effectiveType) {
            this.effectiveType = effectiveType;
            return this;
        }

        public Builder vendor(DatabaseVendor vendor) {
            this.vendor = vendor;
            return this;
        }

        public Builder serverVersion(DatabaseServerVersion serverVersion) {
            this.serverVersion = serverVersion == null ? DatabaseServerVersion.UNKNOWN : serverVersion;
            return this;
        }

        public Builder lz4ToastSupported(boolean lz4ToastSupported) {
            this.lz4ToastSupported = lz4ToastSupported;
            return this;
        }

        public Builder pgTrgmAvailable(boolean pgTrgmAvailable) {
            this.pgTrgmAvailable = pgTrgmAvailable;
            return this;
        }

        public Builder pgTrgmSchema(String pgTrgmSchema) {
            this.pgTrgmSchema = pgTrgmSchema;
            return this;
        }

        public Builder timescaleAvailable(boolean timescaleAvailable) {
            this.timescaleAvailable = timescaleAvailable;
            return this;
        }

        public Builder timescaleVersion(PostgresSchema.TimescaleVersion timescaleVersion) {
            this.timescaleVersion = timescaleVersion;
            return this;
        }

        public Builder timescaleSchema(String timescaleSchema) {
            this.timescaleSchema = timescaleSchema;
            return this;
        }

        public Builder mysqlSessionVariables(Set<String> variables) {
            this.mysqlSessionVariables = variables;
            return this;
        }

        public DatabaseCapabilities build() {
            return new DatabaseCapabilities(configuredType, effectiveType, vendor, serverVersion,
                    lz4ToastSupported, pgTrgmAvailable, pgTrgmSchema, timescaleAvailable, timescaleVersion, timescaleSchema, mysqlSessionVariables);
        }
    }
}

package top.minesunshineone.hyperprotect.database.capability;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

/**
 * Lightweight, read-only runtime catalog and JDBC metadata prober producing a
 * {@link DatabaseCapabilities} snapshot.
 *
 * <p>All optional catalog queries are savepoint-protected and degrade gracefully on
 * restricted permissions or unit-test mock connections without ever throwing uncaught
 * {@link SQLException}s or emitting {@code timescaledb.*} GUCs on native PostgreSQL connections.
 */
public final class DatabaseCatalogProbe {

    private static final Pattern SAFE_EXTENSION_NAME = Pattern.compile("^[a-z0-9_]{1,63}$");

    private DatabaseCatalogProbe() {
        throw new IllegalStateException("Probe utility class");
    }

    /**
     * Probes runtime vendor, server version, and backend-specific capabilities on {@code connection}.
     */
    public static DatabaseCapabilities probe(Connection connection, DatabaseType configuredType) {
        if (connection == null) {
            return DatabaseCapabilities.forFallback(configuredType);
        }
        DatabaseVendor vendor = probeVendor(connection, configuredType);
        if (vendor.isPostgreSQL()) {
            return probePostgres(connection, configuredType, configuredType);
        }
        MysqlSettings settings = vendor.isMySqlFamily() ? mysqlSettings(connection) : null;
        DatabaseServerVersion version = settings != null && settings.version().isKnown()
                ? settings.version() : probeServerVersion(connection, vendor);
        return DatabaseCapabilities.builder(configuredType)
                .effectiveType(configuredType)
                .vendor(vendor)
                .serverVersion(version)
                .mysqlSessionVariables(settings == null ? null : settings.names())
                .build();
    }

    private record MysqlSettings(Set<String> names, DatabaseServerVersion version) {}

    // A successful empty result means unsupported. A failed probe retains the vendor/version fallback.
    private static MysqlSettings mysqlSettings(Connection connection) {
        return JdbcSavepoints.queryOptional(connection, "hp_mysql_session", () -> {
            try (Statement s = connection.createStatement()) {
                s.setQueryTimeout(5);
                try (ResultSet rs = s.executeQuery("SHOW SESSION VARIABLES WHERE Variable_name IN "
                        + "('max_execution_time','max_statement_time','lock_wait_timeout','version_with_update')")) {
                    Set<String> names = new HashSet<>();
                    DatabaseServerVersion version = DatabaseServerVersion.UNKNOWN;
                    while (rs.next()) {
                        String name = rs.getString(1).toLowerCase(Locale.ROOT);
                        if (name.equals("version_with_update")) version = DatabaseServerVersion.parse(rs.getString(2));
                        else names.add(name);
                    }
                    return new MysqlSettings(names, version);
                }
            }
        }, null);
    }

    /**
     * Probes PostgreSQL/TimescaleDB capabilities for the given configured and effective mode.
     *
     * <p>Never issues any {@code timescaledb.*} GUC or extension-creation DDL; purely inspects
     * read-only catalog views ({@code server_version_num}, {@code pg_settings}, {@code pg_extension}).
     */
    public static DatabaseCapabilities probePostgres(
            Connection connection,
            DatabaseType configuredType,
            DatabaseType effectiveType) {
        return probePostgres(connection, configuredType, effectiveType, null);
    }

    /** A successful empty catalog result clears a capability; a failed read preserves it. */
    public static DatabaseCapabilities probePostgres(Connection connection, DatabaseType configuredType,
            DatabaseType effectiveType, DatabaseCapabilities previous) {
        DatabaseType mode = effectiveType != null ? effectiveType : configuredType;
        DatabaseCapabilities.Builder result = DatabaseCapabilities.builder(configuredType)
                .effectiveType(mode).vendor(DatabaseVendor.POSTGRESQL);
        if (previous != null && previous.isPostgreSQL() && previous.effectiveType() == mode) {
            result = previous.toBuilder();
        }
        if (connection == null) return result.build();

        DatabaseServerVersion version = probeServerVersion(connection, DatabaseVendor.POSTGRESQL);
        if (version.isKnown()) result.serverVersion(version);
        Boolean lz4 = readLz4ToastSupport(connection);
        if (lz4 != null) result.lz4ToastSupported(lz4);
        try {
            String schema = readExtensionSchema(connection, "pg_trgm");
            result.pgTrgmAvailable(schema != null).pgTrgmSchema(schema);
        }
        catch (SQLException unavailable) {
            // No evidence of removal; keep the last confirmed value.
        }
        if (mode == DatabaseType.POSTGRESQL_TIMESCALEDB) {
            TimescaleVersionProfile ts = JdbcSavepoints.queryOptional(connection, "hp_ts_profile",
                    () -> readTimescaleProfile(connection), null);
            if (ts != null) {
                result.timescaleAvailable(ts.isAvailable()).timescaleVersion(ts.version()).timescaleSchema(ts.extensionSchema());
            }
        }
        return result.build();
    }

    /**
     * Detects the live database vendor using JDBC {@link DatabaseMetaData}, falling back
     * to {@code fallbackType} if metadata is absent or unreadable.
     */
    public static DatabaseVendor probeVendor(Connection connection, DatabaseType fallbackType) {
        if (connection != null) {
            try {
                DatabaseMetaData metadata = connection.getMetaData();
                if (metadata != null) {
                    String product = safeMetaString(metadata::getDatabaseProductName);
                    String productVersion = safeMetaString(metadata::getDatabaseProductVersion);
                    String url = safeMetaString(metadata::getURL);
                    String driver = safeMetaString(metadata::getDriverName);
                    // Product version string often contains "-MariaDB" even when productName is "MySQL".
                    String combinedProduct = productVersion == null
                            ? product
                            : (product == null ? productVersion : (product + " " + productVersion));
                    DatabaseVendor detected = DatabaseVendor.detect(combinedProduct, url, driver);
                    if (detected != DatabaseVendor.UNKNOWN) {
                        return detected;
                    }
                }
            }
            catch (SQLException | RuntimeException ignored) {
            }
        }
        return DatabaseVendor.fromDatabaseType(fallbackType);
    }

    /**
     * Probes the server version for PostgreSQL, MySQL, or MariaDB.
     *
     * <p>For PostgreSQL, reads exclusively from {@code SHOW server_version_num} (the single
     * authoritative integer GUC compiled into the PostgreSQL backend, e.g. {@code 180007 -> 18.7}),
     * avoiding stale JDBC handshake metadata or connection-pooler greeting strings.
     * For MySQL/MariaDB, prefers {@link DatabaseMetaData#getDatabaseProductVersion()}
     * (which includes MariaDB suffixes) and falls back to {@code SELECT VERSION()}.
     */
    public static DatabaseServerVersion probeServerVersion(Connection connection, DatabaseVendor vendor) {
        if (connection == null) {
            return DatabaseServerVersion.UNKNOWN;
        }
        if (vendor == DatabaseVendor.POSTGRESQL) {
            return probePostgresVersionNum(connection);
        }
        DatabaseServerVersion fromMeta = probeVersionFromMetadata(connection);
        if (fromMeta.isKnown()) {
            return fromMeta;
        }
        if (vendor != null && vendor.isMySqlFamily()) {
            return probeMysqlSelectVersion(connection);
        }
        return DatabaseServerVersion.UNKNOWN;
    }

    /**
     * Probes whether the connected PostgreSQL server build supports {@code COMPRESSION lz4}
     * by checking {@code pg_settings.enumvals} for {@code default_toast_compression}.
     *
     * <p>Do not emit a build-dependent column clause unless the server confirms support.
     */
    public static boolean probeLz4ToastSupport(Connection connection) {
        return connection != null && Boolean.TRUE.equals(readLz4ToastSupport(connection));
    }

    private static Boolean readLz4ToastSupport(Connection connection) {
        return JdbcSavepoints.queryOptional(connection, "hp_probe_lz4", () -> {
            try (Statement stmt = connection.createStatement()) {
                if (stmt == null) {
                    return null;
                }
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT 'lz4' = ANY(enumvals) FROM pg_catalog.pg_settings "
                                + "WHERE name = 'default_toast_compression' LIMIT 1")) {
                    if (rs != null && rs.next()) {
                        boolean supported = rs.getBoolean(1);
                        return rs.wasNull() ? null : Boolean.valueOf(supported);
                    }
                }
            }
            return null;
        }, null);
    }

    /**
     * Queries {@code pg_extension.extversion} for {@code timescaledb} and parses its SemVer.
     * Returns {@code null} when absent, unreadable, or unparseable.
     */
    public static PostgresSchema.TimescaleVersion probeTimescaleVersion(Connection connection) {
        return probeTimescaleProfile(connection).version();
    }

    /**
     * Resolves the unquoted schema name ({@code pg_namespace.nspname}) where {@code extensionName}
     * is installed, or {@code null} if not installed or unreadable.
     */
    public static String probeExtensionSchema(Connection connection, String extensionName) {
        if (connection == null || extensionName == null) {
            return null;
        }
        String normalized = extensionName.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_EXTENSION_NAME.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid PostgreSQL extension name: " + extensionName);
        }
        try {
            return readExtensionSchema(connection, normalized);
        }
        catch (SQLException unavailable) {
            return null;
        }
    }

    private static String readExtensionSchema(Connection connection, String normalized) throws SQLException {
        return JdbcSavepoints.runInSavepoint(connection, "hp_probe_ext_ns", () -> {
            try (Statement stmt = connection.createStatement()) {
                if (stmt == null) throw new SQLException("No statement for extension probe");
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT n.nspname FROM pg_catalog.pg_extension e "
                                + "JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace "
                                + "WHERE e.extname = '" + normalized + "' LIMIT 1")) {
                    if (rs == null) throw new SQLException("No result for extension probe");
                    if (!rs.next()) return null;
                    String schema = rs.getString(1);
                    if (schema == null || schema.isBlank()) throw new SQLException("Missing extension namespace");
                    return schema.trim();
                }
            }
        });
    }

    /** Read schema and version in one snapshot, including for standalone maintenance sessions. */
    public static TimescaleVersionProfile probeTimescaleProfile(Connection connection) {
        if (connection == null) return TimescaleVersionProfile.legacyDefault();
        return JdbcSavepoints.queryOptional(connection, "hp_ts_profile", () -> readTimescaleProfile(connection),
                TimescaleVersionProfile.legacyDefault());
    }

    /** Schema selection must distinguish a missing extension from a failed catalog read. */
    public static TimescaleVersionProfile readTimescaleProfile(Connection connection) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT e.extversion, n.nspname FROM pg_catalog.pg_extension e "
                        + "JOIN pg_catalog.pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='timescaledb'")) {
            if (rs == null) throw new SQLException("No result for TimescaleDB probe");
            if (rs.next()) {
                return TimescaleVersionProfile.installed(PostgresSchema.TimescaleVersion.parse(rs.getString(1)), rs.getString(2));
            }
        }
        return TimescaleVersionProfile.legacyDefault();
    }

    /** Mutating maintenance must never resolve an unknown extension against an arbitrary search_path. */
    public static TimescaleVersionProfile requireTimescaleProfile(Connection connection) throws SQLException {
        TimescaleVersionProfile profile = readTimescaleProfile(connection);
        if (!profile.isAvailable() || profile.extensionSchema() == null || profile.version() == null) {
            throw new SQLException("Cannot verify the TimescaleDB extension version and namespace for maintenance");
        }
        return profile;
    }

    private static DatabaseServerVersion probePostgresVersionNum(Connection connection) {
        return JdbcSavepoints.queryOptional(connection, "hp_probe_pg_ver", () -> {
            try (Statement stmt = connection.createStatement()) {
                if (stmt == null) {
                    return DatabaseServerVersion.UNKNOWN;
                }
                try (ResultSet rs = stmt.executeQuery("SHOW server_version_num")) {
                    if (rs != null && rs.next()) {
                        String raw = rs.getString(1);
                        if (raw != null && !raw.isBlank()) {
                            try {
                                return DatabaseServerVersion.fromPostgresServerVersionNum(Integer.parseInt(raw.trim()));
                            }
                            catch (NumberFormatException ignored) {
                                return DatabaseServerVersion.parse(raw);
                            }
                        }
                    }
                }
            }
            return DatabaseServerVersion.UNKNOWN;
        }, DatabaseServerVersion.UNKNOWN);
    }

    private static DatabaseServerVersion probeMysqlSelectVersion(Connection connection) {
        return JdbcSavepoints.queryOptional(connection, "hp_probe_mysql_ver", () -> {
            try (Statement stmt = connection.createStatement()) {
                if (stmt == null) {
                    return DatabaseServerVersion.UNKNOWN;
                }
                try (ResultSet rs = stmt.executeQuery("SELECT VERSION()")) {
                    if (rs != null && rs.next()) {
                        return DatabaseServerVersion.parse(rs.getString(1));
                    }
                }
            }
            return DatabaseServerVersion.UNKNOWN;
        }, DatabaseServerVersion.UNKNOWN);
    }

    private static DatabaseServerVersion probeVersionFromMetadata(Connection connection) {
        try {
            DatabaseMetaData metadata = connection.getMetaData();
            if (metadata == null) {
                return DatabaseServerVersion.UNKNOWN;
            }
            String productVersion = safeMetaString(metadata::getDatabaseProductVersion);
            DatabaseServerVersion parsed = DatabaseServerVersion.parse(productVersion);
            if (parsed.isKnown()) {
                return parsed;
            }
            int major = safeMetaInt(metadata::getDatabaseMajorVersion);
            int minor = safeMetaInt(metadata::getDatabaseMinorVersion);
            if (major > 0) {
                return DatabaseServerVersion.of(major, Math.max(0, minor));
            }
        }
        catch (SQLException | RuntimeException ignored) {
        }
        return DatabaseServerVersion.UNKNOWN;
    }

    @FunctionalInterface
    private interface MetaStringSupplier {
        String get() throws SQLException;
    }

    @FunctionalInterface
    private interface MetaIntSupplier {
        int get() throws SQLException;
    }

    private static String safeMetaString(MetaStringSupplier supplier) {
        try {
            return supplier.get();
        }
        catch (SQLException | AbstractMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static int safeMetaInt(MetaIntSupplier supplier) {
        try {
            return supplier.get();
        }
        catch (SQLException | AbstractMethodError | RuntimeException ignored) {
            return 0;
        }
    }
}

package top.minesunshineone.hyperprotect.database.capability;

import java.util.Locale;

import net.coreprotect.database.DatabaseType;

/**
 * Runtime database engine vendor detected from JDBC metadata, URL, or driver descriptor.
 *
 * <p>Distinguishes MariaDB from MySQL even though both share {@link DatabaseType#MYSQL}
 * in HyperProtect's high-level configuration enum.
 */
public enum DatabaseVendor {

    POSTGRESQL("PostgreSQL"),
    MYSQL("MySQL"),
    MARIADB("MariaDB"),
    UNKNOWN("Unknown");

    private final String displayName;

    DatabaseVendor(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    public boolean isPostgreSQL() {
        return this == POSTGRESQL;
    }

    public boolean isMySQL() {
        return this == MYSQL;
    }

    public boolean isMariaDb() {
        return this == MARIADB;
    }

    public boolean isMySqlFamily() {
        return this == MYSQL || this == MARIADB;
    }

    /**
     * Detects the database vendor from JDBC metadata descriptors.
     *
     * <p>Evaluates {@code productName} first (checking MariaDB before MySQL because MySQL Connector/J
     * exposes MariaDB via {@code -MariaDB} in the product/version string while MariaDB Connector/J
     * reports {@code "MySQL"} when connected to a genuine MySQL server). Falls back to {@code jdbcUrl}
     * and {@code driverName} only when {@code productName} does not identify a known vendor.
     */
    public static DatabaseVendor detect(String productName, String jdbcUrl, String driverName) {
        DatabaseVendor fromProduct = detectFromDescriptor(productName);
        if (fromProduct != UNKNOWN) {
            return fromProduct;
        }
        // A hostname or database name may contain a different engine's name.
        String url = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:mariadb:") || containsIgnoreCase(driverName, "mariadb")) return MARIADB;
        if (url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:postgres:")) return POSTGRESQL;
        if (url.startsWith("jdbc:mysql:")) return MYSQL;
        return detectFromDescriptor(driverName);
    }

    private static DatabaseVendor detectFromDescriptor(String descriptor) {
        if (containsIgnoreCase(descriptor, "mariadb")) {
            return MARIADB;
        }
        if (containsIgnoreCase(descriptor, "postgresql")
                || containsIgnoreCase(descriptor, "postgres")
                || containsIgnoreCase(descriptor, "timescaledb")) {
            return POSTGRESQL;
        }
        if (containsIgnoreCase(descriptor, "mysql")) {
            return MYSQL;
        }
        return UNKNOWN;
    }

    /**
     * Maps a configured {@link DatabaseType} to its default fallback vendor when live
     * connection metadata is unavailable.
     */
    public static DatabaseVendor fromDatabaseType(DatabaseType type) {
        if (type == null) {
            return UNKNOWN;
        }
        if (type.isPostgreSQL()) {
            return POSTGRESQL;
        }
        if (type.isMySQL()) {
            return MYSQL;
        }
        return UNKNOWN;
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && !value.isEmpty() && value.toLowerCase(Locale.ROOT).contains(needle);
    }
}

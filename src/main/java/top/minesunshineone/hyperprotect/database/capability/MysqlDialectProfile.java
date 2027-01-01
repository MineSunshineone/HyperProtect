package top.minesunshineone.hyperprotect.database.capability;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;

/**
 * Versioned dialect and connection strategy for MySQL (8.0 / 8.4 LTS / 9.x+) and MariaDB (10.x / 11.x+).
 *
 * <p>Eliminates known cross-vendor incompatibilities:
 * <ul>
 *   <li>MySQL deprecation of the {@code BINARY expr} operator (uses portable {@code CAST(expr AS BINARY)})</li>
 *   <li>MariaDB rejection of MySQL's {@code max_execution_time} session variable (uses {@code max_statement_time} in seconds)</li>
 *   <li>MySQL 8.4 LTS / 9.x {@code caching_sha2_password} authentication with opportunistic TLS
 *       ({@code sslMode=PREFERRED}, plus optional {@code allowPublicKeyRetrieval=true} fallback) and
 *       strict TLS ({@code sslMode=REQUIRED})</li>
 *   <li>MariaDB Connector/J 4.0 breaking {@code sslMode=verify-full} default ({@code sslMode=disable} when TLS is off,
 *       {@code sslMode=trust} when enabled) and {@code permitNoResults=true} compatibility</li>
 *   <li>MySQL 8+/9+ ({@code utf8mb4_0900_ai_ci}) and MariaDB 11.8+ ({@code utf8mb4_uca1400_ai_ci})
 *       table/connection collation alignment ({@code utf8mb4_unicode_ci})</li>
 * </ul>
 */
public final class MysqlDialectProfile {

    public static final String DEFAULT_CHARACTER_SET = "utf8mb4";
    public static final String DEFAULT_COLLATION = "utf8mb4_unicode_ci";
    public static final String MYSQL_8_DEFAULT_COLLATION = "utf8mb4_0900_ai_ci";
    public static final String MARIADB_11_8_DEFAULT_COLLATION = "utf8mb4_uca1400_ai_ci";

    private static final List<String> MYSQL_FIRST_DRIVERS = List.of(
            "com.mysql.cj.jdbc.Driver",
            "org.mariadb.jdbc.Driver",
            "com.mysql.jdbc.Driver");

    private static final List<String> MARIADB_FIRST_DRIVERS = List.of(
            "org.mariadb.jdbc.Driver",
            "com.mysql.cj.jdbc.Driver",
            "com.mysql.jdbc.Driver");

    private MysqlDialectProfile() {
        throw new IllegalStateException("Dialect profile utility class");
    }

    /**
     * Returns {@code true} when any supplied descriptor identifies MariaDB.
     */
    public static boolean isMariaDb(String driverClassName, String jdbcUrl, DatabaseVendor vendor) {
        if (vendor != null && vendor != DatabaseVendor.UNKNOWN) return vendor == DatabaseVendor.MARIADB;
        return DatabaseVendor.detect(null, jdbcUrl, driverClassName) == DatabaseVendor.MARIADB;
    }

    /**
     * Returns the vendor-appropriate read-only query timeout session variable fragment:
     * <ul>
     *   <li>{@link DatabaseVendor#MYSQL}: {@code max_execution_time=<millis>}</li>
     *   <li>{@link DatabaseVendor#MARIADB}: {@code max_statement_time=<ceilSeconds>}</li>
     *   <li>Other / {@link DatabaseVendor#UNKNOWN}: {@code ""} (omitted to avoid unknown-variable errors)</li>
     * </ul>
     */
    public static String readOnlyTimeoutSessionVariable(DatabaseVendor vendor, long timeoutMs) {
        long safeMs = Math.max(1L, timeoutMs);
        if (vendor == DatabaseVendor.MARIADB) {
            long seconds = Math.max(1L, 1L + (safeMs - 1L) / 1000L);
            return "max_statement_time=" + seconds;
        }
        if (vendor == DatabaseVendor.MYSQL) {
            return "max_execution_time=" + safeMs;
        }
        return "";
    }

    /**
     * Builds the full comma-separated {@code sessionVariables} value for read-only connections,
     * combining the vendor-appropriate statement timeout with {@code lock_wait_timeout}.
     */
    public static String readOnlySessionVariables(DatabaseVendor vendor, long timeoutMs, int lockWaitTimeoutSeconds) {
        return readOnlySessionVariables(vendor, null, timeoutMs, lockWaitTimeoutSeconds);
    }

    public static String readOnlySessionVariables(DatabaseVendor vendor, DatabaseCapabilities caps,
            long timeoutMs, int lockWaitTimeoutSeconds) {
        boolean matched = caps != null && vendor == caps.vendor();
        List<String> settings = new ArrayList<>(2);
        if (!matched || caps.supportsMaxExecutionTime() || caps.supportsMaxStatementTime()) {
            String timeout = readOnlyTimeoutSessionVariable(vendor, timeoutMs);
            if (!timeout.isEmpty()) settings.add(timeout);
        }
        if (!matched || caps.mysqlSessionVariables() == null || caps.mysqlSessionVariables().contains("lock_wait_timeout")) {
            settings.add("lock_wait_timeout=" + Math.max(1, lockWaitTimeoutSeconds));
        }
        return String.join(",", settings);
    }

    /**
     * Builds a byte-exact, case-sensitive equality expression portable across MySQL 8.0, 8.4, 9.x+,
     * and MariaDB without relying on the {@code BINARY expr} operator deprecated by MySQL.
     */
    public static String binaryEqualsSql(String leftExpr, String rightExpr) {
        Objects.requireNonNull(leftExpr, "leftExpr");
        Objects.requireNonNull(rightExpr, "rightExpr");
        return "CAST(" + leftExpr + " AS BINARY) = CAST(" + rightExpr + " AS BINARY)";
    }

    /**
     * Returns ordered JDBC driver class candidates for MySQL or MariaDB.
     */
    public static List<String> preferredDriverClassNames(boolean preferMariaDb) {
        return preferMariaDb ? MARIADB_FIRST_DRIVERS : MYSQL_FIRST_DRIVERS;
    }

    /**
     * Applies non-deprecated TLS and authentication properties for MySQL Connector/J or MariaDB Connector/J.
     *
     * <p>Convenience overload that enables {@code allowPublicKeyRetrieval} when {@code enableSsl == false}.
     * Prefer {@link #applyTlsProperties(Properties, boolean, boolean, boolean)} when wiring user configuration
     * ({@code mysql-allow-public-key-retrieval}).
     */
    public static void applyTlsProperties(Properties properties, boolean enableSsl, boolean isMariaDbDriver) {
        applyTlsProperties(properties, enableSsl, !enableSsl, isMariaDbDriver);
    }

    /**
     * Applies non-deprecated TLS and authentication properties for MySQL Connector/J or MariaDB Connector/J:
     * <ul>
     *   <li>Always strips deprecated {@code useSSL}.</li>
     *   <li>MySQL Connector/J ({@code !isMariaDbDriver}):
     *     <ul>
     *       <li>{@code enableSsl == true}: sets {@code sslMode=REQUIRED} and clears {@code allowPublicKeyRetrieval}.</li>
     *       <li>{@code enableSsl == false && allowPublicKeyRetrieval == true}: keeps opportunistic TLS
     *           ({@code sslMode=PREFERRED}) and sets {@code allowPublicKeyRetrieval=true} so servers requiring
     *           TLS still negotiate TLS while unencrypted local MySQL 8.4 LTS / 9.x
     *           {@code caching_sha2_password} connections can fall back cleanly.</li>
     *       <li>{@code enableSsl == false && allowPublicKeyRetrieval == false}: sets {@code sslMode=PREFERRED}
     *           (opportunistic TLS) and clears {@code allowPublicKeyRetrieval}.</li>
     *     </ul>
     *   </li>
     *   <li>MariaDB Connector/J ({@code isMariaDbDriver}):
     *     <ul>
     *       <li>{@code enableSsl == true}: sets {@code sslMode=trust} and clears {@code allowPublicKeyRetrieval}.</li>
     *       <li>{@code enableSsl == false}: explicitly sets {@code sslMode=disable} so MariaDB Connector/J 4.0's
     *           default {@code sslMode=verify-full} does not fail against unencrypted local servers; sets
     *           {@code allowPublicKeyRetrieval=true} only when explicitly opted in.</li>
     *     </ul>
     *   </li>
     * </ul>
     */
    public static void applyTlsProperties(
            Properties properties,
            boolean enableSsl,
            boolean allowPublicKeyRetrieval,
            boolean isMariaDbDriver) {
        Objects.requireNonNull(properties, "properties");
        properties.remove("useSSL");
        if (isMariaDbDriver) {
            properties.setProperty("sslMode", enableSsl ? "trust" : "disable");
            if (!enableSsl && allowPublicKeyRetrieval) {
                properties.setProperty("allowPublicKeyRetrieval", "true");
            }
            else {
                properties.remove("allowPublicKeyRetrieval");
            }
            return;
        }
        if (enableSsl) {
            properties.setProperty("sslMode", "REQUIRED");
            properties.remove("allowPublicKeyRetrieval");
        }
        else {
            properties.setProperty("sslMode", "PREFERRED");
            if (allowPublicKeyRetrieval) {
                properties.setProperty("allowPublicKeyRetrieval", "true");
            }
            else {
                properties.remove("allowPublicKeyRetrieval");
            }
        }
    }

    /**
     * Applies MariaDB Connector/J 3.x / 4.x compatibility and security-hardening properties
     * (never applied to MySQL Connector/J).
     *
     * <ul>
     *   <li>Sets {@code allowLocalInfile=false} so MariaDB Connector/J 3.0.5+'s default-enabled
     *       {@code LOAD DATA LOCAL INFILE} is explicitly disabled.</li>
     *   <li>Sets {@code permitNoResults=true} so MariaDB Connector/J 4.0's strict {@code executeQuery()}
     *       check does not reject statements that return no result set.</li>
     * </ul>
     */
    public static void applyMariaDbDriverCompatibilityProperties(Properties properties) {
        Objects.requireNonNull(properties, "properties");
        properties.setProperty("allowLocalInfile", "false");
        properties.setProperty("permitNoResults", "true");
    }

    /**
     * Returns whether the given MySQL/MariaDB server version supports SQL window functions
     * ({@code COUNT(*) OVER()}, {@code SUM(...) OVER()}).
     */
    public static boolean supportsWindowFunctions(DatabaseVendor vendor, DatabaseServerVersion version) {
        if (version == null || !version.isKnown()) {
            return false;
        }
        if (vendor == DatabaseVendor.MARIADB) {
            return version.isAtLeast(10, 2);
        }
        if (vendor == DatabaseVendor.MYSQL) {
            return version.isAtLeast(8, 0);
        }
        return false;
    }

    /**
     * Returns {@code true} for MySQL 8.4 LTS+ where {@code mysql_native_password} is disabled by
     * default (8.4) or completely removed (9.0+), requiring {@code caching_sha2_password} over TLS or
     * {@code allowPublicKeyRetrieval=true}.
     */
    public static boolean requiresCachingSha2OrTls(DatabaseVendor vendor, DatabaseServerVersion version) {
        return vendor == DatabaseVendor.MYSQL
                && version != null
                && version.isKnown()
                && version.isAtLeast(8, 4);
    }

    /**
     * MySQL 9.0 removed mysql_native_password, not the deprecated BINARY expression operator.
     */
    public static boolean isNativePasswordRemoved(DatabaseVendor vendor, DatabaseServerVersion version) {
        return vendor == DatabaseVendor.MYSQL
                && version != null
                && version.isKnown()
                && version.isAtLeast(9, 0);
    }

    /**
     * Returns the server's default {@code utf8mb4} collation for the given vendor and version:
     * <ul>
     *   <li>MySQL &gt;= 8.0: {@code utf8mb4_0900_ai_ci}</li>
     *   <li>MariaDB &gt;= 11.8: {@code utf8mb4_uca1400_ai_ci}</li>
     *   <li>Otherwise: {@code utf8mb4_unicode_ci}</li>
     * </ul>
     */
    public static String defaultServerCollation(DatabaseVendor vendor, DatabaseServerVersion version) {
        if (version != null && version.isKnown()) {
            if (vendor == DatabaseVendor.MYSQL && version.isAtLeast(8, 0)) {
                return MYSQL_8_DEFAULT_COLLATION;
            }
            if (vendor == DatabaseVendor.MARIADB && version.isAtLeast(11, 8)) {
                return MARIADB_11_8_DEFAULT_COLLATION;
            }
        }
        return DEFAULT_COLLATION;
    }

    /**
     * Builds concise startup advisory warnings for MySQL/MariaDB deployments.
     *
     * <p>Convenience overload assuming {@code allowPublicKeyRetrieval = !sslEnabled}.
     */
    public static List<String> buildAdvisoryWarnings(
            DatabaseCapabilities capabilities,
            boolean sslEnabled,
            String driverClassName) {
        return buildAdvisoryWarnings(capabilities, sslEnabled, !sslEnabled, driverClassName);
    }

    /**
     * Builds concise startup advisory warnings for MySQL/MariaDB deployments.
     *
     * <p>Returns an empty list when the deployment is optimal or when {@code capabilities} does not
     * describe a MySQL-family engine.
     */
    public static List<String> buildAdvisoryWarnings(
            DatabaseCapabilities capabilities,
            boolean sslEnabled,
            boolean allowPublicKeyRetrieval,
            String driverClassName) {
        if (capabilities == null || !capabilities.vendor().isMySqlFamily()) {
            return List.of();
        }
        DatabaseVendor vendor = capabilities.vendor();
        DatabaseServerVersion version = capabilities.serverVersion();
        List<String> warnings = new ArrayList<>();

        addAuthAdvisoryWarning(warnings, vendor, version, sslEnabled, allowPublicKeyRetrieval);
        addWindowFunctionWarning(warnings, capabilities, vendor, version);
        addTimeoutOrDriverMismatchWarning(warnings, capabilities, vendor, driverClassName);

        return List.copyOf(warnings);
    }

    private static void addAuthAdvisoryWarning(
            List<String> warnings,
            DatabaseVendor vendor,
            DatabaseServerVersion version,
            boolean sslEnabled,
            boolean allowPublicKeyRetrieval) {
        if (sslEnabled || !requiresCachingSha2OrTls(vendor, version)) {
            return;
        }
        String authStatus = isNativePasswordRemoved(vendor, version)
                ? "removed"
                : "disabled by default";
        if (allowPublicKeyRetrieval) {
            warnings.add("MySQL " + version.majorMinorString() + " has mysql_native_password " + authStatus
                    + "; using opportunistic TLS (sslMode=PREFERRED on MySQL Connector/J) and using allowPublicKeyRetrieval=true fallback for unencrypted caching_sha2_password authentication. "
                    + "Enabling TLS (enable-ssl: true) is recommended for non-local connections.");
        }
        else {
            warnings.add("MySQL " + version.majorMinorString() + " has mysql_native_password " + authStatus
                    + "; using opportunistic TLS (sslMode=PREFERRED on MySQL Connector/J). "
                    + "Enable TLS (enable-ssl: true) or set mysql-allow-public-key-retrieval: true "
                    + "for unencrypted local caching_sha2_password connections.");
        }
    }

    private static void addWindowFunctionWarning(
            List<String> warnings,
            DatabaseCapabilities capabilities,
            DatabaseVendor vendor,
            DatabaseServerVersion version) {
        if (version != null && version.isKnown() && !supportsWindowFunctions(vendor, version)) {
            warnings.add(capabilities.engineDisplayName()
                    + " does not support SQL summary window functions; "
                    + "upgrading to MySQL 8.4 LTS+ or MariaDB 11.4 LTS+ is recommended.");
        }
    }

    private static void addTimeoutOrDriverMismatchWarning(
            List<String> warnings,
            DatabaseCapabilities capabilities,
            DatabaseVendor vendor,
            String driverClassName) {
        if (!capabilities.supportsMaxStatementTime() && !capabilities.supportsMaxExecutionTime()) {
            warnings.add("No supported server-side query timeout on " + capabilities.engineDisplayName()
                    + "; retaining JDBC/socket timeouts on the read pool.");
            return;
        }
        if (driverClassName == null || driverClassName.isBlank()) {
            return;
        }
        boolean driverIsMariaDb = containsIgnoreCase(driverClassName, "mariadb");
        boolean driverIsMySql = containsIgnoreCase(driverClassName, "mysql");
        if (vendor == DatabaseVendor.MARIADB && driverIsMySql && !driverIsMariaDb) {
            warnings.add("Detected MariaDB server behind MySQL JDBC driver (" + driverClassName
                    + "); vendor was auto-detected and read-only session timeout was adapted to max_statement_time.");
        }
        else if (vendor == DatabaseVendor.MYSQL && driverIsMariaDb) {
            warnings.add("Detected MySQL server behind MariaDB JDBC driver (" + driverClassName
                    + "); vendor was auto-detected and read-only session timeout was adapted to max_execution_time.");
        }
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && !value.isEmpty() && value.toLowerCase(Locale.ROOT).contains(needle);
    }
}

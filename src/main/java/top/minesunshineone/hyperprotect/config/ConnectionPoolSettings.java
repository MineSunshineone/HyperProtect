package top.minesunshineone.hyperprotect.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import com.zaxxer.hikari.HikariConfig;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.MysqlDialectProfile;

/** JDBC URL validation, connection properties and Hikari policies for every pool role. */
public final class ConnectionPoolSettings {
    private ConnectionPoolSettings() {}

    public static String mysqlJdbcUrl() {
        String driverClass = resolveMysqlDriverClassName(isMariaDbConfigured());
        boolean mariaDbDriver = MysqlDialectProfile.isMariaDb(driverClass, null, null);
        return mysqlJdbcUrl(ConfigHandler.host, ConfigHandler.port, ConfigHandler.database, mariaDbDriver);
    }

    public static String mysqlJdbcUrl(String host, int port, String database) {
        return mysqlJdbcUrl(host, port, database, false);
    }

    public static String mysqlJdbcUrl(String host, int port, String database, boolean mariaDbDriver) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("MySQL port must be between 1 and 65535");
        }
        if (database == null || database.isBlank() || database.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("MySQL database must be nonempty and cannot contain NUL characters");
        }
        String formattedHost = formatJdbcHost(host);
        String encodedDatabase = URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        String scheme = mariaDbDriver ? "jdbc:mariadb://" : "jdbc:mysql://";
        return scheme + formattedHost + ":" + port + "/" + encodedDatabase;
    }

    static String formatMysqlHost(String host) {
        return formatJdbcHost(host);
    }

    private static final String INVALID_HOST_MESSAGE = "MySQL host must be a hostname or IP address";
    private static final String FORBIDDEN_IPV6_CHARS = "[]?#/\\@,()";
    private static final String FORBIDDEN_HOST_CHARS = "?#/\\@:,()[]%";

    static String formatJdbcHost(String host) {
        if (host == null || host.isBlank() || containsWhitespaceOrControl(host)) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE);
        }
        if (isIpv6Candidate(host)) {
            return formatIpv6JdbcHost(host);
        }
        if (containsAnyChar(host, FORBIDDEN_HOST_CHARS)) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE);
        }
        return host;
    }

    private static boolean containsWhitespaceOrControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIpv6Candidate(String host) {
        return host.indexOf(':') >= 0 || host.indexOf('[') >= 0 || host.indexOf(']') >= 0;
    }

    private static boolean containsAnyChar(String value, String forbiddenChars) {
        for (int i = 0; i < value.length(); i++) {
            if (forbiddenChars.indexOf(value.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String extractIpv6Literal(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE);
        }
        return host;
    }

    private static String formatIpv6JdbcHost(String host) {
        String ipv6Literal = extractIpv6Literal(host);
        if (ipv6Literal.isEmpty() || ipv6Literal.indexOf(':') < 0
                || containsAnyChar(ipv6Literal, FORBIDDEN_IPV6_CHARS)) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE);
        }
        try {
            String bracketed = "[" + ipv6Literal + "]";
            URI endpoint = new URI("mysql", null, bracketed, 3306, null, null, null);
            if (!bracketed.equals(endpoint.getHost())) {
                throw new IllegalArgumentException(INVALID_HOST_MESSAGE);
            }
            return bracketed;
        }
        catch (URISyntaxException exception) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE, exception);
        }
    }

    public static boolean isMariaDbConfigured() {
        Config global = Config.getGlobal();
        return global != null && global.DATABASE_TYPE != null
                && global.DATABASE_TYPE.toLowerCase(Locale.ROOT).contains("mariadb");
    }

    public static boolean isMariaDbDriverSelected() {
        String driverClass = resolveMysqlDriverClassName(isMariaDbConfigured());
        return MysqlDialectProfile.isMariaDb(driverClass, null, null);
    }

    public static DatabaseVendor resolveMysqlVendor(DatabaseVendor explicitVendor, String driverClassName, String jdbcUrl) {
        if (explicitVendor != null) {
            return explicitVendor;
        }
        DatabaseCapabilities capabilities = ConfigHandler.databaseSnapshot().capabilities();
        if (capabilities != null && capabilities.vendor().isMySqlFamily()) {
            return capabilities.vendor();
        }
        if (MysqlDialectProfile.isMariaDb(driverClassName, jdbcUrl, null)) {
            return DatabaseVendor.MARIADB;
        }
        return isMariaDbConfigured() ? DatabaseVendor.MARIADB : DatabaseVendor.MYSQL;
    }

    public static String buildMysqlReadOnlySessionVariables(DatabaseVendor vendor) {
        return MysqlDialectProfile.readOnlySessionVariables(
                vendor, ConfigHandler.databaseSnapshot().capabilities(),
                ConfigHandler.READ_STATEMENT_TIMEOUT_MS,
                ConfigHandler.READ_LOCK_TIMEOUT_MS / 1000);
    }

    public static Properties mysqlConnectionProperties() {
        return mysqlConnectionProperties(isMariaDbDriverSelected());
    }

    public static Properties mysqlConnectionProperties(boolean isMariaDbDriver) {
        Config global = Config.getGlobal();
        boolean enableSsl = global != null && global.ENABLE_SSL;
        boolean allowPublicKeyRetrieval = global != null && global.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL;
        Properties properties = new Properties();
        properties.setProperty("connectionCollation", MysqlDialectProfile.DEFAULT_COLLATION);
        properties.setProperty("connectTimeout", "10000");
        if (!isMariaDbDriver) {
            properties.setProperty("characterEncoding", "UTF-8");
            properties.setProperty("allowLoadLocalInfile", "false");
            properties.setProperty("allowUrlInLocalInfile", "false");
            properties.setProperty("autoDeserialize", "false");
        }
        MysqlDialectProfile.applyTlsProperties(properties, enableSsl, allowPublicKeyRetrieval, isMariaDbDriver);
        if (isMariaDbDriver) {
            MysqlDialectProfile.applyMariaDbDriverCompatibilityProperties(properties);
        }
        return properties;
    }

    public static int mysqlHikariMaximumPoolSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        Config global = Config.getGlobal();
        boolean lockEnabled = global == null || global.DATABASE_LOCK;
        if (lockEnabled && configured >= 2) {
            return configured - 1;
        }
        return configured;
    }

    public static int writePoolMaximumSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        if (configured <= 3) {
            return 1;
        }
        return Math.max(2, Math.min(4, configured / 2));
    }

    public static int readPoolMaximumSize() {
        int configured = Math.max(1, ConfigHandler.maximumPoolSize);
        if (configured == 1) {
            return 1;
        }
        int writeSize = writePoolMaximumSize();
        return Math.max(1, configured - writeSize);
    }

    public static HikariConfig createMysqlHikariConfig() {
        return createMysqlHikariConfig(null);
    }

    public static HikariConfig createMysqlHikariConfig(DatabaseVendor vendor) {
        HikariConfig config = new HikariConfig();
        boolean preferMariaDb = isMariaDbConfigured();
        String driverClass = configureMysqlDriver(config, preferMariaDb);
        boolean mariaDbDriver = MysqlDialectProfile.isMariaDb(driverClass, null, null);

        config.setPoolName("HyperProtect-MySQL-Write");
        config.setJdbcUrl(mysqlJdbcUrl(ConfigHandler.host, ConfigHandler.port, ConfigHandler.database, mariaDbDriver));
        config.setUsername(ConfigHandler.username);
        config.setPassword(ConfigHandler.getMysqlPassword());
        config.setMaximumPoolSize(Math.max(1, mysqlHikariMaximumPoolSize() - mysqlReadPoolSize()));
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(ConfigHandler.HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(ConfigHandler.HIKARI_KEEPALIVE_MS);
        config.setDataSourceProperties(mysqlConnectionProperties(mariaDbDriver));
        applyMysqlPerformanceProperties(config, mariaDbDriver);
        return config;
    }

    public static int mysqlReadPoolSize() {
        return Math.min(readPoolMaximumSize(), Math.max(0, mysqlHikariMaximumPoolSize() - 1));
    }

    public static HikariConfig createMysqlReadOnlyHikariConfig() {
        return createMysqlReadOnlyHikariConfig(null);
    }

    public static HikariConfig createMysqlReadOnlyHikariConfig(DatabaseVendor vendor) {
        HikariConfig config = new HikariConfig();
        boolean preferMariaDb = isMariaDbConfigured();
        String driverClass = configureMysqlDriver(config, preferMariaDb);
        boolean mariaDbDriver = MysqlDialectProfile.isMariaDb(driverClass, null, null);
        String jdbcUrl = mysqlJdbcUrl(ConfigHandler.host, ConfigHandler.port, ConfigHandler.database, mariaDbDriver);
        DatabaseVendor effectiveVendor = resolveMysqlVendor(vendor, driverClass, jdbcUrl);

        config.setPoolName("HyperProtect-MySQL-Read");
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(ConfigHandler.username);
        config.setPassword(ConfigHandler.getMysqlPassword());
        config.setReadOnly(true);
        config.setMaximumPoolSize(Math.max(1, mysqlReadPoolSize()));
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(ConfigHandler.HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(ConfigHandler.HIKARI_KEEPALIVE_MS);
        Properties props = mysqlConnectionProperties(mariaDbDriver);
        props.setProperty("socketTimeout", Integer.toString(ConfigHandler.READ_STATEMENT_TIMEOUT_MS));
        String variables = buildMysqlReadOnlySessionVariables(effectiveVendor);
        if (!variables.isEmpty()) props.setProperty("sessionVariables", variables);
        config.setDataSourceProperties(props);
        applyMysqlPerformanceProperties(config, mariaDbDriver);
        return config;
    }

    static String resolveMysqlDriverClassName(boolean preferMariaDb) {
        List<String> candidates = MysqlDialectProfile.preferredDriverClassNames(preferMariaDb);
        for (String candidate : candidates) {
            if (isDriverAvailable(candidate)) {
                return candidate;
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    private static boolean isDriverAvailable(String className) {
        try {
            Class.forName(className, true, ConnectionPoolSettings.class.getClassLoader());
            return true;
        }
        catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static String configureMysqlDriver(HikariConfig config, boolean preferMariaDb) {
        String driverClass = resolveMysqlDriverClassName(preferMariaDb);
        config.setDriverClassName(driverClass);
        return driverClass;
    }

    static void applyMysqlPerformanceProperties(HikariConfig config, boolean isMariaDbDriver) {
        config.addDataSourceProperty("useServerPrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        if (!isMariaDbDriver) {
            config.addDataSourceProperty("cachePrepStmts", "true");
            config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
            config.addDataSourceProperty("useLocalSessionState", "true");
            config.addDataSourceProperty("cacheServerConfiguration", "true");
            config.addDataSourceProperty("maintainTimeStats", "false");
        }
    }

    public static String postgresJdbcUrl() {
        return postgresJdbcUrl(ConfigHandler.postgresHost, ConfigHandler.postgresPort, ConfigHandler.postgresDatabase);
    }

    public static String postgresJdbcUrl(String host, int port, String database) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("PostgreSQL port must be between 1 and 65535");
        }
        if (database == null || database.isBlank() || database.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("PostgreSQL database must be nonempty and cannot contain NUL characters");
        }
        String formattedHost = formatJdbcHost(host);
        String encodedDatabase = URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:postgresql://" + formattedHost + ":" + port + "/" + encodedDatabase;
    }

    public static Properties postgresConnectionProperties() {
        Properties properties = new Properties();
        if (ConfigHandler.postgresUsername != null) {
            properties.setProperty("user", ConfigHandler.postgresUsername);
        }
        String resolvedPassword = ConfigHandler.getPostgresPassword();
        if (resolvedPassword != null && !resolvedPassword.isEmpty()) {
            properties.setProperty("password", resolvedPassword);
        }
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("reWriteBatchedInserts", "true");
        properties.setProperty("preparedStatementCacheQueries", Integer.toString(ConfigHandler.PG_PREPARED_STATEMENT_CACHE_QUERIES));
        properties.setProperty("preparedStatementCacheSizeMiB", Integer.toString(ConfigHandler.PG_PREPARED_STATEMENT_CACHE_SIZE_MIB));
        properties.setProperty("ApplicationName", "HyperProtect");
        if (ConfigHandler.postgresSslMode != null && !ConfigHandler.postgresSslMode.isBlank()) {
            properties.setProperty("sslmode", ConfigHandler.postgresSslMode.strip());
        }
        if (ConfigHandler.postgresSchema != null && !ConfigHandler.postgresSchema.isBlank()) {
            properties.setProperty("currentSchema", ConfigHandler.postgresSchema.strip());
        }
        return properties;
    }

    // No TimescaleDB startup parameter until the extension and its catalog have been checked.
    // In particular, a failed repair must override even a database/role default of ON.
    private static String chunkSkippingOption(DatabaseType mode) {
        var init = ConfigHandler.databaseSnapshot().initialization();
        if (mode != DatabaseType.POSTGRESQL_TIMESCALEDB || init == null || !init.effectiveMode().isTimescaleDB()
                || !init.capabilities().supportsChunkSkipping()) {
            return "";
        }
        return " -c timescaledb.enable_chunk_skipping=" + (init.chunkSkippingEnabled() ? "on" : "off");
    }

    public static String buildPostgresWriteOptions(boolean asyncCommit) {
        return buildPostgresWriteOptions(asyncCommit, ConfigHandler.databaseType);
    }

    public static String buildPostgresWriteOptions(boolean asyncCommit, DatabaseType mode) {
        StringBuilder options = new StringBuilder();
        options.append("-c idle_in_transaction_session_timeout=").append(ConfigHandler.WRITE_IDLE_IN_TX_TIMEOUT_MS);
        if (asyncCommit) {
            options.append(" -c synchronous_commit=off");
        }
        return options.append(chunkSkippingOption(mode)).toString();
    }

    public static String buildPostgresReadOnlyOptions(DatabaseType mode) {
        StringBuilder options = new StringBuilder();
        options.append("-c jit=off")
                .append(" -c plan_cache_mode=force_custom_plan")
                .append(" -c statement_timeout=").append(ConfigHandler.READ_STATEMENT_TIMEOUT_MS)
                .append(" -c lock_timeout=").append(ConfigHandler.READ_LOCK_TIMEOUT_MS)
                .append(" -c idle_in_transaction_session_timeout=").append(ConfigHandler.READ_IDLE_IN_TX_TIMEOUT_MS);
        return options.append(chunkSkippingOption(mode)).toString();
    }

    public static String buildPostgresMaintenanceOptions(DatabaseType mode) {
        StringBuilder options = new StringBuilder();
        options.append("-c jit=off")
                .append(" -c plan_cache_mode=force_custom_plan")
                .append(" -c statement_timeout=0");
        return options.append(chunkSkippingOption(mode)).toString();
    }

    public static Properties postgresMaintenanceProperties() {
        return postgresMaintenanceProperties(ConfigHandler.databaseType);
    }

    public static Properties postgresMaintenanceProperties(DatabaseType mode) {
        Properties properties = postgresConnectionProperties();
        properties.setProperty("ApplicationName", "HyperProtect-Maintenance");
        properties.setProperty("socketTimeout", "0");
        properties.setProperty("options", buildPostgresMaintenanceOptions(mode));
        return properties;
    }

    public static HikariConfig createPostgresHikariConfig() {
        HikariConfig config = new HikariConfig();
        config.setDriverClassName(org.postgresql.Driver.class.getName());
        config.setPoolName("HyperProtect-PostgreSQL-Write");
        config.setJdbcUrl(postgresJdbcUrl());
        config.setUsername(ConfigHandler.postgresUsername);
        config.setPassword(ConfigHandler.getPostgresPassword());
        config.setMaximumPoolSize(writePoolMaximumSize());
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(ConfigHandler.HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(ConfigHandler.HIKARI_KEEPALIVE_MS);
        Properties props = postgresConnectionProperties();
        props.remove("user");
        props.remove("password");
        props.setProperty("ApplicationName", "HyperProtect-Write");
        props.setProperty("options", buildPostgresWriteOptions(ConfigHandler.postgresAsyncCommit));
        config.setDataSourceProperties(props);
        return config;
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig() {
        return createPostgresReadOnlyHikariConfig(ConfigHandler.databaseType);
    }

    public static HikariConfig createPostgresReadOnlyHikariConfig(DatabaseType mode) {
        HikariConfig config = new HikariConfig();
        config.setDriverClassName(org.postgresql.Driver.class.getName());
        config.setPoolName("HyperProtect-PostgreSQL-Read");
        config.setJdbcUrl(postgresJdbcUrl());
        config.setUsername(ConfigHandler.postgresUsername);
        config.setPassword(ConfigHandler.getPostgresPassword());
        config.setReadOnly(true);
        config.setMaximumPoolSize(readPoolMaximumSize());
        config.setConnectionTimeout(10_000L);
        config.setMaxLifetime(ConfigHandler.HIKARI_MAX_LIFETIME_MS);
        config.setKeepaliveTime(ConfigHandler.HIKARI_KEEPALIVE_MS);
        Properties props = postgresConnectionProperties();
        props.remove("user");
        props.remove("password");
        props.setProperty("ApplicationName", "HyperProtect-Read");
        props.setProperty("socketTimeout", Integer.toString(ConfigHandler.READ_SOCKET_TIMEOUT_SECONDS));
        props.setProperty("cancelSignalTimeout", "5");
        props.setProperty("options", buildPostgresReadOnlyOptions(mode));
        config.setDataSourceProperties(props);
        return config;
    }
}

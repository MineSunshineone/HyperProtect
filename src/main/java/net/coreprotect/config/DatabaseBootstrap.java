package net.coreprotect.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.logging.Logger;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseResources;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.RelationalDatabaseLock;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.MysqlDialectProfile;
import top.minesunshineone.hyperprotect.status.StorageStatus;

/** Starts a single storage target. PostgreSQL plans the schema before creating pools; MySQL needs a writer first. */
final class DatabaseBootstrap {
    private DatabaseBootstrap() {}

    static boolean initialize(boolean startup, boolean createIndexes) throws SQLException {
        QueryGuard.alignWithReadPoolSize(ConfigHandler.readPoolMaximumSize());
        DatabaseResources owner = DatabaseResources.active();
        owner.setProfile(null, null);
        StorageStatus.invalidateCache();
        if (ConfigHandler.databaseType.isMySQL()) {
            HikariConfig mysqlWriteConfig = ConfigHandler.createMysqlHikariConfig();
            HikariDataSource write = new HikariDataSource(mysqlWriteConfig);
            owner.openPools(write, () -> createMysqlReader(owner, write, mysqlWriteConfig));
            return initializeSchema(startup, createIndexes);
        }
        // DriverManager may have been initialized by the server before this plugin's shaded
        // driver was visible. Hikari no longer loads it before the first direct connection.
        if (!org.postgresql.Driver.isRegistered()) {
            org.postgresql.Driver.register();
        }
        // PG advisory lock and schema initialization use dedicated connections. Build both pools
        // once, after effectiveMode and the safety of chunk skipping are known.
        if (!initializeSchema(startup, createIndexes)) {
            return false;
        }
        owner.openPools(new HikariDataSource(ConfigHandler.createPostgresHikariConfig()),
                () -> new HikariDataSource(ConfigHandler.createPostgresReadOnlyHikariConfig()));
        return true;
    }

    private static HikariDataSource createMysqlReader(DatabaseResources owner, HikariDataSource write, HikariConfig settings) {
        DatabaseVendor detected = null;
        try (Connection connection = write.getConnection()) {
            DatabaseCapabilities probed = DatabaseCatalogProbe.probe(connection, ConfigHandler.databaseType);
            owner.setProfile(null, probed);
            detected = probed.vendor();
            logMysqlStartupAdvisories(probed, settings.getDriverClassName());
        }
        catch (SQLException | RuntimeException ignored) {
            // Best-effort probe; fall back to the configured vendor.
        }
        if (ConfigHandler.mysqlReadPoolSize() == 0) return null;
        HikariConfig reader = detected != null && detected.isMySqlFamily()
                ? ConfigHandler.createMysqlReadOnlyHikariConfig(detected) : ConfigHandler.createMysqlReadOnlyHikariConfig();
        return new HikariDataSource(reader);
    }

    private static void logMysqlStartupAdvisories(DatabaseCapabilities capabilities, String driverClassName) {
        try {
            Config global = Config.getGlobal();
            boolean sslEnabled = global != null && global.ENABLE_SSL;
            boolean allowPublicKeyRetrieval = global != null && global.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL;
            List<String> advisories = MysqlDialectProfile.buildAdvisoryWarnings(
                    capabilities, sslEnabled, allowPublicKeyRetrieval, driverClassName);
            if (!advisories.isEmpty()) {
                Logger logger = Logger.getLogger("HyperProtect");
                for (String warning : advisories) {
                    if (warning != null && !warning.isBlank()) {
                        logger.warning(warning);
                    }
                }
            }
        }
        catch (RuntimeException ignored) {
            // Startup advisories are purely diagnostic and must never fail initialization.
        }
    }

    private enum PreSchemaLockOutcome {
        CLAIMED,
        FALLBACK_TO_LEGACY,
        NEEDS_POST_SCHEMA_CLAIM,
        ABORT_STARTUP
    }

    private static boolean initializeSchema(boolean startup, boolean createIndexes) throws SQLException {
        boolean lockManagedByRelationalLease = !Database.isMigrationLeaseActive();
        boolean lockEnabled = Config.getGlobal().DATABASE_LOCK;
        PreSchemaLockOutcome preLock = lockManagedByRelationalLease
                ? claimPreSchemaRelationalLock(lockEnabled, startup)
                : PreSchemaLockOutcome.CLAIMED;
        if (preLock == PreSchemaLockOutcome.ABORT_STARTUP) {
            return false;
        }
        if (preLock == PreSchemaLockOutcome.FALLBACK_TO_LEGACY && startup && lockEnabled && !verifyLegacyStartupLock()) {
            return false;
        }

        createSchemaTables(createIndexes);

        if (preLock == PreSchemaLockOutcome.NEEDS_POST_SCHEMA_CLAIM
                && !Database.isMigrationLeaseActive()
                && !claimPostSchemaRelationalLock(startup)) {
            return false;
        }
        if (lockManagedByRelationalLease) {
            Database.revalidateRelationalDatabaseLock();
        }
        return true;
    }

    private static PreSchemaLockOutcome claimPreSchemaRelationalLock(boolean lockEnabled, boolean startup) throws SQLException {
        try {
            Database.LockClaimOutcome outcome = Database.claimRelationalDatabaseLock(lockEnabled, null, startup);
            return outcome == null ? PreSchemaLockOutcome.FALLBACK_TO_LEGACY : PreSchemaLockOutcome.CLAIMED;
        }
        catch (RelationalDatabaseLock.DatabaseMigrationIncompleteException incompleteException) {
            throw incompleteException;
        }
        catch (RelationalDatabaseLock.DatabaseLockClaimException claimException) {
            if (startup) {
                return PreSchemaLockOutcome.ABORT_STARTUP;
            }
            throw claimException;
        }
        catch (RelationalDatabaseLock.DatabaseLockMissingRowException missingRowException) {
            return lockEnabled ? PreSchemaLockOutcome.NEEDS_POST_SCHEMA_CLAIM : PreSchemaLockOutcome.CLAIMED;
        }
        catch (SQLException exception) {
            return handlePreSchemaLockSqlException(exception, lockEnabled, startup);
        }
    }

    private static PreSchemaLockOutcome handlePreSchemaLockSqlException(
            SQLException exception,
            boolean lockEnabled,
            boolean startup) throws SQLException {
        if (ConfigHandler.isMissingDatabaseLockTable(exception)) {
            return lockEnabled ? PreSchemaLockOutcome.NEEDS_POST_SCHEMA_CLAIM : PreSchemaLockOutcome.CLAIMED;
        }
        if (startup) {
            ErrorReporter.report(exception);
            return PreSchemaLockOutcome.ABORT_STARTUP;
        }
        throw exception;
    }

    private static boolean verifyLegacyStartupLock() throws SQLException {
        try (Connection connection = ConfigHandler.databaseType.isPostgreSQL()
                ? Database.openMaintenanceConnection(true)
                : Database.getConnection(true, 0)) {
            if (connection == null) {
                return false;
            }
            try (Statement statement = connection.createStatement()) {
                return ConfigHandler.checkDatabaseLock(statement, true);
            }
        }
    }

    private static void createSchemaTables(boolean createIndexes) throws SQLException {
        if (createIndexes) {
            Database.createDatabaseTables(ConfigHandler.prefix, false, null, ConfigHandler.databaseType, false);
        }
        else {
            Database.createDatabaseTables(ConfigHandler.prefix, false, null, ConfigHandler.databaseType, false, false);
        }
        var profile = ConfigHandler.databaseSnapshot();
        if (profile.capabilities() == null && profile.initialization() != null) {
            DatabaseResources.active().setProfile(profile.initialization(), profile.initialization().capabilities());
        }
    }

    private static boolean claimPostSchemaRelationalLock(boolean startup) throws SQLException {
        try {
            Database.claimRelationalDatabaseLock(true, null, startup);
            return true;
        }
        catch (RelationalDatabaseLock.DatabaseLockClaimException claimException) {
            if (startup) {
                return false;
            }
            throw claimException;
        }
    }
}

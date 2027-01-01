package net.coreprotect.services;

import java.util.Objects;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;

/** Pure target and connection comparisons used before a reload touches either connection pool. */
final class DatabaseReloadPolicy {
    private DatabaseReloadPolicy() {}

    static boolean sameDatabaseTarget(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        if (previous == null || next == null || previous.databaseType() != next.databaseType()) {
            return false;
        }
        if (!Objects.equals(previous.tablePrefix(), next.tablePrefix())) {
            return false;
        }
        DatabaseType type = next.databaseType();
        if (type == null) {
            return false;
        }
        if (type.isMySQL()) {
            return previous.mysqlPort() == next.mysqlPort()
                    && Objects.equals(previous.mysqlHost(), next.mysqlHost())
                    && Objects.equals(previous.mysqlDatabase(), next.mysqlDatabase());
        }
        return previous.postgresPort() == next.postgresPort()
                && Objects.equals(previous.postgresHost(), next.postgresHost())
                && Objects.equals(previous.postgresDatabase(), next.postgresDatabase())
                && Objects.equals(previous.postgresSchema(), next.postgresSchema());
    }

    static boolean sameDatabaseConnectionSettings(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        if (previous == null || next == null) {
            return false;
        }
        if (previous.databaseLockEnabled() != next.databaseLockEnabled()) {
            return false;
        }
        DatabaseType type = next.databaseType();
        if (type == null || previous.databaseType() != type) {
            return false;
        }
        if (type.isMySQL()) {
            return previous.maximumPoolSize() == next.maximumPoolSize()
                    && previous.mariaDbConfigured() == next.mariaDbConfigured()
                    && previous.mysqlUseSsl() == next.mysqlUseSsl()
                    && previous.mysqlAllowPublicKeyRetrieval() == next.mysqlAllowPublicKeyRetrieval()
                    && Objects.equals(previous.mysqlUsername(), next.mysqlUsername())
                    && Objects.equals(previous.mysqlPassword(), next.mysqlPassword());
        }
        return previous.maximumPoolSize() == next.maximumPoolSize()
                && previous.postgresAsyncCommit() == next.postgresAsyncCommit()
                && Objects.equals(previous.postgresSslMode(), next.postgresSslMode())
                && Objects.equals(previous.postgresUsername(), next.postgresUsername())
                && Objects.equals(previous.postgresPassword(), next.postgresPassword());
    }

    static boolean requiresDatabaseRestart(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        if (!sameDatabaseTarget(previous, next)) {
            return true;
        }
        return !sameDatabaseConnectionSettings(previous, next);
    }
}

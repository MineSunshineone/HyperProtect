package top.minesunshineone.hyperprotect.database.mysql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import net.coreprotect.config.AutoPurgePolicy;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor.CancellationCheck;

/** Autocommit batches shared by manual and scheduled MySQL/MariaDB retention. */
public final class MysqlPurgeExecutor {
    private static final int BATCH_SIZE = 10_000;

    private MysqlPurgeExecutor() {}

    @FunctionalInterface
    public interface Update {
        long execute(String sql) throws SQLException, InterruptedException;
    }

    public static long purge(Connection connection, String prefix, PurgeFilter filter, AutoPurgePolicy policy,
            CancellationCheck cancel) throws SQLException, InterruptedException {
        String p = TablePrefix.of(prefix).raw();
        Update update = sql -> {
            if (cancel != null) cancel.check();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(30);
                return statement.executeUpdate();
            }
        };
        long removed = 0;
        for (String table : policy.tables()) {
            String where = filter.deleteCondition(table, p, DatabaseType.MYSQL);
            if (where != null) removed += batches(connection, "DELETE FROM " + p + table + " WHERE " + where, update);
        }
        if (policy.allTables()) removed += purgeSpawns(connection, p, filter, update);
        return removed;
    }

    public static long purgeSpawns(Connection connection, String prefix, PurgeFilter filter, Update update)
            throws SQLException, InterruptedException {
        String spawn = prefix + "entity_spawn";
        String scope = " WHERE removed=1 AND time < " + filter.endTime() + " AND time >= " + filter.startTime()
                + (filter.worldId() > 0 ? " AND wid = " + filter.worldId() : "");
        batches(connection, "UPDATE " + spawn + " SET kill_rowid=NULL" + scope
                + " AND kill_rowid IS NOT NULL AND NOT EXISTS (SELECT 1 FROM " + prefix + "entity WHERE rowid="
                + spawn + ".kill_rowid)", update);
        batches(connection, "UPDATE " + spawn + " SET block_rowid=NULL" + scope
                + " AND block_rowid IS NOT NULL AND NOT EXISTS (SELECT 1 FROM " + prefix + "block WHERE rowid="
                + spawn + ".block_rowid)", update);
        return batches(connection, "DELETE FROM " + spawn + " WHERE " + filter.unreferencedSpawnCondition(prefix), update);
    }

    public static long batches(Connection connection, String sql, Update update) throws SQLException, InterruptedException {
        String batch = sql + " LIMIT " + BATCH_SIZE;
        long total = 0;
        long count;
        do {
            count = update.execute(batch);
            total += count;
            Database.renewRelationalLockOnConnection(connection);
        } while (count == BATCH_SIZE);
        return total;
    }
}

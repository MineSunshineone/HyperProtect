package top.minesunshineone.hyperprotect.database.mysql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

import net.coreprotect.database.DatabaseSqlDialect;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.capability.MysqlDialectProfile;

/**
 * MySQL / MariaDB schema DDL and deferred online index maintenance helpers.
 *
 * <p>Mirrors {@code PostgresSchema} for the MySQL-family backend (MySQL 8.0 / 8.4 / 9.x and
 * MariaDB 10.x / 11.x+), keeping table creation and online index verification decoupled from
 * {@link net.coreprotect.database.Database}.
 *
 * <p>All tables explicitly declare {@code DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci}
 * to align with {@code connectionCollation=utf8mb4_unicode_ci} and prevent collation-mix errors or
 * index-bypassing coercions on MySQL 8+/9+ ({@code utf8mb4_0900_ai_ci}) and MariaDB 11.8+
 * ({@code utf8mb4_uca1400_ai_ci}).
 */
public final class MysqlSchema {

    public static final String TABLE_OPTIONS = "ENGINE=InnoDB DEFAULT CHARACTER SET "
            + MysqlDialectProfile.DEFAULT_CHARACTER_SET
            + " COLLATE " + MysqlDialectProfile.DEFAULT_COLLATION;

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    private MysqlSchema() {
        throw new IllegalStateException("MySQL schema utility class");
    }

    /**
     * Builds the ordered {@code CREATE TABLE IF NOT EXISTS} DDL statements for all core
     * HyperProtect tables on MySQL / MariaDB.
     */
    public static List<String> buildCreateTableStatements(String prefix) {
        String resolvedPrefix = prefix == null ? "" : prefix;
        return List.of(
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "art_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,art TEXT, INDEX(id)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "block(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data int, meta mediumblob, blockdata blob, action tinyint, rolled_back tinyint, INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(time)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "chat(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, message varchar(16000), INDEX(time), INDEX(user,time), INDEX(wid,x,z,y,time), INDEX message_prefix_index(message(16))) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "command(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, message varchar(16000), INDEX(time), INDEX(user,time), INDEX(wid,x,z,y,time), INDEX message_prefix_index(message(16))) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "container(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data int, amount int, metadata mediumblob, action tinyint, rolled_back tinyint, INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "entity_container(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, entity_spawn_rowid int NOT NULL, wid int, x int, y int, z int, type int, data int, amount int, metadata mediumblob, action tinyint, rolled_back tinyint, INDEX(wid,x,z,y,time), INDEX(entity_spawn_rowid,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "entity_interaction(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, entity_spawn_rowid int NOT NULL, wid int, x int, y int, z int, type int, action tinyint, metadata mediumblob, rolled_back tinyint, INDEX(wid,x,z,y,time), INDEX(entity_spawn_rowid,time), INDEX(user,time), INDEX(type,time), INDEX(action,time)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "item(rowid bigint NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, user int, wid int, x int, y int, z int, type int, data mediumblob, amount int, action tinyint, rolled_back tinyint, INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(type,time), INDEX(rolled_back,time,action)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "database_lock(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),status tinyint,time int) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "entity(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, data mediumblob) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "entity_spawn(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,block_rowid bigint,kill_rowid int,uuid varchar(36),wid int,current_wid int,origin_x double,origin_y double,origin_z double,x double,y double,z double,yaw float,pitch float,data mediumblob NULL,removed tinyint, UNIQUE INDEX(uuid), UNIQUE INDEX entity_spawn_kill_rowid_index(kill_rowid), INDEX entity_spawn_block_rowid_index(block_rowid,removed), INDEX(time), INDEX(wid), INDEX(current_wid,x,z)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "entity_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,entity varchar(255), INDEX(id)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "material_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,material varchar(255), INDEX(id)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "blockdata_map(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,data_hash char(64),data longtext, INDEX(id), UNIQUE INDEX(data_hash)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "session(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, action tinyint, INDEX(wid,x,z,time), INDEX(action,time), INDEX(user,time), INDEX(time)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "sign(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int, user int, wid int, x int, y int, z int, action tinyint, color int, color_secondary int, data tinyint, waxed tinyint, face tinyint, line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT, rolled_back tinyint DEFAULT 0, INDEX(wid,x,z,y,time), INDEX(user,time), INDEX(time)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "skull(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid), time int, owner varchar(255), skin text) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "user(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,user varchar(100),uuid varchar(64), INDEX(user), INDEX(uuid)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "username_log(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,uuid varchar(64),user varchar(100), INDEX(uuid,user)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "version(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),time int,version varchar(64)) " + TABLE_OPTIONS,
                "CREATE TABLE IF NOT EXISTS " + resolvedPrefix + "world(rowid int NOT NULL AUTO_INCREMENT,PRIMARY KEY(rowid),id int,world varchar(255), INDEX(id)) " + TABLE_OPTIONS);
    }

    /**
     * Executes all MySQL / MariaDB {@code CREATE TABLE IF NOT EXISTS} statements on {@code statement}.
     */
    public static void createTables(Statement statement, String prefix) throws SQLException {
        Objects.requireNonNull(statement, "statement");
        for (String ddl : buildCreateTableStatements(prefix)) {
            statement.executeUpdate(ddl);
        }
    }

    /**
     * Builds the online {@code ALTER TABLE ... ADD INDEX} statement for {@code entity_spawn(block_rowid, removed)}.
     */
    public static String buildSpawnBlockIndexDdl(String prefix) {
        String table = (prefix == null ? "" : prefix) + "entity_spawn";
        return "ALTER TABLE " + DatabaseSqlDialect.quoteIdentifier(table, DatabaseType.MYSQL)
                + " ADD INDEX entity_spawn_block_rowid_index(block_rowid,removed), ALGORITHM=INPLACE, LOCK=NONE";
    }

    private static final String SPAWN_INDEX_QUERY = "SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=? "
                + "GROUP BY index_name HAVING MAX(CASE WHEN seq_in_index=1 AND column_name='block_rowid' THEN 1 ELSE 0 END)=1 "
                + "AND MAX(CASE WHEN seq_in_index=2 AND column_name='removed' THEN 1 ELSE 0 END)=1";

    public static boolean hasSpawnBlockIndex(Connection connection, String prefix) throws SQLException {
        try (PreparedStatement check = connection.prepareStatement(SPAWN_INDEX_QUERY)) {
            check.setQueryTimeout(5);
            check.setString(1, prefix + "entity_spawn");
            try (ResultSet rs = check.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Verifies that {@code <prefix>entity_spawn} has a composite index on {@code (block_rowid, removed)}.
     * When {@code allowDdl} is {@code true}, creates it online using {@code ALGORITHM=INPLACE, LOCK=NONE};
     * otherwise logs a warning with the exact manual fallback SQL.
     */
    public static void ensureSpawnBlockIndex(Connection connection, String prefix, boolean allowDdl) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        String resolvedPrefix = prefix == null ? "" : prefix;
        String table = resolvedPrefix + "entity_spawn";
        String ddlSql = buildSpawnBlockIndexDdl(resolvedPrefix);
        try (PreparedStatement check = connection.prepareStatement(SPAWN_INDEX_QUERY)) {
            check.setQueryTimeout(5);
            check.setString(1, table);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
            if (!allowDdl) {
                LOGGER.warning("Missing MySQL entity lookup index. During maintenance, enable mysql-index-maintenance and /hp reload, or run: " + ddlSql);
                return;
            }
            try (Statement ddl = connection.createStatement()) {
                ddl.setQueryTimeout(60);
                ddl.executeUpdate(ddlSql);
            }
            catch (SQLException failure) {
                // Another server sharing this schema may have created the index concurrently.
                try (ResultSet rs = check.executeQuery()) {
                    if (!rs.next()) {
                        throw failure;
                    }
                }
            }
        }
        catch (SQLException e) {
            LOGGER.warning("MySQL index maintenance incomplete; check privileges and retry during maintenance with /hp reload. Manual SQL if the index is missing: " + ddlSql);
            throw e;
        }
    }
}

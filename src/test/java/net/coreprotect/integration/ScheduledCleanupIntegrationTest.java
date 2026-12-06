package net.coreprotect.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.cleanup.CleanupEngine;
import top.minesunshineone.hyperprotect.cleanup.CleanupRule;
import top.minesunshineone.hyperprotect.cleanup.CleanupSettings;

/** Optional real JDBC tests. Point the integration URL at a disposable database with CREATE TABLE privileges. */
@Tag("integration")
class ScheduledCleanupIntegrationTest {
    // Chunks/partitions span [0,100) and [100,200); the cutoff splits the second slice.
    private static final int CUTOFF = 150;

    @Test
    void mysqlScopedCleanup() throws Exception {
        try (Connection c = connect("MYSQL"); Fixture f = new Fixture(c, DatabaseType.MYSQL)) {
            scopedBlocks(f);
        }
    }

    @Test
    void nativePartitionCleanup() throws Exception {
        try (Connection c = connect("PG"); Fixture f = new Fixture(c, DatabaseType.POSTGRESQL)) {
            scopedBlocks(f);
            unscopedChat(f);
        }
    }

    @Test
    void timescaleCompressedAndWritableChunks() throws Exception {
        try (Connection c = connect("PG"); Fixture f = new Fixture(c, DatabaseType.POSTGRESQL_TIMESCALEDB)) {
            assumeTrue(!f.values("SELECT extversion FROM pg_extension WHERE extname='timescaledb'").isEmpty(),
                    "TimescaleDB extension not installed in this database");
            scopedBlocks(f);
            unscopedChat(f);
        }
    }

    private static Connection connect(String backend) throws SQLException {
        String env = "HYPERPROTECT_" + backend + "_INTEGRATION_";
        String url = System.getenv(env + "URL");
        assumeTrue(url != null && !url.isBlank(), env + "URL not configured");
        return DriverManager.getConnection(url, System.getenv(env + "USER"), System.getenv(env + "PASSWORD"));
    }

    private static void scopedBlocks(Fixture f) throws Exception {
        String user = f.type.getUserColumn();
        boolean ts = f.type.isTimescaleDB();
        f.create("user", "(rowid INTEGER PRIMARY KEY, " + user + " VARCHAR(64))");
        f.create("world", "(id INTEGER PRIMARY KEY, world VARCHAR(64))");
        f.create("entity_spawn", "(rowid BIGINT PRIMARY KEY, removed INTEGER, block_rowid BIGINT, kill_rowid BIGINT)");
        f.events("block", ", " + user + " INTEGER, wid INTEGER, action INTEGER, type INTEGER, data INTEGER");
        f.insert("user", "(1,'#water'),(2,'#TNT'),(3,'Steve')");
        f.insert("world", "(1,'World'),(2,'world')");
        f.insert("entity_spawn", "(1,0,8,123),(2,1,2,456)");
        f.insert("block", "(1,148,1,1,0,0,0),"       // eligible
                + "(2,149,1,1,3,1,456),"             // removed spawn no longer protects the block or kill
                + "(3,149,99,1,0,0,0),"              // missing actor mapping
                + "(4,149,2,1,0,0,0),"               // excluded #TNT
                + "(5,149,3,1,0,0,0),"               // real player
                + "(6,150,1,1,0,0,0),"               // exactly at cutoff
                + "(7,149,1,2,0,0,0),"               // wrong case: world != World
                + "(8,149,1,1,0,0,0),"               // live block_rowid
                + "(9,149,1,1,3,1,123),"             // live kill_rowid
                + "(10,10,1,1,0,0,0)");              // eligible unless compressed
        if (ts) {
            f.compressCold("block");
        }
        else {
            f.insert("block", "(11,NULL,1,1,0,0,0)");
        }

        if (f.type.isPostgreSQL()) {
            f.create("rollback_state", "(table_id INTEGER, event_rowid BIGINT, event_time BIGINT, PRIMARY KEY(table_id,event_rowid))");
            // Exact match; other table; same table/id but wrong time; live block.
            f.insert("rollback_state", "(0,1,148),(1,1,148),(0,2,148),(0,8,149)");
        }
        CleanupRule rule = new CleanupRule("scoped", List.of("block"), Duration.ofDays(1), "non-player",
                List.of(), List.of("#tnt"), List.of("World"));
        List<String> before = f.ids("block");
        for (boolean dry : List.of(true, false)) {
            CleanupEngine.Result result = f.run(rule, dry);
            assertEquals(ts ? 2 : 3, result.rows());
            assertEquals(ts ? 1 : 0, result.compressedChunksSkipped());
            assertEquals(0, result.slicesDropped());
            assertEquals(dry ? before : List.of("3", "4", "5", "6", "7", "8", "9", ts ? "10" : "11"), f.ids("block"));
            if (ts) {
                assertEquals(List.of("0:true", "100:false"), f.chunks("block"));
            }
            if (f.type.isPostgreSQL()) {
                assertEquals(dry ? 0 : 1, result.rollbackStateRows());
                assertEquals(dry ? List.of("0:1:148", "0:2:148", "0:8:149", "1:1:148")
                                : List.of("0:2:148", "0:8:149", "1:1:148"),
                        f.values("SELECT concat_ws(':',table_id,event_rowid,event_time) FROM " + f.p
                                + "rollback_state ORDER BY table_id,event_rowid"));
            }
        }
    }

    private static void unscopedChat(Fixture f) throws Exception {
        f.events("chat", "");
        f.insert("chat", "(1,10),(2,149),(3,150)");
        if (f.type.isTimescaleDB()) {
            f.compressCold("chat");
        }
        CleanupRule all = new CleanupRule("chat", List.of("chat"), Duration.ofDays(1), "all", List.of(), List.of(), List.of());
        for (boolean dry : List.of(true, false)) {
            CleanupEngine.Result result = f.run(all, dry);
            assertEquals(1, result.slicesDropped()); // fully expired (compressed on Timescale)
            assertEquals(1, result.rows());          // boundary slice: only the row below cutoff
            assertEquals(dry ? List.of("1", "2", "3") : List.of("3"), f.ids("chat"));
            if (f.type.isTimescaleDB()) {
                assertEquals(dry ? List.of("0:true", "100:false") : List.of("100:false"), f.chunks("chat"));
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Connection c;
        final DatabaseType type;
        final String p = "scit_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + "_";
        final List<String> created = new ArrayList<>();

        Fixture(Connection c, DatabaseType type) {
            this.c = c;
            this.type = type;
        }

        CleanupEngine.Result run(CleanupRule rule, boolean dry) throws Exception {
            CleanupSettings settings = new CleanupSettings(true, LocalTime.MIDNIGHT, ZoneOffset.UTC, 0, 1, 0, 90, true, List.of(rule));
            return CleanupEngine.execute(c, p, type, settings, rule, CUTOFF, dry, CleanupEngine.Control.NONE);
        }

        void events(String name, String extraColumns) throws SQLException {
            boolean nativePg = type == DatabaseType.POSTGRESQL;
            create(name, "(rowid BIGINT" + (type == DatabaseType.MYSQL ? " PRIMARY KEY" : " NOT NULL")
                    + ", time BIGINT" + (type.isTimescaleDB() ? " NOT NULL" : "") + extraColumns + ")"
                    + (nativePg ? " PARTITION BY RANGE(time)" : ""));
            if (nativePg) {
                create(name + "_cold", "PARTITION OF " + p + name + " FOR VALUES FROM (0) TO (100)");
                create(name + "_warm", "PARTITION OF " + p + name + " FOR VALUES FROM (100) TO (200)");
                if (name.equals("block")) {
                    create(name + "_null", "PARTITION OF " + p + name + " DEFAULT");
                }
            }
            else if (type.isTimescaleDB()) {
                sql("SELECT create_hypertable('" + p + name + "', by_range('time', 100))");
                sql("ALTER TABLE " + p + name + " SET (timescaledb.compress, timescaledb.compress_orderby='time DESC')");
            }
        }

        void compressCold(String name) throws SQLException {
            sql("SELECT compress_chunk(c) FROM show_chunks('" + p + name + "', older_than => 100::bigint) c");
            assertEquals(List.of("0:true", "100:false"), chunks(name));
        }

        List<String> chunks(String name) throws SQLException {
            return values("SELECT range_start_integer::text || ':' || is_compressed::text FROM timescaledb_information.chunks"
                    + " WHERE hypertable_schema=current_schema() AND hypertable_name='" + p + name + "' ORDER BY range_start_integer");
        }

        void create(String name, String definition) throws SQLException {
            sql("CREATE TABLE " + p + name + " " + definition);
            created.add(p + name); // Never adopt a pre-existing table, even if CREATE fails.
        }

        void insert(String table, String rows) throws SQLException {
            sql("INSERT INTO " + p + table + " VALUES " + rows);
        }

        void sql(String sql) throws SQLException {
            try (Statement s = c.createStatement()) {
                s.execute(sql);
            }
        }

        List<String> ids(String table) throws SQLException {
            return values("SELECT rowid FROM " + p + table + " ORDER BY rowid");
        }

        List<String> values(String sql) throws SQLException {
            List<String> result = new ArrayList<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
            return result;
        }

        @Override
        public void close() throws SQLException {
            SQLException failure = null;
            for (int i = created.size() - 1; i >= 0; i--) {
                try {
                    sql("DROP TABLE IF EXISTS " + created.get(i));
                }
                catch (SQLException e) {
                    if (failure == null) {
                        failure = e;
                    }
                    else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}

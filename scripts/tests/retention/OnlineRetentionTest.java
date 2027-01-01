package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.coreprotect.config.AutoPurgePolicy;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.WorldUtils;
import top.minesunshineone.hyperprotect.database.PurgeLease;

class OnlineRetentionTest {
    private static final long DAY = 86400, NOW = 1700000000;

    private static Config load(String text) throws Exception {
        Config config = new Config();
        config.load(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        return config;
    }

    @Test void disabledLegacyAndDailyConfiguration() throws Exception {
        assertEquals(0, load("").autoPurgeRetentionSeconds());
        Config old = load("auto-purge: true\nauto-purge-time: 30d");
        assertEquals(30 * DAY, old.autoPurgeRetentionSeconds());
        assertEquals(AutoPurgePolicy.DEFAULT, old.AUTO_PURGE_POLICY);
        Config daily = load("auto-purge: 90d\nauto-purge-time: \"03:30\" # server clock\n"
                + "auto-purge-tables: chat, command,chat\nauto-purge-world: world_nether");
        assertEquals(90 * DAY, daily.autoPurgeRetentionSeconds());
        assertEquals(new AutoPurgePolicy(LocalTime.of(3, 30), List.of("chat", "command"), "world_nether"), daily.AUTO_PURGE_POLICY);
    }

    @Test void invalidScopeOrScheduleNeverTurnsIntoAGlobalPurge() throws Exception {
        for (String option : List.of("time: 24:00", "time: 1:30", "time: 03:30:00", "time: 3d", "time: ''",
                "world: unknown", "world: ''\nauto-purge-tables: chat", "tables: chat,", "tables: chat,wrong",
                "tables: all,chat", "tables: block", "tables: entity", "tables: ''", "table: chat")) {
            assertEquals(0, load("auto-purge: 90d\nauto-purge-" + option).autoPurgeRetentionSeconds(), option);
        }
        assertEquals(0, load("auto-purge: true\nauto-purge-time: '03:30'").autoPurgeRetentionSeconds());
        assertEquals(0, load("auto-purge: 23h").autoPurgeRetentionSeconds());
    }

    @Test void dailyDispatchMatchesOnlyOneLocalMinuteAndNeverAlsoRunsEverySixHours() throws Exception {
        Config config = load("auto-purge: 30d\nauto-purge-time: '03:30'");
        CoreProtectRuntime previous = CoreProtectRuntime.hasBoundActiveRuntime() ? CoreProtectRuntime.active() : null;
        CoreProtectRuntime runtime = new CoreProtectRuntime();
        CoreProtectRuntime.bindActive(runtime);
        var jobs = new ArrayList<Runnable>();
        var now = LocalDateTime.of(2027, 1, 1, 3, 30);
        var maintenance = runtime.databaseResources().maintenance();
        try (var globals = mockStatic(Config.class)) {
            globals.when(Config::getGlobal).thenReturn(config);
            CacheHandler.dispatchPeriodicAutoPurge(21600, DatabaseType.MYSQL, 30 * DAY, jobs::add);
            maintenance.dispatchDailyAutoPurge(now.minusSeconds(1), jobs::add);
            maintenance.dispatchDailyAutoPurge(now.plusMinutes(1), jobs::add);
            assertTrue(jobs.isEmpty());
            assertThrows(RejectedExecutionException.class, () -> maintenance.dispatchDailyAutoPurge(now,
                    task -> { throw new RejectedExecutionException(); }));
            maintenance.dispatchDailyAutoPurge(now, jobs::add);
            maintenance.dispatchDailyAutoPurge(now.plusSeconds(59), jobs::add);
            maintenance.dispatchDailyAutoPurge(now.minusDays(1), jobs::add);
            assertEquals(1, jobs.size());
            maintenance.dispatchDailyAutoPurge(now.plusDays(1), jobs::add);
            assertEquals(2, jobs.size());
        }
        finally {
            CoreProtectRuntime.bindActive(previous);
        }
    }

    @Test void intervalDispatchCoversEveryBackendAndHonorsMinimumAge() {
        var jobs = new ArrayList<Runnable>();
        for (DatabaseType type : DatabaseType.values()) {
            CacheHandler.dispatchPeriodicAutoPurge(21600, type, DAY, jobs::add);
            CacheHandler.dispatchPeriodicAutoPurge(21601, type, DAY, jobs::add);
            CacheHandler.dispatchPeriodicAutoPurge(21600, type, DAY - 1, jobs::add);
        }
        assertEquals(DatabaseType.values().length, jobs.size());
    }

    @Test void mysqlCutoffKeepsTheWriterAndRejectsConflictingMaintenance() {
        boolean running = ConfigHandler.serverRunning;
        ConfigHandler.serverRunning = true;
        PurgeFilter filter = new PurgeFilter(0, NOW - DAY, 0, null, List.of(), List.of(), List.of(), false);
        try (var lease = PurgeLease.acquire(DatabaseType.MYSQL, filter)) {
            assertTrue(lease.acquired());
            assertTrue(lease.online());
            assertFalse(ConfigHandler.purgeRunning);
            assertTrue(Database.databaseAccessAllowed(false));
            assertEquals(Consumer.OperationStartResult.PURGE_RUNNING, Consumer.claimRollback("retention-test"));
            assertEquals(Consumer.OperationStartResult.PURGE_RUNNING, Consumer.beginDatabaseReload());
        }
        finally {
            ConfigHandler.serverRunning = running;
        }
        assertFalse(Consumer.isBackgroundPurgeRunning());
    }

    @Test void scheduledMysqlHonorsScopeMigrationAndLeaseRelease() throws Exception {
        Config config = load("auto-purge: 30d\nauto-purge-tables: chat");
        CoreProtectRuntime previous = CoreProtectRuntime.hasBoundActiveRuntime() ? CoreProtectRuntime.active() : null;
        CoreProtectRuntime runtime = new CoreProtectRuntime();
        DatabaseType oldType = ConfigHandler.databaseType;
        boolean running = ConfigHandler.serverRunning, migrating = ConfigHandler.migrationRunning;
        long rows = ConfigHandler.autoPurgeRowsPurged.get();
        String prefix = ConfigHandler.prefix;
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenAnswer(i -> {
            assertTrue(runtime.isBackgroundPurgeRunning());
            return 17;
        });
        try (var globals = mockStatic(Config.class); var db = mockStatic(Database.class)) {
            CoreProtectRuntime.bindActive(runtime);
            runtime.markEnabled();
            globals.when(Config::getGlobal).thenReturn(config);
            ConfigHandler.serverRunning = true;
            ConfigHandler.databaseType = DatabaseType.MYSQL;
            ConfigHandler.prefix = "hp_";
            var owner = runtime.databaseResources();
            db.when(() -> Database.openOnlinePurgeConnection(owner)).thenReturn(connection);
            db.when(() -> Database.runAutoPurge(same(connection), eq(DatabaseType.MYSQL), eq("hp_"),
                    eq(30 * DAY), anyLong(), same(config.AUTO_PURGE_POLICY), any())).thenCallRealMethod();
            ConfigHandler.migrationRunning = true;
            owner.maintenance().runAutoPurgeIfEnabled();
            db.verify(() -> Database.openOnlinePurgeConnection(owner), never());
            ConfigHandler.migrationRunning = false;
            owner.maintenance().runAutoPurgeIfEnabled();
            assertEquals(rows + 17, ConfigHandler.autoPurgeRowsPurged.get());
            assertFalse(runtime.isBackgroundPurgeRunning());
            verify(connection).prepareStatement(startsWith("DELETE FROM hp_chat WHERE time < "));
            verify(connection).close();
        }
        finally {
            ConfigHandler.autoPurgeRowsPurged.set(rows);
            ConfigHandler.databaseType = oldType;
            ConfigHandler.prefix = prefix;
            ConfigHandler.serverRunning = running;
            ConfigHandler.migrationRunning = migrating;
            CoreProtectRuntime.bindActive(previous);
        }
    }

    @Test void mysqlBatchesUntilShortPageAndProtectsLiveReferences() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        List<String> sql = new ArrayList<>();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            sql.add(invocation.getArgument(0));
            return statement;
        });
        when(statement.executeUpdate()).thenReturn(10000, 3, 0);
        var result = Database.runAutoPurge(connection, DatabaseType.MYSQL, "hp_", DAY, NOW, () -> {});
        assertEquals(10003, result.rowsDeleted());
        assertEquals(0, result.chunksOrPartitionsDropped());
        assertEquals(sql.get(0), sql.get(1));
        assertTrue(sql.stream().allMatch(q -> q.endsWith(" LIMIT 10000") && q.contains("time < " + (NOW - DAY))));
        assertTrue(sql.stream().anyMatch(q -> q.contains("hp_entity_container") && q.contains("es.removed = 0")));
        assertTrue(sql.stream().anyMatch(q -> q.contains("hp_block WHERE") && q.contains("es.block_rowid")));
        assertTrue(sql.stream().anyMatch(q -> q.contains("DELETE FROM hp_entity_spawn") && q.contains("removed=1")));
        assertTrue(sql.stream().noneMatch(q -> q.contains("OPTIMIZE") || q.contains("hp_user")));
    }

    @Test void selectedTablesAndWorldAlwaysUseBoundedDeletesEvenOnTimescale() throws Exception {
        var policy = new AutoPurgePolicy(null, List.of("chat", "command"), "world_nether");
        try (var worlds = mockStatic(WorldUtils.class)) {
            for (DatabaseType type : DatabaseType.values()) {
                Connection connection = mock(Connection.class);
                PreparedStatement statement = mock(PreparedStatement.class);
                List<String> sql = new ArrayList<>();
                when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                    sql.add(invocation.getArgument(0));
                    return statement;
                });
                worlds.when(() -> WorldUtils.findWorldId(connection, "world_nether")).thenReturn(-1, 0, 7);
                assertNull(Database.runAutoPurge(connection, type, "hp_", DAY, NOW, policy, null));
                assertNull(Database.runAutoPurge(connection, type, "hp_", DAY, NOW, policy, null));
                verifyNoInteractions(connection);
                var result = Database.runAutoPurge(connection, type, "hp_", DAY, NOW, policy, null);
                assertEquals(0, result.chunksOrPartitionsDropped());
                assertEquals(2, sql.size());
                assertTrue(sql.get(0).startsWith("DELETE FROM hp_chat "));
                assertTrue(sql.get(1).startsWith("DELETE FROM hp_command "));
                assertTrue(sql.stream().allMatch(q -> q.contains("wid = 7") && q.contains("LIMIT 10000")));
            }
        }
    }

    @Test void mysqlStopsBetweenBatchesAndOnFailure() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(10000).thenThrow(new SQLException("connection lost"));
        var checks = new AtomicInteger();
        assertThrows(InterruptedException.class, () -> Database.runAutoPurge(connection, DatabaseType.MYSQL, "hp_", DAY, NOW,
                () -> { if (checks.incrementAndGet() > 1) throw new InterruptedException(); }));
        verify(statement).executeUpdate();
        assertThrows(SQLException.class, () -> Database.runAutoPurge(connection, DatabaseType.MYSQL, "hp_", DAY, NOW, null));
        verify(statement, times(2)).executeUpdate();
    }
}

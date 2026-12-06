package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import top.minesunshineone.hyperprotect.cleanup.MaintenanceGate;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.FilterMode;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.Options;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.StartResult;

class MysqlToPostgresMigratorCheckpointTest {

    private static final String TARGET = "hp_";

    @TempDir
    Path tempDir;

    private static void assertGateFree(String message) {
        assertTrue(MaintenanceGate.tryAcquire("cleanup"), message);
        MaintenanceGate.release("cleanup");
    }

    private Options options(FilterMode mode, long retainSeconds) {
        return new Options("co_", 0L, mode, 5_000, tempDir.resolve("cp.properties").toFile(), retainSeconds);
    }

    // ---- Options ----

    @Test
    void legacyFiveArgConstructorDisablesNonPlayerRetention() {
        Options legacy = new Options("co_", 123L, FilterMode.NONE, 5_000, null);
        assertEquals(0L, legacy.nonPlayerRetainSeconds());
        assertEquals(123L, legacy.minEpochSeconds());
        assertEquals(FilterMode.NONE, legacy.filterMode());
    }

    @Test
    void negativeRetentionRejected() {
        assertThrows(IllegalArgumentException.class, () -> options(FilterMode.CLEAN, -1L));
    }

    @Test
    void noRetentionDoesNotStampOrValidateLegacyProgress() {
        Properties cp = new Properties();
        assertEquals(0, MysqlToPostgresMigrator.bindBlockRetention(cp, 0, 100));
        assertTrue(cp.isEmpty());
        cp.setProperty("last_rowid.block", "legacy-value");
        assertEquals(0, MysqlToPostgresMigrator.bindBlockRetention(cp, 0, 200));
        assertEquals(1, cp.size());
        assertThrows(IllegalStateException.class, () -> MysqlToPostgresMigrator.bindBlockRetention(cp, 10, 200));
        cp.setProperty("options.non_player_retain_seconds", "0");
        assertEquals(0, MysqlToPostgresMigrator.bindBlockRetention(cp, 0, 200));
    }

    @Test
    void optInResumeReusesCutoffAndRejectsChangedOrMissingRetention() {
        Properties cp = new Properties();
        assertEquals(90, MysqlToPostgresMigrator.bindBlockRetention(cp, 10, 100));
        cp.setProperty("last_rowid.block", "42");
        assertEquals(90, MysqlToPostgresMigrator.bindBlockRetention(cp, 10, 200));
        assertThrows(IllegalStateException.class, () -> MysqlToPostgresMigrator.bindBlockRetention(cp, 11, 200));
        assertThrows(IllegalStateException.class, () -> MysqlToPostgresMigrator.bindBlockRetention(cp, 0, 200));
        cp.remove("options.non_player_min_epoch");
        assertThrows(IllegalStateException.class, () -> MysqlToPostgresMigrator.bindBlockRetention(cp, 10, 200));
    }

    // Run the real table dispatch and row writers against one old source row per table.
    // Actor 0 is deliberate: JDBC getInt(NULL) also yields 0.
    private static ResultSet row() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(3)).thenReturn("#hopper");
        when(rs.getString(5)).thenReturn("00000000-0000-0000-0000-000000000001");
        return rs;
    }

    private Set<String> migratedTables(FilterMode mode, long retain, ResultSet block) throws Exception {
        return migratedTables(mode, retain, block, "#hopper");
    }

    private Set<String> migratedTables(FilterMode mode, long retain, ResultSet block, String actorName) throws Exception {
        Connection mysql = mock(Connection.class);
        Statement dimensions = mock(Statement.class);
        when(mysql.createStatement()).thenReturn(dimensions);
        when(dimensions.executeQuery(anyString())).thenAnswer(call -> {
            ResultSet rs = row();
            when(rs.getString(3)).thenReturn(actorName);
            return rs;
        });
        when(mysql.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            ResultSet rs = sql.contains(" FROM co_block WHERE") ? block : row();
            when(ps.executeQuery()).thenReturn(rs);
            return ps;
        });

        Connection pg = mock(Connection.class);
        Statement sequences = mock(Statement.class);
        when(pg.createStatement()).thenReturn(sequences);
        Set<String> writes = new HashSet<>();
        when(pg.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            String table = sql.split(" ")[2].substring(TARGET.length());
            PreparedStatement ps = mock(PreparedStatement.class);
            doAnswer(i -> writes.add(table) ? 1 : 0).when(ps).executeUpdate();
            doAnswer(i -> { writes.add(table); return new int[] { 1 }; }).when(ps).executeBatch();
            when(ps.executeQuery()).thenAnswer(i -> row()); // skull profile INSERT ... RETURNING
            return ps;
        });
        MysqlToPostgresMigrator.execute(mysql, pg, TARGET, true, new Options("co_", 0, mode, 500, null, retain), null);
        return writes;
    }

    @Test
    void retentionChangesOnlyBlockAndPreservesEveryOtherTable() throws Exception {
        Set<String> otherTables = Set.of("world", "art_map", "entity_map", "material_map", "blockdata_map", "user",
                "username_log", "entity", "entity_spawn", "skull", "container", "entity_container", "item",
                "entity_interaction", "sign", "chat", "command", "session");
        Set<String> all = new HashSet<>(otherTables);
        all.add("block");
        assertEquals(all, migratedTables(FilterMode.NONE, 0, row()));
        assertEquals(otherTables, migratedTables(FilterMode.NONE, 10, row()));

        Set<String> clean = new HashSet<>(otherTables);
        clean.removeAll(Set.of("container", "entity_container", "item", "chat", "command", "session"));
        assertEquals(clean, migratedTables(FilterMode.CLEAN, 0, row()));
        assertEquals(clean, migratedTables(FilterMode.CLEAN, 10, row()));
    }

    @Test
    void retentionKeepsUnknownUserMissingMappingNullTimeAndRecentBlockRows() throws Exception {
        assertTrue(migratedTables(FilterMode.NONE, 3600, row(), "Steve").contains("block"));
        ResultSet nullUser = row();
        when(nullUser.wasNull()).thenReturn(true);
        ResultSet nullTime = row();
        when(nullTime.wasNull()).thenReturn(false, true);
        ResultSet unmapped = row();
        when(unmapped.getInt(3)).thenReturn(99);
        ResultSet recent = row();
        when(recent.getLong(2)).thenReturn(System.currentTimeMillis() / 1000);
        for (ResultSet block : new ResultSet[] { nullUser, nullTime, unmapped, recent }) {
            assertTrue(migratedTables(FilterMode.NONE, 3600, block).contains("block"));
        }
    }

    // ---- maintenance gate integration ----

    @Test
    void startRefusedWhileOtherMaintenanceHoldsGate() {
        assertTrue(MaintenanceGate.tryAcquire("cleanup"));
        AtomicBoolean ran = new AtomicBoolean(false);
        try {
            assertFalse(MysqlToPostgresMigrator.startAsync(options(FilterMode.NONE, 0L), null));
            StartResult result = MysqlToPostgresMigrator.startWith(() -> ran.set(true), Runnable::run);

            assertEquals(StartResult.MAINTENANCE_BUSY, result);
            assertFalse(ran.get());
            assertFalse(MysqlToPostgresMigrator.isRunning());
        }
        finally {
            MaintenanceGate.release("cleanup");
        }
    }

    @Test
    void gateHeldDuringRunAndReleasedAfterCompletion() {
        AtomicBoolean cleanupCouldAcquire = new AtomicBoolean(true);
        AtomicBoolean runningInside = new AtomicBoolean(false);

        StartResult result = MysqlToPostgresMigrator.startWith(() -> {
            runningInside.set(MysqlToPostgresMigrator.isRunning());
            boolean acquired = MaintenanceGate.tryAcquire("cleanup");
            cleanupCouldAcquire.set(acquired);
            if (acquired) {
                MaintenanceGate.release("cleanup");
            }
        }, Runnable::run);

        assertEquals(StartResult.STARTED, result);
        assertTrue(runningInside.get());
        assertFalse(cleanupCouldAcquire.get(), "cleanup must not start while migration holds the gate");
        assertFalse(MysqlToPostgresMigrator.isRunning());
        assertGateFree("gate must be released after migration ends");
    }

    @Test
    void gateReleasedWhenWorkerThrows() {
        StartResult result = MysqlToPostgresMigrator.startWith(() -> {
            throw new IllegalStateException("boom");
        }, Runnable::run);

        assertEquals(StartResult.STARTED, result);
        assertFalse(MysqlToPostgresMigrator.isRunning());
        assertEquals("boom", MysqlToPostgresMigrator.snapshot().lastError());
        assertGateFree("gate must be released when the worker throws");
    }

    @Test
    void gateReleasedWhenLaunchFails() {
        StartResult result = MysqlToPostgresMigrator.startWith(() -> { }, task -> {
            throw new IllegalStateException("cannot create thread");
        });

        assertEquals(StartResult.FAILED, result);
        assertFalse(MysqlToPostgresMigrator.isRunning());
        assertEquals("cannot create thread", MysqlToPostgresMigrator.snapshot().lastError());
        assertGateFree("gate must be released when launching fails");
    }

    @Test
    void secondStartWhileRunningDoesNotTouchGate() {
        AtomicReference<Runnable> pending = new AtomicReference<>();
        assertEquals(StartResult.STARTED, MysqlToPostgresMigrator.startWith(() -> { }, pending::set));
        assertTrue(MysqlToPostgresMigrator.isRunning());

        assertEquals(StartResult.ALREADY_RUNNING, MysqlToPostgresMigrator.startWith(() -> { }, Runnable::run));
        boolean stolen = MaintenanceGate.tryAcquire("cleanup");
        if (stolen) {
            MaintenanceGate.release("cleanup");
        }
        assertFalse(stolen, "first run still owns the gate");

        pending.get().run();
        assertFalse(MysqlToPostgresMigrator.isRunning());
        assertGateFree("gate must be released after the pending run finishes");
    }
}

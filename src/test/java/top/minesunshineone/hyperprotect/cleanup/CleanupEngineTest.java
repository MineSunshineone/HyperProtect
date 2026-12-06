package top.minesunshineone.hyperprotect.cleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.cleanup.CleanupEngine.TimeWindow;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;

class CleanupEngineTest {

    private static final long MIN = Long.MIN_VALUE;
    private static final long CUTOFF = 1_000L;
    private static final String BLOCK_GUARD = " AND NOT EXISTS (SELECT 1 FROM co_entity_spawn es WHERE es.removed = 0"
            + " AND es.block_rowid = t.rowid) AND NOT (t.action = 3 AND t.type <> 0 AND EXISTS (SELECT 1 FROM"
            + " co_entity_spawn es WHERE es.removed = 0 AND es.kill_rowid = t.data))";

    @Test
    void actorPatternsMatchExactAndPrefixCaseInsensitively() {
        assertTrue(CleanupEngine.actorMatches("#TNT", "#tnt"));
        assertTrue(CleanupEngine.actorMatches("#lava_flow", "#LAVA*"));
        assertTrue(CleanupEngine.actorMatches("#water", "#*"));
        assertFalse(CleanupEngine.actorMatches("Steve", "#*"));
        assertFalse(CleanupEngine.actorMatches("#tnt_minecart", "#tnt"));
        assertFalse(CleanupEngine.actorMatches(null, "#tnt"));
    }

    @Test
    void windowsOutsideExcludeCoveredRanges() {
        assertEquals(List.of(new TimeWindow(MIN, CUTOFF)), CleanupEngine.windowsOutside(List.of(), CUTOFF));
        assertEquals(List.of(new TimeWindow(MIN, 0), new TimeWindow(200, 500), new TimeWindow(600, CUTOFF)),
                CleanupEngine.windowsOutside(List.of(
                        new TimeWindow(500, 600), new TimeWindow(0, 100), new TimeWindow(100, 200),
                        new TimeWindow(50, 150), new TimeWindow(2_000, 3_000)), CUTOFF));
        assertEquals(List.of(new TimeWindow(MIN, 900)),
                CleanupEngine.windowsOutside(List.of(new TimeWindow(900, 1_200)), CUTOFF));
    }

    @Test
    void timeRangeInlinesBoundsAndOmitsUnboundedStart() {
        assertEquals("t.time < 1000", CleanupEngine.timeRange("t", new TimeWindow(MIN, CUTOFF)));
        assertEquals("d.time >= 100 AND d.time < 200", CleanupEngine.timeRange("d", new TimeWindow(100, 200)));
    }

    @Test
    void rejectsUnknownTablesPrefixesAndModes() {
        assertThrows(IllegalArgumentException.class, () -> CleanupEngine.validateTables(List.of("block", "user")));
        assertThrows(IllegalArgumentException.class, () -> CleanupEngine.validatePrefix("co_; DROP TABLE x"));
        assertThrows(IllegalArgumentException.class, () -> CleanupEngine.normalizeMode("everyone"));
        assertEquals(List.of("block", "chat"), CleanupEngine.validateTables(List.of("chat", "block")));
        assertEquals("non-player", CleanupEngine.normalizeMode("NON_PLAYER"));
    }

    @Test
    void wholeSliceDropsAreRefusedForTablesWithSidecars() {
        Connection unused = new FakeJdbc().connection();
        for (String table : List.of("block", "container", "item", "entity_container", "entity_interaction", "sign")) {
            assertThrows(IllegalArgumentException.class, () -> PostgresPurgeExecutor.dropExpiredSlices(
                    unused, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", table, CUTOFF, null), table);
        }
    }

    @Test
    void nonPlayerPostgresBatchesByMaterializedKeysetWithLiteralWindow() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(1, "#water"), row(2, "#tnt"), row(5, "#fire"), row(9, "Steve")));
        AtomicInteger call = new AtomicInteger();
        db.on("WITH batch", (sql, params) -> switch (call.getAndIncrement()) {
            case 0 -> rows(row(100L, 11L), row(99L, 10L));
            case 1 -> rows(row(101L, 12L));
            default -> throw new AssertionError("batch after a short batch");
        });
        db.on("DELETE FROM co_rollback_state", (sql, params) -> ((List<?>) params.get(1)).size());
        RecordingControl control = new RecordingControl(Integer.MAX_VALUE);

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL,
                rule("non-player", List.of("block"), List.of(), List.of("#tnt"), List.of()), false, control);

        assertNull(result.skippedReason());
        assertEquals(3L, result.rows());
        assertEquals(2, result.actorsMatched());
        assertEquals(1, result.actorsExcluded());
        assertEquals(3L, result.rollbackStateRows());
        assertEquals(List.of(2L, 1L), control.committed);

        List<FakeJdbc.Exec> batches = db.executed("WITH batch");
        assertEquals(2, batches.size());
        String actor = pgSnapshotGuard() + " AND NOT (LOWER(u.\"user\") = ?))";
        assertEquals("WITH batch AS MATERIALIZED (SELECT t.time, t.rowid FROM co_block t WHERE t.time < 1000"
                + actor + BLOCK_GUARD + " AND (t.time, t.rowid) > (?, ?)"
                + " ORDER BY t.time, t.rowid LIMIT 2) DELETE FROM co_block d USING batch b WHERE d.time < 1000"
                + " AND d.time = b.time AND d.rowid = b.rowid RETURNING d.time, d.rowid", batches.get(0).sql());
        String snapshot = "{\"1\":\"#water\",\"5\":\"#fire\"}";
        assertEquals(List.of(snapshot, "#tnt", MIN, MIN), params(batches.get(0), 4));
        assertEquals(List.of(snapshot, "#tnt", 100L, 11L), params(batches.get(1), 4));

        List<FakeJdbc.Exec> states = db.executed("DELETE FROM co_rollback_state");
        assertEquals("DELETE FROM co_rollback_state s USING unnest(?::bigint[], ?::bigint[]) AS b(rowid, time)"
                + " WHERE s.table_id = 0 AND s.event_rowid = b.rowid AND s.event_time = b.time", states.get(0).sql());
        assertEquals(List.of(100L, 99L), states.get(0).params().get(2));
        assertEquals(List.of(11L, 10L), states.get(0).params().get(1));
        assertEquals(List.of(12L), states.get(1).params().get(1));
        assertTrue(db.executed("co_entity ").isEmpty(), "kill payloads must be kept");
        assertEquals(2, db.commits);
        assertTrue(db.autoCommit);

        String text = result.describe();
        assertTrue(text.contains("cutoff=1000"), text);
        assertTrue(text.contains("例外 #tnt（现有 1 个 actor）"), text);
        assertFalse(text.contains("压缩"), text);
    }

    @Test
    void ruleWithoutMatchingActorsSkipsButStillReportsCutoffAndExclusions() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(2, "#tnt")));

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL,
                rule("non-player", List.of("block", "container"), List.of(), List.of("#TNT"), List.of()), false, null);

        assertNotNull(result.skippedReason());
        assertEquals(1, db.log.size()); // only the actor lookup ran
        String text = result.describe();
        assertTrue(text.contains("已跳过"), text);
        assertTrue(text.contains("cutoff=1000"), text);
        assertTrue(text.contains("例外 #TNT"), text);
    }

    @Test
    void timescaleDryRunWithoutMatchesReportsZeroCompressedChunks() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows());
        db.on("timescaledb_information.chunks", rows());

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB,
                rule("non-player", List.of("block"), List.of(), List.of(), List.of()), true, null);

        assertNotNull(result.skippedReason());
        assertEquals(0L, result.compressedChunksSkipped());
        String text = result.describe();
        assertTrue(text.contains("跳过已压缩块 0 个"), text);
        assertTrue(text.contains("例外 无"), text);
    }

    @Test
    void scopedTimescaleRuleDeletesPerUncompressedChunkAndNeverDecompresses() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("FROM co_user WHERE", rows(row(3, "#WaTeR"), row(4, "#lava_flow"), row(6, "Steve")));
        db.on("FROM co_world", rows(row(7, "world"), row(8, "World")));
        db.on("timescaledb_information.chunks", rows(row(0L, 100L, true), row(100L, 200L, false),
                row(500L, 600L, true), row(900L, 1_200L, false)));
        db.on("SET LOCAL timescaledb.enable_dml_decompression = off", (sql, params) -> 0);
        db.on("WITH batch", rows());

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB, true,
                rule("only", List.of("container"), List.of("#water", "#lava*"), List.of(), List.of("world")), false, null);

        FakeJdbc.Exec lookup = db.executed("FROM co_user WHERE").get(0);
        assertEquals("SELECT rowid, \"user\" FROM co_user WHERE LOWER(\"user\") = ? OR LOWER(\"user\") LIKE ? ESCAPE '!'",
                lookup.sql());
        assertEquals(List.of("#water", "#lava%"), params(lookup, 2));
        assertEquals(List.of("co_container", CUTOFF), params(db.executed("timescaledb_information.chunks").get(0), 2));

        List<FakeJdbc.Exec> batches = db.executed("WITH batch");
        assertEquals(2, batches.size());
        assertEquals("{\"3\":\"#WaTeR\",\"4\":\"#lava_flow\"}", batches.get(0).params().get(1));
        assertTrue(batches.get(0).sql().contains("WHERE t.time >= 100 AND t.time < 200" + pgSnapshotGuard() + ")"
                + " AND t.wid IN (7) AND (t.time, t.rowid)"), batches.get(0).sql());
        assertTrue(batches.get(0).sql().contains("WHERE d.time >= 100 AND d.time < 200 AND d.time = b.time"),
                batches.get(0).sql());
        assertTrue(batches.get(1).sql().contains("WHERE t.time >= 900 AND t.time < 1000 AND"), batches.get(1).sql());
        assertTrue(batches.get(1).sql().contains("WHERE d.time >= 900 AND d.time < 1000 AND"), batches.get(1).sql());
        // Every batch transaction disables DML decompression right before its DELETE.
        for (FakeJdbc.Exec batch : batches) {
            assertTrue(db.log.get(db.log.indexOf(batch) - 1).sql().startsWith("SET LOCAL"));
        }
        assertEquals(2L, result.compressedChunksSkipped());
        assertEquals(1, result.worldsMatched());
        assertTrue(result.describe().contains("跳过已压缩块 2 个（建议"), result.describe());
    }

    @Test
    void scopedRuleCanOptIntoCompressedChunks() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("FROM co_world", rows(row(7, "world")));
        db.on("timescaledb_information.chunks", rows(row(0L, 100L, true)));
        db.on("WITH batch", rows(row(10L, 1L)));
        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB, false,
                rule("all", List.of("chat"), List.of(), List.of(), List.of("world")), false, null);
        assertEquals(1, result.rows());
        assertEquals(0, result.compressedChunksSkipped());
    }

    @Test
    void unscopedRollbackTablesAlwaysUseBatchesOnTimescale() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("timescaledb_information.chunks", rows(row(0L, 100L, true), row(100L, 200L, false)));
        db.on("WITH batch", rows(row(150L, 7L)));
        db.on("DELETE FROM co_rollback_state", (sql, params) -> 1);

        // all + skip-compressed-chunks off: whole compressed chunks may be decompressed, but nothing is dropped.
        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB, false,
                rule("all", List.of("block"), List.of(), List.of(), List.of()), false, null);

        List<FakeJdbc.Exec> batches = db.executed("WITH batch");
        assertEquals(2, batches.size());
        assertTrue(batches.get(0).sql().contains("WHERE t.time >= 0 AND t.time < 100" + BLOCK_GUARD), batches.get(0).sql());
        assertTrue(batches.get(1).sql().contains("WHERE t.time >= 100 AND t.time < 200" + BLOCK_GUARD));
        assertEquals(0L, result.slicesDropped());
        assertEquals(0L, result.compressedChunksSkipped());
        assertEquals(2L, result.rollbackStateRows());
    }

    @Test
    void unscopedChatOnTimescaleDropsWholeChunksThenOnlyTheCutoffChunk() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("drop_chunks", rows(row("_hyper_1_1_chunk"), row("_hyper_1_2_chunk")));
        db.on("timescaledb_information.chunks", rows(row(900L, 1_200L, false)));
        db.on("SET LOCAL timescaledb.enable_dml_decompression = off", (sql, params) -> 0);
        db.on("WITH batch", rows(row(950L, 4L)));

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB,
                rule("all", List.of("chat"), List.of(), List.of(), List.of()), false, null);

        FakeJdbc.Exec drop = db.log.get(0);
        assertEquals("SELECT drop_chunks(?::regclass, older_than => ?::bigint)", drop.sql());
        assertEquals(List.of("co_chat", CUTOFF), params(drop, 2));
        assertTrue(db.log.get(1).sql().contains("timescaledb_information.chunks"));
        FakeJdbc.Exec batch = db.executed("WITH batch").get(0);
        assertTrue(batch.sql().contains("FROM co_chat t WHERE t.time >= 900 AND t.time < 1000 AND (t.time, t.rowid)"),
                batch.sql());
        assertEquals(2L, result.slicesDropped());
        assertEquals(1L, result.rows());
        assertTrue(db.autoCommit);
    }

    @Test
    void unscopedChatDryRunOnPostgresCountsPartitionsWithoutTouchingThem() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("pg_inherits", rows(row("co_chat_p1", "FOR VALUES FROM ('0') TO ('500')"),
                row("co_chat_p2", "FOR VALUES FROM ('500') TO ('1000')"),
                row("co_chat_p3", "FOR VALUES FROM ('1000') TO ('1500')"),
                row("co_chat_default", "DEFAULT")));
        db.on("SELECT COUNT(*)", rows(row(7L)));

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL,
                rule("all", List.of("chat"), List.of(), List.of(), List.of()), true, null);

        assertEquals(2L, result.slicesDropped());
        assertEquals(7L, result.rows());
        FakeJdbc.Exec count = db.executed("SELECT COUNT(*) FROM (SELECT").get(0);
        assertEquals("SELECT COUNT(*) FROM (SELECT 1 FROM co_chat t WHERE t.time < 0 LIMIT ?) AS c", count.sql());
        assertTrue(result.describe().contains("将整块删除 2 个块/分区"), result.describe());
        assertEquals(0, db.commits);
    }

    @Test
    void allWithExclusionsChecksNamesPerRowAndNeverDropsSlices() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("FROM co_user WHERE", rows(row(2, "#tnt")));
        db.on("WITH batch", rows());

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL,
                rule("all", List.of("session"), List.of(), List.of("#tnt", "Admin*"), List.of()), false, null);

        assertNull(result.skippedReason());
        assertEquals(1, result.actorsExcluded());
        FakeJdbc.Exec batch = db.executed("WITH batch").get(0);
        assertTrue(batch.sql().contains("WHERE t.time < 1000 AND EXISTS (SELECT 1 FROM co_user u WHERE"
                + " u.rowid = t.\"user\" AND NOT (LOWER(u.\"user\") = ? OR LOWER(u.\"user\") LIKE ? ESCAPE '!'))"
                + " AND (t.time, t.rowid) > (?, ?)"), batch.sql());
        assertFalse(batch.sql().contains("NOT IN"), batch.sql());
        assertEquals(List.of("#tnt", "admin%", MIN, MIN), params(batch, 4));
    }

    @Test
    void dryRunCountsMatchesWithoutWriting() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(1, "#water")));
        db.on("SELECT COUNT(*)", rows(row(42L)));

        CleanupEngine.Result result = execute(db, DatabaseType.POSTGRESQL,
                rule("non-player", List.of("entity_interaction"), List.of(), List.of(), List.of()), true, null);

        assertEquals(42L, result.rows());
        FakeJdbc.Exec count = db.executed("SELECT COUNT(*)").get(0);
        assertEquals("SELECT COUNT(*) FROM (SELECT 1 FROM co_entity_interaction t WHERE t.time < 1000"
                + pgSnapshotGuard() + ") AND NOT EXISTS (SELECT 1 FROM co_entity_spawn es WHERE es.removed = 0"
                + " AND es.rowid = t.entity_spawn_rowid) LIMIT ?) AS c", count.sql());
        assertEquals(List.of("{\"1\":\"#water\"}", CleanupEngine.DRY_RUN_COUNT_CAP), params(count, 2));
        assertEquals(0, db.commits);
        assertTrue(result.describe().contains("演练"));
    }

    @Test
    void mysqlUsesRowidKeysetAndKeepsKillPayloads() throws Exception {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(1, "#hopper")));
        db.on("SELECT MIN(t.rowid), MAX(t.rowid) FROM co_block", rows(row(10L, 20L)));
        AtomicInteger call = new AtomicInteger();
        db.on("SELECT t.rowid FROM co_block", (sql, params) -> switch (call.getAndIncrement()) {
            case 0 -> rows(row(11L), row(12L));
            case 1 -> rows(row(15L));
            default -> throw new AssertionError("select after a short batch");
        });
        db.on("DELETE t FROM co_block", (sql, params) -> sql.contains("(11,12)") ? 2 : 1);

        CleanupEngine.Result result = execute(db, DatabaseType.MYSQL,
                rule("non-player", List.of("block"), List.of(), List.of(), List.of()), false, null);

        assertEquals(3L, result.rows());
        assertEquals("SELECT MIN(t.rowid), MAX(t.rowid) FROM co_block AS t WHERE t.time < 1000",
                db.executed("SELECT MIN").get(0).sql());
        List<FakeJdbc.Exec> selects = db.executed("SELECT t.rowid FROM co_block");
        String actor = " AND EXISTS (SELECT 1 FROM co_user u WHERE u.rowid = t.user"
                + " AND BINARY u.user = BINARY JSON_UNQUOTE(JSON_EXTRACT(?, CONCAT('$.\"', u.rowid, '\"'))))";
        assertEquals("SELECT t.rowid FROM co_block AS t WHERE t.time < 1000" + actor + BLOCK_GUARD
                + " AND t.rowid > ? AND t.rowid <= ? ORDER BY t.rowid LIMIT 2", selects.get(0).sql());
        String snapshot = "{\"1\":\"#hopper\"}";
        assertEquals(List.of(snapshot, 9L, 20L), params(selects.get(0), 3));
        assertEquals(List.of(snapshot, 12L, 20L), params(selects.get(1), 3));
        assertEquals(snapshot, db.executed("DELETE t FROM").get(0).params().get(1));
        assertEquals("DELETE t FROM co_block AS t WHERE t.time < 1000" + actor + BLOCK_GUARD
                + " AND t.rowid IN (11,12)", db.executed("DELETE t FROM").get(0).sql());
        assertTrue(db.autoCommit);
    }

    @Test
    void failedBatchRollsBackAndRestoresAutoCommit() {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(1, "#water")));
        db.on("WITH batch", (sql, params) -> {
            throw new SQLException("UPDATE/DELETE is disabled on compressed chunks", "0A000");
        });

        assertThrows(SQLException.class, () -> execute(db, DatabaseType.POSTGRESQL,
                rule("non-player", List.of("block"), List.of(), List.of(), List.of()), false, null));
        assertEquals(1, db.rollbacks);
        assertEquals(0, db.commits);
        assertTrue(db.autoCommit);
    }

    @Test
    void cancellationStopsBetweenBatchesAndKeepsCommittedWork() {
        FakeJdbc db = new FakeJdbc();
        db.on("LIKE '#%'", rows(row(1, "#water")));
        db.on("WITH batch", (sql, params) -> rows(row(1L, 1L), row(2L, 2L)));
        RecordingControl control = new RecordingControl(1);

        assertThrows(InterruptedException.class, () -> execute(db, DatabaseType.POSTGRESQL,
                rule("non-player", List.of("chat"), List.of(), List.of(), List.of()), false, control));
        assertEquals(1, db.executed("WITH batch").size());
        assertEquals(List.of(2L), control.committed);
        assertEquals(1, db.commits);
        assertTrue(db.autoCommit);
    }

    // ---------------------------------------------------------------- helpers

    private static CleanupEngine.Result execute(FakeJdbc db, DatabaseType type, CleanupRule rule, boolean dryRun,
            CleanupEngine.Control control) throws Exception {
        return execute(db, type, true, rule, dryRun, control);
    }

    private static CleanupEngine.Result execute(FakeJdbc db, DatabaseType type, boolean skipCompressed, CleanupRule rule,
            boolean dryRun, CleanupEngine.Control control) throws Exception {
        CleanupSettings settings = new CleanupSettings(true, LocalTime.of(4, 0), ZoneId.of("UTC"), 0, 2, 0, 90,
                skipCompressed, List.of(rule));
        return CleanupEngine.execute(db.connection(), "co_", type, settings, rule, CUTOFF, dryRun, control);
    }

    private static CleanupRule rule(String mode, List<String> tables, List<String> actors, List<String> excludes,
            List<String> worlds) {
        return new CleanupRule("r1", tables, Duration.ofDays(7), mode, actors, excludes, worlds);
    }

    private static List<Object> params(FakeJdbc.Exec exec, int count) {
        List<Object> values = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            values.add(exec.params().get(i));
        }
        return values;
    }

    private static Object[] row(Object... values) {
        return values;
    }

    private static List<Object[]> rows(Object[]... rows) {
        return Arrays.asList(rows);
    }

    private static String pgSnapshotGuard() {
        return " AND EXISTS (SELECT 1 FROM co_user u WHERE u.rowid = t.\"user\""
                + " AND u.\"user\" COLLATE \"C\" = (?::jsonb ->> u.rowid::text)";
    }

    @Test
    void failedWriteVerificationRollsBackBothDeletes() {
        FakeJdbc db = new FakeJdbc();
        db.on("WITH batch", rows(row(100L, 1L)));
        db.on("DELETE FROM co_rollback_state", (sql, params) -> 1);
        assertThrows(InterruptedException.class, () -> execute(db, DatabaseType.POSTGRESQL,
                rule("all", List.of("block"), List.of(), List.of(), List.of()), false, rejectWrites()));
        assertEquals(1, db.executed("DELETE FROM co_rollback_state").size());
        assertEquals(1, db.rollbacks);
        assertEquals(0, db.commits);
    }

    @Test
    void mysqlFailedWriteVerificationRollsBackDelete() {
        FakeJdbc db = new FakeJdbc();
        db.on("SELECT MIN", rows(row(1L, 2L)));
        db.on("SELECT t.rowid", rows(row(1L)));
        db.on("DELETE t FROM", (sql, params) -> 1);
        assertThrows(InterruptedException.class, () -> execute(db, DatabaseType.MYSQL,
                rule("all", List.of("chat"), List.of(), List.of(), List.of()), false, rejectWrites()));
        assertEquals(1, db.executed("DELETE t FROM").size());
        assertEquals(1, db.commits); // read-only MIN/MAX query only
        assertEquals(1, db.rollbacks);
    }

    @Test
    void failedWriteVerificationPreventsFirstDrop() {
        FakeJdbc db = new FakeJdbc();
        assertThrows(InterruptedException.class, () -> execute(db, DatabaseType.POSTGRESQL_TIMESCALEDB,
                rule("all", List.of("chat"), List.of(), List.of(), List.of()), false, rejectWrites()));
        assertTrue(db.executed("drop_chunks").isEmpty());
    }

    private static CleanupEngine.Control rejectWrites() {
        return new RecordingControl(Integer.MAX_VALUE) {
            @Override
            public void verifyWrite() throws InterruptedException {
                throw new InterruptedException("write no longer allowed");
            }
        };
    }

    private static class RecordingControl implements CleanupEngine.Control {
        private final int allowedBatches;
        final List<Long> committed = new ArrayList<>();

        RecordingControl(int allowedBatches) {
            this.allowedBatches = allowedBatches;
        }

        @Override
        public void check() throws InterruptedException {
            if (committed.size() >= allowedBatches) {
                throw new InterruptedException("stop requested");
            }
        }

        @Override
        public void committed(long rows) {
            committed.add(rows);
        }
    }

    /**
     * Strict scripted JDBC double. Every statement must match exactly one registered SQL fragment, otherwise the test
     * fails; every statement is recorded with its bound parameters.
     */
    static final class FakeJdbc {
        record Exec(String sql, Map<Integer, Object> params) {
        }

        @FunctionalInterface
        interface Responder {
            Object respond(String sql, Map<Integer, Object> params) throws SQLException;
        }

        private final Map<String, Responder> responders = new LinkedHashMap<>();
        final List<Exec> log = new ArrayList<>();
        boolean autoCommit = true;
        int commits;
        int rollbacks;

        void on(String fragment, List<Object[]> rows) {
            responders.put(fragment, (sql, params) -> rows);
        }

        void on(String fragment, Responder responder) {
            responders.put(fragment, responder);
        }

        List<Exec> executed(String fragment) {
            return log.stream().filter(e -> e.sql().contains(fragment)).toList();
        }

        private Object respond(String sql, Map<Integer, Object> params) throws SQLException {
            Exec exec = new Exec(sql, new TreeMap<>(params));
            log.add(exec);
            List<Responder> matches = responders.entrySet().stream()
                    .filter(entry -> sql.contains(entry.getKey())).map(Map.Entry::getValue).toList();
            if (matches.size() != 1) {
                throw new AssertionError((matches.isEmpty() ? "Unexpected SQL: " : "Ambiguous SQL: ") + sql);
            }
            return matches.get(0).respond(sql, exec.params());
        }

        Connection connection() {
            return proxy(Connection.class, (method, args) -> switch (method) {
                case "prepareStatement" -> statement((String) args[0]);
                case "createStatement" -> statement(null);
                case "getAutoCommit" -> autoCommit;
                case "setAutoCommit" -> {
                    autoCommit = (Boolean) args[0];
                    yield null;
                }
                case "commit" -> {
                    commits++;
                    yield null;
                }
                case "rollback" -> {
                    rollbacks++;
                    yield null;
                }
                case "createArrayOf" -> proxy(Array.class, (m, a) -> m.equals("getArray") ? args[1] : null);
                case "close" -> null;
                default -> throw new AssertionError("Unexpected Connection." + method);
            });
        }

        private PreparedStatement statement(String preparedSql) {
            Map<Integer, Object> params = new TreeMap<>();
            return proxy(PreparedStatement.class, (method, args) -> {
                switch (method) {
                    case "setLong", "setString" -> {
                        params.put((Integer) args[0], args[1]);
                        return null;
                    }
                    case "setArray" -> {
                        params.put((Integer) args[0], Arrays.asList((Object[]) ((Array) args[1]).getArray()));
                        return null;
                    }
                    case "executeQuery" -> {
                        @SuppressWarnings("unchecked")
                        List<Object[]> rows = (List<Object[]>) respond(sqlOf(preparedSql, args), params);
                        return resultSet(rows);
                    }
                    case "executeUpdate" -> {
                        return respond(sqlOf(preparedSql, args), params);
                    }
                    case "execute" -> {
                        respond(sqlOf(preparedSql, args), params);
                        return false;
                    }
                    case "close" -> {
                        return null;
                    }
                    default -> throw new AssertionError("Unexpected PreparedStatement." + method);
                }
            });
        }

        private static String sqlOf(String preparedSql, Object[] args) {
            return preparedSql != null ? preparedSql : (String) args[0];
        }

        private static ResultSet resultSet(List<Object[]> rows) {
            int[] cursor = { -1 };
            boolean[] lastNull = { false };
            return proxy(ResultSet.class, (method, args) -> {
                if (method.equals("next")) {
                    return ++cursor[0] < rows.size();
                }
                if (method.equals("wasNull")) {
                    return lastNull[0];
                }
                if (method.equals("close")) {
                    return null;
                }
                if (method.startsWith("get") && args != null && args.length == 1 && args[0] instanceof Integer column) {
                    Object value = rows.get(cursor[0])[column - 1];
                    lastNull[0] = value == null;
                    return switch (method) {
                        case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                        case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                        case "getBoolean" -> Boolean.TRUE.equals(value);
                        case "getString" -> value == null ? null : value.toString();
                        default -> throw new AssertionError("Unexpected ResultSet." + method);
                    };
                }
                throw new AssertionError("Unexpected ResultSet." + method);
            });
        }

        @FunctionalInterface
        private interface Handler {
            Object handle(String method, Object[] args) throws Throwable;
        }

        private static <T> T proxy(Class<T> type, Handler handler) {
            Object instance = Proxy.newProxyInstance(CleanupEngineTest.class.getClassLoader(), new Class<?>[] { type },
                    (self, method, args) -> {
                        switch (method.getName()) {
                            case "toString" -> {
                                return type.getSimpleName() + "Fake";
                            }
                            case "hashCode" -> {
                                return System.identityHashCode(self);
                            }
                            case "equals" -> {
                                return self == args[0];
                            }
                            default -> {
                                return handler.handle(method.getName(), args);
                            }
                        }
                    });
            return type.cast(instance);
        }
    }
}

package net.coreprotect.database;

import static net.coreprotect.model.rollback.RollbackUpdateTargets.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

import net.coreprotect.model.rollback.RollbackRowSnapshot;

class CompactSnapshotTest {
    @Test void preservesFirstKnownTimeBoundsAndIndependentTables() {
        var builder = RollbackRowSnapshot.builder();
        builder.record(BLOCK, 9, -2);
        builder.record(BLOCK_INVENTORY, 9, 0);
        builder.record(BLOCK, 9, 120);
        builder.record(BLOCK, 7, 0);
        builder.record(BLOCK, 3, 22);
        builder.record(BLOCK, 4, -1);
        builder.record(CONTAINER, 3, 19);
        builder.record(INVENTORY_CONTAINER, 3, -1);
        builder.record(INVENTORY_ITEM, 3, 20);
        builder.record(ENTITY_CONTAINER, 3, 21);
        builder.record(SIGN, 3, 22);
        builder.record(123, 88, 999);
        builder.record(BLOCK, 0, 999);
        var snapshot = builder.build();
        assertEquals(8, snapshot.totalRowCount());
        assertEquals(0, snapshot.minTime());
        assertEquals(120, snapshot.maxTime());
        var rows = snapshot.blockRows();
        assertArrayEquals(new long[]{3, 4, 7, 9}, rows.rowIds());
        assertArrayEquals(new long[]{7, 9, 3}, rows.timedRowIds());
        assertArrayEquals(new long[]{0, 0, 22}, rows.timedRowTimes());
        assertArrayEquals(new long[]{4}, rows.untimedRowIds());
        builder.record(BLOCK, 4, 54);
        rows.batch(0, true).ids()[0] = -1;
        rows.batch(0, false).ids()[0] = -1;
        assertEquals(7, rows.timedRowIds()[0]);
        assertEquals(3, rows.rowIds()[0]);
        assertEquals(1, rows.untimedRowIds().length);
        assertEquals(0, builder.build().blockRows().untimedRowIds().length);
    }

    @Test void concurrentCapturePreservesAllIdsAndOrdersTiesAcrossPages() throws Exception {
        var builder = RollbackRowSnapshot.builder();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> workers = new ArrayList<>();
            for (int worker = 0; worker < 4; worker++) {
                int start = worker + 1;
                workers.add(pool.submit(() -> {
                    for (int i = start; i <= 20001; i += 4) {
                        long id = 10_000_000_000L + i;
                        builder.record(BLOCK, id, i % 11);
                        builder.record(BLOCK_INVENTORY, id, -1);
                    }
                }));
            }
            for (var work : workers) work.get();
        }
        var rows = builder.build().blockRows();
        assertEquals(20001, rows.size());
        assertEquals(41, rows.batchCount(true));
        long previous = -1, lastId = -1;
        for (int i = 0; i < rows.batchCount(true); i++) {
            var batch = rows.batch(i, true);
            assertEquals(i < 40 ? 500 : 1, batch.ids().length);
            for (int j = 0; j < batch.ids().length; j++) {
                long time = batch.times()[j], id = batch.ids()[j];
                assertEquals((id - 10_000_000_000L) % 11, time);
                assertTrue(time > previous || (time == previous && id > lastId));
                lastId = id;
                previous = time;
            }
        }
    }

    @Test void queriesAreCreatedOnDemandWithSeparateLegacyTail() {
        var builder = RollbackRowSnapshot.builder();
        for (int i = 1; i <= 1002; i++) builder.record(BLOCK, i, i <= 501 ? 100 + i : -1);
        var rows = builder.build().blockRows();
        for (DatabaseType type : DatabaseType.values()) {
            var queries = SnapshotLookupSql.buildSnapshotQueries("block", 0, "rowid as id,time,rolled_back", rows,
                    true, 101, 601, false, false, TablePrefix.DEFAULT, type);
            assertEquals(type.isPostgreSQL() ? 4 : 3, queries.size());
            assertNotSame(queries.getFirst(), queries.getFirst());
            assertThrows(IndexOutOfBoundsException.class, () -> queries.get(queries.size()));
            if (type.isPostgreSQL()) {
                assertTrue(queries.getFirst().sql().contains("unnest"));
                assertTrue(queries.get(1).sql().contains("time = ? AND rowid = ?"));
                assertFalse(queries.get(2).sql().contains("time BETWEEN"));
                assertTrue(queries.getLast().parameters().contains(1002L));
            }
            else assertEquals(List.of(1001L, 1002L), queries.getLast().parameters());
        }
    }
}

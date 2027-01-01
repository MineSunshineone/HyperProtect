package net.coreprotect.database;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import net.coreprotect.database.LookupRaw.BoundSql;
import net.coreprotect.database.LookupRaw.SqlBuilder;
import net.coreprotect.model.rollback.RollbackRowSnapshot;

/** Exact time/rowid batches on partitioned backends, with an untimed fallback for legacy snapshots. */
final class SnapshotLookupSql {
    private static final int SNAPSHOT_BATCH_SIZE = 500;

    private SnapshotLookupSql() {}

    /**
     * Builds all snapshot batch queries for a single snapshot table. On PostgreSQL/TimescaleDB, timed rows
     * are sliced in {@code (time, rowid)} order so every batch gets tight partition/chunk bounds and exact
     * {@code PRIMARY KEY (time, rowid)} point lookups via {@code unnest}; any untimed rows fall back cleanly.
     */
    static List<BoundSql> buildSnapshotQueries(String baseTable, int tblValue, String columns,
            RollbackRowSnapshot.TableRows rows, boolean hasTimeBounds, long minTime, long maxTime,
            boolean hasTbl, boolean signQuery, TablePrefix prefix, DatabaseType type) {
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        List<BoundSql> queries = new ArrayList<>();
        if (type != null && type.isPostgreSQL()) {
            long[] timedIds = rows.timedRowIds();
            long[] timedTimes = rows.timedRowTimes();
            for (int start = 0; start < timedIds.length; start += SNAPSHOT_BATCH_SIZE) {
                int end = Math.min(start + SNAPSHOT_BATCH_SIZE, timedIds.length);
                long[] batchIds = Arrays.copyOfRange(timedIds, start, end);
                long[] batchTimes = Arrays.copyOfRange(timedTimes, start, end);
                queries.add(buildSnapshotBatchQuery(baseTable, tblValue, columns, batchIds, batchTimes,
                        true, batchTimes[0], batchTimes[batchTimes.length - 1], hasTbl, signQuery, prefix, type));
            }
            for (long[] batchIds : sliceLongBatches(rows.untimedRowIds(), SNAPSHOT_BATCH_SIZE)) {
                queries.add(buildSnapshotBatchQuery(baseTable, tblValue, columns, batchIds, null,
                        false, 0L, 0L, hasTbl, signQuery, prefix, type));
            }
            return queries;
        }
        for (long[] batchIds : sliceLongBatches(rows.rowIds(), SNAPSHOT_BATCH_SIZE)) {
            queries.add(buildSnapshotBatchQuery(baseTable, tblValue, columns, batchIds, null,
                    hasTimeBounds, minTime, maxTime, hasTbl, signQuery, prefix, type));
        }
        return queries;
    }

    /**
     * Builds a single snapshot batch query without per-row timestamps (legacy / untimed fallback).
     */
    static BoundSql buildSnapshotBatchQuery(String baseTable, int tblValue, String columns, long[] batchIds,
            boolean hasTimeBounds, long minTime, long maxTime, boolean hasTbl, boolean signQuery,
            TablePrefix prefix, DatabaseType type) {
        return buildSnapshotBatchQuery(baseTable, tblValue, columns, batchIds, null,
                hasTimeBounds, minTime, maxTime, hasTbl, signQuery, prefix, type);
    }

    /**
     * Builds a single snapshot batch query. On PostgreSQL/TimescaleDB when per-row {@code batchTimes} are
     * available, emits {@code time BETWEEN ? AND ? AND (time, rowid) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[]))}
     * (or {@code time = ? AND rowid = ?} for a single row) so PostgreSQL performs partition/chunk pruning and
     * O(1) point lookups on {@code PRIMARY KEY (time, rowid)} across all 5 snapshot tables. Falls back cleanly
     * when a legacy snapshot lacks per-row timestamps.
     */
    static BoundSql buildSnapshotBatchQuery(String baseTable, int tblValue, String columns, long[] batchIds,
            long[] batchTimes, boolean hasTimeBounds, long minTime, long maxTime, boolean hasTbl, boolean signQuery,
            TablePrefix prefix, DatabaseType type) {
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(columns)
                .append(" FROM ").append(prefix.table(baseTable)).append(" WHERE ");
        appendSnapshotBatchWhere(sb, batchIds, batchTimes, hasTimeBounds, minTime, maxTime, type);
        return wrapSnapshotBatchQuery(sb.build(), baseTable, hasTbl, signQuery, prefix, type);
    }

    private static void appendSnapshotBatchWhere(SqlBuilder sb, long[] batchIds, long[] batchTimes,
            boolean hasTimeBounds, long minTime, long maxTime, DatabaseType type) {
        long[] pairTimeRange = resolvePairedTimeBounds(batchIds, batchTimes, type);
        if (pairTimeRange != null) {
            if (batchIds.length == 1) {
                sb.append("time = ? AND rowid = ?").addLong(batchTimes[0]).addLong(batchIds[0]);
            }
            else {
                sb.append("time BETWEEN ? AND ? AND (time, rowid) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[]))")
                        .addLong(pairTimeRange[0]).addLong(pairTimeRange[1])
                        .addLongArray(batchTimes).addLongArray(batchIds);
            }
            return;
        }
        if (type != null && type.isPostgreSQL() && hasTimeBounds && maxTime >= minTime) {
            sb.append("time BETWEEN ? AND ? AND ").addLong(minTime).addLong(maxTime);
        }
        sb.appendLongList("rowid", batchIds, false, type);
    }

    private static long[] resolvePairedTimeBounds(long[] batchIds, long[] batchTimes, DatabaseType type) {
        if (type == null || !type.isPostgreSQL() || batchTimes == null
                || batchTimes.length != batchIds.length || batchIds.length == 0) {
            return null;
        }
        long pairMinTime = Long.MAX_VALUE;
        long pairMaxTime = Long.MIN_VALUE;
        for (long t : batchTimes) {
            if (t < 0L) {
                return null;
            }
            pairMinTime = Math.min(pairMinTime, t);
            pairMaxTime = Math.max(pairMaxTime, t);
        }
        return new long[] { pairMinTime, pairMaxTime };
    }

    private static BoundSql wrapSnapshotBatchQuery(BoundSql baseSql, String baseTable,
            boolean hasTbl, boolean signQuery, TablePrefix prefix, DatabaseType type) {
        if (signQuery) {
            return LookupRaw.useRollbackStateTable(type)
                    ? LookupRaw.wrapWithRollbackStateJoin(baseSql, LookupRaw.ROLLBACK_TABLE_SIGN, "", prefix, type)
                    : baseSql;
        }
        if (type == null || !type.isPostgreSQL()) {
            return baseSql;
        }
        short tableId = LookupRaw.rollbackStateTableId(baseTable);
        String resolvedMetaColumn = hasTbl ? "metadata" : "meta";
        return LookupRaw.wrapWithRollbackStateJoin(baseSql, tableId >= 0, tableId, resolvedMetaColumn, "", prefix, type);
    }

    private static List<long[]> sliceLongBatches(long[] ids, int batchSize) {
        if (ids == null || ids.length == 0) {
            return Collections.emptyList();
        }
        int step = Math.max(1, batchSize);
        List<long[]> batches = new ArrayList<>((ids.length + step - 1) / step);
        for (int start = 0; start < ids.length; start += step) {
            int end = Math.min(start + step, ids.length);
            batches.add(Arrays.copyOfRange(ids, start, end));
        }
        return batches;
    }
}

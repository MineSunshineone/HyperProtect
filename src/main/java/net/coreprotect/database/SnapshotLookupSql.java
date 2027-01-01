package net.coreprotect.database;

import java.util.AbstractList;
import java.util.List;

import net.coreprotect.database.LookupRaw.BoundSql;
import net.coreprotect.database.LookupRaw.SqlBuilder;
import net.coreprotect.model.rollback.RollbackRowSnapshot;

/** Exact time/rowid batches on partitioned backends, with an untimed fallback for legacy snapshots. */
final class SnapshotLookupSql {
    private SnapshotLookupSql() {}

    /** Generate one query at a time, so a large undo never retains every JDBC parameter at once. */
    static List<BoundSql> buildSnapshotQueries(String baseTable, int tblValue, String columns,
            RollbackRowSnapshot.TableRows rows, boolean hasTimeBounds, long minTime, long maxTime,
            boolean hasTbl, boolean signQuery, TablePrefix prefix, DatabaseType type) {
        if (rows == null || rows.isEmpty()) return List.of();
        boolean paired = type != null && type.isPostgreSQL();
        return new AbstractList<>() {
            @Override public int size() { return rows.batchCount(paired); }

            @Override public BoundSql get(int index) {
                var batch = rows.batch(index, paired);
                // Legacy untimed IDs on PG must not inherit the bounds of timed rows.
                return buildSnapshotBatchQuery(baseTable, tblValue, columns, batch.ids(), batch.times(),
                        !paired && hasTimeBounds, minTime, maxTime, hasTbl, signQuery, prefix, type);
            }
        };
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
}

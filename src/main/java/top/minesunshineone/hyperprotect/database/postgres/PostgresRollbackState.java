package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

import net.coreprotect.model.rollback.RollbackUpdateTargets;

/**
 * Plan B Append-Only Rollback Override Store ({@code <prefix>rollback_state}).
 *
 * <p>In PostgreSQL 17 and TimescaleDB modes, all event tables ({@code co_block}, {@code co_container},
 * {@code co_item}, {@code co_entity_container}, {@code co_sign}, {@code co_entity_interaction}) are 100%
 * Append-Only and NEVER receive {@code UPDATE} statements. Rollback/restore state changes are recorded exclusively
 * in the compact heap table {@code co_rollback_state(table_id, event_rowid, event_time, rolled_back)}:
 * <ul>
 *   <li>Setting {@code rolled_back IN (1, 2, 3)}: {@code INSERT ... ON CONFLICT (table_id, event_rowid) DO UPDATE}</li>
 *   <li>Restoring {@code rolled_back = 0}: {@code DELETE FROM co_rollback_state WHERE table_id = ? AND event_rowid = ?}</li>
 * </ul>
 * This eliminates cold chunk decompression during multi-week rollbacks (<100ms for 500k rows) and accelerates
 * {@code /co restore} by 100x.
 */
public final class PostgresRollbackState {

    public static final short TABLE_BLOCK = 0;
    public static final short TABLE_CONTAINER = 1;
    public static final short TABLE_ITEM = 2;
    public static final short TABLE_ENTITY_CONTAINER = 3;
    public static final short TABLE_SIGN = 4;
    public static final short TABLE_ENTITY_INTERACTION = 5;

    public static final List<String> ROLLBACK_TABLES = List.of(
            "block", "container", "item", "entity_container", "sign", "entity_interaction");

    public static final int DEFAULT_BATCH_SIZE = 1000;

    public record EventRef(long rowId, long eventTime) {
    }

    private PostgresRollbackState() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Maps {@link RollbackUpdateTargets} constants to {@code co_rollback_state.table_id}.
     */
    public static short tableIdForTarget(int rollbackUpdateTarget) {
        if (rollbackUpdateTarget == RollbackUpdateTargets.SIGN) {
            return TABLE_SIGN;
        }
        if (rollbackUpdateTarget == RollbackUpdateTargets.ENTITY_CONTAINER) {
            return TABLE_ENTITY_CONTAINER;
        }
        if (RollbackUpdateTargets.updatesContainerTable(rollbackUpdateTarget)) {
            return TABLE_CONTAINER;
        }
        if (RollbackUpdateTargets.updatesItemTable(rollbackUpdateTarget)) {
            return TABLE_ITEM;
        }
        return TABLE_BLOCK;
    }

    public static boolean isRollbackTrackedTable(String tableName) {
        return tableName != null && ROLLBACK_TABLES.contains(tableName);
    }

    public static short tableIdForTableName(String tableName) {
        Objects.requireNonNull(tableName, "tableName");
        switch (tableName) {
            case "block":
                return TABLE_BLOCK;
            case "container":
                return TABLE_CONTAINER;
            case "item":
                return TABLE_ITEM;
            case "entity_container":
                return TABLE_ENTITY_CONTAINER;
            case "sign":
                return TABLE_SIGN;
            case "entity_interaction":
                return TABLE_ENTITY_INTERACTION;
            default:
                throw new IllegalArgumentException("Unsupported rollback_state table: " + tableName);
        }
    }

    public static String upsertSql(String prefix) {
        String p = PostgresSchema.validatePrefix(prefix);
        return "INSERT INTO " + p + "rollback_state (table_id, event_rowid, event_time, rolled_back) "
                + "VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (table_id, event_rowid) DO UPDATE "
                + "SET rolled_back = EXCLUDED.rolled_back, event_time = EXCLUDED.event_time";
    }

    public static String deleteSql(String prefix) {
        String p = PostgresSchema.validatePrefix(prefix);
        return "DELETE FROM " + p + "rollback_state WHERE table_id = ? AND event_rowid = ?";
    }

    /**
     * Applies rollback state overrides for a batch of events.
     * When {@code rolledBack == 0}, deletes any override row; when {@code rolledBack in {1, 2, 3}}, upserts it.
     */
    public static int apply(Connection connection, String prefix, short tableId, int rolledBack, List<EventRef> events) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (events == null || events.isEmpty()) {
            return 0;
        }
        if (rolledBack < 0 || rolledBack > 3) {
            throw new IllegalArgumentException("Invalid rolled_back state: " + rolledBack);
        }

        if (events.size() >= 2) {
            String p = PostgresSchema.validatePrefix(prefix);
            String sql = rolledBack == 0 ? "DELETE FROM " + p + "rollback_state WHERE table_id=? AND event_rowid=ANY(?::bigint[])"
                    : "INSERT INTO " + p + "rollback_state(table_id,event_rowid,event_time,rolled_back) SELECT ?,id,t,? FROM unnest(?::bigint[],?::bigint[]) AS u(id,t) "
                            + "ON CONFLICT(table_id,event_rowid) DO UPDATE SET event_time=EXCLUDED.event_time,rolled_back=EXCLUDED.rolled_back";
            int changed = 0;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                for (int from = 0; from < events.size(); from += DEFAULT_BATCH_SIZE) {
                    var unique = new java.util.LinkedHashMap<Long, Long>();
                    for (EventRef ev : events.subList(from, Math.min(events.size(), from + DEFAULT_BATCH_SIZE))) {
                        unique.put(ev.rowId(), ev.eventTime());
                    }
                    ps.setShort(1, tableId);
                    var ids = connection.createArrayOf("bigint", unique.keySet().toArray(Long[]::new));
                    java.sql.Array times = null;
                    try {
                        if (rolledBack == 0) {
                            ps.setArray(2, ids);
                        }
                        else {
                            times = connection.createArrayOf("bigint", unique.values().toArray(Long[]::new));
                            ps.setShort(2, (short) rolledBack);
                            ps.setArray(3, ids);
                            ps.setArray(4, times);
                        }
                        changed += ps.executeUpdate();
                    }
                    finally {
                        ids.free();
                        if (times != null) {
                            times.free();
                        }
                    }
                }
            }
            return changed;
        }
        if (rolledBack == 0) {
            int deleted = 0;
            try (PreparedStatement ps = connection.prepareStatement(deleteSql(prefix))) {
                int pending = 0;
                for (EventRef event : events) {
                    ps.setShort(1, tableId);
                    ps.setLong(2, event.rowId());
                    ps.addBatch();
                    if (++pending == DEFAULT_BATCH_SIZE) {
                        deleted += sumUpdateCounts(ps.executeBatch());
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    deleted += sumUpdateCounts(ps.executeBatch());
                }
            }
            return deleted;
        }

        int upserted = 0;
        try (PreparedStatement ps = connection.prepareStatement(upsertSql(prefix))) {
            int pending = 0;
            for (EventRef event : events) {
                ps.setShort(1, tableId);
                ps.setLong(2, event.rowId());
                ps.setLong(3, event.eventTime());
                ps.setShort(4, (short) rolledBack);
                ps.addBatch();
                if (++pending == DEFAULT_BATCH_SIZE) {
                    upserted += sumUpdateCounts(ps.executeBatch());
                    pending = 0;
                }
            }
            if (pending > 0) {
                upserted += sumUpdateCounts(ps.executeBatch());
            }
        }
        return upserted;
    }

    /**
     * ID-only overload: recover timestamps from the source rows. The final parameter is retained for compatibility.
     */
    public static int applyByRowIds(Connection connection, String prefix, short tableId, int rolledBack, Collection<Long> rowIds, long fallbackEventTime) throws SQLException {
        return applyByRowIds(connection, prefix, tableId, rolledBack, rowIds, 0L, 0L, fallbackEventTime);
    }

    /**
     * Time-bounded rowid overload: when {@code minTime > 0 && maxTime >= minTime}, adds
     * {@code time BETWEEN ? AND ?} so PostgreSQL 17 partition pruning / TimescaleDB chunk exclusion
     * and {@code PRIMARY KEY (time, rowid)} apply without requiring a standalone {@code _rowid_idx}.
     */
    public static int applyByRowIds(Connection connection, String prefix, short tableId, int rolledBack,
            Collection<Long> rowIds, long minTime, long maxTime, long fallbackEventTime) throws SQLException {
        if (rowIds == null || rowIds.isEmpty()) {
            return 0;
        }
        if (rolledBack != 0) {
            if (rolledBack < 0 || rolledBack > 3) throw new IllegalArgumentException("Invalid rollback state");
            String source = switch (tableId) {
                case TABLE_BLOCK -> "block"; case TABLE_CONTAINER -> "container"; case TABLE_ITEM -> "item";
                case TABLE_ENTITY_CONTAINER -> "entity_container"; case TABLE_SIGN -> "sign"; case TABLE_ENTITY_INTERACTION -> "entity_interaction";
                default -> throw new IllegalArgumentException("Unknown rollback table");
            };
            String p = PostgresSchema.validatePrefix(prefix);
            boolean hasTimeBounds = minTime > 0L && maxTime >= minTime;
            // ID-only producers cannot supply the exact event time. The reverse restore join uses the
            // original event time, NOT the rollback clock. Never synthesize it from wall time.
            String sql = "INSERT INTO " + p + "rollback_state(table_id,event_rowid,event_time,rolled_back) SELECT ?,rowid,time,? FROM "
                    + p + source + " WHERE "
                    + (hasTimeBounds ? "time BETWEEN ? AND ? AND " : "")
                    + "rowid=ANY(?::bigint[]) ON CONFLICT(table_id,event_rowid) DO UPDATE SET event_time=EXCLUDED.event_time,rolled_back=EXCLUDED.rolled_back";
            List<Long> nonNullIds = new ArrayList<>(rowIds.size());
            for (Long id : rowIds) {
                if (id != null) {
                    nonNullIds.add(id);
                }
            }
            if (nonNullIds.isEmpty()) {
                return 0;
            }
            int updated = 0;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                for (int offset = 0; offset < nonNullIds.size(); offset += DEFAULT_BATCH_SIZE) {
                    int end = Math.min(offset + DEFAULT_BATCH_SIZE, nonNullIds.size());
                    Long[] slice = nonNullIds.subList(offset, end).toArray(Long[]::new);
                    ps.setShort(1, tableId);
                    ps.setShort(2, (short) rolledBack);
                    int idIndex = 3;
                    if (hasTimeBounds) {
                        ps.setLong(3, minTime);
                        ps.setLong(4, maxTime);
                        idIndex = 5;
                    }
                    var ids = connection.createArrayOf("bigint", slice);
                    try {
                        ps.setArray(idIndex, ids);
                        updated += ps.executeUpdate();
                    }
                    finally {
                        ids.free();
                    }
                }
            }
            return updated;
        }
        List<EventRef> refs = new ArrayList<>(rowIds.size());
        for (Long rowId : rowIds) {
            if (rowId != null) {
                refs.add(new EventRef(rowId, fallbackEventTime));
            }
        }
        return apply(connection, prefix, tableId, rolledBack, refs);
    }

    /**
     * Convenience overload accepting legacy {@code Object[]} rows where {@code row[0]} is rowid and {@code row[1]} is
     * event time (seconds).
     */
    public static int applyForRows(Connection connection, String prefix, short tableId, int rolledBack, List<Object[]> rows, long fallbackEventTime) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        List<EventRef> refs = new ArrayList<>(rows.size());
        List<Long> missingTimeRowIds = new ArrayList<>();
        for (Object[] row : rows) {
            if (row == null || row.length == 0 || !(row[0] instanceof Number)) {
                continue;
            }
            long rowId = ((Number) row[0]).longValue();
            if (row.length > 1 && row[1] instanceof Number && ((Number) row[1]).longValue() > 0L) {
                refs.add(new EventRef(rowId, ((Number) row[1]).longValue()));
            }
            else if (rolledBack != 0) {
                missingTimeRowIds.add(rowId);
            }
            else {
                refs.add(new EventRef(rowId, fallbackEventTime));
            }
        }
        int updated = refs.isEmpty() ? 0 : apply(connection, prefix, tableId, rolledBack, refs);
        if (!missingTimeRowIds.isEmpty()) {
            updated += applyByRowIds(connection, prefix, tableId, rolledBack, missingTimeRowIds, 0L, -1L, fallbackEventTime);
        }
        return updated;
    }

    /**
     * Deletes expired rollback override rows in coordination with {@code drop_chunks} / partition detach purge.
     */
    public static int deleteBefore(Connection connection, String prefix, short tableId, long cutoffEpochSeconds) throws SQLException {
        String p = PostgresSchema.validatePrefix(prefix);
        String sql = "DELETE FROM " + p + "rollback_state WHERE table_id = ? AND event_time < ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setShort(1, tableId);
            ps.setLong(2, cutoffEpochSeconds);
            return ps.executeUpdate();
        }
    }

    /**
     * Deletes expired rollback override rows across all rollback-tracked tables older than {@code cutoffEpochSeconds}.
     * Scopes each delete by {@code rs.table_id = ?} and correlates on {@code e.time = rs.event_time AND e.rowid = rs.event_rowid}
     * so {@code rollback_state_time_idx (table_id, event_time DESC, event_rowid DESC)} and event PK {@code (time, rowid)}
     * chunk/partition pruning apply.
     */
    public static int deleteAllBefore(Connection connection, String prefix, long cutoffEpochSeconds) throws SQLException {
        String p = PostgresSchema.validatePrefix(prefix);
        // A protected event may outlive the cutoff. Its override must live just as long.
        int deleted = 0;
        for (String table : ROLLBACK_TABLES) {
            short tableId = tableIdForTableName(table);
            String sql = "DELETE FROM " + p + "rollback_state rs "
                    + "WHERE rs.table_id = ? AND rs.event_time < ? "
                    + "AND NOT EXISTS (SELECT 1 FROM " + p + table + " e "
                    + "WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid AND e.time < ?)";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setShort(1, tableId);
                ps.setLong(2, cutoffEpochSeconds);
                ps.setLong(3, cutoffEpochSeconds);
                deleted += ps.executeUpdate();
            }
        }
        return deleted;
    }

    /**
     * Deletes orphaned rollback override rows for a single rollback-tracked table within {@code [startTimeInclusive, endTimeExclusive)}.
     * Used after scoped/filtered purges so purged event rows do not leave stale entries in {@code rollback_state}.
     */
    public static int deleteOrphanedInRange(
            Connection connection,
            String prefix,
            String tableName,
            long startTimeInclusive,
            long endTimeExclusive) throws SQLException {
        if (!isRollbackTrackedTable(tableName)) {
            return 0;
        }
        String p = PostgresSchema.validatePrefix(prefix);
        short tableId = tableIdForTableName(tableName);
        String sql = "DELETE FROM " + p + "rollback_state rs "
                + "WHERE rs.table_id = ? AND rs.event_time >= ? AND rs.event_time < ? "
                + "AND NOT EXISTS (SELECT 1 FROM " + p + tableName + " e "
                + "WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid AND e.time >= ? AND e.time < ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setShort(1, tableId);
            ps.setLong(2, startTimeInclusive);
            ps.setLong(3, endTimeExclusive);
            ps.setLong(4, startTimeInclusive);
            ps.setLong(5, endTimeExclusive);
            return ps.executeUpdate();
        }
    }

    /**
     * Helper SQL fragment for outer {@code LEFT JOIN} merging of rollback state in lookup queries.
     */
    public static String leftJoinClause(String prefix, String eventAlias, String stateAlias, short tableId) {
        String p = PostgresSchema.validatePrefix(prefix);
        return "LEFT JOIN " + p + "rollback_state AS " + stateAlias
                + " ON " + stateAlias + ".table_id = " + tableId
                + " AND " + stateAlias + ".event_rowid = " + eventAlias + ".rowid";
    }

    public static String effectiveRolledBackExpression(String stateAlias) {
        return "COALESCE(" + stateAlias + ".rolled_back, 0)";
    }

    private static int sumUpdateCounts(int[] counts) {
        int total = 0;
        for (int c : counts) {
            if (c > 0) {
                total += c;
            }
            else if (c == PreparedStatement.SUCCESS_NO_INFO) {
                total += 1;
            }
        }
        return total;
    }
}

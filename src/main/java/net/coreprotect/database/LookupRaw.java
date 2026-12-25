package net.coreprotect.database;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.command.CommandSender;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.lookup.SignLookupText;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.listener.channel.PluginChannelHandshakeListener;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.model.rollback.SignRollbackChange;
import net.coreprotect.utility.DatabaseUtils;

import top.minesunshineone.hyperprotect.lookup.LookupPlanner;
import top.minesunshineone.hyperprotect.lookup.LookupRowDecoder;
import top.minesunshineone.hyperprotect.rollback.RollbackReadBudget;
import top.minesunshineone.hyperprotect.rollback.RollbackRows;

public class LookupRaw extends Queue {

    /** Maximum span (xmax - xmin + 1) for discrete {@code x IN (...) AND z IN (...)} index rewrite. */
    public static final int SMALL_RADIUS_IN_MAX_SPAN = 21;

    /** Maximum 128x128 grid-cell span for {@code grid_x = ANY(?::int[])} before falling back to {@code BETWEEN}. */
    public static final int GRID_DISCRETE_ANY_MAX_SPAN = 16;

    /** Maximum total 128x128 grid cells ({@code spanGx * spanGz}) eligible for multi-cell {@code LATERAL} / {@code E2-UNIFIED}. */
    public static final int GRID_LATERAL_MAX_CELLS = 25;

    /** Maximum distinct keys for non-spatial PostgreSQL multi-user / multi-material {@code CROSS JOIN LATERAL}. */
    public static final int MULTI_KEY_LATERAL_MAX_VALUES = 32;

    /** Maximum pre-resolved {@code entity_spawn_rowid} IDs using {@code LATERAL} on {@code *_spawn_idx} before switching to a {@code MATERIALIZED} {@code unnest} Hash Join. */
    public static final int ENTITY_ARM2_LATERAL_MAX_IDS = 16;

    /** Minimum time span (seconds) that triggers 2-step {@code rollback_state} literal time-bound tightening on PostgreSQL. */
    public static final long ROLLED_BACK_TIGHTEN_MIN_SPAN_SECONDS = 86_400L;

    /** Prefix length matching PostgreSQL {@code LOWER(LEFT(message, 64)) text_pattern_ops} indexes. */
    public static final int MESSAGE_PREFIX_INDEX_LENGTH = 64;

    /** Pagination bounds: row-based offset guard keeps PG outer sort within work_mem=24MB (<500ms) while letting every rendered page jump directly. */
    public static final int MAX_OFFSET_ROWS = 50_000;
    public static final int MAX_OFFSET_PAGE = Integer.MAX_VALUE;
    public static final int COUNT_CAP = 10_000;
    public static final int MAX_PAGE_SIZE = 50;

    /** Maximum matched spatial {@code entity_spawn} rows pre-resolved in Java on PostgreSQL/TimescaleDB. */
    public static final int ENTITY_SPAWN_PRERESOLVE_LIMIT = 10_000;

    /** Table IDs for PostgreSQL/TimescaleDB Plan B {@code co_rollback_state}. */
    public static final short ROLLBACK_TABLE_BLOCK = 0;
    public static final short ROLLBACK_TABLE_CONTAINER = 1;
    public static final short ROLLBACK_TABLE_ITEM = 2;
    public static final short ROLLBACK_TABLE_ENTITY_CONTAINER = 3;
    public static final short ROLLBACK_TABLE_SIGN = 4;
    public static final short ROLLBACK_TABLE_ENTITY_INTERACTION = 5;

    /** Dedicated higher query timeout (seconds) for unbounded rollback/restore SELECTs when caller did not specify unbounded (0). */
    public static final int ROLLBACK_QUERY_TIMEOUT_SECONDS = 300;

    private static final int SNAPSHOT_BATCH_SIZE = 500;
    private static volatile boolean postgresRollbackStateTableEnabled = true;

    public static boolean isPostgresRollbackStateTableEnabled() {
        return postgresRollbackStateTableEnabled;
    }

    public static void setPostgresRollbackStateTableEnabled(boolean enabled) {
        postgresRollbackStateTableEnabled = enabled;
    }

    public static boolean useRollbackStateTable(DatabaseType type) {
        return postgresRollbackStateTableEnabled && type != null && type.isPostgreSQL();
    }

    /**
     * Returns whether the given table carries TimescaleDB/PG {@code grid_x}/{@code grid_z}
     * generated 128x128 spatial segmentation columns.
     */
    public static boolean supportsGridPruning(DatabaseType type, String baseTable) {
        if (type == null || !type.isPostgreSQL() || baseTable == null) {
            return false;
        }
        return "block".equals(baseTable)
                || "container".equals(baseTable)
                || "item".equals(baseTable)
                || "entity_container".equals(baseTable);
    }

    public static short rollbackStateTableId(String baseTable) {
        if (baseTable == null) {
            return -1;
        }
        switch (baseTable) {
            case "block":
                return ROLLBACK_TABLE_BLOCK;
            case "container":
                return ROLLBACK_TABLE_CONTAINER;
            case "item":
                return ROLLBACK_TABLE_ITEM;
            case "entity_container":
                return ROLLBACK_TABLE_ENTITY_CONTAINER;
            case "sign":
                return ROLLBACK_TABLE_SIGN;
            case "entity_interaction":
                return ROLLBACK_TABLE_ENTITY_INTERACTION;
            default:
                return -1;
        }
    }

    /**
     * Immutable parameterized SQL container with typed parameter values (scalars and JDBC arrays).
     */
    public static final class BoundSql {
        private final String sql;
        private final List<Object> parameters;
        private final boolean emptyShortCircuit;

        public BoundSql(String sql, List<Object> parameters) {
            this(sql, parameters, false);
        }

        private BoundSql(String sql, List<Object> parameters, boolean emptyShortCircuit) {
            this.sql = sql;
            this.parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
            this.emptyShortCircuit = emptyShortCircuit;
        }

        public static BoundSql emptyShortCircuit(String fallbackSql) {
            return new BoundSql(fallbackSql, Collections.emptyList(), true);
        }

        public String sql() {
            return sql;
        }

        public List<Object> parameters() {
            return parameters;
        }

        public boolean isEmptyShortCircuit() {
            return emptyShortCircuit;
        }

        public PreparedStatement prepare(Connection connection, int timeoutSeconds) throws SQLException {
            return prepare(connection, timeoutSeconds, false, false);
        }

        public PreparedStatement prepare(Connection connection, int timeoutSeconds,
                boolean allowUnboundedTimeout, boolean enableStreaming) throws SQLException {
            PreparedStatement ps = connection.prepareStatement(sql);
            try {
                int effectiveTimeout = timeoutSeconds > 0
                        ? timeoutSeconds
                        : (allowUnboundedTimeout ? 0 : QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                if (effectiveTimeout > 0) {
                    QueryGuard.applyTimeout(ps, effectiveTimeout);
                }
                if (enableStreaming) {
                    applyStreamingFetchSizeIfTransactional(connection, ps);
                }
                bindParameters(connection, ps, parameters);
                return ps;
            }
            catch (SQLException | RuntimeException e) {
                ps.close();
                throw e;
            }
        }

        public ResultSet executeClosingStatement(Statement callerStatement) throws SQLException {
            return executeClosingStatement(callerStatement, false);
        }

        public ResultSet executeClosingStatement(Statement callerStatement, boolean rollbackQuery) throws SQLException {
            return executeClosingStatement(callerStatement, rollbackQuery, -1);
        }

        public ResultSet executeClosingStatement(Statement callerStatement, boolean rollbackQuery, int timeoutOverrideSeconds) throws SQLException {
            int timeoutSeconds;
            if (timeoutOverrideSeconds > 0) {
                timeoutSeconds = timeoutOverrideSeconds;
            }
            else {
                timeoutSeconds = rollbackQuery ? ROLLBACK_QUERY_TIMEOUT_SECONDS : QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS;
                try {
                    int callerTimeout = callerStatement.getQueryTimeout();
                    if (callerTimeout > 0) {
                        timeoutSeconds = callerTimeout;
                    }
                    else if (rollbackQuery && callerTimeout == 0) {
                        timeoutSeconds = 0;
                    }
                }
                catch (SQLException ignored) {
                    // Keep default timeout.
                }
            }
            PreparedStatement ps = prepare(callerStatement.getConnection(), timeoutSeconds, rollbackQuery, rollbackQuery);
            try {
                ps.closeOnCompletion();
                return ps.executeQuery();
            }
            catch (SQLException | RuntimeException e) {
                ps.close();
                throw e;
            }
        }

        private static void applyStreamingFetchSizeIfTransactional(Connection connection, PreparedStatement ps) {
            try {
                if (connection != null && !connection.getAutoCommit()) {
                    ps.setFetchSize(QueryGuard.DEFAULT_FETCH_SIZE);
                }
            }
            catch (SQLException ignored) {
                // Driver does not support streaming fetchSize or autoCommit check; safe to ignore.
            }
        }
    }

    /**
     * Type-safe parameterized SQL builder supporting MySQL placeholders and PostgreSQL native arrays.
     */
    public static final class SqlBuilder {
        private final StringBuilder sql = new StringBuilder(256);
        public int length() { return sql.length(); }
        private final List<Object> params = new ArrayList<>(16);

        public SqlBuilder append(String fragment) {
            sql.append(fragment);
            return this;
        }

        public SqlBuilder append(char c) {
            sql.append(c);
            return this;
        }

        public SqlBuilder append(SqlBuilder other) {
            sql.append(other.sql);
            params.addAll(other.params);
            return this;
        }

        public SqlBuilder append(BoundSql other) {
            sql.append(other.sql);
            params.addAll(other.parameters);
            return this;
        }

        public SqlBuilder addInt(int value) {
            params.add(Integer.valueOf(value));
            return this;
        }

        public SqlBuilder addShort(short value) {
            params.add(Short.valueOf(value));
            return this;
        }

        public SqlBuilder addLong(long value) {
            params.add(Long.valueOf(value));
            return this;
        }

        public SqlBuilder addString(String value) {
            params.add(value);
            return this;
        }

        public SqlBuilder addUuid(UUID value) {
            params.add(value);
            return this;
        }

        public SqlBuilder addUuidArray(UUID[] values) {
            params.add(new ArrayParam("uuid", values.clone()));
            return this;
        }

        public SqlBuilder addIntArray(int[] values) {
            Integer[] boxed = new Integer[values.length];
            for (int i = 0; i < values.length; i++) {
                boxed[i] = Integer.valueOf(values[i]);
            }
            params.add(new ArrayParam("int4", boxed));
            return this;
        }

        public SqlBuilder addShortArray(short[] values) {
            Short[] boxed = new Short[values.length];
            for (int i = 0; i < values.length; i++) {
                boxed[i] = Short.valueOf(values[i]);
            }
            params.add(new ArrayParam("int2", boxed));
            return this;
        }

        public SqlBuilder addLongArray(long[] values) {
            Long[] boxed = new Long[values.length];
            for (int i = 0; i < values.length; i++) {
                boxed[i] = Long.valueOf(values[i]);
            }
            params.add(new ArrayParam("int8", boxed));
            return this;
        }

        public SqlBuilder addStringArray(String[] values) {
            params.add(new ArrayParam("text", values.clone()));
            return this;
        }

        public SqlBuilder appendIntList(String column, int[] values, boolean negate, DatabaseType type) {
            if (values == null || values.length == 0) {
                sql.append(negate ? "1=1" : "1=0");
                return this;
            }
            if (values.length == 1) {
                sql.append(column).append(negate ? " <> ?" : " = ?");
                addInt(values[0]);
                return this;
            }
            if (type.isPostgreSQL()) {
                if (negate) {
                    sql.append("NOT (").append(column).append(" = ANY(?::int[]))");
                }
                else {
                    sql.append(column).append(" = ANY(?::int[])");
                }
                addIntArray(values);
            }
            else {
                sql.append(column).append(negate ? " NOT IN (" : " IN (");
                for (int i = 0; i < values.length; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                    addInt(values[i]);
                }
                sql.append(')');
            }
            return this;
        }

        public SqlBuilder appendShortList(String column, short[] values, boolean negate, DatabaseType type) {
            if (values == null || values.length == 0) {
                sql.append(negate ? "1=1" : "1=0");
                return this;
            }
            if (values.length == 1) {
                sql.append(column).append(negate ? " <> ?" : " = ?");
                addShort(values[0]);
                return this;
            }
            if (type.isPostgreSQL()) {
                if (negate) {
                    sql.append("NOT (").append(column).append(" = ANY(?::smallint[]))");
                }
                else {
                    sql.append(column).append(" = ANY(?::smallint[])");
                }
                addShortArray(values);
            }
            else {
                sql.append(column).append(negate ? " NOT IN (" : " IN (");
                for (int i = 0; i < values.length; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                    addShort(values[i]);
                }
                sql.append(')');
            }
            return this;
        }

        public SqlBuilder appendLongList(String column, long[] values, boolean negate, DatabaseType type) {
            if (values == null || values.length == 0) {
                sql.append(negate ? "1=1" : "1=0");
                return this;
            }
            if (values.length == 1) {
                sql.append(column).append(negate ? " <> ?" : " = ?");
                addLong(values[0]);
                return this;
            }
            if (type.isPostgreSQL()) {
                if (negate) {
                    sql.append("NOT (").append(column).append(" = ANY(?::bigint[]))");
                }
                else {
                    sql.append(column).append(" = ANY(?::bigint[])");
                }
                addLongArray(values);
            }
            else {
                sql.append(column).append(negate ? " NOT IN (" : " IN (");
                for (int i = 0; i < values.length; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                    addLong(values[i]);
                }
                sql.append(')');
            }
            return this;
        }

        public SqlBuilder appendStringList(String column, String[] values, boolean negate, DatabaseType type) {
            if (values == null || values.length == 0) {
                sql.append(negate ? "1=1" : "1=0");
                return this;
            }
            if (values.length == 1) {
                sql.append(column).append(negate ? " <> ?" : " = ?");
                addString(values[0]);
                return this;
            }
            if (type.isPostgreSQL()) {
                if (negate) {
                    sql.append("NOT (").append(column).append(" = ANY(?::text[]))");
                }
                else {
                    sql.append(column).append(" = ANY(?::text[])");
                }
                addStringArray(values);
            }
            else {
                sql.append(column).append(negate ? " NOT IN (" : " IN (");
                for (int i = 0; i < values.length; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                    addString(values[i]);
                }
                sql.append(')');
            }
            return this;
        }

        public SqlBuilder appendUuidList(String column, UUID[] values, boolean negate, DatabaseType type) {
            if (values == null || values.length == 0) {
                sql.append(negate ? "1=1" : "1=0");
                return this;
            }
            if (values.length == 1) {
                sql.append(column).append(negate ? " <> ?" : " = ?");
                if (type.isPostgreSQL()) {
                    addUuid(values[0]);
                }
                else {
                    addString(values[0].toString());
                }
                return this;
            }
            if (type.isPostgreSQL()) {
                if (negate) {
                    sql.append("NOT (").append(column).append(" = ANY(?::uuid[]))");
                }
                else {
                    sql.append(column).append(" = ANY(?::uuid[])");
                }
                addUuidArray(values);
            }
            else {
                sql.append(column).append(negate ? " NOT IN (" : " IN (");
                for (int i = 0; i < values.length; i++) {
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                    addString(values[i].toString());
                }
                sql.append(')');
            }
            return this;
        }

        public BoundSql build() {
            return new BoundSql(sql.toString(), params);
        }

        public String rawSql() {
            return sql.toString();
        }

        public List<Object> rawParams() {
            return params;
        }
    }

    public static final class ArrayParam {
        private final String sqlTypeName;
        private final Object[] elements;

        public ArrayParam(String sqlTypeName, Object[] elements) {
            this.sqlTypeName = sqlTypeName;
            this.elements = elements;
        }

        public String sqlTypeName() {
            return sqlTypeName;
        }

        public Object[] elements() {
            return elements.clone();
        }
    }

    public static void bindParameters(Connection connection, PreparedStatement ps, List<Object> parameters) throws SQLException {
        for (int i = 0; i < parameters.size(); i++) {
            Object value = parameters.get(i);
            int idx = i + 1;
            if (value instanceof Integer) {
                ps.setInt(idx, ((Integer) value).intValue());
            }
            else if (value instanceof Long) {
                ps.setLong(idx, ((Long) value).longValue());
            }
            else if (value instanceof Short) {
                ps.setShort(idx, ((Short) value).shortValue());
            }
            else if (value instanceof String) {
                ps.setString(idx, (String) value);
            }
            else if (value instanceof ArrayParam) {
                ArrayParam arrayParam = (ArrayParam) value;
                Array sqlArray = connection.createArrayOf(arrayParam.sqlTypeName, arrayParam.elements);
                ps.setArray(idx, sqlArray);
            }
            else {
                ps.setObject(idx, value);
            }
        }
    }

    /**
     * Appends spatial bounds optimized for the unified {@code (wid, x, z, y, time DESC)} index:
     * <ul>
     *   <li>Small-radius discrete {@code x IN (...) AND z IN (...)} (or PG {@code = ANY(?::int[])})
     *       when span &lt;= {@link #SMALL_RADIUS_IN_MAX_SPAN}</li>
     *   <li>PostgreSQL/TimescaleDB 128x128 segment pruning via {@code grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?}</li>
     * </ul>
     */
    public static BoundSql buildSpatialPredicate(String baseTable, Integer worldId, int xmin, int xmax,
            Integer ymin, Integer ymax, int zmin, int zmax, DatabaseType type) {
        SqlBuilder sb = new SqlBuilder();
        appendSpatialPredicate(sb, baseTable, worldId, xmin, xmax, ymin, ymax, zmin, zmax, type);
        return sb.build();
    }

    public static void appendSpatialPredicate(SqlBuilder sb, String baseTable, Integer worldId,
            int xmin, int xmax, Integer ymin, Integer ymax, int zmin, int zmax, DatabaseType type) {
        boolean needAnd = false;
        if (worldId != null) {
            sb.append("wid = ?").addInt(worldId.intValue());
            needAnd = true;
        }
        long spanX = (long) xmax - (long) xmin + 1L;
        long spanZ = (long) zmax - (long) zmin + 1L;
        boolean gridIndexed = supportsGridPruning(type, baseTable);
        boolean exactPoint = xmin == xmax && zmin == zmax
                && ymin != null && ymax != null && ymin.intValue() == ymax.intValue();
        // On PostgreSQL/TimescaleDB, always emit range predicates x >= ? AND x <= ? AND z >= ? AND z <= ?
        // (except exact points) on both grid and non-grid tables so Hypercore minmax(x), minmax(z) sparse-index
        // pruning stays active and non-grid tables avoid 21x21 discrete = ANY Cartesian probes.
        boolean useDiscreteIn = !gridIndexed
                && !type.isPostgreSQL()
                && spanX >= 1L && spanX <= SMALL_RADIUS_IN_MAX_SPAN
                && spanZ >= 1L && spanZ <= SMALL_RADIUS_IN_MAX_SPAN;

        if (needAnd) {
            sb.append(" AND ");
        }
        if (exactPoint) {
            sb.append("x = ? AND z = ?").addInt(xmin).addInt(zmin);
        }
        else if (useDiscreteIn) {
            int[] xs = rangeArray(xmin, (int) spanX);
            int[] zs = rangeArray(zmin, (int) spanZ);
            sb.appendIntList("x", xs, false, type);
            sb.append(" AND ");
            sb.appendIntList("z", zs, false, type);
        }
        else {
            sb.append("x >= ? AND x <= ? AND z >= ? AND z <= ?")
                    .addInt(xmin).addInt(xmax).addInt(zmin).addInt(zmax);
        }

        if (ymin != null && ymax != null) {
            if (ymin.intValue() == ymax.intValue()) {
                sb.append(" AND y = ?").addInt(ymin.intValue());
            }
            else {
                sb.append(" AND y >= ? AND y <= ?").addInt(ymin.intValue()).addInt(ymax.intValue());
            }
        }

        if (gridIndexed) {
            appendGridBounds(sb, xmin, xmax, zmin, zmax, type);
        }
    }

    public static void appendGridBounds(SqlBuilder sb, int minX, int maxX, int minZ, int maxZ, DatabaseType type) {
        sb.append(" AND ");
        appendGridAxisPredicate(sb, "grid_x", minX >> 7, maxX >> 7, type);
        sb.append(" AND ");
        appendGridAxisPredicate(sb, "grid_z", minZ >> 7, maxZ >> 7, type);
    }

    private static void appendGridAxisPredicate(SqlBuilder sb, String column, int gridMin, int gridMax, DatabaseType type) {
        long span = (long) gridMax - (long) gridMin + 1L;
        if (gridMin == gridMax) {
            sb.append(column).append(" = ?").addInt(gridMin);
        }
        else if (span >= 2L && span <= GRID_DISCRETE_ANY_MAX_SPAN) {
            sb.appendIntList(column, rangeArray(gridMin, (int) span), false, type);
        }
        else {
            sb.append(column).append(" BETWEEN ? AND ?").addInt(gridMin).addInt(gridMax);
        }
    }

    /**
     * Builds a parameterized keyset pagination predicate:
     * {@code time <= ? AND (time, rowid) < (?, ?)} on PostgreSQL (for partition/chunk pruning)
     * and index-friendly equivalent on MySQL.
     */
    public static BoundSql buildKeysetPredicate(String timeColumn, String idColumn, String tblColumn,
            LookupCursor cursor, DatabaseType type) {
        SqlBuilder sb = new SqlBuilder();
        appendKeysetPredicate(sb, timeColumn, idColumn, tblColumn, cursor, type);
        return sb.build();
    }

    public static void appendKeysetPredicate(SqlBuilder sb, String timeColumn, String idColumn, String tblColumn,
            LookupCursor cursor, DatabaseType type) {
        if (cursor == null) {
            return;
        }
        if (tblColumn == null) {
            if (type.isPostgreSQL()) {
                sb.append(timeColumn).append(" <= ? AND (").append(timeColumn).append(", ").append(idColumn).append(") < (?, ?)")
                        .addLong(cursor.getTime()).addLong(cursor.getTime()).addLong(cursor.getRowId());
            }
            else {
                sb.append("(").append(timeColumn).append(" < ? OR (").append(timeColumn).append(" = ? AND ")
                        .append(idColumn).append(" < ?))")
                        .addLong(cursor.getTime()).addLong(cursor.getTime()).addLong(cursor.getRowId());
            }
        }
        else {
            if (type.isPostgreSQL()) {
                sb.append(timeColumn).append(" <= ? AND (").append(timeColumn).append(", ").append(tblColumn).append(", ").append(idColumn)
                        .append(") < (?, ?, ?)")
                        .addLong(cursor.getTime()).addLong(cursor.getTime()).addInt(cursor.getSource()).addLong(cursor.getRowId());
            }
            else {
                sb.append("(").append(timeColumn).append(" < ? OR (").append(timeColumn).append(" = ? AND (")
                        .append(tblColumn).append(" < ? OR (").append(tblColumn).append(" = ? AND ")
                        .append(idColumn).append(" < ?))))")
                        .addLong(cursor.getTime()).addLong(cursor.getTime())
                        .addInt(cursor.getSource()).addInt(cursor.getSource()).addLong(cursor.getRowId());
            }
        }
    }

    /**
     * Builds a Plan B {@code co_rollback_state} filter predicate for PG/TimescaleDB
     * ({@code EXISTS} for restore / rolled-back, {@code NOT EXISTS} for rollback / not-rolled-back)
     * or column {@code rolled_back IN (?, ?)} predicate for MySQL.
     */
    public static BoundSql buildRollbackStatePredicate(String baseTable, String aliasPrefix,
            LookupRollbackState rollbackState, boolean inventoryRollback, TablePrefix prefix, DatabaseType type) {
        SqlBuilder sb = new SqlBuilder();
        appendRollbackStatePredicate(sb, baseTable, aliasPrefix, rollbackState, inventoryRollback, prefix, type);
        return sb.build();
    }

    public static void appendRollbackStatePredicate(SqlBuilder sb, String baseTable, String aliasPrefix,
            LookupRollbackState rollbackState, boolean inventoryRollback, TablePrefix prefix, DatabaseType type) {
        if (rollbackState == null || rollbackState == LookupRollbackState.ANY) {
            return;
        }
        String qualifier = (aliasPrefix == null || aliasPrefix.isEmpty()) ? "" : aliasPrefix + ".";
        short[] rolledValues = inventoryRollback ? new short[] { 2, 3 } : new short[] { 1, 3 };
        short[] unrolledValues = inventoryRollback ? new short[] { 0, 1 } : new short[] { 0, 2 };

        if (useRollbackStateTable(type)) {
            short tableId = rollbackStateTableId(baseTable);
            if (tableId < 0) {
                sb.append("1=0");
                return;
            }
            String rsTable = prefix.table("rollback_state");
            boolean wantRolledBack = rollbackState == LookupRollbackState.ROLLED_BACK;
            sb.append(wantRolledBack ? "EXISTS (" : "NOT EXISTS (")
                    .append("SELECT 1 FROM ").append(rsTable)
                    .append(" rs WHERE rs.table_id = ? AND rs.event_time = ").append(qualifier).append("time AND rs.event_rowid = ").append(qualifier).append("rowid AND ")
                    .addShort(tableId);
            sb.appendShortList("rs.rolled_back", rolledValues, false, type);
            sb.append(')');
        }
        else {
            short[] targets = rollbackState == LookupRollbackState.ROLLED_BACK ? rolledValues : unrolledValues;
            sb.appendShortList(qualifier + "rolled_back", targets, false, type);
        }
    }

    /**
     * Wraps a limited PostgreSQL/TimescaleDB inner query with an outer {@code LEFT JOIN co_rollback_state}
     * so rolled-back status is merged on only the final page rows (&lt;0.1ms) without decompressing chunks.
     */
    public static BoundSql wrapWithRollbackStateJoin(BoundSql innerLimitedQuery, short singleTableId,
            String outerOrderBy, TablePrefix prefix, DatabaseType type) {
        return wrapWithRollbackStateJoin(innerLimitedQuery, true, singleTableId, null, outerOrderBy, prefix, type);
    }

    /**
     * Wraps a limited PostgreSQL/TimescaleDB inner query with deferred outer {@code LEFT JOIN co_item_meta_map}
     * and/or {@code LEFT JOIN co_rollback_state} joins over only the final returned page rows.
     */
    public static BoundSql wrapWithRollbackStateJoin(BoundSql innerLimitedQuery, boolean joinRollbackState,
            short singleTableId, String resolvedMetaColumn, String outerOrderBy, TablePrefix prefix, DatabaseType type) {
        if (type == null || !type.isPostgreSQL()) {
            return innerLimitedQuery;
        }
        boolean doMetaJoin = resolvedMetaColumn != null && !resolvedMetaColumn.isEmpty();
        boolean doRollbackJoin = joinRollbackState && useRollbackStateTable(type);
        if (!doMetaJoin && !doRollbackJoin) {
            return innerLimitedQuery;
        }
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT q.*");
        if (doMetaJoin) {
            sb.append(", COALESCE(m.data, q.raw_metadata) AS ").append(resolvedMetaColumn);
        }
        if (doRollbackJoin) {
            sb.append(", COALESCE(rs.rolled_back, 0) AS effective_rolled_back");
        }
        sb.append(" FROM (").append(innerLimitedQuery).append(") AS q");
        if (doMetaJoin) {
            sb.append(" LEFT JOIN ").append(prefix.table("item_meta_map")).append(" m ON m.id = q.meta_id");
        }
        if (doRollbackJoin) {
            String rsTable = prefix.table("rollback_state");
            sb.append(" LEFT JOIN ").append(rsTable).append(" rs ON ");
            if (singleTableId >= 0) {
                sb.append("rs.table_id = ? AND rs.event_rowid = q.id").addShort(singleTableId);
            }
            else {
                sb.append("rs.table_id = q.rs_table_id AND rs.event_rowid = q.id");
            }
        }
        if (outerOrderBy != null && !outerOrderBy.isEmpty()) {
            sb.append(outerOrderBy);
        }
        return sb.build();
    }

    /**
     * Builds a high-speed {@code /co restore} reverse-lookup query driven from the small
     * {@code co_rollback_state} heap table on PostgreSQL/TimescaleDB.
     */
    public static BoundSql buildRestoreReverseLookupSql(TablePrefix prefix, DatabaseType type,
            String baseTable, long startTime, long endTime, boolean inventoryRollback, int limit) {
        short tableId = rollbackStateTableId(baseTable);
        if (tableId < 0) {
            throw new IllegalArgumentException("Unsupported restore table: " + baseTable);
        }
        String eventTable = prefix.readTable(baseTable, type);
        String rsTable = prefix.table("rollback_state");
        short[] rolledValues = inventoryRollback ? new short[] { 2, 3 } : new short[] { 1, 3 };
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT e.*, rs.rolled_back AS effective_rolled_back FROM ").append(rsTable)
                .append(" rs INNER JOIN ").append(eventTable)
                .append(" e ON e.time = rs.event_time AND e.rowid = rs.event_rowid WHERE rs.table_id = ? AND ")
                .addShort(tableId);
        sb.appendShortList("rs.rolled_back", rolledValues, false, type);
        if (startTime > 0) {
            sb.append(" AND rs.event_time > ?").addLong(startTime);
        }
        if (endTime > 0) {
            sb.append(" AND rs.event_time <= ?").addLong(endTime);
        }
        sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC");
        if (limit > 0) {
            sb.append(" LIMIT ?").addInt(limit);
        }
        return sb.build();
    }

    public static int[] rangeArray(int start, int length) {
        int[] values = new int[length];
        for (int i = 0; i < length; i++) {
            values[i] = start + i;
        }
        return values;
    }

    // ---- Existing public/protected entrypoints (preserved 100% for compatibility) ----

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, Collections.emptyList(), location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, messageFilters, Collections.emptySet(), Collections.emptySet(), location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, EntityActionFilter.DEFAULT, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, null);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, LookupRollbackState.ANY);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, 0);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, 0);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, null, explicitWorldId);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId) {
        return performLookupRawInternal(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, explicitWorldId, null);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, RollbackRowSnapshot snapshot) {
        if (snapshot == null) {
            return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, LookupRollbackState.ANY);
        }
        return performSnapshotLookupRaw(statement, restrictList, excludeList, actionList, entityActionFilter, lookup, entityContainerId, snapshot);
    }

    private static List<Object[]> replayRows(boolean lookup, List<Integer> actions) {
        if (lookup || actions.contains(LookupActions.CHAT) || actions.contains(LookupActions.COMMAND)
                || actions.contains(LookupActions.SESSION) || actions.contains(LookupActions.USERNAME)) return new ArrayList<>();
        return new RollbackRows();
    }

    static List<Object[]> performSnapshotLookupRaw(Statement statement, List<Object> restrictList, Map<Object, Boolean> excludeList, List<Integer> actionList, EntityActionFilter entityActionFilter, boolean lookup, Integer entityContainerId, RollbackRowSnapshot snapshot) {
        List<Object[]> list = replayRows(lookup, actionList);
        if (snapshot == null || snapshot.isEmpty()) {
            return list;
        }

        List<Integer> invalidRollbackActions = new ArrayList<>();
        invalidRollbackActions.add(LookupActions.INTERACTION);
        if (!entityActionFilter.includesAnySpawn(actionList, Config.getGlobal().ROLLBACK_ENTITIES)) {
            invalidRollbackActions.add(LookupActions.ENTITY_SPAWN);
        }
        if (!entityActionFilter.includesAnyKill(actionList, Config.getGlobal().ROLLBACK_ENTITIES)) {
            invalidRollbackActions.add(LookupActions.ENTITY_KILL);
        }
        if (LookupActions.isInventoryLookup(actionList)) {
            invalidRollbackActions.clear();
        }

        try (QueryGuard.Permit ignored = QueryGuard.acquire()) {
            DatabaseType type = activeDatabaseType();
            TablePrefix prefix = TablePrefix.current();
            String userColumn = type.getUserColumn();
            String rolledBackExpr = useRollbackStateTable(type) ? "0 as rolled_back" : "rolled_back";
            boolean signQuery = actionList.contains(LookupActions.SIGN);
            boolean inventoryQuery = !signQuery && LookupActions.isInventoryLookup(actionList);
            boolean containerOnlyQuery = !signQuery && !inventoryQuery && (actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER));
            boolean itemOnlyQuery = !signQuery && !inventoryQuery && !containerOnlyQuery && actionList.contains(LookupActions.ITEM);

            boolean hasTimeBounds = snapshot.hasTimeBounds();
            long minTime = snapshot.minTime();
            long maxTime = snapshot.maxTime();

            if (signQuery) {
                List<?> signIncludes = !lookup ? List.copyOf(restrictList) : List.of();
                List<?> signExcludes = !lookup ? List.copyOf(excludeList.keySet()) : List.of();
                String columns = "rowid as id,time," + userColumn + ",wid,x,y,z,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8"
                        + LookupPlanner.rolledBackExprForSign(rolledBackExpr, lookup);
                for (BoundSql query : buildSnapshotQueries("sign", 0, columns, snapshot.signRows(),
                        hasTimeBounds, minTime, maxTime, false, true, prefix, type)) {
                    try (ResultSet results = query.executeClosingStatement(statement, !lookup)) {
                        while (results.next()) {
                            long eventTime = results.getLong("time");
                            Number resultTime = lookup ? (Number) Long.valueOf(eventTime) : Integer.valueOf(Math.toIntExact(eventTime));
                            long resultId = results.getLong("id");
                            int resultUserId = results.getInt("user");
                            int resultWorldId = results.getInt("wid");
                            int resultX = results.getInt("x");
                            int resultY = results.getInt("y");
                            int resultZ = results.getInt("z");
                            boolean isFront = results.getInt("face") == 0;
                            if (!lookup) {
                                int rolledBack = LookupRowDecoder.readRolledBack(results, type);
                                SignRollbackChange change = new SignRollbackChange(SignState.read(results), isFront, signIncludes, signExcludes);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, 0, 0, LookupActions.SIGN, rolledBack, resultWorldId, -1, null, null, change, 0 });
                            }
                            else {
                                String message = SignLookupText.read(results, isFront);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultWorldId, resultX, resultY, resultZ, message, LookupRowDecoder.readRolledBack(results, type) });
                            }
                        }
                    }
                }
                sortSnapshotRows(list, false, type.isPostgreSQL());
                if (!lookup && !list.isEmpty()) {
                    SignStatement.loadRollbackStates(statement, list);
                }
                return list;
            }

            boolean deferMeta = type.isPostgreSQL();
            if (inventoryQuery) {
                String blockCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata") + ",data,1 as amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                String containerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                String entityContainerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackExpr + ",entity_spawn_rowid";
                String itemCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                querySnapshotBatches(statement, "block", InventorySources.BLOCK, blockCols, snapshot.blockRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                querySnapshotBatches(statement, "container", InventorySources.CONTAINER, containerCols, snapshot.containerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                querySnapshotBatches(statement, "entity_container", InventorySources.ENTITY_CONTAINER, entityContainerCols, snapshot.entityContainerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                querySnapshotBatches(statement, "item", InventorySources.ITEM, itemCols, snapshot.itemRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                sortSnapshotRows(list, true, true);
                return list;
            }

            if (containerOnlyQuery) {
                boolean includeEntityContainers = entityContainerId != null || actionList.contains(LookupActions.CONTAINER);
                if (entityContainerId == null) {
                    String containerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                    querySnapshotBatches(statement, "container", 0, containerCols, snapshot.containerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                }
                if (includeEntityContainers) {
                    String entityContainerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackExpr + ",entity_spawn_rowid";
                    querySnapshotBatches(statement, "entity_container", InventorySources.ENTITY_CONTAINER, entityContainerCols, snapshot.entityContainerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                }
                sortSnapshotRows(list, true, true);
                return list;
            }

            if (itemOnlyQuery) {
                String itemCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                querySnapshotBatches(statement, "item", 0, itemCols, snapshot.itemRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                sortSnapshotRows(list, false, type.isPostgreSQL());
                return list;
            }

            String blockCols = "rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta") + ",blockdata," + rolledBackExpr;
            querySnapshotBatches(statement, "block", 0, blockCols, snapshot.blockRows(), hasTimeBounds, minTime, maxTime, false, lookup, invalidRollbackActions, prefix, type, list);
            sortSnapshotRows(list, false, type.isPostgreSQL());
            return list;
        }
        catch (RollbackReadBudget.Exceeded overBudget) {
            throw overBudget;
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
            return null;
        }
    }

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
        boolean usePairedLookup = false;
        long pairMinTime = Long.MAX_VALUE;
        long pairMaxTime = Long.MIN_VALUE;
        if (type != null && type.isPostgreSQL() && batchTimes != null
                && batchTimes.length == batchIds.length && batchIds.length > 0) {
            boolean allValid = true;
            for (long t : batchTimes) {
                if (t < 0L) {
                    allValid = false;
                    break;
                }
                if (t < pairMinTime) {
                    pairMinTime = t;
                }
                if (t > pairMaxTime) {
                    pairMaxTime = t;
                }
            }
            usePairedLookup = allValid;
        }
        if (usePairedLookup) {
            if (batchIds.length == 1) {
                sb.append("time = ? AND rowid = ?").addLong(batchTimes[0]).addLong(batchIds[0]);
            }
            else {
                sb.append("time BETWEEN ? AND ? AND (time, rowid) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[]))")
                        .addLong(pairMinTime).addLong(pairMaxTime)
                        .addLongArray(batchTimes).addLongArray(batchIds);
            }
        }
        else {
            if (type != null && type.isPostgreSQL() && hasTimeBounds && maxTime >= minTime) {
                sb.append("time BETWEEN ? AND ? AND ").addLong(minTime).addLong(maxTime);
            }
            sb.appendLongList("rowid", batchIds, false, type);
        }
        if (signQuery) {
            return useRollbackStateTable(type)
                    ? wrapWithRollbackStateJoin(sb.build(), ROLLBACK_TABLE_SIGN, "", prefix, type)
                    : sb.build();
        }
        short tableId = rollbackStateTableId(baseTable);
        String resolvedMetaColumn = (type != null && type.isPostgreSQL()) ? (hasTbl ? "metadata" : "meta") : null;
        return (type != null && type.isPostgreSQL())
                ? wrapWithRollbackStateJoin(sb.build(), tableId >= 0, tableId, resolvedMetaColumn, "", prefix, type)
                : sb.build();
    }

    private static void querySnapshotBatches(Statement statement, String baseTable, int tblValue, String columns,
            RollbackRowSnapshot.TableRows rows, boolean hasTimeBounds, long minTime, long maxTime, boolean hasTbl,
            boolean lookup, List<Integer> invalidRollbackActions, TablePrefix prefix, DatabaseType type,
            List<Object[]> out) throws Exception {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (BoundSql query : buildSnapshotQueries(baseTable, tblValue, columns, rows,
                hasTimeBounds, minTime, maxTime, hasTbl, false, prefix, type)) {
            try (ResultSet results = query.executeClosingStatement(statement, !lookup)) {
                while (results.next()) {
                    long eventTime = results.getLong("time");
                    Number resultTime = lookup ? (Number) Long.valueOf(eventTime) : Integer.valueOf(Math.toIntExact(eventTime));
                    long resultId = results.getLong("id");
                    int resultUserId = results.getInt("user");
                    int resultAction = results.getInt("action");
                    int resultRolledBack = LookupRowDecoder.readRolledBack(results, type);
                    int resultType = results.getInt("type");
                    int resultX = results.getInt("x");
                    int resultY = results.getInt("y");
                    int resultZ = results.getInt("z");
                    int resultWorldId = results.getInt("wid");
                    int resultData = results.getInt("data");
                    int resultAmount = -1;
                    int resultTable = 0;
                    int resultEntitySpawnId = 0;
                    byte[] resultMeta = null;
                    byte[] resultBlockData = null;
                    if (hasTbl) {
                        resultAmount = results.getInt("amount");
                        resultMeta = DatabaseUtils.getBytes(results, "metadata");
                        resultTable = results.getInt("tbl");
                        resultEntitySpawnId = results.getInt("entity_spawn_rowid");
                    }
                    else {
                        resultMeta = DatabaseUtils.getBytes(results, "meta");
                        resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
                    }
                    if (!lookup && invalidRollbackActions.contains(resultAction)) {
                        continue;
                    }
                    out.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, resultType, resultData, resultAction, resultRolledBack, resultWorldId, resultAmount, resultMeta, resultBlockData, resultTable, resultEntitySpawnId });
                }
            }
        }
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

    private static void sortSnapshotRows(List<Object[]> rows, boolean multiTable, boolean orderByTime) {
        if (rows.size() <= 1) {
            return;
        }
        if (rows instanceof RollbackRows paged) {
            paged.sortSnapshot(multiTable, orderByTime);
            return;
        }
        rows.sort((first, second) -> {
            if (multiTable || orderByTime) {
                int timeCmp = Long.compare(((Number) second[1]).longValue(), ((Number) first[1]).longValue());
                if (timeCmp != 0) {
                    return timeCmp;
                }
                if (multiTable) {
                    int tblCmp = Integer.compare(((Number) second[14]).intValue(), ((Number) first[14]).intValue());
                    if (tblCmp != 0) {
                        return tblCmp;
                    }
                }
            }
            return Long.compare(((Number) second[0]).longValue(), ((Number) first[0]).longValue());
        });
    }

    public static int resolveLookupBranch(List<Integer> actionList, Integer entityContainerId, boolean lookup) {
        List<Integer> actions = actionList == null ? Collections.emptyList() : actionList;
        boolean containerLookup = actions.contains(LookupActions.CONTAINER) || actions.contains(LookupActions.INSPECT_CONTAINER);
        boolean chatLookup = actions.contains(LookupActions.CHAT);
        boolean commandLookup = actions.contains(LookupActions.COMMAND);
        boolean messageLookup = !containerLookup && (chatLookup || commandLookup);
        boolean sessionLookup = !containerLookup && !messageLookup && actions.contains(LookupActions.SESSION);
        boolean usernameLookup = !containerLookup && !messageLookup && !sessionLookup && actions.contains(LookupActions.USERNAME);
        boolean signLookup = !containerLookup && !messageLookup && !sessionLookup && !usernameLookup && actions.contains(LookupActions.SIGN);
        boolean inventoryQuery = LookupActions.isInventoryLookup(actions);
        boolean itemOnly = actions.contains(LookupActions.ITEM) && !containerLookup;
        boolean standardActionLookup = !containerLookup && !actions.contains(LookupActions.ITEM)
                && !chatLookup && !commandLookup && !sessionLookup && !usernameLookup && !signLookup;
        boolean includeEntityInteractions = lookup && standardActionLookup && (actions.isEmpty() || actions.contains(LookupActions.INTERACTION));
        boolean includeEntityContainers = entityContainerId != null || actions.contains(LookupActions.CONTAINER) || inventoryQuery || (lookup && actions.isEmpty());

        int branch = 0;
        if (lookup) {
            branch |= 1 << 0;
        }
        if (entityContainerId != null) {
            branch |= 1 << 1;
        }
        if (containerLookup) {
            branch |= 1 << 2;
        }
        if (inventoryQuery) {
            branch |= 1 << 3;
        }
        if (itemOnly) {
            branch |= 1 << 4;
        }
        if (chatLookup && !containerLookup) {
            branch |= 1 << 5;
        }
        if (commandLookup && !containerLookup) {
            branch |= 1 << 6;
        }
        if (sessionLookup) {
            branch |= 1 << 7;
        }
        if (usernameLookup) {
            branch |= 1 << 8;
        }
        if (signLookup) {
            branch |= 1 << 9;
        }
        if (includeEntityInteractions) {
            branch |= 1 << 10;
        }
        if (includeEntityContainers) {
            branch |= 1 << 11;
        }
        if (standardActionLookup && actions.isEmpty()) {
            branch |= 1 << 12;
        }
        if (standardActionLookup && !actions.isEmpty()) {
            branch |= 1 << 13;
        }
        if (actions.contains(LookupActions.BLOCK_BREAK)) {
            branch |= 1 << 14;
        }
        if (actions.contains(LookupActions.BLOCK_PLACE)) {
            branch |= 1 << 15;
        }
        if (actions.contains(LookupActions.INTERACTION)) {
            branch |= 1 << 16;
        }
        if (actions.contains(LookupActions.ENTITY_KILL)) {
            branch |= 1 << 17;
        }
        if (actions.contains(LookupActions.ENTITY_SPAWN)) {
            branch |= 1 << 18;
        }
        return branch;
    }

    static List<Object[]> performLookupRawInternal(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId, java.util.function.IntConsumer pageTailSource) {
        return performLookupRawInternal(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, explicitWorldId, pageTailSource, null);
    }

    static List<Object[]> performLookupRawInternal(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId, java.util.function.IntConsumer pageTailSource, EntitySpawnCache entitySpawnCache) {
        return performLookupRawInternal(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, 0, explicitWorldId, pageTailSource, entitySpawnCache);
    }

    static List<Object[]> performLookupRawInternal(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset, int explicitWorldId, java.util.function.IntConsumer pageTailSource, EntitySpawnCache entitySpawnCache) {
        return performLookupRawInternal(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, cursorOffset, explicitWorldId, pageTailSource, entitySpawnCache, 0);
    }

    static List<Object[]> performLookupRawInternal(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset, int explicitWorldId, java.util.function.IntConsumer pageTailSource, EntitySpawnCache entitySpawnCache, int minWinnersToHydrate) {
        List<Object[]> list = replayRows(lookup, actionList);
        List<Integer> invalidRollbackActions = new ArrayList<>();
        invalidRollbackActions.add(LookupActions.INTERACTION);
        if (!entityActionFilter.includesAnySpawn(actionList, Config.getGlobal().ROLLBACK_ENTITIES)) {
            invalidRollbackActions.add(LookupActions.ENTITY_SPAWN);
        }

        if (!entityActionFilter.includesAnyKill(actionList, Config.getGlobal().ROLLBACK_ENTITIES)) {
            invalidRollbackActions.add(LookupActions.ENTITY_KILL);
        }

        if (LookupActions.isInventoryLookup(actionList)) {
            invalidRollbackActions.clear();
        }

        DatabaseType type = activeDatabaseType();
        boolean streamUnbounded = type != null && type.isPostgreSQL() && (!lookup || (limitOffset < 0 && limitCount < 0));
        try (QueryGuard.Permit ignored = QueryGuard.acquire()) {
            TablePrefix prefix = TablePrefix.current();
            RolledBackTimeBounds rbBounds = resolveRolledBackTimeBoundsIfNeeded(
                    statement.getConnection(), prefix, type, actionList, entityContainerId,
                    lookup, false, rollbackState, startTime, endTime, cursor);
            if (rbBounds != null && rbBounds.empty()) {
                return list;
            }
            QueryOptions options = QueryOptions.rows(QueryMode.ROWS, limitOffset, limitCount, restrictWorld, lookup,
                    entityContainerId, rollbackState, cursor, cursorOffset, explicitWorldId, entitySpawnCache, rbBounds);
            LookupPlan plan = buildLookupPlan(statement.getConnection(), user, checkUuids, checkUsers, restrictList,
                    excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext,
                    location, radius, startTime, endTime, options, prefix, type);
            if (plan.primarySql.isEmptyShortCircuit()) {
                return list;
            }
            if (plan.isTwoStepHydration()) {
                List<WinnerKey> winners = new ArrayList<>(Math.max(8, Math.min(limitCount > 0 ? limitCount : 16, 256)));
                QueryGuard.RowBudget budget = lookup ? QueryGuard.newLookupRowBudget() : null;
                try (ResultSet winnerResults = plan.primarySql.executeClosingStatement(statement, false)) {
                    if (winnerResults == null) {
                        return null;
                    }
                    while (winnerResults.next()) {
                        if (budget != null && !budget.tryConsumeRow(256)) {
                            break;
                        }
                        winners.add(new WinnerKey(
                                winnerResults.getInt("w_tbl"),
                                winnerResults.getLong("w_time"),
                                winnerResults.getLong("w_id"),
                                winnerResults.getInt("w_wid"),
                                winnerResults.getInt("w_grid_x"),
                                winnerResults.getInt("w_grid_z")));
                    }
                }
                if (winners.isEmpty() || winners.size() < minWinnersToHydrate) {
                    // A successful, undersized probe needs no hydration. Null is reserved for failure
                    // so the caller never broadens a query that already timed out.
                    return list;
                }
                return hydrateTwoStepWinners(statement, plan, winners, actionList, invalidRollbackActions,
                        lookup, limitCount, pageTailSource, prefix, type);
            }
            boolean rollbackSelect = !options.lookup
                    || (options.limitOffset == -1 && options.limitCount == -1 && options.mode == QueryMode.ROWS);
            try (QueryGuard.StreamingScope streamingScope = streamUnbounded
                    ? QueryGuard.beginStreamingRead(statement.getConnection())
                    : null) {
                try (ResultSet results = plan.primarySql.executeClosingStatement(statement, rollbackSelect, lookup && rollbackSelect ? QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS : -1)) {
                    if (results == null) {
                        return null;
                    }

                    QueryGuard.RowBudget budget = lookup ? QueryGuard.newLookupRowBudget() : null;
                    List<?> signIncludes = !lookup && actionList.contains(LookupActions.SIGN) ? List.copyOf(restrictList) : List.of();
                    List<?> signExcludes = !lookup && actionList.contains(LookupActions.SIGN) ? List.copyOf(excludeList.keySet()) : List.of();
                    while (results.next()) {
                        if (budget != null && !budget.tryConsumeRow(256)) {
                            break;
                        }
                        if (pageTailSource != null && list.size() + 2 == limitCount) {
                            pageTailSource.accept(results.getInt("tbl"));
                        }
                        long eventTime = results.getLong("time");
                        Number resultTime = lookup ? (Number) Long.valueOf(eventTime) : Integer.valueOf(Math.toIntExact(eventTime));
                        if (actionList.contains(LookupActions.CHAT) || actionList.contains(LookupActions.COMMAND)) {
                            long resultId = results.getLong("id");
                            int resultUserId = results.getInt("user");
                            String resultMessage = results.getString("message");

                            Object[] dataArray = new Object[] { resultId, resultTime, resultUserId, resultMessage };
                            if (plan.messageCoordinates) {
                                int resultWorldId = results.getInt("wid");
                                int resultX = results.getInt("x");
                                int resultY = results.getInt("y");
                                int resultZ = results.getInt("z");
                                dataArray = new Object[] { resultId, resultTime, resultUserId, resultMessage, resultWorldId, resultX, resultY, resultZ };
                            }
                            list.add(dataArray);
                        }
                        else if (actionList.contains(LookupActions.SESSION)) {
                            long resultId = results.getLong("id");
                            int resultUserId = results.getInt("user");
                            int resultWorldId = results.getInt("wid");
                            int resultX = results.getInt("x");
                            int resultY = results.getInt("y");
                            int resultZ = results.getInt("z");
                            int resultAction = results.getInt("action");

                            Object[] dataArray = new Object[] { resultId, resultTime, resultUserId, resultWorldId, resultX, resultY, resultZ, resultAction };
                            list.add(dataArray);
                        }
                        else if (actionList.contains(LookupActions.USERNAME)) {
                            long resultId = results.getLong("id");
                            String resultUuid = results.getString("uuid");
                            String resultUser = results.getString("user");

                            Object[] dataArray = new Object[] { resultId, resultTime, resultUuid, resultUser };
                            list.add(dataArray);
                        }
                        else if (actionList.contains(LookupActions.SIGN)) {
                            long resultId = results.getLong("id");
                            int resultUserId = results.getInt("user");
                            int resultWorldId = results.getInt("wid");
                            int resultX = results.getInt("x");
                            int resultY = results.getInt("y");
                            int resultZ = results.getInt("z");
                            boolean isFront = results.getInt("face") == 0;
                            if (!lookup) {
                                int rolledBack = LookupRowDecoder.readRolledBack(results, type);
                                SignRollbackChange change = new SignRollbackChange(SignState.read(results), isFront, signIncludes, signExcludes);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, 0, 0, LookupActions.SIGN, rolledBack, resultWorldId, -1, null, null, change, 0 });
                                continue;
                            }
                            String message = SignLookupText.read(results, isFront);
                            Object[] dataArray = new Object[] { resultId, resultTime, resultUserId, resultWorldId, resultX, resultY, resultZ, message, LookupRowDecoder.readRolledBack(results, type) };
                            list.add(dataArray);
                        }
                        else {
                            long resultId = results.getLong("id");
                            Object[] dataArray = LookupRowDecoder.readStandardLookupRow(results, eventTime, resultId, actionList, invalidRollbackActions, lookup, type);
                            if (dataArray != null) {
                                list.add(dataArray);
                            }
                        }
                    }
                }
            }
            if (!lookup && actionList.contains(LookupActions.SIGN)) {
                SignStatement.loadRollbackStates(statement, list);
            }
        }
        catch (RollbackReadBudget.Exceeded overBudget) {
            throw overBudget;
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
            return null;
        }
        return list;
    }

    private static List<Object[]> hydrateTwoStepWinners(Statement statement, LookupPlan plan,
            List<WinnerKey> winners, List<Integer> actionList, List<Integer> invalidRollbackActions,
            boolean lookup, int limitCount, java.util.function.IntConsumer pageTailSource,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        Map<Integer, HydrationTableSpec> specByTbl = new HashMap<>(plan.twoStepHydrationTables.size() * 2);
        for (HydrationTableSpec spec : plan.twoStepHydrationTables) {
            specByTbl.put(Integer.valueOf(spec.tblValue), spec);
        }
        Map<Integer, List<WinnerKey>> byTbl = new LinkedHashMap<>();
        for (WinnerKey w : winners) {
            byTbl.computeIfAbsent(Integer.valueOf(w.tbl), ignored -> new ArrayList<>()).add(w);
        }
        Map<WinnerRowKey, Object[]> hydratedByKey = new HashMap<>(winners.size() * 2);
        for (Map.Entry<Integer, List<WinnerKey>> entry : byTbl.entrySet()) {
            HydrationTableSpec spec = specByTbl.get(entry.getKey());
            if (spec == null) {
                continue;
            }
            BoundSql hydrateSql = buildSingleTableHydrationSql(spec, entry.getValue(),
                    plan.joinRollbackOuter, plan.resolvedMetaColumn, prefix, type);
            try (ResultSet results = hydrateSql.executeClosingStatement(statement, false)) {
                if (results == null) {
                    return null;
                }
                while (results.next()) {
                    long eventTime = results.getLong("time");
                    long resultId = results.getLong("id");
                    Object[] dataArray = LookupRowDecoder.readStandardLookupRow(results, eventTime, resultId, actionList, invalidRollbackActions, lookup, type);
                    if (dataArray != null) {
                        hydratedByKey.put(new WinnerRowKey(spec.tblValue, eventTime, resultId), dataArray);
                    }
                }
            }
        }
        return assembleHydratedWinners(winners, hydratedByKey, limitCount, pageTailSource);
    }

    static List<Object[]> assembleHydratedWinners(List<WinnerKey> winners, Map<WinnerRowKey, Object[]> hydratedByKey,
            int limitCount, java.util.function.IntConsumer pageTailSource) {
        List<Object[]> list = new ArrayList<>(winners.size());
        for (WinnerKey w : winners) {
            Object[] row = hydratedByKey.get(new WinnerRowKey(w.tbl, w.time, w.id));
            if (row == null) {
                continue;
            }
            if (pageTailSource != null && list.size() + 2 == limitCount) {
                pageTailSource.accept(w.tbl);
            }
            list.add(row);
        }
        return list;
    }

    static ResultSet rawLookupResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, boolean count, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return queryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime,
                QueryOptions.rows(count ? QueryMode.COUNT : QueryMode.ROWS, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, null, explicitWorldId));
    }

    static ResultSet rawCountResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId,
            LookupRollbackState rollbackState, int explicitWorldId, int countLimit, int timeoutSeconds,
            EntitySpawnCache entitySpawnCache) throws SQLException {
        return rawCountResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                actionList, entityActionFilter, messageFilters, entityContext, location, radius, startTime, endTime,
                restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, countLimit, timeoutSeconds,
                entitySpawnCache, null);
    }

    static ResultSet rawCountResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId,
            LookupRollbackState rollbackState, int explicitWorldId, int countLimit, int timeoutSeconds,
            EntitySpawnCache entitySpawnCache, LookupCursor cursor) throws SQLException {
        DatabaseType type = activeDatabaseType();
        TablePrefix prefix = TablePrefix.current();
        QueryOptions options = QueryOptions.rows(QueryMode.COUNT, -1, countLimit, restrictWorld, lookup,
                entityContainerId, rollbackState, cursor, explicitWorldId, entitySpawnCache);
        BoundSql bound = buildLookupSql(statement.getConnection(), user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                actionList, entityActionFilter, messageFilters, entityContext, location, radius, startTime, endTime, options, prefix, type);
        if (bound.isEmptyShortCircuit()) {
            return null;
        }
        return bound.executeClosingStatement(statement, !lookup, timeoutSeconds);
    }

    static ResultSet rawSummaryResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, boolean countGroups, LookupRollbackState rollbackState) {
        return rawSummaryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, countGroups, rollbackState, 0);
    }

    static ResultSet rawSummaryResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, boolean countGroups, LookupRollbackState rollbackState, int explicitWorldId) {
        return queryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), entityContext, location, radius, null, startTime, endTime,
                QueryOptions.rows(countGroups ? QueryMode.SUMMARY_COUNT : QueryMode.SUMMARY, limitOffset, limitCount, restrictWorld, true, entityContainerId, rollbackState, null, explicitWorldId));
    }

    static ResultSet rawSummaryPageResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return queryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), entityContext, location, radius, null, startTime, endTime,
                QueryOptions.rows(QueryMode.SUMMARY_PAGE, limitOffset, limitCount, restrictWorld, true, entityContainerId, rollbackState, null, explicitWorldId));
    }

    private static ResultSet queryResultSet(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, QueryOptions options) {
        try {
            DatabaseType type = activeDatabaseType();
            TablePrefix prefix = TablePrefix.current();
            BoundSql bound = buildLookupSql(statement.getConnection(), user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                    actionList, entityActionFilter, messageFilters, entityContext, location, radius, startTime, endTime, options, prefix, type);
            boolean rollbackSelect = !options.lookup
                    || (options.limitOffset == -1 && options.limitCount == -1 && options.mode == QueryMode.ROWS);
            return bound.executeClosingStatement(statement, rollbackSelect);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
            return null;
        }
    }

    static BoundSql buildLookupSql(Connection connection, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext,
            Location location, Integer[] radius, long startTime, long endTime, QueryOptions options,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        return buildLookupPlan(connection, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                actionList, entityActionFilter, messageFilters, entityContext, location, radius, startTime, endTime,
                options, prefix, type).primarySql;
    }

    static LookupPlan buildLookupPlan(Connection connection, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext,
            Location location, Integer[] radius, long startTime, long endTime, QueryOptions options,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        LookupCursor effectiveCursor = options.mode == QueryMode.COUNT || (options.mode == QueryMode.ROWS && options.limitCount > 0)
                ? options.cursor : null;
        RolledBackTimeBounds bounds = options.rolledBackTimeBounds;
        if (bounds == null && connection != null) {
            bounds = resolveRolledBackTimeBoundsIfNeeded(connection, prefix, type, actionList, options.entityContainerId,
                    options.lookup, options.mode != QueryMode.ROWS && options.mode != QueryMode.COUNT,
                    options.rollbackState, startTime, endTime, effectiveCursor);
        }
        var request = new LookupPlanner.Request(LookupPlanner.Mode.valueOf(options.mode.name()), options.limitOffset,
                options.limitCount, options.restrictWorld, options.lookup, options.entityContainerId, options.rollbackState,
                options.cursor, options.cursorOffset, options.explicitWorldId,
                options.entitySpawnCache == null ? null : options.entitySpawnCache.cache,
                bounds == null ? null : new LookupPlanner.Bounds(bounds.empty(), bounds.hasTightenedBounds(),
                        bounds.minTimeInclusive(), bounds.maxTimeInclusive()));
        // The channel can connect or disconnect while SQL is running. Decode the columns we selected.
        boolean messageCoordinates = options.mode == QueryMode.ROWS
                && (actionList.contains(LookupActions.CHAT) || actionList.contains(LookupActions.COMMAND))
                && isPluginChannelPlayer(user);
        var plan = LookupPlanner.buildLookupPlan(connection, messageCoordinates, checkUuids, checkUsers, restrictList, excludeList,
                excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius,
                startTime, endTime, request, prefix, type);
        List<HydrationTableSpec> hydration = plan.tables() == null ? null : plan.tables().stream()
                .map(t -> new HydrationTableSpec(t.tblValue(), t.baseTable(), t.cols(), t.gridIndexed())).toList();
        return new LookupPlan(plan.sql(), hydration, plan.rollback(), plan.metadata(), messageCoordinates);
    }

    static boolean shouldTightenRolledBackTimeBounds(long startTime, long endTime, LookupCursor cursor) {
        long effectiveEnd = endTime;
        if (cursor != null && cursor.getTime() > 0L) {
            effectiveEnd = effectiveEnd > 0L ? Math.min(effectiveEnd, cursor.getTime()) : cursor.getTime();
        }
        return startTime <= 0L || effectiveEnd <= 0L || (effectiveEnd - startTime) > ROLLED_BACK_TIGHTEN_MIN_SPAN_SECONDS;
    }

    static BoundSql buildRollbackStateTimeBoundsSql(TablePrefix prefix, DatabaseType type, short[] tableIds,
            short[] rolledValues, long startTime, long endTime) {
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT MIN(event_time) AS min_time, MAX(event_time) AS max_time FROM ")
                .append(prefix.table("rollback_state"))
                .append(" WHERE table_id = ANY(?::smallint[]) AND ")
                .addShortArray(tableIds);
        sb.appendShortList("rolled_back", rolledValues, false, type);
        if (startTime > 0L) {
            sb.append(" AND event_time > ?").addLong(startTime);
        }
        if (endTime > 0L) {
            sb.append(" AND event_time <= ?").addLong(endTime);
        }
        return sb.build();
    }

    private static short[] resolveRolledBackTargetTableIds(List<Integer> actionList, Integer entityContainerId,
            boolean lookup, boolean summary) {
        boolean containerLookup = actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER);
        boolean chatLookup = !containerLookup && actionList.contains(LookupActions.CHAT);
        boolean commandLookup = !containerLookup && actionList.contains(LookupActions.COMMAND);
        boolean messageLookup = chatLookup || commandLookup;
        boolean sessionLookup = !containerLookup && !messageLookup && actionList.contains(LookupActions.SESSION);
        boolean usernameLookup = !containerLookup && !messageLookup && !sessionLookup && actionList.contains(LookupActions.USERNAME);
        boolean signLookup = !containerLookup && !messageLookup && !sessionLookup && !usernameLookup && actionList.contains(LookupActions.SIGN);
        if (usernameLookup || messageLookup || sessionLookup) {
            return new short[0];
        }
        if (signLookup) {
            return new short[] { ROLLBACK_TABLE_SIGN };
        }
        boolean inventoryQuery = LookupActions.isInventoryLookup(actionList);
        boolean standardActionLookup = !containerLookup && !actionList.contains(LookupActions.ITEM)
                && !chatLookup && !commandLookup && !sessionLookup && !usernameLookup && !signLookup;
        boolean includeEntityInteractions = !summary && lookup && standardActionLookup
                && (actionList.isEmpty() || actionList.contains(LookupActions.INTERACTION));
        if ((lookup && actionList.isEmpty()) || (inventoryQuery && !actionList.contains(LookupActions.BLOCK_BREAK))) {
            return includeEntityInteractions
                    ? new short[] { ROLLBACK_TABLE_BLOCK, ROLLBACK_TABLE_CONTAINER, ROLLBACK_TABLE_ENTITY_CONTAINER, ROLLBACK_TABLE_ITEM, ROLLBACK_TABLE_ENTITY_INTERACTION }
                    : new short[] { ROLLBACK_TABLE_BLOCK, ROLLBACK_TABLE_CONTAINER, ROLLBACK_TABLE_ENTITY_CONTAINER, ROLLBACK_TABLE_ITEM };
        }
        if (inventoryQuery) {
            return new short[] { ROLLBACK_TABLE_CONTAINER, ROLLBACK_TABLE_ENTITY_CONTAINER, ROLLBACK_TABLE_ITEM };
        }
        if (containerLookup) {
            boolean includeEntityContainers = entityContainerId != null || actionList.contains(LookupActions.CONTAINER);
            if (entityContainerId == null && !includeEntityContainers) {
                return new short[] { ROLLBACK_TABLE_CONTAINER };
            }
            if (entityContainerId != null) {
                return new short[] { ROLLBACK_TABLE_ENTITY_CONTAINER };
            }
            return new short[] { ROLLBACK_TABLE_CONTAINER, ROLLBACK_TABLE_ENTITY_CONTAINER };
        }
        if (includeEntityInteractions) {
            return new short[] { ROLLBACK_TABLE_BLOCK, ROLLBACK_TABLE_ENTITY_INTERACTION };
        }
        if (actionList.contains(LookupActions.ITEM)) {
            return new short[] { ROLLBACK_TABLE_ITEM };
        }
        return new short[] { ROLLBACK_TABLE_BLOCK };
    }

    static RolledBackTimeBounds resolveRolledBackTimeBoundsIfNeeded(Connection connection, TablePrefix prefix,
            DatabaseType type, List<Integer> actionList, Integer entityContainerId, boolean lookup, boolean summary,
            LookupRollbackState rollbackState, long startTime, long endTime, LookupCursor cursor) throws SQLException {
        if (connection == null || !useRollbackStateTable(type) || rollbackState != LookupRollbackState.ROLLED_BACK
                || !shouldTightenRolledBackTimeBounds(startTime, endTime, cursor)) {
            return null;
        }
        short[] tableIds = resolveRolledBackTargetTableIds(actionList, entityContainerId, lookup, summary);
        if (tableIds.length == 0) {
            return null;
        }
        long effectiveEnd = endTime;
        if (cursor != null && cursor.getTime() > 0L) {
            effectiveEnd = effectiveEnd > 0L ? Math.min(effectiveEnd, cursor.getTime()) : cursor.getTime();
        }
        short[] rolledValues = actionList.contains(LookupActions.ITEM) ? new short[] { 2, 3 } : new short[] { 1, 3 };
        BoundSql boundsSql = buildRollbackStateTimeBoundsSql(prefix, type, tableIds, rolledValues, startTime, effectiveEnd);
        PreparedStatement ps = connection.prepareStatement(boundsSql.sql());
        if (ps == null) {
            return null;
        }
        try (PreparedStatement statement = ps) {
            QueryGuard.applyTimeout(statement, QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
            bindParameters(connection, statement, boundsSql.parameters());
            try (ResultSet rs = statement.executeQuery()) {
                if (rs == null || !rs.next()) {
                    return null;
                }
                long minTime = rs.getLong("min_time");
                if (rs.wasNull()) {
                    return RolledBackTimeBounds.EMPTY;
                }
                long maxTime = rs.getLong("max_time");
                if (rs.wasNull() || maxTime < minTime) {
                    return RolledBackTimeBounds.EMPTY;
                }
                return RolledBackTimeBounds.of(minTime, maxTime);
            }
        }
    }

    /**
     * Step 2 of 2-step E2-UNIFIED hydration: hydrates ONLY the winning rows of a single table using
     * literal {@code [minTime, maxTime]} bounds (pruning to 1 chunk), exact Hypercore {@code segmentby}
     * join keys, deferred {@code item_meta_map} join, and constant {@code smallint} {@code rollback_state} PK join.
     */
    static BoundSql buildSingleTableHydrationSql(HydrationTableSpec spec, List<WinnerKey> winners,
            boolean joinRollback, String resolvedMetaColumn, TablePrefix prefix, DatabaseType type) {
        int n = winners.size();
        int[] wids = new int[n];
        int[] gxs = spec.gridIndexed ? new int[n] : null;
        int[] gzs = spec.gridIndexed ? new int[n] : null;
        long[] times = new long[n];
        long[] ids = new long[n];
        long minTime = Long.MAX_VALUE;
        long maxTime = Long.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            WinnerKey w = winners.get(i);
            wids[i] = w.wid;
            if (spec.gridIndexed) {
                gxs[i] = w.gridX;
                gzs[i] = w.gridZ;
            }
            times[i] = w.time;
            ids[i] = w.id;
            if (w.time < minTime) {
                minTime = w.time;
            }
            if (w.time > maxTime) {
                maxTime = w.time;
            }
        }
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT ").append(Integer.toString(spec.tblValue)).append(" as tbl,").append(spec.cols);
        if (spec.gridIndexed) {
            sb.append(" FROM unnest(?::int[], ?::int[], ?::int[], ?::bigint[], ?::bigint[]) AS w(w_wid, w_grid_x, w_grid_z, w_time, w_id) INNER JOIN ")
                    .append(prefix.table(spec.baseTable))
                    .append(" e ON e.wid = w.w_wid AND e.grid_x = w.w_grid_x AND e.grid_z = w.w_grid_z AND e.time = w.w_time AND e.rowid = w.w_id")
                    .addIntArray(wids).addIntArray(gxs).addIntArray(gzs).addLongArray(times).addLongArray(ids);
        }
        else {
            sb.append(" FROM unnest(?::int[], ?::bigint[], ?::bigint[]) AS w(w_wid, w_time, w_id) INNER JOIN ")
                    .append(prefix.table(spec.baseTable))
                    .append(" e ON e.wid = w.w_wid AND e.time = w.w_time AND e.rowid = w.w_id")
                    .addIntArray(wids).addLongArray(times).addLongArray(ids);
        }
        sb.append(" WHERE e.time >= ? AND e.time <= ?").addLong(minTime).addLong(maxTime);
        short tableId = joinRollback ? rollbackStateTableId(spec.baseTable) : -1;
        return wrapWithRollbackStateJoin(sb.build(), joinRollback && tableId >= 0, tableId, resolvedMetaColumn, "", prefix, type);
    }

    static void appendUnionArmCursor(SqlBuilder target, int source, String id, LookupCursor cursor, DatabaseType type) {
        LookupPlanner.appendUnionArmCursor(target, source, "time", id, cursor, type);
    }

    public static String appendMessageFilters(String baseQuery, List<String> included, List<String> excluded, String table, List<String> bindings) {
        return appendMessageFilters(baseQuery, included, excluded, table, bindings, activeDatabaseType());
    }

    public static String appendMessageFilters(String baseQuery, List<String> included, List<String> excluded, String table, List<String> bindings, DatabaseType type) {
        return appendMessageFilters(baseQuery, included, excluded, table, bindings, type, true);
    }

    public static String appendMessageFilters(String baseQuery, List<String> included, List<String> excluded, String table, List<String> bindings, DatabaseType type, boolean wildcards) {
        DatabaseType resolvedType = type != null ? type : activeDatabaseType();
        List<String> safeIncluded = included == null ? Collections.emptyList() : included;
        List<String> safeExcluded = excluded == null ? Collections.emptyList() : excluded;
        boolean sign = "sign".equals(table);
        String query = sign
                ? appendSignMessagePrefixes(baseQuery, safeIncluded, bindings, resolvedType, wildcards)
                : appendMessagePrefixes(baseQuery, safeIncluded, bindings, resolvedType, wildcards);
        return appendMessageExclusions(query, safeExcluded, sign, bindings, resolvedType, wildcards);
    }

    private static String appendMessagePrefixes(String baseQuery, List<String> messageFilters, List<String> bindings, DatabaseType type, boolean wildcards) {
        if (messageFilters.isEmpty()) {
            return baseQuery;
        }
        StringBuilder query = new StringBuilder(baseQuery).append(" AND (");
        for (int index = 0; index < messageFilters.size(); index++) {
            if (index > 0) {
                query.append(" OR ");
            }
            String filter = messageFilters.get(index) == null ? "" : messageFilters.get(index);
            boolean substring = wildcards && isSubstringWildcardFilter(filter);
            String pattern = toLikePattern(filter, substring);
            if (type.isPostgreSQL()) {
                if (!substring && filter.length() <= MESSAGE_PREFIX_INDEX_LENGTH) {
                    query.append("LOWER(LEFT(message, 64)) LIKE LOWER(?) ESCAPE '~'");
                }
                else {
                    // Matches USING gin (message gin_trgm_ops) directly for substring (%kw%) and >64-char patterns.
                    query.append("message ILIKE ? ESCAPE '~'");
                }
            }
            else {
                query.append("message LIKE ? ESCAPE '~'");
            }
            bindings.add(pattern);
        }
        return query.append(')').toString();
    }

    private static String appendSignMessagePrefixes(String baseQuery, List<String> messageFilters, List<String> bindings, DatabaseType type, boolean wildcards) {
        if (messageFilters.isEmpty()) {
            return baseQuery;
        }
        String match = type.isPostgreSQL() ? " ILIKE ? ESCAPE '~'" : " LIKE ? ESCAPE '~'";
        StringBuilder query = new StringBuilder(baseQuery).append(" AND (");
        for (int filterIndex = 0; filterIndex < messageFilters.size(); filterIndex++) {
            if (filterIndex > 0) {
                query.append(" OR ");
            }
            query.append("((").append(SignLookupText.frontFace("face")).append(" AND (");
            appendSignLines(query, 1, 4, match);
            query.append(")) OR (face<>0 AND (");
            appendSignLines(query, 5, 8, match);
            query.append(")))");

            String filter = messageFilters.get(filterIndex) == null ? "" : messageFilters.get(filterIndex);
            String message = toLikePattern(filter, wildcards && isSubstringWildcardFilter(filter));
            for (int line = 1; line <= 8; line++) {
                bindings.add(message);
            }
        }
        return query.append(')').toString();
    }

    private static String appendMessageExclusions(String baseQuery, List<String> excluded, boolean sign, List<String> bindings, DatabaseType type, boolean wildcards) {
        if (excluded.isEmpty()) {
            return baseQuery;
        }
        String signMatch = type.isPostgreSQL() ? " NOT ILIKE ? ESCAPE '~'" : " NOT LIKE ? ESCAPE '~'";
        StringBuilder query = new StringBuilder(baseQuery);
        for (String rawFilter : excluded) {
            String filter = rawFilter == null ? "" : rawFilter;
            boolean substring = wildcards && isSubstringWildcardFilter(filter);
            String pattern = toLikePattern(filter, substring);
            if (sign) {
                query.append(" AND ((").append(SignLookupText.frontFace("face")).append(" AND (");
                appendExcludedSignLines(query, 1, 4, signMatch);
                query.append(")) OR (face<>0 AND (");
                appendExcludedSignLines(query, 5, 8, signMatch);
                query.append(")))");
                for (int line = 1; line <= 8; line++) {
                    bindings.add(pattern);
                }
            }
            else {
                if (type.isPostgreSQL()) {
                    if (!substring && filter.length() <= MESSAGE_PREFIX_INDEX_LENGTH) {
                        query.append(" AND (message IS NULL OR LOWER(LEFT(message, 64)) NOT LIKE LOWER(?) ESCAPE '~')");
                    }
                    else {
                        query.append(" AND (message IS NULL OR message NOT ILIKE ? ESCAPE '~')");
                    }
                }
                else {
                    query.append(" AND (message IS NULL OR message NOT LIKE ? ESCAPE '~')");
                }
                bindings.add(pattern);
            }
        }
        return query.toString();
    }

    private static boolean isSubstringWildcardFilter(String filter) {
        return filter != null && filter.length() > 1 && filter.startsWith("*") && !stripOuterWildcards(filter).isEmpty();
    }

    private static String stripOuterWildcards(String filter) {
        int start = 0;
        int end = filter.length();
        while (start < end && filter.charAt(start) == '*') {
            start++;
        }
        while (end > start && filter.charAt(end - 1) == '*') {
            end--;
        }
        return filter.substring(start, end);
    }

    private static String toLikePattern(String filter, boolean substring) {
        if (substring) {
            return "%" + escapeLike(stripOuterWildcards(filter)) + "%";
        }
        return escapeLike(filter) + "%";
    }

    private static void appendExcludedSignLines(StringBuilder query, int firstLine, int lastLine, String match) {
        for (int line = firstLine; line <= lastLine; line++) {
            if (line > firstLine) {
                query.append(" AND ");
            }
            String column = "line_" + line;
            query.append('(').append(column).append(" IS NULL OR ").append(column).append(match).append(')');
        }
    }

    private static void appendSignLines(StringBuilder query, int firstLine, int lastLine, String match) {
        for (int line = firstLine; line <= lastLine; line++) {
            if (line > firstLine) {
                query.append(" OR ");
            }
            query.append("line_").append(line).append(match);
        }
    }

    private static String escapeLike(String value) {
        return value.replace("~", "~~").replace("%", "~%").replace("_", "~_");
    }

    public static boolean isPluginChannelPlayer(CommandSender user) {
        if (user == null) {
            return false;
        }
        PluginChannelHandshakeListener listener = PluginChannelHandshakeListener.getInstance();
        return listener != null && listener.isPluginChannelPlayer(user);
    }

    private static DatabaseType activeDatabaseType() {
        return ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
    }

    /** Candidate identities are reusable across event-time windows; the arguments are retained for compatibility. */
    public static EntitySpawnCache newEntitySpawnCache(long resolveStartTime, long resolveEndTime) {
        return new EntitySpawnCache();
    }

    enum QueryMode {
        ROWS, COUNT, SUMMARY, SUMMARY_COUNT, SUMMARY_PAGE
    }

    static final class RolledBackTimeBounds {
        static final RolledBackTimeBounds NONE = new RolledBackTimeBounds(false, false, 0L, 0L);
        static final RolledBackTimeBounds EMPTY = new RolledBackTimeBounds(true, false, 0L, 0L);

        private final boolean empty;
        private final boolean tightened;
        private final long minTimeInclusive;
        private final long maxTimeInclusive;

        private RolledBackTimeBounds(boolean empty, boolean tightened, long minTimeInclusive, long maxTimeInclusive) {
            this.empty = empty;
            this.tightened = tightened;
            this.minTimeInclusive = minTimeInclusive;
            this.maxTimeInclusive = maxTimeInclusive;
        }

        static RolledBackTimeBounds of(long minTimeInclusive, long maxTimeInclusive) {
            return new RolledBackTimeBounds(false, true, minTimeInclusive, maxTimeInclusive);
        }

        boolean empty() {
            return empty;
        }

        boolean hasTightenedBounds() {
            return tightened;
        }

        long minTimeInclusive() {
            return minTimeInclusive;
        }

        long maxTimeInclusive() {
            return maxTimeInclusive;
        }
    }

    public static final class EntitySpawnCache {
        private final LookupPlanner.SpawnCache cache = new LookupPlanner.SpawnCache();
    }

    static final class QueryOptions {
        final QueryMode mode;
        final int limitOffset;
        final int limitCount;
        final boolean restrictWorld;
        final boolean lookup;
        final Integer entityContainerId;
        final LookupRollbackState rollbackState;
        final LookupCursor cursor;
        final int cursorOffset;
        final int explicitWorldId;
        final EntitySpawnCache entitySpawnCache;
        final RolledBackTimeBounds rolledBackTimeBounds;

        private QueryOptions(QueryMode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
                Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset,
                int explicitWorldId, EntitySpawnCache entitySpawnCache, RolledBackTimeBounds rolledBackTimeBounds) {
            this.mode = mode;
            this.limitOffset = limitOffset;
            this.limitCount = limitCount;
            this.restrictWorld = restrictWorld;
            this.lookup = lookup;
            this.entityContainerId = entityContainerId;
            this.rollbackState = rollbackState;
            this.cursor = cursor;
            this.cursorOffset = Math.max(0, cursorOffset);
            this.explicitWorldId = explicitWorldId;
            this.entitySpawnCache = entitySpawnCache;
            this.rolledBackTimeBounds = rolledBackTimeBounds;
        }

        static QueryOptions rows(QueryMode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
                Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId) {
            return new QueryOptions(mode, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, 0, explicitWorldId, null, null);
        }

        static QueryOptions rows(QueryMode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
                Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId,
                EntitySpawnCache entitySpawnCache) {
            return new QueryOptions(mode, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, 0, explicitWorldId, entitySpawnCache, null);
        }

        static QueryOptions rows(QueryMode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
                Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId,
                EntitySpawnCache entitySpawnCache, RolledBackTimeBounds rolledBackTimeBounds) {
            return new QueryOptions(mode, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, 0, explicitWorldId, entitySpawnCache, rolledBackTimeBounds);
        }

        static QueryOptions rows(QueryMode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
                Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset,
                int explicitWorldId, EntitySpawnCache entitySpawnCache, RolledBackTimeBounds rolledBackTimeBounds) {
            return new QueryOptions(mode, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, cursorOffset, explicitWorldId, entitySpawnCache, rolledBackTimeBounds);
        }
    }

    static record HydrationTableSpec(int tblValue, String baseTable, String cols, boolean gridIndexed) {
    }

    static record WinnerKey(int tbl, long time, long id, int wid, int gridX, int gridZ) {
    }

    static record WinnerRowKey(int tbl, long time, long id) {
    }

    static final class LookupPlan {
        final BoundSql primarySql;
        final List<HydrationTableSpec> twoStepHydrationTables;
        final boolean joinRollbackOuter;
        final String resolvedMetaColumn;
        final boolean messageCoordinates;

        LookupPlan(BoundSql primarySql, List<HydrationTableSpec> twoStepHydrationTables,
                boolean joinRollbackOuter, String resolvedMetaColumn, boolean messageCoordinates) {
            this.messageCoordinates = messageCoordinates;
            this.primarySql = primarySql;
            this.twoStepHydrationTables = twoStepHydrationTables;
            this.joinRollbackOuter = joinRollbackOuter;
            this.resolvedMetaColumn = resolvedMetaColumn;
        }

        static LookupPlan singleStep(BoundSql sql) {
            return new LookupPlan(sql, null, false, null, false);
        }

        boolean isTwoStepHydration() {
            return twoStepHydrationTables != null && !twoStepHydrationTables.isEmpty();
        }
    }

}

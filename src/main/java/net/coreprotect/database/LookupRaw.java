package net.coreprotect.database;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.lookup.SignLookupText;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.listener.channel.PluginChannelHandshakeListener;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.model.rollback.SignRollbackChange;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class LookupRaw extends Queue {

    private static final ThreadLocal<long[]> COUNT_OLDEST_TIME_SINK = new ThreadLocal<>();

    @FunctionalInterface
    public interface CountTimeCapture extends AutoCloseable {
        @Override
        void close();
    }

    public static CountTimeCapture captureCountOldestTime(long[] target) {
        long[] previous = COUNT_OLDEST_TIME_SINK.get();
        if (target == null) {
            COUNT_OLDEST_TIME_SINK.remove();
        }
        else {
            COUNT_OLDEST_TIME_SINK.set(target);
        }
        return () -> {
            if (previous == null) {
                COUNT_OLDEST_TIME_SINK.remove();
            }
            else {
                COUNT_OLDEST_TIME_SINK.set(previous);
            }
        };
    }

    static long[] currentCountOldestTimeTarget() {
        return COUNT_OLDEST_TIME_SINK.get();
    }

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

        static BoundSql emptyShortCircuit(String fallbackSql) {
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

    private static int[] rangeArray(int start, int length) {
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

    static List<Object[]> performSnapshotLookupRaw(Statement statement, List<Object> restrictList, Map<Object, Boolean> excludeList, List<Integer> actionList, EntityActionFilter entityActionFilter, boolean lookup, Integer entityContainerId, RollbackRowSnapshot snapshot) {
        List<Object[]> list = new ArrayList<>();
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
                        + rolledBackExprForSign(rolledBackExpr, lookup);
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
                                int rolledBack = readRolledBack(results, type);
                                SignRollbackChange change = new SignRollbackChange(SignState.read(results), isFront, signIncludes, signExcludes);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, 0, 0, LookupActions.SIGN, rolledBack, resultWorldId, -1, null, null, change, 0 });
                            }
                            else {
                                String message = SignLookupText.read(results, isFront);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultWorldId, resultX, resultY, resultZ, message, readRolledBack(results, type) });
                            }
                        }
                    }
                }
                sortSnapshotRows(list, false);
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
                sortSnapshotRows(list, true);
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
                sortSnapshotRows(list, true);
                return list;
            }

            if (itemOnlyQuery) {
                String itemCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
                querySnapshotBatches(statement, "item", 0, itemCols, snapshot.itemRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
                sortSnapshotRows(list, false);
                return list;
            }

            String blockCols = "rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta") + ",blockdata," + rolledBackExpr;
            querySnapshotBatches(statement, "block", 0, blockCols, snapshot.blockRows(), hasTimeBounds, minTime, maxTime, false, lookup, invalidRollbackActions, prefix, type, list);
            sortSnapshotRows(list, false);
            return list;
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
                    int resultRolledBack = readRolledBack(results, type);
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

    private static void sortSnapshotRows(List<Object[]> rows, boolean multiTable) {
        if (rows.size() <= 1) {
            return;
        }
        rows.sort((first, second) -> {
            if (multiTable) {
                int timeCmp = Long.compare(((Number) second[1]).longValue(), ((Number) first[1]).longValue());
                if (timeCmp != 0) {
                    return timeCmp;
                }
                int tblCmp = Integer.compare(((Number) second[14]).intValue(), ((Number) first[14]).intValue());
                if (tblCmp != 0) {
                    return tblCmp;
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
        List<Object[]> list = new ArrayList<>();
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
                            if (isPluginChannelPlayer(user)) {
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
                                int rolledBack = readRolledBack(results, type);
                                SignRollbackChange change = new SignRollbackChange(SignState.read(results), isFront, signIncludes, signExcludes);
                                list.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, 0, 0, LookupActions.SIGN, rolledBack, resultWorldId, -1, null, null, change, 0 });
                                continue;
                            }
                            String message = SignLookupText.read(results, isFront);
                            Object[] dataArray = new Object[] { resultId, resultTime, resultUserId, resultWorldId, resultX, resultY, resultZ, message, readRolledBack(results, type) };
                            list.add(dataArray);
                        }
                        else {
                            long resultId = results.getLong("id");
                            Object[] dataArray = readStandardLookupRow(results, eventTime, resultId, actionList, invalidRollbackActions, lookup, type);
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
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
            return null;
        }
        return list;
    }

    private static Object[] readStandardLookupRow(ResultSet results, long eventTime, long resultId,
            List<Integer> actionList, List<Integer> invalidRollbackActions, boolean lookup, DatabaseType type) throws SQLException {
        Number resultTime = lookup ? (Number) Long.valueOf(eventTime) : Integer.valueOf(Math.toIntExact(eventTime));
        int resultData = 0;
        int resultAmount = -1;
        int resultTable = 0;
        int resultEntitySpawnId = 0;
        byte[] resultMeta = null;
        byte[] resultBlockData = null;
        int resultUserId = results.getInt("user");
        int resultAction = results.getInt("action");
        int resultRolledBack = readRolledBack(results, type);
        int resultType = results.getInt("type");
        int resultX = results.getInt("x");
        int resultY = results.getInt("y");
        int resultZ = results.getInt("z");
        int resultWorldId = results.getInt("wid");

        if ((lookup && actionList.isEmpty()) || actionList.contains(LookupActions.INTERACTION) || actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER) || actionList.contains(LookupActions.ITEM)) {
            resultData = results.getInt("data");
            resultAmount = results.getInt("amount");
            resultMeta = DatabaseUtils.getBytes(results, "metadata");
            resultTable = results.getInt("tbl");
            resultEntitySpawnId = results.getInt("entity_spawn_rowid");
        }
        else {
            resultData = results.getInt("data");
            resultMeta = DatabaseUtils.getBytes(results, "meta");
            resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
        }

        boolean valid = lookup || !invalidRollbackActions.contains(resultAction);
        if (!valid) {
            return null;
        }
        return new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, resultType, resultData, resultAction, resultRolledBack, resultWorldId, resultAmount, resultMeta, resultBlockData, resultTable, resultEntitySpawnId };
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
                    Object[] dataArray = readStandardLookupRow(results, eventTime, resultId, actionList, invalidRollbackActions, lookup, type);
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

    private static int readRolledBack(ResultSet results, DatabaseType type) throws SQLException {
        if (useRollbackStateTable(type)) {
            return results.getInt("effective_rolled_back");
        }
        return results.getInt("rolled_back");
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
        boolean restrictWorld = options.restrictWorld;
        boolean lookup = options.lookup;
        boolean count = options.mode == QueryMode.COUNT;
        boolean countGroups = options.mode == QueryMode.SUMMARY_COUNT;
        boolean includeGroupCount = options.mode == QueryMode.SUMMARY_PAGE;
        boolean summary = options.mode == QueryMode.SUMMARY || countGroups || includeGroupCount;
        Integer entityContainerId = options.entityContainerId;
        LookupRollbackState rollbackState = options.rollbackState;
        LookupCursor cursor = options.cursor;
        int explicitWorldId = options.explicitWorldId;
        int limitOffset = options.limitOffset;
        int limitCount = options.limitCount;
        boolean useKeyset = !summary && !count && cursor != null && limitCount > 0;
        boolean applyCountCursor = count && !summary && cursor != null;
        LookupCursor effectiveCursor = (useKeyset || applyCountCursor) ? cursor : null;

        Set<UUID> loadedEntityUuids = entityContext.getLoadedEntityUuids();
        Set<UUID> loadedEntityCandidates = entityContext.getLoadedEntityCandidates();
        List<Integer> validActions = Arrays.asList(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.INTERACTION, LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN);
        boolean containerLookup = actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER);
        boolean chatLookup = !containerLookup && actionList.contains(LookupActions.CHAT);
        boolean commandLookup = !containerLookup && actionList.contains(LookupActions.COMMAND);
        boolean messageLookup = chatLookup || commandLookup;
        boolean sessionLookup = !containerLookup && !messageLookup && actionList.contains(LookupActions.SESSION);
        boolean usernameLookup = !containerLookup && !messageLookup && !sessionLookup && actionList.contains(LookupActions.USERNAME);
        boolean signLookup = !containerLookup && !messageLookup && !sessionLookup && !usernameLookup && actionList.contains(LookupActions.SIGN);
        boolean unsupportedLocation = usernameLookup && (restrictWorld || radius != null || explicitWorldId > 0);
        if (usernameLookup) {
            restrictWorld = false;
            radius = null;
            explicitWorldId = 0;
        }
        if (radius != null || explicitWorldId > 0) {
            restrictWorld = true;
        }
        boolean requiresLocationWorld = restrictWorld || (radius == null && actionList.contains(LookupActions.INSPECT_CONTAINER) && entityContainerId == null);
        int locationWorldId = explicitWorldId > 0 ? explicitWorldId : -1;
        if (requiresLocationWorld && locationWorldId < 0) {
            if (location == null || location.getWorld() == null) {
                throw new IllegalArgumentException("Unable to resolve lookup world");
            }
            locationWorldId = WorldUtils.getWorldId(location.getWorld().getName());
        }
        Integer[] sourceBounds = radius;
        if (sourceBounds == null && actionList.contains(LookupActions.INSPECT_CONTAINER) && entityContainerId == null) {
            sourceBounds = new Integer[] {
                    0,
                    (int) Math.floor(location.getX()),
                    (int) Math.ceil(location.getX()),
                    location.getBlockY(),
                    location.getBlockY(),
                    (int) Math.floor(location.getZ()),
                    (int) Math.ceil(location.getZ())
            };
        }

        boolean inventoryQuery = LookupActions.isInventoryLookup(actionList);
        boolean standardActionLookup = !containerLookup && !actionList.contains(LookupActions.ITEM)
                && !chatLookup && !commandLookup && !sessionLookup && !usernameLookup && !signLookup;

        // Determine primary table
        String queryTable = "block";
        if (containerLookup) {
            queryTable = "container";
        }
        else if (chatLookup || commandLookup) {
            queryTable = (!chatLookup && commandLookup) ? "command" : "chat";
        }
        else if (sessionLookup) {
            queryTable = "session";
        }
        else if (usernameLookup) {
            queryTable = "username_log";
        }
        else if (signLookup) {
            queryTable = "sign";
        }
        else if (actionList.contains(LookupActions.ITEM)) {
            queryTable = "item";
        }

        boolean includeEntityInteractions = !summary && lookup && standardActionLookup && (actionList.isEmpty() || actionList.contains(LookupActions.INTERACTION));
        boolean includeEntityContainers = entityContainerId != null || actionList.contains(LookupActions.CONTAINER) || inventoryQuery || (lookup && actionList.isEmpty());
        boolean includeEntitySpawnLocations = !summary && entityActionFilter.includesAnySpawn(actionList, lookup || Config.getGlobal().ROLLBACK_ENTITIES);
        boolean entitySpawnLocation = restrictWorld && locationWorldId > 0 && includeEntitySpawnLocations && "block".equals(queryTable);
        boolean entityContainerLocation = restrictWorld && locationWorldId > 0 && includeEntityContainers;
        boolean entityInteractionLocation = restrictWorld && locationWorldId > 0 && includeEntityInteractions;
        boolean entitySpawnRadius = entitySpawnLocation && radius != null;
        boolean entityContainerRadius = entityContainerLocation && radius != null;
        boolean currentEntityRadius = !lookup && (entitySpawnRadius || entityContainerRadius);

        int[] includedUserIds = resolveUserIds(connection, usernameLookup, checkUsers);
        int[] excludedUserIds = resolveExcludedUserIds(connection, usernameLookup, excludeUserList);
        boolean hasExcludeUsersFilter = !usernameLookup && !excludeUserList.isEmpty();

        List<Integer> includeBlockIds = new ArrayList<>();
        List<Integer> includeEntityIds = new ArrayList<>();
        boolean restrictTypes = false;
        for (Object restrictTarget : restrictList) {
            if (restrictTarget instanceof Material) {
                restrictTypes = true;
                addMaterialTypeIds(includeBlockIds, (Material) restrictTarget);
            }
            else if (restrictTarget instanceof EntityType) {
                restrictTypes = true;
                addEntityTypeIds(includeEntityIds, (EntityType) restrictTarget);
            }
            else if (restrictTarget instanceof String) {
                restrictTypes = true;
                addTypeId(includeBlockIds, MaterialUtils.getBlockId((String) restrictTarget, false));
            }
        }
        int[] includeBlockArr = toIntArray(includeBlockIds);
        int[] includeEntityArr = toIntArray(includeEntityIds);

        List<Integer> excludeBlockIds = new ArrayList<>();
        List<Integer> excludeEntityIds = new ArrayList<>();
        boolean hasExcludeMaterial = false;
        boolean hasExcludeEntity = false;
        for (Object restrictTarget : excludeList.keySet()) {
            if (restrictTarget instanceof Material) {
                hasExcludeMaterial = true;
                addMaterialTypeIds(excludeBlockIds, (Material) restrictTarget);
            }
            else if (restrictTarget instanceof EntityType) {
                hasExcludeEntity = true;
                addEntityTypeIds(excludeEntityIds, (EntityType) restrictTarget);
            }
            else if (restrictTarget instanceof String) {
                hasExcludeMaterial = true;
                addTypeId(excludeBlockIds, MaterialUtils.getBlockId((String) restrictTarget, false));
            }
        }
        int[] excludeBlockArr = toIntArray(excludeBlockIds);
        int[] excludeEntityArr = toIntArray(excludeEntityIds);

        int[] itemExcludeActions = ((lookup && actionList.isEmpty()) || (actionList.contains(LookupActions.ITEM) && actionList.size() == 1))
                ? new int[] {
                        ItemTransactionActions.BREAK,
                        ItemTransactionActions.DESTROY,
                        ItemTransactionActions.CREATE,
                        ItemTransactionActions.SELL,
                        ItemTransactionActions.BUY
                }
                : new int[0];

        int[] resolvedActions = resolveActionIds(actionList, validActions);
        boolean validAction = resolvedActions.length > 0;
        UUID[] loadedCandidatesArr = uuidsToArray(loadedEntityCandidates);
        UUID[] loadedUuidsArr = uuidsToArray(loadedEntityUuids);

        // Pre-resolve username lookup UUIDs once
        Set<String> includedUsernameUuids = Collections.emptySet();
        boolean usernameCheckNonGlobal = false;
        Set<String> excludedUsernameUuids = Collections.emptySet();
        if (usernameLookup) {
            usernameCheckNonGlobal = !checkUsers.contains("#global")
                    && checkUsers.stream().anyMatch(name -> !"#container".equals(name));
            if (usernameCheckNonGlobal) {
                includedUsernameUuids = resolveUsernameUuids(connection, checkUsers);
            }
            excludedUsernameUuids = resolveUsernameUuids(connection, excludeUserList);
        }

        // Pre-resolve spatial hp_entity_spawn rows once on PostgreSQL/TimescaleDB to eliminate
        // full-hypertable Arm-2 scans and Hypercore-blocking OR subqueries.
        // For world-only block-spawn lookups (radius == null without entity_container/entity_interaction),
        // restrict to cross-world movers (wid <> current_wid) because Arm 1 already covers every event
        // recorded in locationWorldId. Entity container/interaction lookups must NOT filter wid <> current_wid
        // because an entity spawned in A, interacted with in B, and returned to A has wid == current_wid.
        boolean crossWorldOnly = type.isPostgreSQL() && lookup && radius == null
                && !entityContainerLocation && !entityInteractionLocation;
        ResolvedEntitySpawns resolvedEntitySpawns = ResolvedEntitySpawns.UNRESOLVED;
        if (type.isPostgreSQL()
                && (entitySpawnLocation || entityContainerLocation || entityInteractionLocation)) {
            EntitySpawnCache spawnCache = options.entitySpawnCache;
            if (spawnCache != null && spawnCache.result != null) {
                resolvedEntitySpawns = spawnCache.result;
            }
            else if (entityContext != null && entityContext.isOverflowed() && radius != null) {
                resolvedEntitySpawns = ResolvedEntitySpawns.UNRESOLVED;
            }
            else if (entityContext != null && entityContext.isReusable() && radius != null) {
                resolvedEntitySpawns = resolveEntitySpawnsFromContext(entityContext, locationWorldId, radius,
                        currentEntityRadius, loadedEntityUuids, loadedEntityCandidates);
            }
            else if (connection != null) {
                resolvedEntitySpawns = resolveEntitySpawns(connection, prefix, type, locationWorldId, radius,
                        currentEntityRadius, crossWorldOnly, loadedCandidatesArr, loadedUuidsArr);
            }
            if (spawnCache != null) {
                spawnCache.result = resolvedEntitySpawns;
            }
        }

        boolean multiArmSplitBlock;
        if (type.isPostgreSQL()) {
            if (!entitySpawnLocation || !queryTable.equals("block") || summary) {
                multiArmSplitBlock = false;
            }
            else if (resolvedEntitySpawns.isResolved()) {
                multiArmSplitBlock = resolvedEntitySpawns.hasSpawnBlocks();
            }
            else {
                // Fallback (connection == null or > ENTITY_SPAWN_PRERESOLVE_LIMIT): split into 2 UNION ALL arms
                // so spatial Hypercore grid_x/grid_z pushdown is never blocked by OR.
                multiArmSplitBlock = true;
            }
        }
        else {
            multiArmSplitBlock = entitySpawnRadius && queryTable.equals("block") && !summary
                    && (includedUserIds.length == 0 || ((long) radius[2] - radius[1] <= 50 && (long) radius[6] - radius[5] <= 50))
                    && (count || limitCount < 0 || includedUserIds.length == 0);
        }

        String blockIndexHint = "";
        if (type.isMySQL() && queryTable.equals("block") && !multiArmSplitBlock) {
            if (!entitySpawnRadius && radius != null && ((long) radius[2] - radius[1]) <= 50 && ((long) radius[6] - radius[5]) <= 50) {
                blockIndexHint = "USE INDEX(wid) ";
            }
            else if (includedUserIds.length > 0) {
                blockIndexHint = "USE INDEX(user) ";
            }
            else if (includeBlockArr.length > 0 || includeEntityArr.length > 0) {
                blockIndexHint = "USE INDEX(type) ";
            }
            else if (restrictWorld && !entitySpawnLocation) {
                blockIndexHint = "USE INDEX(wid) ";
            }
        }

        RolledBackTimeBounds rolledBackBounds = options.rolledBackTimeBounds;
        if (rolledBackBounds == null && connection != null) {
            rolledBackBounds = resolveRolledBackTimeBoundsIfNeeded(
                    connection, prefix, type, actionList, entityContainerId,
                    lookup, summary, rollbackState, startTime, endTime, effectiveCursor);
        }
        if (rolledBackBounds != null && rolledBackBounds.empty()) {
            return LookupPlan.singleStep(BoundSql.emptyShortCircuit(emptySqlForMode(options.mode, type)));
        }

        int countLimit = (count && limitCount > 0) ? Math.min(limitCount, COUNT_CAP + 1) : (COUNT_CAP + 1);
        FilterContext ctx = new FilterContext(
                prefix, type, lookup, count, countLimit, summary, restrictWorld, locationWorldId, radius, sourceBounds, location,
                actionList, entityActionFilter, standardActionLookup, inventoryQuery, validAction, resolvedActions,
                itemExcludeActions, usernameLookup, messageLookup, sessionLookup, signLookup, unsupportedLocation,
                checkUuids, usernameCheckNonGlobal, includedUsernameUuids, excludedUsernameUuids,
                includedUserIds, excludedUserIds, hasExcludeUsersFilter,
                restrictTypes, includeBlockArr, includeEntityArr, excludeBlockArr, excludeEntityArr,
                hasExcludeMaterial, hasExcludeEntity, startTime, endTime, rollbackState,
                rolledBackBounds != null ? rolledBackBounds : RolledBackTimeBounds.NONE,
                entityContainerId, entitySpawnLocation, entityContainerLocation, entityInteractionLocation,
                currentEntityRadius, crossWorldOnly, loadedCandidatesArr, loadedUuidsArr, resolvedEntitySpawns, messageFilters,
                effectiveCursor, multiArmSplitBlock, blockIndexHint);

        boolean pgRollbackState = useRollbackStateTable(type);
        boolean pgPerArmSummary = summary && type.isPostgreSQL();
        boolean deferMeta = type.isPostgreSQL() && !count && !summary;
        String userColumn = type.getUserColumn();
        boolean useUnion = false;
        boolean cursorAppliedInArms = false;
        boolean hasRollbackStatusOutput = false;
        boolean allArmsDrivenByRollback = false;
        short singleRollbackTableId = -1;
        String singleTableName = queryTable;
        String resolvedMetaColumn = null;

        int effectiveKeysetOffset = useKeyset ? Math.max(0, options.cursorOffset) : 0;
        long innerUnionLimit = (!summary && !count && limitCount > 0)
                ? (useKeyset ? ((long) effectiveKeysetOffset + limitCount) : ((long) Math.max(0, limitOffset) + limitCount))
                : -1L;

        boolean e2GridCovered = isSingleOrMultiCellGridLookup(ctx) && innerUnionLimit > 0L && !hasGridHeapFilters(ctx);
        boolean useUnifiedE2 = false;
        List<HydrationTableSpec> e2HydrationTables = null;
        String winnerGridCols = "time,rowid as id,wid,grid_x,grid_z";
        String winnerNonGridCols = "time,rowid as id,wid,0 as grid_x,0 as grid_z";

        SqlBuilder assembled = new SqlBuilder();
        String queryOrder = count ? "" : " ORDER BY " + ConfigHandler.getDescendingEventOrder();
        if (!count) {
            if (lookup) {
                queryOrder = " ORDER BY time DESC, id DESC";
            }
            else if (type.isPostgreSQL()) {
                queryOrder = multiArmSplitBlock ? " ORDER BY time DESC, id DESC" : " ORDER BY time DESC, rowid DESC";
            }
            else if (multiArmSplitBlock) {
                queryOrder = " ORDER BY id DESC";
            }
        }

        if (chatLookup && commandLookup) {
            useUnion = true;
            String cols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",message" + (isPluginChannelPlayer(user) ? ",wid,x,y,z" : ""));
            appendUnionArm(assembled, false, 0, cols, "chat", "", ctx, innerUnionLimit, false);
            appendUnionArm(assembled, true, 1, cols, "command", "", ctx, innerUnionLimit, false);
            if (!count) {
                queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
            }
        }
        else if ((lookup && actionList.isEmpty()) || (inventoryQuery && !actionList.contains(LookupActions.BLOCK_BREAK))) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColBlock = needRsTableId ? "," + ROLLBACK_TABLE_BLOCK + "::smallint as rs_table_id" : "";
            String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColItem = needRsTableId ? "," + ROLLBACK_TABLE_ITEM + "::smallint as rs_table_id" : "";

            String blockCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type," + (inventoryQuery ? "1" : "-1") + " as amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata") + ",data," + (inventoryQuery ? "1" : "-1") + " as amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColBlock);
            String containerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
            String entityContainerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
            String itemCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColItem);

            if (pgPerArmSummary) {
                appendPostgresSummaryBlockArm(assembled, false, ctx, inventoryQuery);
                appendPostgresSummaryTxnArm(assembled, true, "container", ctx, false);
                appendPostgresSummaryEntityContainerArm(assembled, true, ctx);
                appendPostgresSummaryTxnArm(assembled, true, "item", ctx, true);
            }
            else {
                useUnifiedE2 = e2GridCovered && !allArmsDrivenByRollback;
                String blockArmCols = useUnifiedE2 ? winnerGridCols : blockCols;
                String containerArmCols = useUnifiedE2 ? winnerGridCols : containerCols;
                String entityContainerArmCols = useUnifiedE2 ? winnerGridCols : entityContainerCols;
                String itemArmCols = useUnifiedE2 ? winnerGridCols : itemCols;

                appendBlockArmInUnion(assembled, false, blockArmCols, ctx, innerUnionLimit, inventoryQuery);
                appendUnionArm(assembled, true, 1, containerArmCols, "container", "", ctx, innerUnionLimit, false);
                appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_CONTAINER, entityContainerArmCols, "entity_container", ctx, innerUnionLimit);
                appendUnionArm(assembled, true, 2, itemArmCols, "item", "", ctx, innerUnionLimit, true);
                if (!count) {
                    queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                }
                String interactionCols = null;
                if (includeEntityInteractions) {
                    String rsColInteraction = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_INTERACTION + "::smallint as rs_table_id" : "";
                    interactionCols = count ? "1 as hit"
                            : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "NULL::bigint as meta_id,metadata as raw_metadata" : "metadata") + ",action as data,-1 as amount," + LookupActions.INTERACTION + " as action," + rolledBackCol + ",entity_spawn_rowid" + rsColInteraction);
                    appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_INTERACTION, useUnifiedE2 ? winnerNonGridCols : interactionCols, "entity_interaction", ctx, innerUnionLimit);
                }
                if (useUnifiedE2) {
                    e2HydrationTables = new ArrayList<>(5);
                    e2HydrationTables.add(new HydrationTableSpec(0, "block", blockCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(1, "container", containerCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container", entityContainerCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(2, "item", itemCols, true));
                    if (includeEntityInteractions) {
                        e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_INTERACTION, "entity_interaction", interactionCols, false));
                    }
                }
            }
        }
        else if (inventoryQuery) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColItem = needRsTableId ? "," + ROLLBACK_TABLE_ITEM + "::smallint as rs_table_id" : "";

            String containerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
            String entityContainerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
            String itemCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColItem);

            if (pgPerArmSummary) {
                appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                appendPostgresSummaryEntityContainerArm(assembled, true, ctx);
                appendPostgresSummaryTxnArm(assembled, true, "item", ctx, true);
            }
            else {
                appendUnionArm(assembled, false, 1, containerCols, "container", "", ctx, innerUnionLimit, false);
                appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_CONTAINER, entityContainerCols, "entity_container", ctx, innerUnionLimit);
                appendUnionArm(assembled, true, 2, itemCols, "item", "", ctx, innerUnionLimit, true);
                if (!count) {
                    queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                }
            }
        }
        else if (containerLookup) {
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean singleContainerOnly = entityContainerId == null && !includeEntityContainers;
            boolean splitEntityContainer = type.isPostgreSQL() && ctx.entityContainerLocation && lookup
                    && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
            boolean singleEntityContainerOnly = entityContainerId != null && includeEntityContainers && !splitEntityContainer;
            if (singleContainerOnly) {
                useUnion = false;
                singleTableName = "container";
                singleRollbackTableId = hasRollbackStatusOutput ? ROLLBACK_TABLE_CONTAINER : -1;
                String containerCols = count ? "1 as hit"
                        : summary ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid");
                if (pgPerArmSummary) {
                    appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                }
                else if (e2GridCovered && !allArmsDrivenByRollback) {
                    useUnifiedE2 = true;
                    if (isGridTableLateralEligible("container", ctx, innerUnionLimit)) {
                        appendLateralGridArm(assembled, 0, winnerGridCols, "container", ctx, innerUnionLimit, false, false, false, false);
                        cursorAppliedInArms = true;
                    }
                    else {
                        appendSingleSelectFromAndWhere(assembled, 0, winnerGridCols, "container", "", ctx, false, false);
                        if (useKeyset) {
                            assembled.append(" AND ");
                            appendKeysetPredicate(assembled, "time", "rowid", null, cursor, type);
                            cursorAppliedInArms = true;
                        }
                    }
                    e2HydrationTables = List.of(new HydrationTableSpec(0, "container", containerCols, true));
                }
                else if (isGridTableLateralEligible("container", ctx, innerUnionLimit)) {
                    appendLateralGridArm(assembled, 0, containerCols, "container", ctx, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else {
                    LateralKeySpec keySpec = resolveMultiKeyLateralSpec("container", ctx, innerUnionLimit);
                    if (keySpec != null) {
                        appendLateralKeyArm(assembled, 0, containerCols, "container", ctx, keySpec, innerUnionLimit, false, false, false, false);
                        cursorAppliedInArms = true;
                    }
                    else {
                        appendSingleSelectFromAndWhere(assembled, 0, containerCols, "container", "", ctx, false, false);
                        if (!count && isDrivenByRollbackState("container", ctx)) {
                            queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                        }
                    }
                }
            }
            else if (singleEntityContainerOnly) {
                useUnion = false;
                singleTableName = "entity_container";
                singleRollbackTableId = hasRollbackStatusOutput ? ROLLBACK_TABLE_ENTITY_CONTAINER : -1;
                String entityContainerCols = count ? "1 as hit"
                        : summary ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid");
                if (pgPerArmSummary) {
                    appendPostgresSummaryTxnArm(assembled, false, "entity_container", ctx, false);
                }
                else {
                    appendSingleSelectFromAndWhere(assembled, InventorySources.ENTITY_CONTAINER, entityContainerCols, "entity_container", "", ctx, false, false);
                    if (!count && isDrivenByRollbackState("entity_container", ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
            else {
                useUnion = true;
                boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
                String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
                String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
                if (pgPerArmSummary) {
                    boolean addedFirst = false;
                    if (entityContainerId == null) {
                        appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                        addedFirst = true;
                    }
                    if (includeEntityContainers) {
                        appendPostgresSummaryEntityContainerArm(assembled, addedFirst, ctx);
                    }
                }
                else {
                    useUnifiedE2 = e2GridCovered && entityContainerId == null && !allArmsDrivenByRollback;
                    boolean addedFirst = false;
                    String containerCols = null;
                    String entityContainerCols = null;
                    if (entityContainerId == null) {
                        containerCols = count ? "1 as hit"
                                : summary ? (userColumn + ",type,amount,action")
                                : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
                        appendUnionArm(assembled, false, 0, useUnifiedE2 ? winnerGridCols : containerCols, "container", "", ctx, innerUnionLimit, false);
                        addedFirst = true;
                    }
                    if (includeEntityContainers) {
                        entityContainerCols = count ? "1 as hit"
                                : summary ? (userColumn + ",type,amount,action")
                                : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
                        appendEntityArmInUnion(assembled, addedFirst, InventorySources.ENTITY_CONTAINER, useUnifiedE2 ? winnerGridCols : entityContainerCols, "entity_container", ctx, innerUnionLimit);
                    }
                    if (!count) {
                        queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                    }
                    if (useUnifiedE2) {
                        e2HydrationTables = new ArrayList<>(2);
                        e2HydrationTables.add(new HydrationTableSpec(0, "container", containerCols, true));
                        if (includeEntityContainers) {
                            e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container", entityContainerCols, true));
                        }
                    }
                }
            }
        }
        else if (includeEntityInteractions) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColBlock = needRsTableId ? "," + ROLLBACK_TABLE_BLOCK + "::smallint as rs_table_id" : "";
            String rsColInteraction = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_INTERACTION + "::smallint as rs_table_id" : "";
            String blockCols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata") + ",data,-1 as amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColBlock);
            String interactionCols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "NULL::bigint as meta_id,metadata as raw_metadata" : "metadata") + ",action as data,-1 as amount," + LookupActions.INTERACTION + " as action," + rolledBackCol + ",entity_spawn_rowid" + rsColInteraction);
            appendBlockArmInUnion(assembled, false, blockCols, ctx, innerUnionLimit, false);
            appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_INTERACTION, interactionCols, "entity_interaction", ctx, innerUnionLimit);
            if (!count) {
                queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
            }
        }
        else {
            hasRollbackStatusOutput = !count && !summary
                    && ("block".equals(queryTable) || "container".equals(queryTable) || "item".equals(queryTable) || "sign".equals(queryTable));
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            singleRollbackTableId = hasRollbackStatusOutput ? rollbackStateTableId(queryTable) : -1;
            resolvedMetaColumn = deferMeta ? resolvedMetaColumnForTable(queryTable) : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            String cols = selectColumnsForSingleTable(queryTable, user, userColumn, rolledBackCol, deferMeta, summary, lookup, count);

            if (pgPerArmSummary) {
                if ("block".equals(queryTable)) {
                    appendPostgresSummaryBlockArm(assembled, false, ctx, false);
                }
                else {
                    appendPostgresSummaryTxnArm(assembled, false, queryTable, ctx, "item".equals(queryTable));
                }
            }
            else if ("block".equals(queryTable)) {
                List<BoundSql> rareActionClauses;
                LateralKeySpec keySpec;
                if (multiArmSplitBlock && type.isPostgreSQL()) {
                    appendPostgresSplitBlockArms(assembled, false, cols, ctx, innerUnionLimit, false, false);
                    cursorAppliedInArms = true;
                }
                else if (isGridTableLateralEligible("block", ctx, innerUnionLimit)
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendLateralGridArm(assembled, 0, cols, "block", ctx, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else if ((keySpec = resolveMultiKeyLateralSpec("block", ctx, innerUnionLimit)) != null
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendLateralKeyArm(assembled, 0, cols, "block", ctx, keySpec, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else if (!(rareActionClauses = resolveMultiRareActionClauses(ctx, innerUnionLimit)).isEmpty()
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendMultiRareActionUnion(assembled, false, cols, ctx, rareActionClauses, innerUnionLimit, false);
                    cursorAppliedInArms = true;
                }
                else {
                    appendBlockSelect(assembled, cols, ctx, false, false);
                    if (multiArmSplitBlock && count && effectiveCursor != null) {
                        cursorAppliedInArms = true;
                    }
                    if (!count && !multiArmSplitBlock && isDrivenByRollbackState("block", ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
            else if (isGridTableLateralEligible(queryTable, ctx, innerUnionLimit)) {
                appendLateralGridArm(assembled, 0, cols, queryTable, ctx, innerUnionLimit, false, "item".equals(queryTable), false, false);
                cursorAppliedInArms = true;
            }
            else {
                LateralKeySpec keySpec = resolveMultiKeyLateralSpec(queryTable, ctx, innerUnionLimit);
                if (keySpec != null) {
                    appendLateralKeyArm(assembled, 0, cols, queryTable, ctx, keySpec, innerUnionLimit, false, "item".equals(queryTable), false, false);
                    cursorAppliedInArms = true;
                }
                else {
                    appendSingleSelectFromAndWhere(assembled, 0, cols, queryTable, "", ctx, false, "item".equals(queryTable));
                    if (!count && isDrivenByRollbackState(queryTable, ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
        }

        if (summary) {
            if (pgPerArmSummary) {
                return LookupPlan.singleStep(prependNearCandidateCte(
                        buildPostgresSummarySql(assembled.build(), useUnion || ctx.summaryMultipleArms, countGroups, includeGroupCount, limitOffset, limitCount, type),
                        ctx));
            }
            return LookupPlan.singleStep(prependNearCandidateCte(
                    buildSummarySql(assembled.build(), inventoryQuery, countGroups, includeGroupCount, limitOffset, limitCount, type),
                    ctx));
        }

        if (count) {
            if (!useUnion && effectiveCursor != null && !cursorAppliedInArms) {
                assembled.append(multiArmSplitBlock ? " WHERE " : " AND ");
                boolean driven = !multiArmSplitBlock && isDrivenByRollbackState(singleTableName, ctx);
                String timeCol = driven ? "rs.event_time" : "time";
                String idCol = driven ? "rs.event_rowid" : (multiArmSplitBlock ? "id" : "rowid");
                if (lookup || type.isPostgreSQL()) {
                    appendKeysetPredicate(assembled, timeCol, idCol, null, effectiveCursor, type);
                }
                else {
                    assembled.append(idCol).append(" < ?").addLong(effectiveCursor.getRowId());
                }
            }
            SqlBuilder bounded = new SqlBuilder();
            bounded.append("SELECT tbl, COUNT(*) AS count FROM (SELECT tbl FROM (").append(assembled)
                    .append(") AS candidates LIMIT ? ) AS capped GROUP BY tbl").addInt(ctx.countLimit);
            return LookupPlan.singleStep(prependNearCandidateCte(bounded.build(), ctx));
        }

        boolean joinRollbackOuter = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
        boolean willWrapOuter = type.isPostgreSQL() && (joinRollbackOuter || resolvedMetaColumn != null);

        if (useUnifiedE2 && e2HydrationTables != null && !e2HydrationTables.isEmpty()) {
            // 2-step Java hydration: Step 1 selects ONLY the <= limitCount winning keys without planning
            // hydration hypertables, item_meta_map, or rollback_state. Step 2 hydrates only the winning tbl(s)
            // with literal [min_time, max_time] chunk pruning.
            SqlBuilder winnersSql = new SqlBuilder();
            winnersSql.append("SELECT tbl AS w_tbl,time AS w_time,id AS w_id,wid AS w_wid,grid_x AS w_grid_x,grid_z AS w_grid_z FROM (")
                    .append(assembled).append(") AS hp_all_candidates").append(queryOrder);
            if (useKeyset) {
                if (effectiveKeysetOffset > 0) {
                    winnersSql.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(effectiveKeysetOffset);
                }
                else {
                    winnersSql.append(" LIMIT ?").addInt(limitCount);
                }
            }
            else if (limitOffset > -1 && limitCount > -1) {
                winnersSql.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
            return new LookupPlan(prependNearCandidateCte(winnersSql.build(), ctx), e2HydrationTables, joinRollbackOuter, resolvedMetaColumn);
        }

        // UNION arms apply their full cursor before their local LIMIT. Single-table
        // detail pages (and PostgreSQL replay queries) use chronological order; MySQL replay keeps row order.
        if (!useUnion && useKeyset && !cursorAppliedInArms) {
            assembled.append(multiArmSplitBlock ? " WHERE " : " AND ");
            boolean driven = !multiArmSplitBlock && isDrivenByRollbackState(singleTableName, ctx);
            String timeCol = driven ? "rs.event_time" : "time";
            String idCol = driven ? "rs.event_rowid" : (multiArmSplitBlock ? "id" : "rowid");
            if (lookup || type.isPostgreSQL()) {
                appendKeysetPredicate(assembled, timeCol, idCol, null, cursor, type);
            }
            else {
                assembled.append(idCol).append(" < ?").addLong(cursor.getRowId());
            }
        }

        boolean hasLimit = useKeyset || (limitOffset > -1 && limitCount > -1);
        if (hasLimit || !willWrapOuter) {
            assembled.append(queryOrder);
        }
        if (useKeyset) {
            if (effectiveKeysetOffset > 0) {
                assembled.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(effectiveKeysetOffset);
            }
            else {
                assembled.append(" LIMIT ?").addInt(limitCount);
            }
        }
        else if (limitOffset > -1 && limitCount > -1) {
            assembled.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
        }

        BoundSql finalSql = assembled.build();
        if (willWrapOuter) {
            String outerOrder = useUnion ? " ORDER BY q.time DESC, q.tbl DESC, q.id DESC" : qualifyOuterOrder(queryOrder);
            finalSql = wrapWithRollbackStateJoin(finalSql, joinRollbackOuter,
                    useUnion ? (short) -1 : singleRollbackTableId, resolvedMetaColumn, outerOrder, prefix, type);
        }
        return LookupPlan.singleStep(prependNearCandidateCte(finalSql, ctx));
    }

    private static String rolledBackOutputColumn(boolean pgRollbackState, boolean drivenByRollback) {
        if (drivenByRollback) {
            return "rs.rolled_back as effective_rolled_back";
        }
        return pgRollbackState ? "0 as rolled_back" : "rolled_back";
    }

    private static String resolvedMetaColumnForTable(String baseTable) {
        if ("block".equals(baseTable)) {
            return "meta";
        }
        if ("container".equals(baseTable) || "entity_container".equals(baseTable) || "item".equals(baseTable)) {
            return "metadata";
        }
        return null;
    }

    private static boolean isDrivenByRollbackState(String baseTable, FilterContext ctx) {
        return useRollbackStateTable(ctx.type)
                && ctx.rollbackState == LookupRollbackState.ROLLED_BACK
                && rollbackStateTableId(baseTable) >= 0;
    }

    private static void appendRollbackStateDriverFrom(SqlBuilder sb, String baseTable, FilterContext ctx) {
        sb.append(" FROM ").append(ctx.prefix.table("rollback_state"))
                .append(" rs INNER JOIN ").append(sourceTable(baseTable, ctx))
                .append(" e ON e.time = rs.event_time AND e.rowid = rs.event_rowid WHERE ");
    }

    private static void appendRollbackStateDriverFromWithJoin(SqlBuilder sb, String baseTable, String extraJoinSql, FilterContext ctx) {
        sb.append(" FROM ").append(ctx.prefix.table("rollback_state"))
                .append(" rs INNER JOIN ").append(sourceTable(baseTable, ctx))
                .append(" e ON e.time = rs.event_time AND e.rowid = rs.event_rowid ")
                .append(extraJoinSql).append(" WHERE ");
    }

    private static void appendRollbackStateDriverWhere(SqlBuilder sb, String baseTable, FilterContext ctx) {
        short tableId = rollbackStateTableId(baseTable);
        short[] rolledValues = ctx.actionList.contains(LookupActions.ITEM) ? new short[] { 2, 3 } : new short[] { 1, 3 };
        sb.append("rs.table_id = ? AND ").addShort(tableId);
        sb.appendShortList("rs.rolled_back", rolledValues, false, ctx.type);
        if (ctx.rolledBackBounds != null && ctx.rolledBackBounds.hasTightenedBounds()) {
            sb.append(" AND rs.event_time >= ? AND rs.event_time <= ? AND e.time >= ? AND e.time <= ?")
                    .addLong(ctx.rolledBackBounds.minTimeInclusive())
                    .addLong(ctx.rolledBackBounds.maxTimeInclusive())
                    .addLong(ctx.rolledBackBounds.minTimeInclusive())
                    .addLong(ctx.rolledBackBounds.maxTimeInclusive());
        }
        else {
            if (ctx.startTime > 0L) {
                sb.append(" AND rs.event_time > ?").addLong(ctx.startTime);
            }
            if (ctx.endTime > 0L) {
                sb.append(" AND rs.event_time <= ?").addLong(ctx.endTime);
            }
        }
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

    private static String emptySqlForMode(QueryMode mode, DatabaseType type) {
        String userColumn = type.getUserColumn();
        switch (mode) {
            case COUNT:
                return "SELECT 0 AS tbl, 0::bigint AS count WHERE 1=0";
            case SUMMARY_COUNT:
                return "SELECT 0::bigint AS count";
            case SUMMARY:
                return "SELECT 0 AS " + userColumn + ", 0 AS type, 0::bigint AS removed_amount, 0::bigint AS placed_amount, 0::bigint AS amount WHERE 1=0";
            case SUMMARY_PAGE:
                return "SELECT 0 AS " + userColumn + ", 0 AS type, 0::bigint AS removed_amount, 0::bigint AS placed_amount, 0::bigint AS amount, 0::bigint AS total_count, 0::bigint AS total_record_rows WHERE 1=0";
            default:
                return "SELECT 1 WHERE 1=0";
        }
    }

    private static void appendSingleSelectFromAndWhere(SqlBuilder target, int tblValue, String cols,
            String baseTable, String indexHint, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude) {
        target.append("SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        if (isDrivenByRollbackState(baseTable, ctx)) {
            if ("entity_container".equals(baseTable) && ctx.entityContainerLocation && !ctx.lookup
                    && !ctx.resolvedEntitySpawns.isResolved()) {
                ctx.needsCandidateCte = true;
                appendRollbackStateDriverFromWithJoin(target, baseTable,
                        "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                appendExtraTablePredicates(target, baseTable, ctx, true);
                appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
            }
            else {
                appendRollbackStateDriverFrom(target, baseTable, ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                appendTableWhere(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, true);
            }
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(' ').append(indexHint).append("WHERE ");
            appendTableWhere(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, false);
        }
    }

    private static BoundSql prependNearCandidateCte(BoundSql query, FilterContext ctx) {
        if (!ctx.needsCandidateCte && ctx.materializedCtes.isEmpty()) {
            return query;
        }
        SqlBuilder with = new SqlBuilder();
        boolean first = true;
        if (ctx.needsCandidateCte) {
            with.append("WITH hp_near_candidates AS MATERIALIZED (SELECT rowid AS nc_rowid,block_rowid AS nc_block_rowid FROM ")
                    .append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
            appendEntitySpawnDatabaseLocation(with, ctx);
            with.append("))");
            first = false;
        }
        for (NamedCte cte : ctx.materializedCtes) {
            with.append(first ? "WITH " : ", ");
            with.append(cte.name).append(" AS MATERIALIZED (").append(cte.query).append(')');
            first = false;
        }
        with.append(' ').append(query);
        return with.build();
    }

    private static boolean isSingleOrMultiCellGridLookup(FilterContext ctx) {
        if (!ctx.type.isPostgreSQL() || !ctx.lookup || ctx.count || ctx.summary
                || !ctx.restrictWorld || ctx.locationWorldId <= 0 || ctx.radius == null) {
            return false;
        }
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        long spanGx = (long) maxGx - (long) minGx + 1L;
        long spanGz = (long) maxGz - (long) minGz + 1L;
        return spanGx >= 1L && spanGz >= 1L
                && spanGx <= GRID_LATERAL_MAX_CELLS
                && spanGz <= GRID_LATERAL_MAX_CELLS
                && spanGx * spanGz <= GRID_LATERAL_MAX_CELLS;
    }

    private static boolean isMultiCellGridLookup(FilterContext ctx) {
        if (!isSingleOrMultiCellGridLookup(ctx)) {
            return false;
        }
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        long spanGx = (long) maxGx - (long) minGx + 1L;
        long spanGz = (long) maxGz - (long) minGz + 1L;
        return spanGx * spanGz > 1L;
    }

    private static boolean isRareBlockAction(int action) {
        return action == LookupActions.INTERACTION
                || action == LookupActions.ENTITY_KILL
                || action == LookupActions.ENTITY_SPAWN;
    }

    private static boolean targetsOnlyRareBlockActions(FilterContext ctx) {
        if (!ctx.validAction || !ctx.standardActionLookup || ctx.resolvedActions.length == 0) {
            return false;
        }
        for (int action : ctx.resolvedActions) {
            if (!isRareBlockAction(action)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasSelectiveLeadingIndexFilter(FilterContext ctx) {
        return ctx.includedUserIds.length > 0
                || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0
                || ctx.includeEntityArr.length > 0
                || targetsOnlyRareBlockActions(ctx);
    }

    private static boolean isGridTableLateralEligible(String baseTable, FilterContext ctx, long armLimit) {
        return armLimit > 0L
                && isMultiCellGridLookup(ctx)
                && supportsGridPruning(ctx.type, baseTable)
                && !isDrivenByRollbackState(baseTable, ctx)
                && !hasSelectiveLeadingIndexFilter(ctx)
                && !("entity_container".equals(baseTable) && ctx.entityContainerId != null);
    }

    private static LateralKeySpec resolveMultiKeyLateralSpec(String baseTable, FilterContext ctx, long armLimit) {
        if (!ctx.type.isPostgreSQL() || !ctx.lookup || ctx.count || ctx.summary
                || ctx.radius != null || armLimit <= 0L
                || isDrivenByRollbackState(baseTable, ctx)
                || ctx.usernameLookup
                || ("entity_container".equals(baseTable) && ctx.entityContainerId != null)
                || (ctx.actionList.contains(LookupActions.INSPECT_CONTAINER) && ctx.entityContainerId == null && ctx.sourceBounds != null)
                || targetsOnlyRareBlockActions(ctx)) {
            return null;
        }
        if (ctx.includedUserIds.length >= 2
                && !ctx.restrictTypes && ctx.includeBlockArr.length == 0 && ctx.includeEntityArr.length == 0) {
            int[] distinctUsers = distinctInts(ctx.includedUserIds);
            if (distinctUsers.length >= 2 && distinctUsers.length <= MULTI_KEY_LATERAL_MAX_VALUES) {
                return new LateralKeySpec(LateralKeyMode.USER, ctx.type.getUserColumn(), distinctUsers);
            }
        }
        if (ctx.includedUserIds.length == 0 && ctx.restrictTypes && supportsGridPruning(ctx.type, baseTable)) {
            int[] candidateTypes;
            if ("block".equals(baseTable)) {
                if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length > 0) {
                    candidateTypes = unionIntArrays(ctx.includeBlockArr, ctx.includeEntityArr);
                }
                else if (ctx.includeBlockArr.length > 0) {
                    candidateTypes = distinctInts(ctx.includeBlockArr);
                }
                else {
                    candidateTypes = distinctInts(ctx.includeEntityArr);
                }
            }
            else {
                candidateTypes = distinctInts(ctx.includeBlockArr);
            }
            if (candidateTypes.length >= 2 && candidateTypes.length <= MULTI_KEY_LATERAL_MAX_VALUES) {
                return new LateralKeySpec(LateralKeyMode.TYPE, "type", candidateTypes);
            }
        }
        return null;
    }

    private static void appendLateralKeyArm(SqlBuilder target, int tblValue, String innerCols, String baseTable,
            FilterContext ctx, LateralKeySpec keySpec, long armLimit, boolean forceBlockPlaceForInventory,
            boolean applyItemActionExclude, boolean unionCursorMode, boolean appendOuterOrderLimit) {
        target.append("SELECT ").append(Integer.toString(tblValue))
                .append(" as tbl,t.* FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(keySpec.values)
                .append(innerCols).append(" FROM ").append(sourceTable(baseTable, ctx))
                .append(" WHERE ").append(keySpec.column).append(" = k.v");
        if (ctx.restrictWorld) {
            target.append(" AND ");
            appendOriginalLocation(target, baseTable, ctx);
        }
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, keySpec.mode, false);
        if (ctx.cursor != null && !ctx.count && !ctx.summary) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, tblValue, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        target.append(" ORDER BY time DESC, rowid DESC LIMIT ?) AS t").addLong(armLimit);
        if (appendOuterOrderLimit) {
            target.append(" ORDER BY t.time DESC, t.id DESC LIMIT ?").addLong(armLimit);
        }
    }

    private static List<BoundSql> resolveMultiRareActionClauses(FilterContext ctx, long armLimit) {
        if (!ctx.type.isPostgreSQL() || !ctx.lookup || ctx.count || ctx.summary
                || ctx.radius != null || armLimit <= 0L
                || isDrivenByRollbackState("block", ctx)
                || ctx.includedUserIds.length > 0
                || ctx.restrictTypes || ctx.includeBlockArr.length > 0 || ctx.includeEntityArr.length > 0
                || !ctx.validAction || !ctx.standardActionLookup) {
            return Collections.emptyList();
        }
        List<BoundSql> clauses = new ArrayList<>(3);
        if (ctx.entityActionFilter == EntityActionFilter.DEFAULT) {
            boolean hasInteraction = false;
            boolean hasKill = false;
            boolean hasSpawn = false;
            for (int act : ctx.resolvedActions) {
                if (act == LookupActions.INTERACTION) {
                    hasInteraction = true;
                }
                else if (act == LookupActions.ENTITY_KILL) {
                    hasKill = true;
                }
                else if (act == LookupActions.ENTITY_SPAWN) {
                    hasSpawn = true;
                }
                else {
                    return Collections.emptyList();
                }
            }
            if (hasInteraction) {
                clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.INTERACTION).build());
            }
            if (hasKill) {
                clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.ENTITY_KILL).build());
            }
            if (hasSpawn) {
                clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.ENTITY_SPAWN).build());
            }
        }
        else {
            boolean hasInteraction = false;
            for (int act : ctx.resolvedActions) {
                if (act == LookupActions.INTERACTION) {
                    hasInteraction = true;
                }
                else if (act != LookupActions.ENTITY_KILL && act != LookupActions.ENTITY_SPAWN) {
                    return Collections.emptyList();
                }
            }
            int[] placedEntityTypes = placedEntityTypeIdArray();
            boolean includePlacedSpawn = ctx.entityActionFilter.includesPlacedSpawn(ctx.actionList, false);
            boolean includeSpawnedEntity = ctx.entityActionFilter.includesSpawnedEntity(ctx.actionList, false);
            boolean includeVehicleKill = ctx.entityActionFilter.includesVehicleKill(ctx.actionList, false);
            boolean includeKilledEntity = ctx.entityActionFilter.includesKilledEntity(ctx.actionList, false);
            if (hasInteraction) {
                clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.INTERACTION).build());
            }
            if (includeVehicleKill || includeKilledEntity) {
                SqlBuilder killClause = new SqlBuilder();
                appendEntityActionClause(killClause, LookupActions.ENTITY_KILL, includeVehicleKill, includeKilledEntity, placedEntityTypes, ctx.type);
                clauses.add(killClause.build());
            }
            if (includePlacedSpawn || includeSpawnedEntity) {
                SqlBuilder spawnClause = new SqlBuilder();
                appendEntityActionClause(spawnClause, LookupActions.ENTITY_SPAWN, includePlacedSpawn, includeSpawnedEntity, placedEntityTypes, ctx.type);
                clauses.add(spawnClause.build());
            }
        }
        return clauses.size() >= 2 ? clauses : Collections.emptyList();
    }

    private static void appendMultiRareActionUnion(SqlBuilder target, boolean needsLeadingUnionAll, String cols,
            FilterContext ctx, List<BoundSql> rareActionClauses, long armLimit, boolean unionCursorMode) {
        String table = sourceTable("block", ctx);
        for (int i = 0; i < rareActionClauses.size(); i++) {
            if (needsLeadingUnionAll || i > 0) {
                target.append(" UNION ALL ");
            }
            target.append("(SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(" WHERE ")
                    .append(rareActionClauses.get(i));
            if (ctx.restrictWorld) {
                target.append(" AND ");
                appendOriginalLocation(target, "block", ctx);
            }
            appendExtraTablePredicates(target, "block", ctx, true);
            appendCommonNonLocationPredicates(target, "block", ctx, false, false, LateralKeyMode.NONE, true);
            if (ctx.cursor != null && !ctx.count && !ctx.summary) {
                target.append(" AND ");
                if (unionCursorMode) {
                    appendUnionArmCursor(target, 0, "time", "rowid", ctx.cursor, ctx.type);
                }
                else {
                    appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
                }
            }
            target.append(" ORDER BY time DESC, rowid DESC LIMIT ?)").addLong(armLimit);
        }
    }

    private static boolean hasGridHeapFilters(FilterContext ctx) {
        return ctx.includedUserIds.length > 0
                || ctx.excludedUserIds.length > 0
                || ctx.hasExcludeUsersFilter
                || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0
                || ctx.includeEntityArr.length > 0
                || ctx.excludeBlockArr.length > 0
                || ctx.excludeEntityArr.length > 0
                || ctx.hasExcludeMaterial
                || ctx.hasExcludeEntity
                || ctx.validAction
                || (ctx.rollbackState != null && ctx.rollbackState != LookupRollbackState.ANY);
    }

    private static void appendLateralSpatialPredicate(SqlBuilder sb, FilterContext ctx) {
        sb.append("wid = ? AND grid_x = gx.v AND grid_z = gz.v AND x >= ? AND x <= ? AND z >= ? AND z <= ?")
                .addInt(ctx.locationWorldId)
                .addInt(ctx.radius[1]).addInt(ctx.radius[2])
                .addInt(ctx.radius[5]).addInt(ctx.radius[6]);
        if (ctx.radius[3] != null && ctx.radius[4] != null) {
            if (ctx.radius[3].intValue() == ctx.radius[4].intValue()) {
                sb.append(" AND y = ?").addInt(ctx.radius[3].intValue());
            }
            else {
                sb.append(" AND y >= ? AND y <= ?").addInt(ctx.radius[3].intValue()).addInt(ctx.radius[4].intValue());
            }
        }
    }

    /**
     * Emits a multi-cell PostgreSQL {@code CROSS JOIN LATERAL} query over discrete {@code (grid_x, grid_z)}
     * pairs so each grid cell uses an ordered {@code (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)}
     * scan stopping at {@code LIMIT armLimit} instead of scanning all rows across all cells for a Top-N sort.
     */
    private static void appendLateralGridArm(SqlBuilder target, int tblValue, String innerCols, String baseTable,
            FilterContext ctx, long armLimit, boolean forceBlockPlaceForInventory, boolean applyItemActionExclude,
            boolean unionCursorMode, boolean appendOuterOrderLimit) {
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        int[] gxValues = rangeArray(minGx, maxGx - minGx + 1);
        int[] gzValues = rangeArray(minGz, maxGz - minGz + 1);
        target.append("SELECT ").append(Integer.toString(tblValue))
                .append(" as tbl,t.* FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(gxValues).addIntArray(gzValues)
                .append(innerCols).append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
        appendLateralSpatialPredicate(target, ctx);
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
        if (ctx.cursor != null && !ctx.count && !ctx.summary) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, tblValue, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        target.append(" ORDER BY time DESC, rowid DESC LIMIT ?) AS t").addLong(armLimit);
        if (appendOuterOrderLimit) {
            target.append(" ORDER BY t.time DESC, t.id DESC LIMIT ?").addLong(armLimit);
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

    private static String rolledBackExprForSign(String column, boolean lookup) {
        return "," + column + (lookup ? "" : ",action,color,color_secondary,data,waxed");
    }

    private static String qualifyOuterOrder(String queryOrder) {
        if (queryOrder == null || queryOrder.isEmpty()) {
            return "";
        }
        if (queryOrder.contains("rs.event_time") || queryOrder.contains("time")) {
            if (queryOrder.contains("tbl")) {
                return " ORDER BY q.time DESC, q.tbl DESC, q.id DESC";
            }
            return " ORDER BY q.time DESC, q.id DESC";
        }
        return queryOrder.replace("rowid", "q.id").replace(" id", " q.id");
    }

    private static String selectColumnsForSingleTable(String queryTable, CommandSender user, String userColumn, String rolledBackCol,
            boolean deferMeta, boolean summary, boolean lookup, boolean count) {
        if (count) {
            return "1 as hit";
        }
        switch (queryTable) {
            case "container":
                return summary
                        ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + rolledBackCol + ",amount," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",0 as entity_spawn_rowid");
            case "chat":
            case "command":
                return "rowid as id,time," + userColumn + ",message" + (isPluginChannelPlayer(user) ? ",wid,x,y,z" : "");
            case "session":
                return "rowid as id,time," + userColumn + ",wid,x,y,z,action";
            case "username_log":
                return "rowid as id,time,uuid," + userColumn;
            case "sign":
                return "rowid as id,time," + userColumn + ",wid,x,y,z,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8"
                        + rolledBackExprForSign(rolledBackCol, lookup);
            case "item":
                return summary
                        ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid");
            default:
                return summary
                        ? (userColumn + ",type,-1 as amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta") + ",blockdata," + rolledBackCol);
        }
    }

    static void appendUnionArmCursor(SqlBuilder target, int source, String id, LookupCursor cursor, DatabaseType type) {
        appendUnionArmCursor(target, source, "time", id, cursor, type);
    }

    static void appendUnionArmCursor(SqlBuilder target, int source, String timeCol, String idCol, LookupCursor cursor, DatabaseType type) {
        // Sort tuple: (time, source, rowid) DESC. Source is constant within this arm.
        if (source == cursor.getSource()) {
            appendKeysetPredicate(target, timeCol, idCol, null, cursor, type);
        }
        else {
            target.append(source < cursor.getSource() ? timeCol + " <= ?" : timeCol + " < ?").addLong(cursor.getTime());
        }
    }

    private static String sourceTable(String baseTable, FilterContext ctx) {
        return ctx.prefix.table(baseTable);
    }

    private static void appendUnionArm(SqlBuilder target, boolean needsUnionAll, int tblValue, String cols,
            String baseTable, String indexHint, FilterContext ctx, long unionLimit, boolean applyItemActionExclude) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        if (isGridTableLateralEligible(baseTable, ctx, unionLimit)) {
            target.append('(');
            appendLateralGridArm(target, tblValue, cols, baseTable, ctx, unionLimit, false, applyItemActionExclude, true, true);
            target.append(')');
            return;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec(baseTable, ctx, unionLimit);
        if (keySpec != null) {
            target.append('(');
            appendLateralKeyArm(target, tblValue, cols, baseTable, ctx, keySpec, unionLimit, false, applyItemActionExclude, true, true);
            target.append(')');
            return;
        }
        boolean driven = isDrivenByRollbackState(baseTable, ctx);
        target.append('(');
        appendSingleSelectFromAndWhere(target, tblValue, cols, baseTable, indexHint, ctx, false, applyItemActionExclude);
        if (ctx.cursor != null && !ctx.summary) {
            target.append(" AND ");
            appendUnionArmCursor(target, tblValue, driven ? "rs.event_time" : "time", driven ? "rs.event_rowid" : "rowid", ctx.cursor, ctx.type);
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (unionLimit > 0L) {
            target.append(driven ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?" : " ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
        }
        target.append(')');
    }

    /**
     * Emits {@code entity_container} or {@code entity_interaction} UNION arm(s).
     * On PostgreSQL/TimescaleDB with spatial filtering, splits {@code spatial OR entity_spawn_rowid IN (...)}
     * into two disjoint {@code UNION ALL} arms (or a single pure-spatial arm when 0 entities matched in
     * {@code hp_entity_spawn}) so Hypercore {@code (wid, grid_x, grid_z)} segment pushdown is never blocked by {@code OR}.
     */
    private static void appendEntityArmInUnion(SqlBuilder target, boolean needsUnionAll, int tblValue, String cols,
            String baseTable, FilterContext ctx, long unionLimit) {
        boolean entityLocation = "entity_container".equals(baseTable) ? ctx.entityContainerLocation : ctx.entityInteractionLocation;
        boolean splitOnPostgres = ctx.type.isPostgreSQL() && entityLocation
                && (ctx.lookup || "entity_interaction".equals(baseTable))
                && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
        if (!splitOnPostgres) {
            appendUnionArm(target, needsUnionAll, tblValue, cols, baseTable, "", ctx, unionLimit, false);
            return;
        }
        boolean driven = isDrivenByRollbackState(baseTable, ctx);
        String table = sourceTable(baseTable, ctx);
        String armOrder = driven ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?" : " ORDER BY time DESC, id DESC LIMIT ?";
        // Arm 1: pure spatial (keeps Hypercore wid/grid_x/grid_z segment pushdown & multi-cell/multi-key LATERAL index scan)
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        LateralKeySpec keySpec;
        if (isGridTableLateralEligible(baseTable, ctx, unionLimit)) {
            target.append('(');
            appendLateralGridArm(target, tblValue, cols, baseTable, ctx, unionLimit, false, false, true, true);
            target.append(')');
        }
        else if ((keySpec = resolveMultiKeyLateralSpec(baseTable, ctx, unionLimit)) != null) {
            target.append('(');
            appendLateralKeyArm(target, tblValue, cols, baseTable, ctx, keySpec, unionLimit, false, false, true, true);
            target.append(')');
        }
        else {
            target.append("(SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
            if (driven) {
                appendRollbackStateDriverFrom(target, baseTable, ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                target.append(" AND ");
            }
            else {
                target.append(" FROM ").append(table).append(" WHERE ");
            }
            appendOriginalLocation(target, baseTable, ctx);
            appendExtraTablePredicates(target, baseTable, ctx, true);
            appendCommonNonLocationPredicates(target, baseTable, ctx, false, false);
            if (ctx.cursor != null && !ctx.summary) {
                target.append(" AND ");
                appendUnionArmCursor(target, tblValue, driven ? "rs.event_time" : "time", driven ? "rs.event_rowid" : "rowid", ctx.cursor, ctx.type);
            }
            if (ctx.count) {
                target.append(" LIMIT ?").addInt(ctx.countLimit);
            }
            else if (unionLimit > 0L) {
                target.append(armOrder).addLong(unionLimit);
            }
            target.append(')');
        }

        // Arm 2: moved entities matched via entity_spawn_rowid, excluding Arm 1's spatial box.
        String cteName = "entity_container".equals(baseTable) ? "hp_ec_arm2_hits" : "hp_ei_arm2_hits";
        if (!ctx.resolvedEntitySpawns.isResolved()) {
            if (!driven) {
                appendEntityArm2MaterializedCte(ctx, cteName, tblValue, cols, baseTable, null);
                target.append(" UNION ALL (SELECT * FROM ").append(cteName);
                if (ctx.count) {
                    target.append(" LIMIT ?").addInt(ctx.countLimit);
                }
                else if (unionLimit > 0L) {
                    target.append(" ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
                }
                target.append(')');
                return;
            }
            // driven == true (ROLLED_BACK restore) overflow: INNER JOIN hp_near_candidates instead of = ANY(ARRAY(...))
            ctx.needsCandidateCte = true;
            target.append(" UNION ALL (SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
            appendRollbackStateDriverFromWithJoin(target, baseTable,
                    "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
            appendRollbackStateDriverWhere(target, baseTable, ctx);
            target.append(" AND NOT (");
            appendOriginalLocation(target, baseTable, ctx);
            target.append(')');
            appendExtraTablePredicates(target, baseTable, ctx, true);
            appendCommonNonLocationPredicates(target, baseTable, ctx, false, false);
            if (ctx.cursor != null && !ctx.summary) {
                target.append(" AND ");
                appendUnionArmCursor(target, tblValue, "rs.event_time", "rs.event_rowid", ctx.cursor, ctx.type);
            }
            if (ctx.count) {
                target.append(" LIMIT ?").addInt(ctx.countLimit);
            }
            else if (unionLimit > 0L) {
                target.append(armOrder).addLong(unionLimit);
            }
            target.append(')');
            return;
        }

        int[] spawnIds = distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds);
        if (!driven && spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
            // >16 pre-resolved IDs: join unnest(?::int[]) AS s(id) inside MATERIALIZED CTE (forces Hash Join!)
            appendEntityArm2MaterializedCte(ctx, cteName, tblValue, cols, baseTable, spawnIds);
            target.append(" UNION ALL (SELECT * FROM ").append(cteName);
            if (ctx.count) {
                target.append(" LIMIT ?").addInt(ctx.countLimit);
            }
            else if (unionLimit > 0L) {
                target.append(" ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
            }
            target.append(')');
            return;
        }

        // 1..16 pre-resolved IDs: single-pass entity_spawn_rowid = ? / = ANY(?::int[]) so compressed
        // TimescaleDB Hypercore chunks are scanned once instead of N times via CROSS JOIN LATERAL.
        target.append(" UNION ALL (SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        if (driven) {
            if (spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
                appendRollbackStateDriverFromWithJoin(target, baseTable,
                        "INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id", ctx);
                target.addIntArray(spawnIds);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
            }
            else {
                appendRollbackStateDriverFrom(target, baseTable, ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                target.append(" AND ");
                appendResolvedOrSubqueryEntitySpawnId(target, ctx);
            }
        }
        else {
            target.append(" FROM ").append(table).append(" WHERE ");
            appendResolvedOrSubqueryEntitySpawnId(target, ctx);
        }
        target.append(" AND NOT (");
        appendOriginalLocation(target, baseTable, ctx);
        target.append(')');
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, false, false);
        if (ctx.cursor != null && !ctx.summary) {
            target.append(" AND ");
            appendUnionArmCursor(target, tblValue, driven ? "rs.event_time" : "time", driven ? "rs.event_rowid" : "rowid", ctx.cursor, ctx.type);
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (unionLimit > 0L) {
            target.append(armOrder).addLong(unionLimit);
        }
        target.append(')');
    }

    private static void appendEntityArm2MaterializedCte(FilterContext ctx, String cteName, int tblValue, String cols,
            String baseTable, int[] preResolvedSpawnIds) {
        SqlBuilder cte = new SqlBuilder();
        cte.append("SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols)
                .append(" FROM ").append(sourceTable(baseTable, ctx));
        if (preResolvedSpawnIds != null) {
            cte.append(" e INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id WHERE ")
                    .addIntArray(preResolvedSpawnIds);
            cte.append("NOT (");
        }
        else {
            ctx.needsCandidateCte = true;
            cte.append(" e INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid")
                    .append(" WHERE NOT (");
        }
        appendOriginalLocation(cte, baseTable, ctx);
        cte.append(')');
        appendExtraTablePredicates(cte, baseTable, ctx, true);
        appendCommonNonLocationPredicates(cte, baseTable, ctx, false, false);
        if (ctx.cursor != null && !ctx.summary) {
            cte.append(" AND ");
            appendUnionArmCursor(cte, tblValue, "time", "rowid", ctx.cursor, ctx.type);
        }
        ctx.addMaterializedCte(cteName, cte.build());
    }

    private static void appendBlockArmInUnion(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long unionLimit, boolean forceBlockPlaceForInventory) {
        if (ctx.multiArmSplitBlock && ctx.type.isPostgreSQL()) {
            appendPostgresSplitBlockArms(target, needsUnionAll, cols, ctx, unionLimit, forceBlockPlaceForInventory, true);
            return;
        }
        boolean noBlockArm2 = !ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks());
        if (noBlockArm2) {
            if (isGridTableLateralEligible("block", ctx, unionLimit)) {
                if (needsUnionAll) {
                    target.append(" UNION ALL ");
                }
                target.append('(');
                appendLateralGridArm(target, 0, cols, "block", ctx, unionLimit, forceBlockPlaceForInventory, false, true, true);
                target.append(')');
                return;
            }
            LateralKeySpec keySpec = resolveMultiKeyLateralSpec("block", ctx, unionLimit);
            if (keySpec != null) {
                if (needsUnionAll) {
                    target.append(" UNION ALL ");
                }
                target.append('(');
                appendLateralKeyArm(target, 0, cols, "block", ctx, keySpec, unionLimit, forceBlockPlaceForInventory, false, true, true);
                target.append(')');
                return;
            }
            if (!forceBlockPlaceForInventory) {
                List<BoundSql> rareActionClauses = resolveMultiRareActionClauses(ctx, unionLimit);
                if (!rareActionClauses.isEmpty()) {
                    appendMultiRareActionUnion(target, needsUnionAll, cols, ctx, rareActionClauses, unionLimit, true);
                    return;
                }
            }
        }
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        boolean driven = !ctx.multiArmSplitBlock && isDrivenByRollbackState("block", ctx);
        target.append('(');
        appendBlockSelect(target, cols, ctx, forceBlockPlaceForInventory, true);
        if (ctx.cursor != null && !(ctx.count && ctx.multiArmSplitBlock)) {
            target.append(ctx.multiArmSplitBlock ? " WHERE " : " AND ");
            appendUnionArmCursor(target, 0, driven ? "rs.event_time" : "time",
                    driven ? "rs.event_rowid" : (ctx.multiArmSplitBlock ? "id" : "rowid"), ctx.cursor, ctx.type);
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (unionLimit > 0L) {
            target.append(driven ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?" : " ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
        }
        target.append(')');
    }

    /**
     * Emits two direct {@code UNION ALL} arms for {@code hp_block} on PostgreSQL/TimescaleDB:
     * Arm 1 (spatial original location, using multi-cell/multi-key {@code LATERAL} or multi rare-action {@code UNION ALL} when eligible)
     * and Arm 2 (entity_spawn moved entities isolated in a {@code MATERIALIZED} CTE with segmentby-safe paired joins so {@code action = 13}
     * with outer {@code ORDER BY time DESC LIMIT k} never hijacks {@code hp_block_rare_action_idx}).
     */
    private static void appendPostgresSplitBlockArms(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long armLimit, boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        boolean driven = isDrivenByRollbackState("block", ctx);
        String table = sourceTable("block", ctx);
        String armOrder = driven
                ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?"
                : " ORDER BY time DESC, id DESC LIMIT ?";

        // Arm 1: original spatial location
        LateralKeySpec keySpec;
        List<BoundSql> rareActionClauses;
        if (isGridTableLateralEligible("block", ctx, armLimit)) {
            if (needsUnionAll) {
                target.append(" UNION ALL ");
            }
            target.append('(');
            appendLateralGridArm(target, 0, cols, "block", ctx, armLimit, forceBlockPlaceForInventory, false, unionCursorMode, true);
            target.append(')');
        }
        else if ((keySpec = resolveMultiKeyLateralSpec("block", ctx, armLimit)) != null) {
            if (needsUnionAll) {
                target.append(" UNION ALL ");
            }
            target.append('(');
            appendLateralKeyArm(target, 0, cols, "block", ctx, keySpec, armLimit, forceBlockPlaceForInventory, false, unionCursorMode, true);
            target.append(')');
        }
        else if (!forceBlockPlaceForInventory && !(rareActionClauses = resolveMultiRareActionClauses(ctx, armLimit)).isEmpty()) {
            appendMultiRareActionUnion(target, needsUnionAll, cols, ctx, rareActionClauses, armLimit, unionCursorMode);
        }
        else {
            if (needsUnionAll) {
                target.append(" UNION ALL ");
            }
            target.append("(SELECT 0 as tbl,").append(cols);
            if (driven) {
                appendRollbackStateDriverFrom(target, "block", ctx);
                appendRollbackStateDriverWhere(target, "block", ctx);
                target.append(" AND ");
            }
            else {
                target.append(" FROM ").append(table).append(" WHERE ");
            }
            appendBlockSplitArmWhere(target, ctx, true, forceBlockPlaceForInventory);
            if (ctx.cursor != null && !ctx.summary) {
                target.append(" AND ");
                String timeCol = driven ? "rs.event_time" : "time";
                String idCol = driven ? "rs.event_rowid" : "rowid";
                if (unionCursorMode) {
                    appendUnionArmCursor(target, 0, timeCol, idCol, ctx.cursor, ctx.type);
                }
                else {
                    appendKeysetPredicate(target, timeCol, idCol, null, ctx.cursor, ctx.type);
                }
            }
            if (ctx.count) {
                target.append(" LIMIT ?").addInt(ctx.countLimit);
            }
            else if (armLimit > 0L) {
                target.append(armOrder).addLong(armLimit);
            }
            target.append(')');
        }

        // Arm 2: moved entity spawns. Isolate inside a MATERIALIZED CTE (no ORDER BY / LIMIT inside CTE)
        // so PostgreSQL resolves candidate rowids via PK/segmentby index instead of scanning hp_block_rare_action_idx.
        if (!driven) {
            appendBlockArm2MaterializedCte(ctx, cols, forceBlockPlaceForInventory, unionCursorMode);
            target.append(" UNION ALL (SELECT * FROM hp_block_arm2_hits");
            if (ctx.count) {
                target.append(" LIMIT ?").addInt(ctx.countLimit);
            }
            else if (armLimit > 0L) {
                target.append(" ORDER BY time DESC, id DESC LIMIT ?").addLong(armLimit);
            }
            target.append(')');
            return;
        }

        target.append(" UNION ALL (SELECT 0 as tbl,").append(cols);
        // The rollback-state driver already has the authoritative (event_time, event_rowid).
        if (ctx.resolvedEntitySpawns.isResolved()) {
            appendRollbackStateDriverFrom(target, "block", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            target.append(" AND ");
            appendBlockSplitArmWhere(target, ctx, false, forceBlockPlaceForInventory);
        }
        else {
            ctx.needsCandidateCte = true;
            appendRollbackStateDriverFromWithJoin(target, "block",
                    "INNER JOIN (SELECT DISTINCT nc_block_rowid FROM hp_near_candidates WHERE nc_block_rowid IS NOT NULL) c ON e.rowid=c.nc_block_rowid", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            target.append(" AND e.action = ?").addInt(LookupActions.ENTITY_SPAWN);
            if (ctx.lookup) {
                target.append(" AND NOT (");
                appendOriginalLocation(target, "block", ctx);
                target.append(')');
            }
            appendCommonNonLocationPredicates(target, "block", ctx, forceBlockPlaceForInventory, false);
        }
        if (ctx.cursor != null && !ctx.summary) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, 0, "rs.event_time", "rs.event_rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "rs.event_time", "rs.event_rowid", null, ctx.cursor, ctx.type);
            }
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (armLimit > 0L) {
            target.append(armOrder).addLong(armLimit);
        }
        target.append(')');
    }

    private static void appendBlockArm2MaterializedCte(FilterContext ctx, String cols,
            boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        String table = sourceTable("block", ctx);
        SqlBuilder cte = new SqlBuilder().append("SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(" b ");
        if (ctx.resolvedEntitySpawns.isResolved()) {
            // A tracking identity can be created before its block log, or imported afterwards.
            // COALESCE runs the rowid-index probe only if the cheap (time,rowid) probe missed.
            SqlBuilder keys = new SqlBuilder().append("SELECT h.link_id, COALESCE("
                    + "(SELECT f.time FROM ").append(table).append(" f WHERE f.rowid=h.link_id "
                    + "AND f.time BETWEEN NULLIF(h.hint_time,0)-1 AND h.hint_time+1 LIMIT 1), "
                    + "(SELECT f.time FROM ").append(table).append(" f WHERE f.rowid=h.link_id LIMIT 1)) AS link_time "
                    + "FROM unnest(?::bigint[], ?::bigint[]) AS h(link_id,hint_time)")
                    .addLongArray(ctx.resolvedEntitySpawns.spawnBlockRowIds).addLongArray(ctx.resolvedEntitySpawns.blockTimeHints);
            ctx.addMaterializedCte("hp_linked_block_keys", keys.build());
            cte.append("INNER JOIN hp_linked_block_keys k ON b.rowid=k.link_id AND b.time=k.link_time");
        }
        else {
            // Large or overflowed candidate sets use a set join, not one probe per identity.
            ctx.needsCandidateCte = true;
            cte.append("INNER JOIN (SELECT DISTINCT nc_block_rowid FROM hp_near_candidates WHERE nc_block_rowid IS NOT NULL) c "
                    + "ON b.rowid=c.nc_block_rowid");
        }
        cte.append(" WHERE b.action = ?").addInt(LookupActions.ENTITY_SPAWN);
        if (ctx.lookup) {
            cte.append(" AND NOT (");
            appendOriginalLocation(cte, "block", ctx);
            cte.append(')');
        }
        appendCommonNonLocationPredicates(cte, "block", ctx, forceBlockPlaceForInventory, false);
        appendBlockArm2CursorIfNeeded(cte, ctx, unionCursorMode);
        ctx.addMaterializedCte("hp_block_arm2_hits", cte.build());
    }

    private static void appendBlockArm2CursorIfNeeded(SqlBuilder cte, FilterContext ctx, boolean unionCursorMode) {
        if (ctx.cursor != null && !ctx.summary) {
            cte.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(cte, 0, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(cte, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
    }

    private static void appendBlockSelect(SqlBuilder target, String cols, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        String table = sourceTable("block", ctx);
        if (!ctx.multiArmSplitBlock) {
            appendSingleSelectFromAndWhere(target, 0, cols, "block", ctx.blockIndexHint, ctx, forceBlockPlaceForInventory, false);
            return;
        }
        // Split original-location vs current-entity-spawn-location arms so spatial & PK indexes both apply.
        target.append("SELECT * FROM (");
        if (ctx.count) target.append('(');
        target.append("SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(' ').append(ctx.blockIndexHint).append("WHERE ");
        appendBlockSplitArmWhere(target, ctx, true, forceBlockPlaceForInventory);
        if (ctx.count && ctx.cursor != null) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, 0, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        if (ctx.count) target.append(" LIMIT ?) ").addInt(ctx.countLimit);
        target.append(" UNION ALL ");
        if (ctx.count) target.append('(');
        String currentIndex = ctx.type.isMySQL() ? "USE INDEX(PRIMARY) " : "";
        target.append("SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(' ').append(currentIndex).append("WHERE ");
        appendBlockSplitArmWhere(target, ctx, false, forceBlockPlaceForInventory);
        if (ctx.count && ctx.cursor != null) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, 0, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        if (ctx.count) target.append(" LIMIT ?) ").addInt(ctx.countLimit);
        target.append(") AS coreprotect_block");
    }

    private static void appendBlockSplitArmWhere(SqlBuilder sb, FilterContext ctx, boolean originalArm, boolean forceBlockPlaceForInventory) {
        if (originalArm) {
            sb.append('(');
            appendOriginalLocation(sb, "block", ctx);
            if (ctx.lookup) {
                if (!ctx.type.isPostgreSQL()) {
                    sb.append(" AND action IS NOT NULL");
                }
            }
            else {
                sb.append(" AND action <> ?").addInt(LookupActions.ENTITY_SPAWN);
            }
            sb.append(')');
        }
        else {
            sb.append("(action = ? AND ").addInt(LookupActions.ENTITY_SPAWN);
            appendResolvedOrSubqueryBlockSpawn(sb, ctx);
            if (ctx.lookup) {
                sb.append(" AND NOT (");
                appendOriginalLocation(sb, "block", ctx);
                sb.append(')');
            }
            sb.append(')');
        }
        appendCommonNonLocationPredicates(sb, "block", ctx, forceBlockPlaceForInventory, false);
    }

    private static void appendTableWhere(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude, boolean hasPrefixPredicate) {
        int startLen = sb.sql.length();
        boolean prefixWritten = hasPrefixPredicate;
        // 1. Location predicate
        if ("block".equals(baseTable) && ctx.entitySpawnLocation) {
            if (prefixWritten) {
                sb.append(" AND ");
            }
            if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()) {
                // 0 matching entity_spawn rows with block_rowid: pure spatial predicate with no OR or Arm 2!
                if (ctx.lookup) {
                    appendOriginalLocation(sb, baseTable, ctx);
                }
                else {
                    sb.append('(');
                    appendOriginalLocation(sb, baseTable, ctx);
                    sb.append(" AND action <> ?)").addInt(LookupActions.ENTITY_SPAWN);
                }
            }
            else {
                sb.append("((action = ? AND ").addInt(LookupActions.ENTITY_SPAWN);
                if (ctx.lookup) {
                    sb.append('(');
                    appendOriginalLocation(sb, baseTable, ctx);
                    sb.append(" OR ");
                    appendResolvedOrSubqueryBlockSpawn(sb, ctx);
                    sb.append(')');
                }
                else {
                    appendResolvedOrSubqueryBlockSpawn(sb, ctx);
                }
                sb.append(") OR (action <> ? AND ").addInt(LookupActions.ENTITY_SPAWN);
                appendOriginalLocation(sb, baseTable, ctx);
                sb.append("))");
            }
            prefixWritten = true;
        }
        else if ("entity_container".equals(baseTable) && ctx.entityContainerLocation) {
            if (prefixWritten) {
                sb.append(" AND ");
            }
            if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved()) {
                if (!ctx.resolvedEntitySpawns.hasEntitySpawns()) {
                    if (ctx.lookup) {
                        appendOriginalLocation(sb, baseTable, ctx);
                    }
                    else {
                        sb.append("1=0");
                    }
                }
                else if (ctx.lookup) {
                    sb.append('(');
                    appendOriginalLocation(sb, baseTable, ctx);
                    sb.append(" OR ");
                    appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
                    sb.append(')');
                }
                else {
                    appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
                }
            }
            else if (ctx.lookup) {
                sb.append('(');
                appendOriginalLocation(sb, baseTable, ctx);
                sb.append(" OR ");
                appendEntitySpawnContainerRowIdIn(sb, ctx);
                sb.append(')');
            }
            else {
                appendEntitySpawnContainerRowIdIn(sb, ctx);
            }
            prefixWritten = true;
        }
        else if ("entity_interaction".equals(baseTable) && ctx.entityInteractionLocation) {
            if (prefixWritten) {
                sb.append(" AND ");
            }
            if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasEntitySpawns()) {
                appendOriginalLocation(sb, baseTable, ctx);
            }
            else {
                sb.append('(');
                appendOriginalLocation(sb, baseTable, ctx);
                sb.append(" OR ");
                appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
                sb.append(')');
            }
            prefixWritten = true;
        }
        else if (ctx.restrictWorld || ctx.radius != null) {
            if (prefixWritten) {
                sb.append(" AND ");
            }
            appendOriginalLocation(sb, baseTable, ctx);
            prefixWritten = true;
        }

        appendExtraTablePredicates(sb, baseTable, ctx, prefixWritten);

        if (!prefixWritten && sb.sql.length() == startLen) {
            sb.append("1=1");
        }
        appendCommonNonLocationPredicates(sb, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
    }

    private static void appendExtraTablePredicates(SqlBuilder sb, String baseTable, FilterContext ctx, boolean hasPrefixPredicate) {
        boolean needAnd = hasPrefixPredicate;
        if (ctx.radius == null && ctx.actionList.contains(LookupActions.INSPECT_CONTAINER) && ctx.entityContainerId == null && ctx.sourceBounds != null) {
            if (needAnd) {
                sb.append(" AND ");
            }
            int x1 = ctx.sourceBounds[1];
            int x2 = ctx.sourceBounds[2];
            int z1 = ctx.sourceBounds[5];
            int z2 = ctx.sourceBounds[6];
            int y = ctx.location.getBlockY();
            if (ctx.type.isPostgreSQL()) {
                sb.append("wid = ? AND ").addInt(ctx.locationWorldId);
                sb.appendIntList("x", x1 == x2 ? new int[] { x1 } : new int[] { x1, x2 }, false, ctx.type);
                sb.append(" AND ");
                sb.appendIntList("z", z1 == z2 ? new int[] { z1 } : new int[] { z1, z2 }, false, ctx.type);
                sb.append(" AND y = ?").addInt(y);
            }
            else {
                sb.append("wid = ? AND (x = ? OR x = ?) AND (z = ? OR z = ?) AND y = ?")
                        .addInt(ctx.locationWorldId).addInt(x1).addInt(x2).addInt(z1).addInt(z2).addInt(y);
            }
            if (supportsGridPruning(ctx.type, baseTable)) {
                appendGridBounds(sb, Math.min(x1, x2), Math.max(x1, x2), Math.min(z1, z2), Math.max(z1, z2), ctx.type);
            }
            needAnd = true;
        }

        if ("entity_container".equals(baseTable) && ctx.entityContainerId != null) {
            if (needAnd) {
                sb.append(" AND ");
            }
            sb.append("entity_spawn_rowid = ?").addInt(ctx.entityContainerId.intValue());
        }
    }

    private static void appendCommonNonLocationPredicates(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude) {
        appendCommonNonLocationPredicates(sb, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, LateralKeyMode.NONE, false);
    }

    private static void appendCommonNonLocationPredicates(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude, LateralKeyMode lateralKeyMode,
            boolean skipActionPredicate) {
        // 2. Action predicate
        if (!skipActionPredicate && !"entity_interaction".equals(baseTable)) {
            if (forceBlockPlaceForInventory) {
                sb.append(" AND action = ?").addInt(LookupActions.BLOCK_PLACE);
            }
            else if (ctx.summary && "block".equals(baseTable)) {
                int[] summaryBlockActions = resolveSummaryBlockActions(ctx);
                sb.append(" AND ");
                sb.appendIntList("action", summaryBlockActions, false, ctx.type);
            }
            else if (ctx.validAction) {
                sb.append(" AND ");
                if (ctx.standardActionLookup) {
                    appendBlockActionPredicate(sb, ctx.resolvedActions, ctx.actionList, ctx.entityActionFilter, ctx.type);
                }
                else {
                    sb.appendIntList("action", ctx.resolvedActions, false, ctx.type);
                }
            }
            else if (applyItemActionExclude && ctx.itemExcludeActions.length > 0) {
                sb.append(" AND ");
                sb.appendIntList("action", ctx.itemExcludeActions, true, ctx.type);
            }
        }

        // 3. Username / UUID predicates
        if (ctx.usernameLookup) {
            if (!ctx.checkUuids.isEmpty()) {
                sb.append(" AND ");
                sb.appendStringList("uuid", ctx.checkUuids.toArray(new String[0]), false, ctx.type);
            }
            if (ctx.usernameCheckNonGlobal) {
                if (ctx.includedUsernameUuids.isEmpty()) {
                    sb.append(" AND 1=0");
                }
                else {
                    sb.append(" AND ");
                    sb.appendStringList("uuid", ctx.includedUsernameUuids.toArray(new String[0]), false, ctx.type);
                }
            }
            if (!ctx.excludedUsernameUuids.isEmpty()) {
                sb.append(" AND ");
                sb.appendStringList("uuid", ctx.excludedUsernameUuids.toArray(new String[0]), true, ctx.type);
            }
            if (ctx.unsupportedLocation) {
                sb.append(" AND 1=0");
            }
        }
        else if (!ctx.checkUuids.isEmpty()) {
            sb.append(" AND 1=0");
        }

        // 4. User IDs
        String userColumn = ctx.type.getUserColumn();
        if (lateralKeyMode != LateralKeyMode.USER && ctx.includedUserIds.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(userColumn, ctx.includedUserIds, false, ctx.type);
        }
        if (ctx.excludedUserIds.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(userColumn, ctx.excludedUserIds, true, ctx.type);
        }
        else if (ctx.hasExcludeUsersFilter) {
            sb.append(" AND ").append(userColumn).append(" IS NOT NULL");
        }

        // 5. Time bounds (when driven by rollback_state with tightened bounds, e.time >= ? AND e.time <= ? is already emitted)
        boolean tightenedByRollbackDriver = isDrivenByRollbackState(baseTable, ctx)
                && ctx.rolledBackBounds != null && ctx.rolledBackBounds.hasTightenedBounds();
        if (!tightenedByRollbackDriver) {
            if (ctx.startTime > 0L) {
                sb.append(" AND time > ?").addLong(ctx.startTime);
            }
            if (ctx.endTime > 0L) {
                sb.append(" AND time <= ?").addLong(ctx.endTime);
            }
        }

        // 6. Rollback state
        if (ctx.rollbackState != null && ctx.rollbackState != LookupRollbackState.ANY && !isDrivenByRollbackState(baseTable, ctx)) {
            boolean hasRollbackColumn = !ctx.usernameLookup && !ctx.messageLookup && !ctx.sessionLookup;
            sb.append(" AND ");
            if (hasRollbackColumn) {
                appendRollbackStatePredicate(sb, baseTable, "", ctx.rollbackState, ctx.actionList.contains(LookupActions.ITEM), ctx.prefix, ctx.type);
            }
            else {
                sb.append("1=0");
            }
        }

        // 7. Sign action predicate
        if (ctx.signLookup && "sign".equals(baseTable)) {
            sb.append(" AND ");
            sb.appendIntList("action", new int[] { SignActions.PLACE, SignActions.EDIT }, false, ctx.type);
            if (ctx.lookup) sb.append(" AND ").append(SignLookupText.HAS_VISIBLE_TEXT);
        }

        // 8. Type / material / entity predicates
        boolean typeBoundByLateral = lateralKeyMode == LateralKeyMode.TYPE;
        if ("block".equals(baseTable)) {
            appendBlockTypePredicate(sb, ctx, typeBoundByLateral);
        }
        else if ("container".equals(baseTable) || "entity_container".equals(baseTable) || "item".equals(baseTable)) {
            appendSourceTypePredicate(sb, ctx.restrictTypes, ctx.includeBlockArr, ctx.excludeBlockArr, ctx.hasExcludeMaterial, ctx.type, typeBoundByLateral);
        }
        else if ("entity_interaction".equals(baseTable)) {
            appendSourceTypePredicate(sb, ctx.restrictTypes, ctx.includeEntityArr, ctx.excludeEntityArr, ctx.hasExcludeEntity, ctx.type, false);
        }
        else if (ctx.restrictTypes && (ctx.lookup || !"sign".equals(baseTable))) {
            sb.append(" AND 1=0");
        }

        // 9. Message filters
        if ("chat".equals(baseTable) || "command".equals(baseTable) || "sign".equals(baseTable)) {
            appendMessageFiltersToBuilder(sb, ctx.messageFilters, baseTable, ctx.type);
        }

    }

    private static void appendOriginalLocation(SqlBuilder sb, String baseTable, FilterContext ctx) {
        sb.append('(');
        if (ctx.radius != null) {
            appendSpatialPredicate(sb, baseTable, ctx.restrictWorld ? Integer.valueOf(ctx.locationWorldId) : null,
                    ctx.radius[1], ctx.radius[2], ctx.radius[3], ctx.radius[4], ctx.radius[5], ctx.radius[6], ctx.type);
        }
        else if (ctx.restrictWorld) {
            sb.append("wid = ?").addInt(ctx.locationWorldId);
        }
        else {
            sb.append("1=1");
        }
        sb.append(')');
    }

    private static void appendResolvedOrSubqueryBlockSpawn(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL()) {
            if (ctx.resolvedEntitySpawns.isResolved()) {
                if (!ctx.resolvedEntitySpawns.hasSpawnBlocks()) {
                    sb.append("1=0");
                    return;
                }
                sb.appendLongList("rowid", ctx.resolvedEntitySpawns.spawnBlockRowIds, false, ctx.type);
                return;
            }
            appendNearCandidatePredicate(sb, ctx, true);
            return;
        }
        appendEntitySpawnRowIdIn(sb, ctx);
    }

    private static void appendResolvedOrSubqueryEntitySpawnId(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL()) {
            if (ctx.resolvedEntitySpawns.isResolved()) {
                sb.appendIntList("entity_spawn_rowid", ctx.resolvedEntitySpawns.entitySpawnRowIds, false, ctx.type);
                return;
            }
            appendNearCandidatePredicate(sb, ctx, false);
            return;
        }
        appendEntitySpawnContainerRowIdIn(sb, ctx);
    }

    /**
     * Fallback PostgreSQL predicate (when {@code connection == null} or more than
     * {@link #ENTITY_SPAWN_PRERESOLVE_LIMIT} entities match): materializes {@code hp_entity_spawn}
     * once in {@code hp_near_candidates}, adds an {@code EXISTS} executor gate, uses
     * {@code = ANY(ARRAY(...))} to prevent PostgreSQL O(N*M) Nested Loop Semi Joins over
     * {@code ORDER BY time DESC LIMIT k}. Time bounds apply to the actual event, not the identity.
     */
    private static void appendNearCandidatePredicate(SqlBuilder sb, FilterContext ctx, boolean block) {
        ctx.needsCandidateCte = true;
        String key = block ? "rowid" : "entity_spawn_rowid";
        String column = block ? "nc_block_rowid" : "nc_rowid";
        SqlBuilder eligible = new SqlBuilder().append(" FROM hp_near_candidates WHERE ").append(column).append(" IS NOT NULL");
        sb.append("(EXISTS (SELECT 1").append(eligible).append(") AND ")
                .append(key).append(" = ANY(ARRAY(SELECT ").append(column).append(eligible).append("))");
        sb.append(')');
    }

    private static void appendEntitySpawnRowIdIn(SqlBuilder sb, FilterContext ctx) {
        sb.append("rowid IN (SELECT block_rowid FROM ").append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, ctx);
        sb.append(')');
        if (ctx.startTime > 0L) {
            sb.append(" AND time > ?").addLong(ctx.startTime);
        }
        if (ctx.endTime > 0L) {
            sb.append(" AND time <= ?").addLong(ctx.endTime);
        }
        sb.append(')');
    }

    private static void appendEntitySpawnContainerRowIdIn(SqlBuilder sb, FilterContext ctx) {
        sb.append("entity_spawn_rowid IN (SELECT rowid FROM ").append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, ctx);
        sb.append("))");
    }

    private static void appendEntitySpawnDatabaseLocation(SqlBuilder sb, FilterContext ctx) {
        appendEntitySpawnDatabaseLocation(sb, ctx.locationWorldId, ctx.radius, ctx.currentEntityRadius,
                ctx.crossWorldOnly, ctx.loadedCandidatesArr, ctx.loadedUuidsArr, ctx.type);
    }

    private static void appendEntitySpawnDatabaseLocation(SqlBuilder sb, int locationWorldId, Integer[] radius,
            boolean currentEntityRadius, boolean crossWorldOnly, UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr, DatabaseType type) {
        boolean hasCandidates = loadedCandidatesArr.length > 0;
        if (hasCandidates) {
            sb.append('(');
        }
        sb.append("(current_wid = ?").addInt(locationWorldId);
        if (radius != null) {
            long entityMinX = radius[1];
            long entityMaxX = (long) radius[2] + 1L;
            long entityMinZ = radius[5];
            long entityMaxZ = (long) radius[6] + 1L;
            if (currentEntityRadius) {
                entityMinX = Math.floorDiv(radius[1], 16) << 4;
                entityMaxX = ((long) Math.floorDiv(radius[2], 16) << 4) + 16L;
                entityMinZ = Math.floorDiv(radius[5], 16) << 4;
                entityMaxZ = ((long) Math.floorDiv(radius[6], 16) << 4) + 16L;
            }
            sb.append(" AND x >= ? AND x < ? AND z >= ? AND z < ?")
                    .addLong(entityMinX).addLong(entityMaxX).addLong(entityMinZ).addLong(entityMaxZ);
            if (!currentEntityRadius && radius[3] != null && radius[4] != null) {
                sb.append(" AND y >= ? AND y < ?").addInt(radius[3]).addLong((long) radius[4] + 1L);
            }
        }
        else if (crossWorldOnly) {
            sb.append(" AND wid <> current_wid");
        }
        sb.append(')');
        if (hasCandidates) {
            sb.append(" AND ");
            sb.appendUuidList("uuid", loadedCandidatesArr, true, type);
            sb.append(')');
        }
        if (loadedUuidsArr.length > 0) {
            sb.append(" OR ");
            sb.appendUuidList("uuid", loadedUuidsArr, false, type);
        }
    }

    private static ResolvedEntitySpawns resolveEntitySpawnsFromContext(EntityLookupContext entityContext,
            int locationWorldId, Integer[] radius, boolean currentEntityRadius,
            Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates) {
        SpawnCandidates candidates = new SpawnCandidates();
        for (EntityLookupContext.Row row : entityContext.getRows()) {
            boolean match;
            if (loadedEntityUuids.contains(row.getUuid())) {
                match = true;
            }
            else if (loadedEntityCandidates.contains(row.getUuid())) {
                match = false;
            }
            else {
                match = matchesEntitySpawnSpatial(row, locationWorldId, radius, currentEntityRadius);
            }
            if (!match) {
                continue;
            }
            if (!candidates.add(row.getRowId(), row.getBlockRowId(), row.getTime())) return ResolvedEntitySpawns.UNRESOLVED;
        }
        return candidates.build();
    }

    private static boolean matchesEntitySpawnSpatial(EntityLookupContext.Row row, int locationWorldId,
            Integer[] radius, boolean currentEntityRadius) {
        Integer rowWid = row.getCurrentWorldId();
        if (rowWid == null || rowWid.intValue() != locationWorldId) {
            return false;
        }
        if (radius == null) {
            return true;
        }
        Double rx = row.getX();
        Double rz = row.getZ();
        if (rx == null || rz == null) {
            return false;
        }
        long entityMinX = radius[1];
        long entityMaxX = (long) radius[2] + 1L;
        long entityMinZ = radius[5];
        long entityMaxZ = (long) radius[6] + 1L;
        if (currentEntityRadius) {
            entityMinX = Math.floorDiv(radius[1], 16) << 4;
            entityMaxX = ((long) Math.floorDiv(radius[2], 16) << 4) + 16L;
            entityMinZ = Math.floorDiv(radius[5], 16) << 4;
            entityMaxZ = ((long) Math.floorDiv(radius[6], 16) << 4) + 16L;
        }
        double x = rx.doubleValue();
        double z = rz.doubleValue();
        if (x < entityMinX || x >= entityMaxX || z < entityMinZ || z >= entityMaxZ) {
            return false;
        }
        if (!currentEntityRadius && radius[3] != null && radius[4] != null) {
            Double ry = row.getY();
            if (ry == null) {
                return false;
            }
            double y = ry.doubleValue();
            if (y < radius[3].intValue() || y >= (long) radius[4].intValue() + 1L) {
                return false;
            }
        }
        return true;
    }

    private static ResolvedEntitySpawns resolveEntitySpawns(Connection connection, TablePrefix prefix, DatabaseType type,
            int locationWorldId, Integer[] radius, boolean currentEntityRadius, boolean crossWorldOnly,
            UUID[] loadedCandidates, UUID[] loadedUuids) throws SQLException {
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT rowid, block_rowid, time FROM ").append(prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, locationWorldId, radius, currentEntityRadius, crossWorldOnly, loadedCandidates, loadedUuids, type);
        sb.append(')');
        sb.append(" LIMIT ?").addInt(ENTITY_SPAWN_PRERESOLVE_LIMIT + 1);
        BoundSql query = sb.build();
        PreparedStatement ps = connection.prepareStatement(query.sql());
        if (ps == null) {
            return ResolvedEntitySpawns.UNRESOLVED;
        }
        try (PreparedStatement statement = ps) {
            QueryGuard.applyTimeout(statement, QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
            bindParameters(connection, statement, query.parameters());
            try (ResultSet rs = statement.executeQuery()) {
                if (rs == null) {
                    return ResolvedEntitySpawns.UNRESOLVED;
                }
                SpawnCandidates candidates = new SpawnCandidates();
                while (rs.next()) {
                    long id = rs.getLong("block_rowid");
                    Long blockId = rs.wasNull() ? null : id;
                    long time = rs.getLong("time");
                    Long hint = rs.wasNull() ? null : time;
                    if (!candidates.add(rs.getInt("rowid"), blockId, hint)) return ResolvedEntitySpawns.UNRESOLVED;
                }
                return candidates.build();
            }
        }
    }

    private static final class SpawnCandidates {
        final List<Integer> identities = new ArrayList<>();
        final Map<Long, Long> links = new LinkedHashMap<>();

        boolean add(int identity, Long blockId, Long time) {
            if (identities.size() >= ENTITY_SPAWN_PRERESOLVE_LIMIT) {
                return false;
            }
            identities.add(identity);
            if (blockId != null && blockId > 0) {
                links.putIfAbsent(blockId, time == null ? 0L : time);
            }
            return true;
        }

        ResolvedEntitySpawns build() {
            return new ResolvedEntitySpawns(true, toIntArray(identities), toLongArray(links.keySet()),
                    toLongArray(links.values()));
        }
    }

    private static int[] resolveSummaryBlockActions(FilterContext ctx) {
        if (!ctx.validAction) {
            return new int[] { LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE };
        }
        boolean hasBreak = false;
        boolean hasPlace = false;
        for (int action : ctx.resolvedActions) {
            if (action == LookupActions.BLOCK_BREAK) {
                hasBreak = true;
            }
            else if (action == LookupActions.BLOCK_PLACE) {
                hasPlace = true;
            }
        }
        if (hasBreak && hasPlace) {
            return new int[] { LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE };
        }
        if (hasBreak) {
            return new int[] { LookupActions.BLOCK_BREAK };
        }
        if (hasPlace) {
            return new int[] { LookupActions.BLOCK_PLACE };
        }
        return new int[0];
    }

    private static void appendBlockActionPredicate(SqlBuilder sb, int[] actions, List<Integer> actionList,
            EntityActionFilter entityActionFilter, DatabaseType type) {
        if (entityActionFilter == EntityActionFilter.DEFAULT) {
            sb.appendIntList("action", actions, false, type);
            return;
        }
        List<Integer> nonEntity = new ArrayList<>();
        for (int act : actions) {
            if (act != LookupActions.ENTITY_KILL && act != LookupActions.ENTITY_SPAWN) {
                nonEntity.add(act);
            }
        }
        int[] placedEntityTypes = placedEntityTypeIdArray();
        boolean includePlacedSpawn = entityActionFilter.includesPlacedSpawn(actionList, false);
        boolean includeSpawnedEntity = entityActionFilter.includesSpawnedEntity(actionList, false);
        boolean includeVehicleKill = entityActionFilter.includesVehicleKill(actionList, false);
        boolean includeKilledEntity = entityActionFilter.includesKilledEntity(actionList, false);

        boolean hasSpawn = includePlacedSpawn || includeSpawnedEntity;
        boolean hasKill = includeVehicleKill || includeKilledEntity;
        if (nonEntity.isEmpty() && !hasSpawn && !hasKill) {
            sb.append("action = ?").addInt(-1);
            return;
        }
        sb.append('(');
        boolean first = true;
        if (!nonEntity.isEmpty()) {
            sb.appendIntList("action", toIntArray(nonEntity), false, type);
            first = false;
        }
        if (hasSpawn) {
            if (!first) {
                sb.append(" OR ");
            }
            appendEntityActionClause(sb, LookupActions.ENTITY_SPAWN, includePlacedSpawn, includeSpawnedEntity, placedEntityTypes, type);
            first = false;
        }
        if (hasKill) {
            if (!first) {
                sb.append(" OR ");
            }
            appendEntityActionClause(sb, LookupActions.ENTITY_KILL, includeVehicleKill, includeKilledEntity, placedEntityTypes, type);
        }
        sb.append(')');
    }

    private static void appendEntityActionClause(SqlBuilder sb, int action, boolean includePlaced, boolean includeOther,
            int[] placedEntityTypes, DatabaseType type) {
        if (includePlaced && includeOther) {
            sb.append("action = ?").addInt(action);
        }
        else {
            sb.append("(action = ? AND ").addInt(action);
            sb.appendIntList("type", placedEntityTypes, !includePlaced, type);
            sb.append(')');
        }
    }

    private static void appendSourceTypePredicate(SqlBuilder sb, boolean restrictTypes, int[] include, int[] exclude,
            boolean hasExclude, DatabaseType type, boolean typeAlreadyBoundByLateral) {
        if (restrictTypes && !typeAlreadyBoundByLateral) {
            sb.append(" AND ");
            if (include.length == 0) {
                sb.append("1=0");
            }
            else {
                sb.appendIntList("type", include, false, type);
            }
        }
        if (exclude.length > 0) {
            sb.append(" AND ");
            sb.appendIntList("type", exclude, true, type);
        }
        else if (hasExclude) {
            sb.append(" AND type IS NOT NULL");
        }
    }

    private static void appendBlockTypePredicate(SqlBuilder sb, FilterContext ctx, boolean typeAlreadyBoundByLateral) {
        int[] entityActions = new int[] { LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN };
        if (ctx.restrictTypes) {
            if (ctx.includeBlockArr.length == 0 && ctx.includeEntityArr.length == 0) {
                sb.append(" AND 1=0");
            }
            else if (typeAlreadyBoundByLateral) {
                if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length == 0) {
                    sb.append(" AND ");
                    sb.appendIntList("action", entityActions, true, ctx.type);
                }
                else if (ctx.includeEntityArr.length > 0 && ctx.includeBlockArr.length == 0) {
                    sb.append(" AND ");
                    sb.appendIntList("action", entityActions, false, ctx.type);
                }
                else {
                    sb.append(" AND ((");
                    sb.appendIntList("action", entityActions, true, ctx.type);
                    sb.append(" AND ");
                    sb.appendIntList("type", ctx.includeBlockArr, false, ctx.type);
                    sb.append(") OR (");
                    sb.appendIntList("action", entityActions, false, ctx.type);
                    sb.append(" AND ");
                    sb.appendIntList("type", ctx.includeEntityArr, false, ctx.type);
                    sb.append("))");
                }
            }
            else {
                sb.append(" AND ");
                if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length > 0) {
                    int[] unionTypes = unionIntArrays(ctx.includeBlockArr, ctx.includeEntityArr);
                    sb.appendIntList("type", unionTypes, false, ctx.type);
                    sb.append(" AND ");
                }
                sb.append('(');
                boolean first = true;
                if (ctx.includeBlockArr.length > 0) {
                    sb.append('(');
                    sb.appendIntList("action", entityActions, true, ctx.type);
                    sb.append(" AND ");
                    sb.appendIntList("type", ctx.includeBlockArr, false, ctx.type);
                    sb.append(')');
                    first = false;
                }
                if (ctx.includeEntityArr.length > 0) {
                    if (!first) {
                        sb.append(" OR ");
                    }
                    sb.append('(');
                    sb.appendIntList("action", entityActions, false, ctx.type);
                    sb.append(" AND ");
                    sb.appendIntList("type", ctx.includeEntityArr, false, ctx.type);
                    sb.append(')');
                }
                sb.append(')');
            }
        }
        if (ctx.excludeBlockArr.length > 0) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" OR ");
            sb.appendIntList("type", ctx.excludeBlockArr, true, ctx.type);
            sb.append(')');
        }
        else if (ctx.hasExcludeMaterial) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" OR type IS NOT NULL)");
        }
        if (ctx.excludeEntityArr.length > 0) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" OR ");
            sb.appendIntList("type", ctx.excludeEntityArr, true, ctx.type);
            sb.append(')');
        }
        else if (ctx.hasExcludeEntity) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" OR type IS NOT NULL)");
        }
    }

    /**
     * PostgreSQL/TimescaleDB per-arm pre-aggregation for {@code hp_block} in {@code #summary}:
     * pushes {@code action IN (0, 1)} (or {@code action = 1} for {@code a:inv}) and aggregates
     * {@code GROUP BY "user", type} inside each table arm BEFORE {@code UNION ALL}, unlocking
     * TimescaleDB {@code Custom Scan (VectorAgg)} on compressed chunks with 0 disk spill.
     */
    private static void appendPostgresSummaryBlockArm(SqlBuilder target, boolean needsUnionAll,
            FilterContext ctx, boolean forceBlockPlaceForInventory) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
            ctx.summaryMultipleArms = true;
        }
        String userColumn = ctx.type.getUserColumn();
        target.append("(SELECT ").append(userColumn).append(",type,");
        if (forceBlockPlaceForInventory) {
            target.append("COUNT(*)::bigint AS removed_amount,0::bigint AS placed_amount,-COUNT(*)::bigint AS net_amount,COUNT(*)::bigint AS group_rows");
        }
        else {
            target.append("COUNT(*) FILTER (WHERE action = 0)::bigint AS removed_amount,")
                    .append("COUNT(*) FILTER (WHERE action = 1)::bigint AS placed_amount,")
                    .append("(COUNT(*) FILTER (WHERE action = 1) - COUNT(*) FILTER (WHERE action = 0))::bigint AS net_amount,")
                    .append("COUNT(*)::bigint AS group_rows");
        }
        if (isDrivenByRollbackState("block", ctx)) {
            appendRollbackStateDriverFrom(target, "block", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            appendTableWhere(target, "block", ctx, forceBlockPlaceForInventory, false, true);
        }
        else {
            target.append(" FROM ").append(sourceTable("block", ctx)).append(" WHERE ");
            appendTableWhere(target, "block", ctx, forceBlockPlaceForInventory, false, false);
        }
        target.append(" GROUP BY ").append(userColumn).append(",type)");
    }

    private static String pgSummaryTxnSelectPrefix(FilterContext ctx) {
        String userColumn = ctx.type.getUserColumn();
        String positiveList = ctx.inventoryQuery ? "(0,3,4,10,12)" : "(1,3,4,10,12)";
        return "SELECT " + userColumn + ",type,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN CASE WHEN amount < 0 THEN -amount ELSE 0 END ELSE CASE WHEN amount > 0 THEN amount ELSE 0 END END), 0)::bigint AS removed_amount,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN CASE WHEN amount > 0 THEN amount ELSE 0 END ELSE CASE WHEN amount < 0 THEN -amount ELSE 0 END END), 0)::bigint AS placed_amount,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN amount ELSE -amount END), 0)::bigint AS net_amount,"
                + "COUNT(*)::bigint AS group_rows";
    }

    private static void appendPostgresSummaryTxnArm(SqlBuilder target, boolean needsUnionAll,
            String baseTable, FilterContext ctx, boolean applyItemActionExclude) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
            ctx.summaryMultipleArms = true;
        }
        String userColumn = ctx.type.getUserColumn();
        target.append('(').append(pgSummaryTxnSelectPrefix(ctx));
        if (isDrivenByRollbackState(baseTable, ctx)) {
            appendRollbackStateDriverFrom(target, baseTable, ctx);
            appendRollbackStateDriverWhere(target, baseTable, ctx);
            appendTableWhere(target, baseTable, ctx, false, applyItemActionExclude, true);
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
            appendTableWhere(target, baseTable, ctx, false, applyItemActionExclude, false);
        }
        target.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type)")
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);
    }

    private static void appendPostgresSummaryEntityContainerArm(SqlBuilder target, boolean needsUnionAll, FilterContext ctx) {
        boolean splitOnPostgres = ctx.entityContainerLocation && ctx.lookup
                && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
        if (!splitOnPostgres) {
            appendPostgresSummaryTxnArm(target, needsUnionAll, "entity_container", ctx, false);
            return;
        }
        String userColumn = ctx.type.getUserColumn();
        String selectPrefix = pgSummaryTxnSelectPrefix(ctx);
        boolean driven = isDrivenByRollbackState("entity_container", ctx);
        // Arm 1: pure spatial pre-aggregated
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        ctx.summaryMultipleArms = true;
        target.append('(').append(selectPrefix);
        if (driven) {
            appendRollbackStateDriverFrom(target, "entity_container", ctx);
            appendRollbackStateDriverWhere(target, "entity_container", ctx);
            target.append(" AND ");
        }
        else {
            target.append(" FROM ").append(sourceTable("entity_container", ctx)).append(" WHERE ");
        }
        appendOriginalLocation(target, "entity_container", ctx);
        appendExtraTablePredicates(target, "entity_container", ctx, true);
        appendCommonNonLocationPredicates(target, "entity_container", ctx, false, false);
        target.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type)")
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);

        // Arm 2: moved entities pre-aggregated
        if (!driven && (!ctx.resolvedEntitySpawns.isResolved()
                || distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds).length > ENTITY_ARM2_LATERAL_MAX_IDS)) {
            SqlBuilder cte = new SqlBuilder();
            cte.append(selectPrefix).append(" FROM ").append(sourceTable("entity_container", ctx));
            if (ctx.resolvedEntitySpawns.isResolved()) {
                cte.append(" e INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id WHERE ")
                        .addIntArray(distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds));
            }
            else {
                ctx.needsCandidateCte = true;
                cte.append(" e INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid")
                        .append(" WHERE ");
            }
            cte.append("NOT (");
            appendOriginalLocation(cte, "entity_container", ctx);
            cte.append(')');
            appendExtraTablePredicates(cte, "entity_container", ctx, true);
            appendCommonNonLocationPredicates(cte, "entity_container", ctx, false, false);
            cte.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type")
                    .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);
            ctx.addMaterializedCte("hp_ec_arm2_hits", cte.build());
            target.append(" UNION ALL (SELECT * FROM hp_ec_arm2_hits)");
            return;
        }

        target.append(" UNION ALL (").append(selectPrefix);
        if (driven) {
            if (!ctx.resolvedEntitySpawns.isResolved()) {
                ctx.needsCandidateCte = true;
                appendRollbackStateDriverFromWithJoin(target, "entity_container",
                        "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
                appendRollbackStateDriverWhere(target, "entity_container", ctx);
            }
            else {
                int[] spawnIds = distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds);
                if (spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
                    appendRollbackStateDriverFromWithJoin(target, "entity_container",
                            "INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id", ctx);
                    target.addIntArray(spawnIds);
                    appendRollbackStateDriverWhere(target, "entity_container", ctx);
                }
                else {
                    appendRollbackStateDriverFrom(target, "entity_container", ctx);
                    appendRollbackStateDriverWhere(target, "entity_container", ctx);
                    target.append(" AND ");
                    appendResolvedOrSubqueryEntitySpawnId(target, ctx);
                }
            }
        }
        else {
            target.append(" FROM ").append(sourceTable("entity_container", ctx)).append(" WHERE ");
            appendResolvedOrSubqueryEntitySpawnId(target, ctx);
        }
        target.append(" AND NOT (");
        appendOriginalLocation(target, "entity_container", ctx);
        target.append(')');
        appendExtraTablePredicates(target, "entity_container", ctx, true);
        appendCommonNonLocationPredicates(target, "entity_container", ctx, false, false);
        target.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type)")
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);
    }

    private static BoundSql buildPostgresSummarySql(BoundSql preAggregatedArmsSql, boolean multipleArms,
            boolean countGroups, boolean includeGroupCount, int limitOffset, int limitCount, DatabaseType type) {
        String userColumn = type.getUserColumn();
        SqlBuilder sb = new SqlBuilder();
        if (countGroups) {
            sb.append("SELECT COUNT(*) AS count FROM (");
        }
        else {
            String totalCount = includeGroupCount ? ",COUNT(*) OVER() AS total_count,SUM(group_rows) OVER() AS total_record_rows" : "";
            sb.append("SELECT ").append(userColumn).append(",type,removed_amount,placed_amount,net_amount AS amount")
                    .append(totalCount).append(" FROM (");
        }
        if (multipleArms) {
            sb.append("SELECT ").append(userColumn).append(",type,")
                    .append("SUM(removed_amount)::bigint AS removed_amount,")
                    .append("SUM(placed_amount)::bigint AS placed_amount,")
                    .append("SUM(net_amount)::bigint AS net_amount,")
                    .append("SUM(group_rows)::bigint AS group_rows FROM (")
                    .append(preAggregatedArmsSql)
                    .append(") summary_arms GROUP BY ").append(userColumn).append(",type) summary_groups");
        }
        else {
            sb.append(preAggregatedArmsSql).append(") summary_groups");
        }
        if (!countGroups) {
            sb.append(" ORDER BY ABS(net_amount) DESC,").append(userColumn).append(" ASC,type ASC");
            if (limitOffset > -1 && limitCount > -1) {
                sb.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
        }
        return sb.build();
    }

    private static BoundSql buildSummarySql(BoundSql sourceSql, boolean inventoryQuery, boolean countGroups,
            boolean includeGroupCount, int limitOffset, int limitCount, DatabaseType type) {
        String userColumn = type.getUserColumn();
        int blockPositiveAction = inventoryQuery ? LookupActions.BLOCK_BREAK : LookupActions.BLOCK_PLACE;
        int transactionPositiveAction = inventoryQuery ? ItemTransactionActions.REMOVE : ItemTransactionActions.ADD;
        int[] positiveActions = new int[] {
                transactionPositiveAction,
                ItemTransactionActions.PICKUP,
                ItemTransactionActions.REMOVE_ENDER,
                ItemTransactionActions.CREATE,
                ItemTransactionActions.BUY
        };

        SqlBuilder sb = new SqlBuilder();
        if (countGroups) {
            sb.append("SELECT COUNT(*) AS count FROM (");
        }
        else {
            String totalCount = includeGroupCount ? ",COUNT(*) OVER() AS total_count,SUM(group_rows) OVER() AS total_record_rows" : "";
            sb.append("SELECT ").append(userColumn).append(",type,removed_amount,placed_amount,net_amount AS amount")
                    .append(totalCount).append(" FROM (");
        }
        sb.append("SELECT ").append(userColumn).append(",type,SUM(CASE WHEN delta<0 THEN -delta ELSE 0 END) AS removed_amount,")
                .append("SUM(CASE WHEN delta>0 THEN delta ELSE 0 END) AS placed_amount,SUM(delta) AS net_amount,COUNT(*) AS group_rows FROM (")
                .append("SELECT ").append(userColumn).append(",type,CASE WHEN amount=-1 THEN CASE WHEN action=? THEN 1 ELSE -1 END WHEN ")
                .addInt(blockPositiveAction);
        sb.appendIntList("action", positiveActions, false, type);
        sb.append(" THEN amount ELSE -amount END AS delta FROM (").append(sourceSql)
                .append(") summary_source WHERE ((amount=-1 AND action IN (?,?)) OR (amount<>-1 AND action BETWEEN ? AND ?))")
                .addInt(LookupActions.BLOCK_BREAK).addInt(LookupActions.BLOCK_PLACE)
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY)
                .append(") summary_contributions GROUP BY ").append(userColumn).append(",type) summary_groups");

        if (!countGroups) {
            sb.append(" ORDER BY ABS(net_amount) DESC,").append(userColumn).append(" ASC,type ASC");
            if (limitOffset > -1 && limitCount > -1) {
                sb.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
        }
        return sb.build();
    }

    private static int[] resolveUserIds(Connection connection, boolean usernameLookup, List<String> checkUsers) throws SQLException {
        if (usernameLookup || checkUsers == null || checkUsers.isEmpty() || checkUsers.contains("#global")) {
            return new int[0];
        }
        List<Integer> ids = new ArrayList<>(checkUsers.size());
        for (String checkUser : checkUsers) {
            if (!"#container".equals(checkUser)) {
                ids.add(UserStatement.findId(connection, checkUser));
            }
        }
        return toIntArray(ids);
    }

    private static int[] resolveExcludedUserIds(Connection connection, boolean usernameLookup, List<String> excludeUsers) throws SQLException {
        if (usernameLookup || excludeUsers == null || excludeUsers.isEmpty()) {
            return new int[0];
        }
        List<Integer> ids = new ArrayList<>(excludeUsers.size());
        for (String excludeTarget : excludeUsers) {
            int userId = UserStatement.findId(connection, excludeTarget);
            if (userId >= 0) {
                ids.add(userId);
            }
        }
        return toIntArray(ids);
    }

    private static Set<String> resolveUsernameUuids(Connection connection, List<String> users) throws SQLException {
        Set<String> result = new LinkedHashSet<>();
        if (users == null) {
            return result;
        }
        for (String name : users) {
            if ("#container".equals(name) || "#global".equals(name)) {
                continue;
            }
            String uuid = UserStatement.getUuid(connection, name);
            if (uuid != null && !uuid.isEmpty()) {
                result.add(uuid);
            }
        }
        return result;
    }

    private static int[] resolveActionIds(List<Integer> actionList, List<Integer> validActions) {
        if (actionList == null || actionList.isEmpty()) {
            return new int[0];
        }
        List<Integer> resolved = new ArrayList<>();
        for (Integer actionTarget : actionList) {
            if (!validActions.contains(actionTarget)) {
                continue;
            }
            int target = actionTarget.intValue();
            if (actionList.contains(LookupActions.ITEM) && !actionList.contains(LookupActions.CONTAINER)) {
                if (target == ItemTransactionActions.REMOVE && !actionList.contains(ItemTransactionActions.DROP)) {
                    target = ItemTransactionActions.DROP;
                }
                else if (target == ItemTransactionActions.ADD && !actionList.contains(ItemTransactionActions.PICKUP)) {
                    target = ItemTransactionActions.PICKUP;
                }
            }
            resolved.add(target);

            if (LookupActions.isInventoryLookup(actionList)) {
                if (target == ItemTransactionActions.REMOVE) {
                    resolved.add(ItemTransactionActions.PICKUP);
                    resolved.add(ItemTransactionActions.REMOVE_ENDER);
                    resolved.add(ItemTransactionActions.CREATE);
                    resolved.add(ItemTransactionActions.BUY);
                }
                if (target == ItemTransactionActions.ADD) {
                    resolved.add(ItemTransactionActions.DROP);
                    resolved.add(ItemTransactionActions.ADD_ENDER);
                    resolved.add(ItemTransactionActions.THROW);
                    resolved.add(ItemTransactionActions.SHOOT);
                    resolved.add(ItemTransactionActions.BREAK);
                    resolved.add(ItemTransactionActions.DESTROY);
                    resolved.add(ItemTransactionActions.SELL);
                }
            }
            else if (actionList.contains(LookupActions.ITEM) && !actionList.contains(LookupActions.CONTAINER)) {
                if (target == ItemTransactionActions.DROP) {
                    resolved.add(ItemTransactionActions.ADD_ENDER);
                    resolved.add(ItemTransactionActions.THROW);
                    resolved.add(ItemTransactionActions.SHOOT);
                }
                if (target == ItemTransactionActions.PICKUP) {
                    resolved.add(ItemTransactionActions.REMOVE_ENDER);
                }
            }
        }
        return toIntArray(resolved);
    }

    private static void addEntityTypeIds(List<Integer> target, EntityType type) {
        for (int id : EntityUtils.getEntityIds(type)) {
            addTypeId(target, id);
        }
    }

    private static void addMaterialTypeIds(List<Integer> target, Material material) {
        addTypeId(target, MaterialUtils.getBlockId(material.name(), false));
        int legacyId = BukkitAdapter.ADAPTER.getLegacyBlockId(material);
        if (legacyId > 0) {
            addTypeId(target, legacyId);
        }
    }

    private static void addTypeId(List<Integer> target, int id) {
        if (id >= 0) {
            target.add(id);
        }
    }

    private static int[] placedEntityTypeIdArray() {
        Set<Integer> ids = EntitySpawnTracking.getPlacedEntityTypeIds();
        if (ids.isEmpty()) {
            return new int[] { 0 };
        }
        int[] result = new int[ids.size()];
        int i = 0;
        for (Integer id : ids) {
            result[i++] = id.intValue();
        }
        return result;
    }

    private static int[] toIntArray(List<Integer> list) {
        if (list.isEmpty()) {
            return new int[0];
        }
        int[] result = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            result[i] = list.get(i).intValue();
        }
        return result;
    }

    private static long[] toLongArray(Collection<Long> values) {
        if (values == null || values.isEmpty()) {
            return new long[0];
        }
        long[] result = new long[values.size()];
        int i = 0;
        for (Long value : values) {
            result[i++] = value.longValue();
        }
        return result;
    }

    private static UUID[] uuidsToArray(Set<UUID> uuids) {
        if (uuids == null || uuids.isEmpty()) {
            return new UUID[0];
        }
        return uuids.toArray(new UUID[0]);
    }

    private static void appendMessageFiltersToBuilder(SqlBuilder sb, List<String> messageFilters, String table, DatabaseType type) {
        if (messageFilters == null || messageFilters.isEmpty()) {
            return;
        }
        List<String> included = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (String filter : messageFilters) {
            if (filter != null && filter.startsWith("-")) {
                excluded.add(filter.substring(1));
            }
            else if (filter != null) {
                included.add(filter);
            }
        }
        List<String> bindings = new ArrayList<>();
        String fragment = appendMessageFilters("", included, excluded, table, bindings, type);
        sb.append(fragment);
        for (String binding : bindings) {
            sb.addString(binding);
        }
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

    private static int[] unionIntArrays(int[] first, int[] second) {
        Set<Integer> merged = new LinkedHashSet<>(first.length + second.length);
        for (int v : first) {
            merged.add(v);
        }
        for (int v : second) {
            merged.add(v);
        }
        int[] result = new int[merged.size()];
        int i = 0;
        for (Integer v : merged) {
            result[i++] = v.intValue();
        }
        return result;
    }

    private static boolean isPluginChannelPlayer(CommandSender user) {
        if (user == null) {
            return false;
        }
        PluginChannelHandshakeListener listener = PluginChannelHandshakeListener.getInstance();
        return listener != null && listener.isPluginChannelPlayer(user);
    }

    private static DatabaseType activeDatabaseType() {
        return ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
    }

    private static int[] distinctInts(int[] values) {
        if (values == null || values.length <= 1) {
            return values == null ? new int[0] : values;
        }
        Set<Integer> seen = new LinkedHashSet<>(values.length);
        for (int v : values) {
            seen.add(v);
        }
        if (seen.size() == values.length) {
            return values;
        }
        int[] result = new int[seen.size()];
        int i = 0;
        for (Integer v : seen) {
            result[i++] = v.intValue();
        }
        return result;
    }

    /** Candidate identities are reusable across event-time windows; the arguments are retained for compatibility. */
    public static EntitySpawnCache newEntitySpawnCache(long resolveStartTime, long resolveEndTime) {
        return new EntitySpawnCache();
    }

    enum QueryMode {
        ROWS, COUNT, SUMMARY, SUMMARY_COUNT, SUMMARY_PAGE
    }

    private enum LateralKeyMode {
        NONE, USER, TYPE
    }

    private record LateralKeySpec(LateralKeyMode mode, String column, int[] values) {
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
        private ResolvedEntitySpawns result;
    }

    static final class QueryOptions {
        private final QueryMode mode;
        private final int limitOffset;
        private final int limitCount;
        private final boolean restrictWorld;
        private final boolean lookup;
        private final Integer entityContainerId;
        private final LookupRollbackState rollbackState;
        private final LookupCursor cursor;
        private final int cursorOffset;
        private final int explicitWorldId;
        private final EntitySpawnCache entitySpawnCache;
        private final RolledBackTimeBounds rolledBackTimeBounds;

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

    private record ResolvedEntitySpawns(boolean isResolved, int[] entitySpawnRowIds, long[] spawnBlockRowIds,
            long[] blockTimeHints) {
        static final ResolvedEntitySpawns UNRESOLVED = new ResolvedEntitySpawns(false, new int[0], new long[0], new long[0]);
        boolean hasEntitySpawns() { return entitySpawnRowIds.length > 0; }
        boolean hasSpawnBlocks() { return spawnBlockRowIds.length > 0; }
    }

    private record NamedCte(String name, BoundSql query) {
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

        LookupPlan(BoundSql primarySql, List<HydrationTableSpec> twoStepHydrationTables,
                boolean joinRollbackOuter, String resolvedMetaColumn) {
            this.primarySql = primarySql;
            this.twoStepHydrationTables = twoStepHydrationTables;
            this.joinRollbackOuter = joinRollbackOuter;
            this.resolvedMetaColumn = resolvedMetaColumn;
        }

        static LookupPlan singleStep(BoundSql sql) {
            return new LookupPlan(sql, null, false, null);
        }

        boolean isTwoStepHydration() {
            return twoStepHydrationTables != null && !twoStepHydrationTables.isEmpty();
        }
    }

    private static final class FilterContext {
        boolean needsCandidateCte;
        boolean summaryMultipleArms;
        final List<NamedCte> materializedCtes = new ArrayList<>(4);

        void addMaterializedCte(String name, BoundSql query) {
            materializedCtes.add(new NamedCte(name, query));
        }
        final TablePrefix prefix;
        final DatabaseType type;
        final boolean lookup;
        final boolean count;
        final int countLimit;
        final boolean summary;
        final boolean restrictWorld;
        final int locationWorldId;
        final Integer[] radius;
        final Integer[] sourceBounds;
        final Location location;
        final List<Integer> actionList;
        final EntityActionFilter entityActionFilter;
        final boolean standardActionLookup;
        final boolean inventoryQuery;
        final boolean validAction;
        final int[] resolvedActions;
        final int[] itemExcludeActions;
        final boolean usernameLookup;
        final boolean messageLookup;
        final boolean sessionLookup;
        final boolean signLookup;
        final boolean unsupportedLocation;
        final List<String> checkUuids;
        final boolean usernameCheckNonGlobal;
        final Set<String> includedUsernameUuids;
        final Set<String> excludedUsernameUuids;
        final int[] includedUserIds;
        final int[] excludedUserIds;
        final boolean hasExcludeUsersFilter;
        final boolean restrictTypes;
        final int[] includeBlockArr;
        final int[] includeEntityArr;
        final int[] excludeBlockArr;
        final int[] excludeEntityArr;
        final boolean hasExcludeMaterial;
        final boolean hasExcludeEntity;
        final long startTime;
        final long endTime;
        final LookupRollbackState rollbackState;
        final RolledBackTimeBounds rolledBackBounds;
        final Integer entityContainerId;
        final boolean entitySpawnLocation;
        final boolean entityContainerLocation;
        final boolean entityInteractionLocation;
        final boolean currentEntityRadius;
        final boolean crossWorldOnly;
        final UUID[] loadedCandidatesArr;
        final UUID[] loadedUuidsArr;
        final ResolvedEntitySpawns resolvedEntitySpawns;
        final List<String> messageFilters;
        final LookupCursor cursor;
        final boolean multiArmSplitBlock;
        final String blockIndexHint;

        FilterContext(TablePrefix prefix, DatabaseType type, boolean lookup, boolean count, int countLimit, boolean summary,
                boolean restrictWorld, int locationWorldId, Integer[] radius, Integer[] sourceBounds, Location location,
                List<Integer> actionList, EntityActionFilter entityActionFilter, boolean standardActionLookup,
                boolean inventoryQuery, boolean validAction, int[] resolvedActions, int[] itemExcludeActions,
                boolean usernameLookup, boolean messageLookup, boolean sessionLookup, boolean signLookup,
                boolean unsupportedLocation, List<String> checkUuids, boolean usernameCheckNonGlobal,
                Set<String> includedUsernameUuids, Set<String> excludedUsernameUuids,
                int[] includedUserIds, int[] excludedUserIds, boolean hasExcludeUsersFilter,
                boolean restrictTypes, int[] includeBlockArr, int[] includeEntityArr,
                int[] excludeBlockArr, int[] excludeEntityArr, boolean hasExcludeMaterial, boolean hasExcludeEntity,
                long startTime, long endTime, LookupRollbackState rollbackState, RolledBackTimeBounds rolledBackBounds,
                Integer entityContainerId, boolean entitySpawnLocation, boolean entityContainerLocation,
                boolean entityInteractionLocation, boolean currentEntityRadius, boolean crossWorldOnly,
                UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr, ResolvedEntitySpawns resolvedEntitySpawns,
                List<String> messageFilters, LookupCursor cursor, boolean multiArmSplitBlock, String blockIndexHint) {
            this.prefix = prefix;
            this.type = type;
            this.lookup = lookup;
            this.count = count;
            this.countLimit = countLimit;
            this.summary = summary;
            this.restrictWorld = restrictWorld;
            this.locationWorldId = locationWorldId;
            this.radius = radius;
            this.sourceBounds = sourceBounds;
            this.location = location;
            this.actionList = actionList;
            this.entityActionFilter = entityActionFilter;
            this.standardActionLookup = standardActionLookup;
            this.inventoryQuery = inventoryQuery;
            this.validAction = validAction;
            this.resolvedActions = resolvedActions;
            this.itemExcludeActions = itemExcludeActions;
            this.usernameLookup = usernameLookup;
            this.messageLookup = messageLookup;
            this.sessionLookup = sessionLookup;
            this.signLookup = signLookup;
            this.unsupportedLocation = unsupportedLocation;
            this.checkUuids = checkUuids;
            this.usernameCheckNonGlobal = usernameCheckNonGlobal;
            this.includedUsernameUuids = includedUsernameUuids;
            this.excludedUsernameUuids = excludedUsernameUuids;
            this.includedUserIds = includedUserIds;
            this.excludedUserIds = excludedUserIds;
            this.hasExcludeUsersFilter = hasExcludeUsersFilter;
            this.restrictTypes = restrictTypes;
            this.includeBlockArr = includeBlockArr;
            this.includeEntityArr = includeEntityArr;
            this.excludeBlockArr = excludeBlockArr;
            this.excludeEntityArr = excludeEntityArr;
            this.hasExcludeMaterial = hasExcludeMaterial;
            this.hasExcludeEntity = hasExcludeEntity;
            this.startTime = startTime;
            this.endTime = endTime;
            this.rollbackState = rollbackState;
            this.rolledBackBounds = rolledBackBounds;
            this.entityContainerId = entityContainerId;
            this.entitySpawnLocation = entitySpawnLocation;
            this.entityContainerLocation = entityContainerLocation;
            this.entityInteractionLocation = entityInteractionLocation;
            this.currentEntityRadius = currentEntityRadius;
            this.crossWorldOnly = crossWorldOnly;
            this.loadedCandidatesArr = loadedCandidatesArr;
            this.loadedUuidsArr = loadedUuidsArr;
            this.resolvedEntitySpawns = resolvedEntitySpawns;
            this.messageFilters = messageFilters;
            this.cursor = cursor;
            this.multiArmSplitBlock = multiArmSplitBlock;
            this.blockIndexHint = blockIndexHint;
        }
    }
}

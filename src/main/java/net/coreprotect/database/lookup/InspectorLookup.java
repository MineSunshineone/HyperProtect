package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.bukkit.command.CommandSender;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.model.lookup.InspectSessionStore.InspectSession;
import net.coreprotect.services.CoreProtectRuntime;

import top.minesunshineone.hyperprotect.lookup.PageTail;

public final class InspectorLookup {

    private static final String DEFAULT_NAMESPACE = "minecraft:";
    public static final String PG_DESCENDING_EVENT_ORDER = "time DESC, rowid DESC";
    public static final String PG_ASCENDING_EVENT_ORDER = "time ASC, rowid ASC";
    public static final long RECENT_PROBE_WINDOW_SECONDS = 86_400L;
    static final int MAX_COUNT_CACHE_ENTRIES = 512;
    static final long COUNT_CACHE_TTL_MILLIS = 5L * 60L * 1000L;

    public record CountResolution(long count, boolean lowerBound) {
    }

    public record PageCursor(long time, long rowId) {}

    static PageCursor resume(String name, long generation, String target, int page, int limit, DatabaseType type) {
        if (page <= 1 || !type.isPostgreSQL()) return null;
        var sessions = ConfigHandler.inspectSessionStore();
        InspectSession session = sessions.get(name);
        if (session == null || !sessions.isCurrentGeneration(generation)) return null;
        PageTail tail = session.tail();
        if (tail == null || tail.page() + 1 != page || tail.limit() != limit
                || tail.expiresAt() <= System.currentTimeMillis() || !tail.target().equals(target)) return null;
        return new PageCursor(tail.time(), tail.rowId());
    }

    static InspectSession withTail(InspectSession session, String target, PageCursor cursor) {
        if (cursor == null) return session;
        return session.withTail(new PageTail(target, session.page(), session.rowsPerPage(), cursor.time(), cursor.rowId(),
                System.currentTimeMillis() + COUNT_CACHE_TTL_MILLIS));
    }

    private static void appendSeek(LookupRaw.SqlBuilder query, PageCursor cursor, DatabaseType type) {
        if (cursor == null) return;
        query.append(" AND (");
        appendInspectorCursorPredicate(query, cursor, type);
        query.append(')');
    }

    @FunctionalInterface
    public interface CountSliceQueryBuilder {
        LookupRaw.BoundSql build(long minTimeInclusive, long maxTimeExclusive, int capLimit);
    }

    @FunctionalInterface
    public interface CursorCountSliceQueryBuilder {
        LookupRaw.BoundSql build(long minTimeInclusive, long maxTimeExclusive, int capLimit, PageCursor cursor);
    }

    @FunctionalInterface
    public interface CursorSliceCountExecutor {
        long countSlice(Lookup.TimeSlice slice, PageCursor cursor, int remainingCap, int timeoutSeconds) throws SQLException;
    }

    private InspectorLookup() {
    }

    public static String descendingEventOrder(DatabaseType type) {
        if (type != null && type.isPostgreSQL()) {
            return PG_DESCENDING_EVENT_ORDER;
        }
        return ConfigHandler.getDescendingEventOrder();
    }

    public static String normalizeOrder(String order, DatabaseType type) {
        if (type != null && type.isPostgreSQL()) {
            if (order == null || order.isBlank()) {
                return PG_DESCENDING_EVENT_ORDER;
            }
            String trimmed = order.trim();
            if ("rowid DESC".equalsIgnoreCase(trimmed)) {
                return PG_DESCENDING_EVENT_ORDER;
            }
            if ("rowid ASC".equalsIgnoreCase(trimmed)) {
                return PG_ASCENDING_EVENT_ORDER;
            }
            return trimmed;
        }
        return (order == null || order.isBlank()) ? ConfigHandler.getDescendingEventOrder() : order.trim();
    }

    static String resolveCommand(String command, CommandSender sender) {
        if (command != null && !command.isEmpty()) {
            return command;
        }
        if (sender.hasPermission("coreprotect.co")) {
            return "hp";
        }
        if (sender.hasPermission("coreprotect.core")) {
            return "core";
        }
        return sender.hasPermission("coreprotect.coreprotect") ? "coreprotect" : "hp";
    }

    static String displayTarget(String target) {
        return target.startsWith(DEFAULT_NAMESPACE) ? target.substring(DEFAULT_NAMESPACE.length()) : target;
    }

    static int totalPages(long count, int limit) {
        return count == 0L ? 0 : (int) Math.min(Integer.MAX_VALUE, 1L + (count - 1L) / Math.max(1, limit));
    }

    static int clampPage(int page) {
        return Math.max(1, page);
    }

    static int clampLimit(int limit) {
        return Math.max(1, Math.min(LookupRaw.MAX_PAGE_SIZE, limit));
    }

    public static boolean shouldProbeRecentWindow(DatabaseType type, int page, long existingMinTime, long nowSeconds) {
        return type != null && type.isPostgreSQL() && clampPage(page) >= 1
                && recentProbeStart(nowSeconds) > Math.max(0L, existingMinTime);
    }

    public static long recentProbeStart(long nowSeconds) {
        return Math.max(0L, nowSeconds - RECENT_PROBE_WINDOW_SECONDS);
    }

    public static boolean isLowerBoundCount(CountResolution resolution) {
        return resolution != null && resolution.lowerBound();
    }

    public static boolean isLowerBoundCount(long countedRows, boolean timedOut) {
        return timedOut || countedRows > LookupRaw.COUNT_CAP;
    }

    private static InspectorCountCache counts() {
        return CoreProtectRuntime.active().commandState().inspectorCounts();
    }

    public static void clearCountCache(String identity) {
        counts().forget(identity);
    }

    public static void clearCountCacheForTesting() {
        counts().clear();
    }

    public static void appendInspectorCursorPredicate(LookupRaw.SqlBuilder sb, PageCursor cursor, DatabaseType type) {
        if (cursor == null) {
            return;
        }
        if (type != null && type.isPostgreSQL()) {
            sb.append("time <= ? AND (time, rowid) < (?, ?)")
                    .addLong(cursor.time()).addLong(cursor.time()).addLong(cursor.rowId());
        }
        else {
            sb.append("(time < ? OR (time = ? AND rowid < ?))")
                    .addLong(cursor.time()).addLong(cursor.time()).addLong(cursor.rowId());
        }
    }

    /**
     * Builds the capped {@code COUNT(*)} pagination query against the base event table (never a {@code *_read} view,
     * never MySQL index hints on PostgreSQL).
     */
    public static LookupRaw.BoundSql buildCountSql(String baseTable, String index, LookupRaw.BoundSql where,
            TablePrefix prefix, DatabaseType type) {
        return buildCountSql(baseTable, index, where, LookupRaw.COUNT_CAP + 1, null, prefix, type);
    }

    public static LookupRaw.BoundSql buildCountSql(String baseTable, String index, LookupRaw.BoundSql where,
            int capLimit, TablePrefix prefix, DatabaseType type) {
        return buildCountSql(baseTable, index, where, capLimit, null, prefix, type);
    }

    public static LookupRaw.BoundSql buildCountSql(String baseTable, String index, LookupRaw.BoundSql where,
            int capLimit, PageCursor cursor, TablePrefix prefix, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String hint = isPg || index == null ? "" : index;
        int effectiveCap = Math.max(1, capLimit);
        LookupRaw.SqlBuilder countSql = new LookupRaw.SqlBuilder();
        countSql.append("SELECT COUNT(*) AS count FROM (SELECT 1 FROM ").append(table).append(' ').append(hint)
                .append("WHERE ").append(where);
        if (cursor != null) {
            countSql.append(" AND ");
            appendInspectorCursorPredicate(countSql, cursor, type);
        }
        countSql.append(" LIMIT ?) AS capped")
                .addInt(effectiveCap);
        return countSql.build();
    }

    /**
     * Builds a capped {@code COUNT(*)} query over a multi-arm {@code UNION ALL} (e.g., PostgreSQL
     * double-chest queries) with both per-arm and outer {@code LIMIT ?} so PostgreSQL short-circuits
     * immediately once the cap is reached without scanning the second arm unnecessarily.
     */
    public static LookupRaw.BoundSql buildUnionCountSql(String baseTable, LookupRaw.BoundSql[] armWheres,
            int capLimit, TablePrefix prefix, DatabaseType type) {
        return buildUnionCountSql(baseTable, armWheres, capLimit, null, prefix, type);
    }

    public static LookupRaw.BoundSql buildUnionCountSql(String baseTable, LookupRaw.BoundSql[] armWheres,
            int capLimit, PageCursor cursor, TablePrefix prefix, DatabaseType type) {
        String table = prefix.table(baseTable);
        int effectiveCap = Math.max(1, capLimit);
        LookupRaw.SqlBuilder countSql = new LookupRaw.SqlBuilder();
        countSql.append("SELECT COUNT(*) AS count FROM (SELECT 1 FROM (");
        for (int i = 0; i < armWheres.length; i++) {
            if (i > 0) {
                countSql.append(" UNION ALL ");
            }
            countSql.append("(SELECT 1 FROM ").append(table)
                    .append(" WHERE ").append(armWheres[i]);
            if (cursor != null) {
                countSql.append(" AND ");
                appendInspectorCursorPredicate(countSql, cursor, type);
            }
            countSql.append(" LIMIT ?)").addInt(effectiveCap);
        }
        countSql.append(") AS arms LIMIT ?) AS capped").addInt(effectiveCap);
        return countSql.build();
    }

    /**
     * Builds the PostgreSQL/TimescaleDB-optimal (and MySQL-compatible) inspector page query.
     *
     * <p>On PostgreSQL/TimescaleDB:
     * <ul>
     *   <li>Inner query always targets the base hypertable directly (no {@code *_read} view expansion across chunks)
     *       with {@code ORDER BY time DESC, rowid DESC LIMIT (limit + 1) OFFSET offset} so TimescaleDB
     *       {@code ChunkAppend} stops as soon as the page is satisfied.</li>
     *   <li>{@code item_meta_map} (when {@code resolveItemMeta == true}) and {@code rollback_state} joins are deferred
     *       to the outer query over only the {@code limit + 1} returned rows.</li>
     *   <li>Fetching {@code limit + 1} rows lets callers detect single-page / last-page / empty results without
     *       executing a redundant second {@code COUNT(*)} scan across all chunks.</li>
     * </ul>
     */
    public static PreparedPage buildPage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta,
                page, limit, -1, prefix, type);
    }

    public static PreparedPage buildPage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, int maxFetchRows, TablePrefix prefix, DatabaseType type) {
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta,
                page, limit, maxFetchRows, prefix, type, null);
    }

    static PreparedPage buildPage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, int maxFetchRows, TablePrefix prefix, DatabaseType type, PageCursor cursor) {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        int fetchLimit = maxFetchRows > 0 ? Math.min(safeLimit + 1, maxFetchRows) : safeLimit + 1;
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String hint = isPg || index == null ? "" : index;
        String effectiveOrder = normalizeOrder(order, type);

        LookupRaw.SqlBuilder innerSql = new LookupRaw.SqlBuilder();
        innerSql.append("SELECT ").append(columns).append(" FROM ").append(table).append(' ').append(hint)
                .append("WHERE ").append(where);
        appendSeek(innerSql, cursor, type);
        innerSql.append(" ORDER BY ").append(effectiveOrder)
                .append(" LIMIT ? OFFSET ?")
                .addInt(fetchLimit)
                .addLong(cursor == null ? offset : 0L);

        LookupRaw.BoundSql boundPage = innerSql.build();
        WrappedQuery wrapped = wrapPgDeferredJoins(boundPage, baseTable, effectiveOrder, includeRollbackStateJoin, resolveItemMeta, prefix, type);
        LookupRaw.BoundSql countQuery = buildCountSql(baseTable, index, where, prefix, type);
        return new PreparedPage(wrapped.query, countQuery, safePage, safeLimit, offset, end, wrapped.wrappedRollbackState, isPg);
    }

    public static PreparedPage buildUnionPage(String baseTable, LookupRaw.BoundSql[] armWheres,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        return buildUnionPage(baseTable, armWheres, columns, order, includeRollbackStateJoin, resolveItemMeta,
                page, limit, prefix, type, null);
    }

    static PreparedPage buildUnionPage(String baseTable, LookupRaw.BoundSql[] armWheres,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, TablePrefix prefix, DatabaseType type, PageCursor cursor) {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String effectiveOrder = normalizeOrder(order, type);
        long armLimit = (cursor == null ? offset : 0L) + safeLimit + 1L;

        LookupRaw.SqlBuilder unionSql = new LookupRaw.SqlBuilder();
        unionSql.append("SELECT * FROM (");
        for (int i = 0; i < armWheres.length; i++) {
            if (i > 0) {
                unionSql.append(" UNION ALL ");
            }
            unionSql.append("(SELECT ").append(columns).append(" FROM ").append(table)
                    .append(" WHERE ").append(armWheres[i]);
            appendSeek(unionSql, cursor, type);
            unionSql.append(" ORDER BY ").append(effectiveOrder)
                    .append(" LIMIT ?)").addLong(armLimit);
        }
        unionSql.append(") AS u ORDER BY ").append(effectiveOrder.replace("rowid", "id"))
                .append(" LIMIT ? OFFSET ?")
                .addInt(safeLimit + 1)
                .addLong(cursor == null ? offset : 0L);

        WrappedQuery wrapped = wrapPgDeferredJoins(unionSql.build(), baseTable, effectiveOrder, includeRollbackStateJoin, resolveItemMeta, prefix, type);

        LookupRaw.BoundSql countQuery = buildUnionCountSql(baseTable, armWheres, LookupRaw.COUNT_CAP + 1, prefix, type);
        return new PreparedPage(wrapped.query, countQuery, safePage, safeLimit, offset, end, wrapped.wrappedRollbackState, isPg);
    }

    private static WrappedQuery wrapPgDeferredJoins(LookupRaw.BoundSql boundPage, String baseTable,
            String effectiveOrder, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            TablePrefix prefix, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        if (!isPg) {
            return new WrappedQuery(boundPage, false);
        }
        short tableId = includeRollbackStateJoin && LookupRaw.useRollbackStateTable(type)
                ? LookupRaw.rollbackStateTableId(baseTable)
                : -1;
        boolean joinMeta = resolveItemMeta;
        boolean joinRollback = tableId >= 0;
        if (!joinMeta && !joinRollback) {
            return new WrappedQuery(boundPage, false);
        }
        LookupRaw.SqlBuilder wrapped = new LookupRaw.SqlBuilder();
        wrapped.append("SELECT q.*");
        if (joinMeta) {
            wrapped.append(", COALESCE(m.data, q.raw_metadata) AS metadata");
        }
        if (joinRollback) {
            wrapped.append(", COALESCE(rs.rolled_back, 0) AS effective_rolled_back");
        }
        wrapped.append(" FROM (").append(boundPage).append(") AS q");
        if (joinMeta) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("item_meta_map"))
                    .append(" m ON m.id = q.meta_id");
        }
        if (joinRollback) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("rollback_state"))
                    .append(" rs ON rs.table_id = ? AND rs.event_rowid = q.id")
                    .addShort(tableId);
        }
        wrapped.append(" ORDER BY ").append(qualifyOuterOrder(effectiveOrder));
        return new WrappedQuery(wrapped.build(), joinRollback);
    }

    record SlicePage<T>(List<T> rows, boolean hasMore) {
    }

    @FunctionalInterface
    interface DisjointSliceFetcher<T> {
        SlicePage<T> fetch(long minTime, long maxTimeExclusive, int remainingLimit) throws SQLException;
    }

    /**
     * C9: Accumulates page-1 ({@code offset == 0}) inspector rows across disjoint half-open
     * {@code [minTime, maxTimeExclusive)} time slices from newest to oldest without ever rescanning
     * or discarding already-hydrated hot rows. Exact because inspector ordering is strictly descending
     * by {@code (time, rowid)} and slice intervals partition {@code [minTimeFloor, +inf)} with no gaps
     * or overlaps.
     */
    static <T> SlicePage<T> fetchDisjointPageOne(long anchorTime, long minTimeFloor, int safeLimit,
            DisjointSliceFetcher<T> fetcher) throws SQLException {
        long[] starts = Lookup.steppedProbeStarts(anchorTime, minTimeFloor, false);
        List<T> collected = new java.util.ArrayList<>(safeLimit);
        long upperExclusive = 0L;
        for (long sliceStart : starts) {
            int remaining = safeLimit - collected.size();
            if (remaining == 0) {
                break; // Probe the entire remaining (older) range once below.
            }
            SlicePage<T> slice = fetcher.fetch(sliceStart, upperExclusive, remaining);
            appendSliceRows(collected, slice);
            if (slice != null && slice.hasMore) {
                return new SlicePage<>(collected, true);
            }
            upperExclusive = sliceStart;
        }
        return fetchFinalDisjointSlice(collected, minTimeFloor, upperExclusive, safeLimit - collected.size(), fetcher);
    }

    private static <T> void appendSliceRows(List<T> collected, SlicePage<T> slice) {
        if (slice != null && slice.rows != null && !slice.rows.isEmpty()) {
            collected.addAll(slice.rows);
        }
    }

    private static <T> boolean hasAnyRowsOrMore(SlicePage<T> slice) {
        if (slice == null) {
            return false;
        }
        return slice.hasMore || (slice.rows != null && !slice.rows.isEmpty());
    }

    private static <T> SlicePage<T> fetchFinalDisjointSlice(List<T> collected, long minTimeFloor,
            long upperExclusive, int remaining, DisjointSliceFetcher<T> fetcher) throws SQLException {
        if (remaining <= 0) {
            // Exactly safeLimit rows already collected from prior slices; probe final slice for 1 extra row
            // only to know whether more rows exist on page 2.
            SlicePage<T> probeMore = fetcher.fetch(minTimeFloor, upperExclusive, 1);
            return new SlicePage<>(collected, hasAnyRowsOrMore(probeMore));
        }
        SlicePage<T> tail = fetcher.fetch(minTimeFloor, upperExclusive, remaining);
        appendSliceRows(collected, tail);
        return new SlicePage<>(collected, tail != null && tail.hasMore);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, int page, int limit) {
        return preparePage(baseTable, index, where, columns, order, includeRollbackStateJoin, false, -1, page, limit);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta, int page, int limit) {
        return preparePage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta, -1, page, limit);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta, int maxFetchRows, int page, int limit) {
        TablePrefix prefix = TablePrefix.current();
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta, page, limit, maxFetchRows, prefix, type);
    }

    /**
     * Legacy compatibility entry point for callers without stepped slice builders or session caching.
     */
    public static long resolveTotalCount(Statement statement, PreparedPage pageQuery, int rowsRead, boolean hasMore) throws SQLException {
        CountResolution resolution = resolveTotalCount(statement, pageQuery, rowsRead, hasMore,
                null, null, System.currentTimeMillis() / 1000L, 0L, false,
                (minTime, maxTimeExclusive, capLimit) -> pageQuery.countQuery);
        return resolution.count();
    }

    /**
     * Resolves total row count and exact-vs-lowerBound status across all 5 {@code /co i} inspectors:
     * <ul>
     *   <li>Single-page / last-page / empty page 1: returns exact {@code offset + rowsRead} with zero count SQL.</li>
     *   <li>Page 2+ cache hit for the same {@code (player, targetKey)}: reuses Page-1 resolved count with zero SQL.</li>
     *   <li>PostgreSQL/TimescaleDB with {@code hasMore == true}: probes disjoint newest-first time slices
     *       ({@code 24h -> 7d -> 30d -> 180d -> full}) up to {@code COUNT_CAP + 1}, stopping immediately once
     *       {@code COUNT_CAP} is exceeded, guarded by a {@link QueryGuard#PAGINATION_COUNT_DEADLINE_MILLIS} safety timeout
     *       so adversarial queries fall back cleanly to {@code (pageFloor, lowerBound=true)} without stalling Page 1.</li>
     *   <li>Exact small results ({@code <= COUNT_CAP}) return {@code lowerBound = false} (no {@code +} badge).</li>
     * </ul>
     */
    public static CountResolution resolveTotalCount(Statement statement, PreparedPage pageQuery, int rowsRead, boolean hasMore,
            String cacheIdentity, String targetKey, long anchorSeconds, long existingMinTime,
            boolean allowSteppedSlicing, CountSliceQueryBuilder sliceQueryBuilder) throws SQLException {
        return resolveTotalCount(statement, pageQuery, rowsRead, hasMore, cacheIdentity, targetKey,
                anchorSeconds, existingMinTime, allowSteppedSlicing, null,
                sliceQueryBuilder != null
                        ? (minTime, maxTimeExclusive, capLimit, cursor) -> sliceQueryBuilder.build(minTime, maxTimeExclusive, capLimit)
                        : null);
    }

    public static CountResolution resolveTotalCount(Statement statement, PreparedPage pageQuery, int rowsRead, boolean hasMore,
            String cacheIdentity, String targetKey, long anchorSeconds, long existingMinTime,
            boolean allowSteppedSlicing, PageCursor lastRowCursor, CursorCountSliceQueryBuilder sliceQueryBuilder) throws SQLException {
        return resolveTotalCountWithCursorExecutor(pageQuery, rowsRead, hasMore, cacheIdentity, targetKey,
                anchorSeconds, existingMinTime, allowSteppedSlicing, QueryGuard.PAGINATION_COUNT_DEADLINE_MILLIS,
                lastRowCursor,
                (slice, cursor, remainingCap, timeoutSeconds) -> {
                    LookupRaw.BoundSql countSql = sliceQueryBuilder != null
                            ? sliceQueryBuilder.build(slice.startTime(), slice.endTime(), remainingCap, cursor)
                            : pageQuery.countQuery;
                    int effectiveTimeout = timeoutSeconds > 0 ? timeoutSeconds : QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS;
                    try (QueryGuard.Permit ignored = QueryGuard.acquire();
                            PreparedStatement countStmt = countSql.prepare(statement.getConnection(), effectiveTimeout);
                            ResultSet results = countStmt.executeQuery()) {
                        return results.next() ? results.getLong("count") : 0L;
                    }
                });
    }

    public static CountResolution resolveTotalCountWithExecutor(PreparedPage pageQuery, int rowsRead, boolean hasMore,
            String cacheIdentity, String targetKey, long anchorSeconds, long existingMinTime,
            boolean allowSteppedSlicing, long deadlineMillis, Lookup.SliceCountExecutor executor) throws SQLException {
        return resolveTotalCountWithCursorExecutor(pageQuery, rowsRead, hasMore, cacheIdentity, targetKey,
                anchorSeconds, existingMinTime, allowSteppedSlicing, deadlineMillis, null,
                (slice, cursor, remainingCap, timeoutSeconds) -> executor.countSlice(slice, remainingCap, timeoutSeconds));
    }

    public static CountResolution resolveTotalCountWithCursorExecutor(PreparedPage pageQuery, int rowsRead, boolean hasMore,
            String cacheIdentity, String targetKey, long anchorSeconds, long existingMinTime,
            boolean allowSteppedSlicing, long deadlineMillis, PageCursor lastRowCursor,
            CursorSliceCountExecutor executor) throws SQLException {
        // Capture one owner before any slow slice query; do not publish into a replacement runtime.
        return counts().resolve(pageQuery, rowsRead, hasMore, cacheIdentity, targetKey, anchorSeconds,
                existingMinTime, allowSteppedSlicing, deadlineMillis, lastRowCursor, executor);
    }

    private static String qualifyOuterOrder(String order) {
        return order.replace("rowid", "q.id").replace("time", "q.time");
    }

    static int readRolledBack(ResultSet results, PreparedPage pageQuery) throws SQLException {
        return pageQuery.wrappedRollbackState ? results.getInt("effective_rolled_back") : results.getInt("rolled_back");
    }

    private static final class WrappedQuery {
        private final LookupRaw.BoundSql query;
        private final boolean wrappedRollbackState;

        private WrappedQuery(LookupRaw.BoundSql query, boolean wrappedRollbackState) {
            this.query = query;
            this.wrappedRollbackState = wrappedRollbackState;
        }
    }

    public static final class PreparedPage {
        public final LookupRaw.BoundSql query;
        public final LookupRaw.BoundSql countQuery;
        public final int page;
        public final int limit;
        public final long offset;
        public final long end;
        public final boolean wrappedRollbackState;
        public final boolean postgres;

        private PreparedPage(LookupRaw.BoundSql query, LookupRaw.BoundSql countQuery, int page, int limit,
                long offset, long end, boolean wrappedRollbackState, boolean postgres) {
            this.query = query;
            this.countQuery = countQuery;
            this.page = page;
            this.limit = limit;
            this.offset = offset;
            this.end = end;
            this.wrappedRollbackState = wrappedRollbackState;
            this.postgres = postgres;
        }
    }
}

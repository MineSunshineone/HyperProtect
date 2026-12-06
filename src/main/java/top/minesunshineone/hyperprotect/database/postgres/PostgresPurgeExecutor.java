package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.model.action.LookupActions;

/**
 * Online PostgreSQL 17 and TimescaleDB purge executor.
 *
 * <ul>
 *   <li><b>TimescaleDB mode</b>: Executes {@code SELECT drop_chunks(table, older_than => cutoff)} online without
 *       pausing Consumer writes, and removes expired {@code co_rollback_state} rows in lockstep.</li>
 *   <li><b>Native PG 17 mode</b>: Discovers expired range partitions and executes
 *       {@code ALTER TABLE parent DETACH PARTITION child CONCURRENTLY} followed by {@code DROP TABLE child}.</li>
 *   <li><b>Active live-entity protection</b>: Before dropping a {@code block}, {@code entity_container}, or
 *       {@code entity_interaction} chunk/partition, checks for active {@code co_entity_spawn (removed = 0)}
 *       references in that time slice. If any live reference exists, preserves it safely using targeted batched
 *       {@code DELETE} excluding active rows instead of dropping the referenced slice.</li>
 *   <li><b>Scoped/filtered purges</b>: Executes batched {@code (time,rowid) ... LIMIT 10000} deletes to avoid long locks.</li>
 * </ul>
 */
public final class PostgresPurgeExecutor {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    public static final int DEFAULT_DELETE_BATCH_SIZE = 10_000;
    public static final List<String> MUTABLE_HEAP_TABLES = List.of("rollback_state", "entity_spawn", "entity", "skull");
    public static final List<String> DEDUP_GC_TABLES = List.of("item_meta_map", "skull_profile_map");
    /** Event tables nothing else points at: no {@code rollback_state} rows and no {@code entity_spawn} references. */
    public static final List<String> SIDECAR_FREE_TABLES = List.of("chat", "command", "session");

    private static final Pattern RANGE_BOUND_PATTERN = Pattern.compile(
            "FOR\\s+VALUES\\s+FROM\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)\\s+TO\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    public record PartitionRange(String partitionName, long fromInclusive, long toExclusive) {
    }

    public record TimescaleChunk(
            String chunkSchema,
            String chunkName,
            long fromInclusive,
            long toExclusive,
            boolean compressed) {
    }

    public record PurgeSummary(
            long chunksOrPartitionsDropped,
            long rowsDeleted,
            long rollbackStateRowsDeleted,
            long protectedSlicesWithTargetedDelete) {
    }

    @FunctionalInterface
    public interface CancellationCheck {
        void check() throws InterruptedException;
    }

    private PostgresPurgeExecutor() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Returns whether this purge filter qualifies for zero-downtime online chunk/partition dropping
     * (global time-based cutoff with no world/radius/material/entity-kill restriction).
     */
    public static boolean canRunOnline(PurgeFilter filter) {
        return filter != null && filter.purgesEntitiesByTime() && filter.startTime() <= 0L && filter.endTime() > 0L;
    }

    /**
     * Executes an online purge on PostgreSQL 17 or TimescaleDB without pausing Consumer writes.
     */
    public static PurgeSummary executeOnlinePurge(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            PurgeFilter filter,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(databaseType, "databaseType");
        Objects.requireNonNull(filter, "filter");
        if (!databaseType.isPostgreSQL()) {
            throw new IllegalArgumentException("PostgresPurgeExecutor requires PostgreSQL or TimescaleDB");
        }
        String p = PostgresSchema.validatePrefix(prefix);
        if (!canRunOnline(filter)) {
            throw new IllegalArgumentException("Partition drops require an unrestricted cutoff purge");
        }
        long cutoff = filter.endTime();

        long droppedSlices = 0L;
        long deletedRows = 0L;
        long protectedSlices = 0L;

        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            checkCancelled(cancellationCheck);
            String fullTable = p + table;
            String condition = buildEventTableDeleteCondition(filter, table, p, databaseType);
            if (databaseType.isTimescaleDB()) {
                List<TimescaleChunk> chunks = findTimescaleChunksBefore(connection, fullTable, cutoff);
                List<TimescaleChunk> targetedDeleteChunks = new ArrayList<>();
                for (TimescaleChunk chunk : chunks) {
                    checkCancelled(cancellationCheck);
                    if (chunk.toExclusive() <= cutoff) {
                        if (requiresActiveEntitySpawnCheck(table)
                                && hasActiveEntityReferencesInRange(connection, p, table, chunk.fromInclusive(), chunk.toExclusive())) {
                            protectedSlices++;
                            targetedDeleteChunks.add(chunk);
                        }
                        else {
                            droppedSlices += dropTimescaleChunk(connection, fullTable, chunk);
                        }
                    }
                    else if (chunk.fromInclusive() < cutoff) {
                        targetedDeleteChunks.add(chunk);
                    }
                }
                for (TimescaleChunk chunk : targetedDeleteChunks) {
                    checkCancelled(cancellationCheck);
                    long sliceFrom = Math.max(filter.startTime(), chunk.fromInclusive());
                    long sliceTo = Math.min(cutoff, chunk.toExclusive());
                    if (sliceFrom >= sliceTo || condition == null) {
                        continue;
                    }
                    String sliceCondition = boundConditionToTimeRange(condition, sliceFrom, sliceTo);
                    if (chunk.compressed() && !hasMatchingRows(connection, fullTable, sliceCondition)) {
                        continue;
                    }
                    deletedRows += deleteBatched(connection, fullTable, sliceCondition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
                }
            }
            else {
                List<PartitionRange> expired = findExpiredNativePartitions(connection, fullTable, cutoff);
                for (PartitionRange part : expired) {
                    checkCancelled(cancellationCheck);
                    if (requiresActiveEntitySpawnCheck(table)
                            && hasActiveEntityReferencesInRange(connection, p, table, part.fromInclusive(), part.toExclusive())) {
                        protectedSlices++;
                    }
                    else {
                        detachAndDropPartition(connection, fullTable, part.partitionName());
                        droppedSlices++;
                    }
                }
                // Drop only whole slices; finish the cutoff slice, default partition and retained
                // partitions through the parent. Correlated retention predicates name the parent.
                if (condition != null) {
                    deletedRows += deleteBatched(connection, fullTable, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
                }
            }
        }

        // Clean co_entity rows safely (excluding any row referenced by active co_entity_spawn)
        checkCancelled(cancellationCheck);
        String entityCondition = filter.deleteCondition("entity", p, databaseType);
        if (entityCondition != null) {
            deletedRows += deleteBatchedByRowId(connection, p + "entity", entityCondition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
        }

        // Clean co_skull rows older than cutoff
        checkCancelled(cancellationCheck);
        String skullCondition = filter.deleteCondition("skull", p, databaseType);
        if (skullCondition != null) {
            deletedRows += deleteBatchedByRowId(connection, p + "skull", skullCondition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
        }

        // Coordinate co_rollback_state cleanup with expired time cutoff
        checkCancelled(cancellationCheck);
        long rollbackStateDeleted = PostgresRollbackState.deleteAllBefore(connection, p, cutoff);

        return new PurgeSummary(droppedSlices, deletedRows, rollbackStateDeleted, protectedSlices);
    }

    /**
     * Drops whole TimescaleDB chunks or native partitions of {@code chat}, {@code command} or {@code session} that end
     * at or before {@code cutoff}; returns how many were dropped. Other tables are refused because a whole-slice drop
     * would orphan their {@code rollback_state} rows or break live-entity references. Native partitions detach
     * CONCURRENTLY only in auto-commit mode.
     */
    public static long dropExpiredSlices(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            String table,
            long cutoff,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        if (databaseType == null || !databaseType.isPostgreSQL()) {
            throw new IllegalArgumentException("PostgresPurgeExecutor requires PostgreSQL or TimescaleDB");
        }
        if (!SIDECAR_FREE_TABLES.contains(table)) {
            throw new IllegalArgumentException("Whole-slice drops are limited to " + SIDECAR_FREE_TABLES + ": " + table);
        }
        String fullTable = PostgresSchema.validatePrefix(prefix) + table;
        if (databaseType.isTimescaleDB()) {
            return dropTimescaleChunks(connection, fullTable, cutoff);
        }
        long dropped = 0L;
        for (PartitionRange part : findExpiredNativePartitions(connection, fullTable, cutoff)) {
            checkCancelled(cancellationCheck);
            detachAndDropPartition(connection, fullTable, part.partitionName());
            dropped++;
        }
        return dropped;
    }

    /**
     * Executes a scoped/filtered purge on PostgreSQL using batched {@code (time,rowid) ... LIMIT 10000} deletes,
     * batched kill-entity cleanup, and per-table {@code rollback_state} orphan cleanup.
     */
    public static long executeScopedPurge(
            Connection connection,
            String prefix,
            PurgeFilter filter,
            List<String> tables,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(filter, "filter");
        String p = PostgresSchema.validatePrefix(prefix);
        long totalRemoved = 0L;

        for (String table : tables) {
            checkCancelled(cancellationCheck);
            String condition = buildEventTableDeleteCondition(filter, table, p, DatabaseType.POSTGRESQL);
            if (condition == null) {
                continue;
            }
            if (table.equals("block") && filter.removesKills() && !filter.purgesEntitiesByTime()) {
                String entityKillWhere = filter.purgedKillEntityWhereCondition(DatabaseType.POSTGRESQL, p);
                totalRemoved += deleteBatchedByRowId(connection, p + "entity", entityKillWhere, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
            }
            if ("entity".equals(table) || "skull".equals(table)) {
                totalRemoved += deleteBatchedByRowId(connection, p + table, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
            }
            else {
                totalRemoved += deleteBatched(connection, p + table, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
            }
            if (PostgresRollbackState.isRollbackTrackedTable(table)) {
                checkCancelled(cancellationCheck);
                totalRemoved += PostgresRollbackState.deleteOrphanedInRange(
                        connection, p, table, filter.startTime(), filter.endTime());
            }
        }
        return totalRemoved;
    }

    /**
     * Batched PostgreSQL {@code DELETE} using the logical {@code (time,rowid)} key sub-selection to prevent long locks and WAL spikes.
     */
    public static long deleteBatched(
            Connection connection,
            String fullTable,
            String whereClause,
            int batchSize,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        int limit = Math.max(1, batchSize);
        String sql = "DELETE FROM " + fullTable + " WHERE (time, rowid) IN (SELECT time, rowid FROM " + fullTable
                + " WHERE " + whereClause + " LIMIT " + limit + ")";
        long total = 0L;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (;;) {
                checkCancelled(cancellationCheck);
                int affected = ps.executeUpdate();
                total += affected;
                if (affected < limit) {
                    break;
                }
            }
        }
        return total;
    }

    /**
     * Batched PostgreSQL {@code DELETE} using the single-column {@code rowid} primary key for non-partitioned heap tables
     * ({@code entity}, {@code skull}, {@code entity_spawn}).
     */
    public static long deleteBatchedByRowId(
            Connection connection,
            String fullTable,
            String whereClause,
            int batchSize,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        return deleteBatchedByKey(connection, fullTable, "rowid", whereClause, batchSize, cancellationCheck);
    }

    static long deleteBatchedByKey(
            Connection connection,
            String fullTable,
            String keyColumn,
            String whereClause,
            int batchSize,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        int limit = Math.max(1, batchSize);
        String sql = "DELETE FROM " + fullTable + " WHERE " + keyColumn + " IN (SELECT " + keyColumn + " FROM " + fullTable
                + " WHERE " + whereClause + " LIMIT " + limit + ")";
        long total = 0L;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (;;) {
                checkCancelled(cancellationCheck);
                int affected = ps.executeUpdate();
                total += affected;
                if (affected < limit) {
                    break;
                }
            }
        }
        return total;
    }

    /**
     * Batched orphan sweep of {@code <prefix>entity} rows inside the purge time range that have no matching kill row
     * in {@code <prefix>block} and no active {@code <prefix>entity_spawn} reference (for {@code #optimize}).
     */
    public static long sweepOrphanedEntities(
            Connection connection,
            String prefix,
            PurgeFilter filter,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(filter, "filter");
        String p = PostgresSchema.validatePrefix(prefix);
        String entityTable = p + "entity";
        String where = "time < " + filter.endTime() + " AND time >= " + filter.startTime()
                + " AND NOT EXISTS (SELECT 1 FROM " + p + "block b WHERE b.time = " + entityTable + ".time"
                + " AND b.action = " + LookupActions.ENTITY_KILL + " AND b.type <> 0 AND b.data = " + entityTable + ".rowid)"
                + " AND NOT EXISTS (SELECT 1 FROM " + p + "entity_spawn es WHERE es.removed = 0"
                + " AND es.kill_rowid IS NOT NULL AND es.kill_rowid = " + entityTable + ".rowid)";
        return deleteBatchedByRowId(connection, entityTable, where, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
    }

    /**
     * Batched orphan GC for {@code <prefix>skull_profile_map} and {@code <prefix>item_meta_map}.
     * Must only be invoked while Consumer writes are paused so in-memory {@link DeduplicationStore} caches can be
     * cleared safely without racing concurrent {@code WriteDictionary} inserts.
     */
    public static long gcOrphanedDedupMaps(Connection connection, String prefix, CancellationCheck cancellationCheck)
            throws SQLException, InterruptedException {
        return gcOrphanedDedupMaps(connection, prefix, cancellationCheck, Database.deduplicationStore()::clearCaches);
    }

    static long gcOrphanedDedupMaps(
            Connection connection,
            String prefix,
            CancellationCheck cancellationCheck,
            Runnable clearDictionaryCaches) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        String p = PostgresSchema.validatePrefix(prefix);
        Objects.requireNonNull(clearDictionaryCaches, "clearDictionaryCaches");
        try {
            long removed = 0L;

            checkCancelled(cancellationCheck);
            String skullMapTable = p + "skull_profile_map";
            String skullOrphanWhere = "NOT EXISTS (SELECT 1 FROM " + p + "skull s WHERE s.profile_id = " + skullMapTable + ".id)";
            removed += deleteBatchedByKey(connection, skullMapTable, "id", skullOrphanWhere, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);

            checkCancelled(cancellationCheck);
            String itemMapTable = p + "item_meta_map";
            String itemOrphanWhere = "NOT EXISTS (SELECT 1 FROM " + p + "block b WHERE b.meta_id = " + itemMapTable + ".id)"
                    + " AND NOT EXISTS (SELECT 1 FROM " + p + "container c WHERE c.meta_id = " + itemMapTable + ".id)"
                    + " AND NOT EXISTS (SELECT 1 FROM " + p + "item i WHERE i.meta_id = " + itemMapTable + ".id)"
                    + " AND NOT EXISTS (SELECT 1 FROM " + p + "entity_container ec WHERE ec.meta_id = " + itemMapTable + ".id)";
            removed += deleteBatchedByKey(connection, itemMapTable, "id", itemOrphanWhere, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);

            return removed;
        }
        finally {
            // Earlier batches may have committed even if a later DELETE fails or is cancelled.
            clearDictionaryCaches.run();
        }
    }

    /**
     * Runs {@code VACUUM ANALYZE} on mutable PostgreSQL heap tables ({@code rollback_state}, {@code entity_spawn},
     * {@code entity}, {@code skull}, plus deduplication maps when {@code includeDedupTables} is true).
     * Falls back to {@code ANALYZE} if the connection is inside an explicit transaction block.
     */
    public static void vacuumAnalyzeMutableTables(
            Connection connection,
            String prefix,
            boolean includeDedupTables,
            CancellationCheck cancellationCheck,
            Runnable renewLock) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        String p = PostgresSchema.validatePrefix(prefix);
        List<String> targets = new ArrayList<>(MUTABLE_HEAP_TABLES);
        if (includeDedupTables) {
            targets.addAll(DEDUP_GC_TABLES);
        }
        boolean canVacuum = connection.getAutoCommit();
        if (!canVacuum) {
            LOGGER.warning("Skipping VACUUM on PostgreSQL mutable tables because connection is inside a transaction; running ANALYZE instead.");
        }
        String commandPrefix = canVacuum ? "VACUUM ANALYZE " : "ANALYZE ";
        try (Statement stmt = connection.createStatement()) {
            for (String table : targets) {
                checkCancelled(cancellationCheck);
                String safeFullTable = PostgresSchema.validatePrefix(p + table);
                stmt.execute(commandPrefix + safeFullTable);
                if (renewLock != null) {
                    renewLock.run();
                }
            }
        }
    }

    private static String buildEventTableDeleteCondition(PurgeFilter filter, String table, String p, DatabaseType databaseType) {
        String condition = filter.deleteCondition(table, p, databaseType);
        if (condition == null) {
            return null;
        }
        if ("entity_container".equals(table) || "entity_interaction".equals(table)) {
            condition += " AND NOT EXISTS (SELECT 1 FROM " + p + "entity_spawn es WHERE es.removed = 0"
                    + " AND es.rowid = " + p + table + ".entity_spawn_rowid)";
        }
        return condition;
    }

    static String boundConditionToTimeRange(String condition, long fromInclusive, long toExclusive) {
        return "time >= " + fromInclusive + " AND time < " + toExclusive + " AND (" + condition + ")";
    }

    static List<TimescaleChunk> findTimescaleChunksBefore(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        List<TimescaleChunk> chunks = new ArrayList<>();
        String sql = "SELECT chunk_schema, chunk_name, range_start_integer, range_end_integer, COALESCE(is_compressed, false) "
                + "FROM timescaledb_information.chunks "
                + "WHERE hypertable_schema = current_schema() "
                + "AND hypertable_name = ? "
                + "AND range_start_integer IS NOT NULL "
                + "AND range_end_integer IS NOT NULL "
                + "AND range_start_integer < ? "
                + "ORDER BY range_start_integer ASC";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, fullTable.toLowerCase(Locale.ROOT));
            ps.setLong(2, cutoffEpochSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    chunks.add(new TimescaleChunk(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getLong(3),
                            rs.getLong(4),
                            rs.getBoolean(5)));
                }
            }
        }
        return chunks;
    }

    static long dropTimescaleChunk(Connection connection, String fullTable, TimescaleChunk chunk) throws SQLException {
        long dropped = 0L;
        if (chunk.fromInclusive() > Long.MIN_VALUE) {
            try (PreparedStatement ps = connection.prepareStatement("SELECT drop_chunks(?, older_than => ?, newer_than => ?)")) {
                ps.setString(1, fullTable);
                ps.setLong(2, chunk.toExclusive());
                ps.setLong(3, chunk.fromInclusive() - 1L);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs != null && rs.next()) {
                        dropped++;
                    }
                }
            }
        }
        else {
            dropped = dropTimescaleChunks(connection, fullTable, chunk.toExclusive());
        }
        return dropped;
    }

    static boolean hasMatchingRows(Connection connection, String fullTable, String whereClause) throws SQLException {
        String sql = "SELECT 1 FROM " + fullTable + " WHERE " + whereClause + " LIMIT 1";
        try (PreparedStatement ps = connection.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            return rs != null && rs.next();
        }
    }

    static long dropTimescaleChunks(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        long dropped = 0L;
        try (PreparedStatement ps = connection.prepareStatement("SELECT drop_chunks(?::regclass, older_than => ?::bigint)")) {
            ps.setString(1, fullTable);
            ps.setLong(2, cutoffEpochSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    dropped++;
                }
            }
        }
        return dropped;
    }

    /** Lists range partitions of {@code fullTable} whose upper bound is at or before the cutoff. */
    public static List<PartitionRange> findExpiredNativePartitions(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        List<PartitionRange> expired = new ArrayList<>();
        String sql = "SELECT child.relname, pg_get_expr(child.relpartbound, child.oid) AS bound_expr "
                + "FROM pg_inherits inh "
                + "JOIN pg_class parent ON inh.inhparent = parent.oid "
                + "JOIN pg_class child ON inh.inhrelid = child.oid "
                + "WHERE parent.oid = to_regclass(?) AND child.relnamespace = parent.relnamespace";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, fullTable);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    String childName = rs.getString(1);
                    String boundExpr = rs.getString(2);
                    PartitionRange parsed = parsePartitionRangeBounds(childName, boundExpr);
                    if (parsed != null && parsed.toExclusive() <= cutoffEpochSeconds) {
                        expired.add(parsed);
                    }
                }
            }
        }
        return expired;
    }

    /**
     * Parses PostgreSQL {@code pg_get_expr(relpartbound, oid)} output such as
     * {@code FOR VALUES FROM ('1700000000') TO ('1700043200')}. Returns {@code null} for DEFAULT or non-range partitions.
     */
    public static PartitionRange parsePartitionRangeBounds(String partitionName, String boundExpr) {
        if (partitionName == null || boundExpr == null) {
            return null;
        }
        Matcher matcher = RANGE_BOUND_PATTERN.matcher(boundExpr);
        if (!matcher.find()) {
            return null;
        }
        try {
            long from = Long.parseLong(matcher.group(1));
            long to = Long.parseLong(matcher.group(2));
            return new PartitionRange(partitionName, from, to);
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    static void detachAndDropPartition(Connection connection, String parentTable, String childPartition) throws SQLException {
        String safeParent = PostgresSchema.validatePrefix(parentTable);
        String safeChild = PostgresSchema.validatePrefix(childPartition);
        try (Statement stmt = connection.createStatement()) {
            try {
                stmt.execute("ALTER TABLE " + safeParent + " DETACH PARTITION " + safeChild
                        + (connection.getAutoCommit() ? " CONCURRENTLY" : ""));
            }
            catch (SQLException concurrentlyFailure) {
                if (!connection.getAutoCommit()) {
                    throw concurrentlyFailure;
                }
                LOGGER.warning("DETACH PARTITION CONCURRENTLY failed on " + safeChild
                        + " (" + concurrentlyFailure.getMessage() + "); retrying standard DETACH PARTITION.");
                stmt.execute("ALTER TABLE " + safeParent + " DETACH PARTITION " + safeChild);
            }
            stmt.execute("DROP TABLE IF EXISTS " + safeChild);
        }
    }

    static boolean requiresActiveEntitySpawnCheck(String table) {
        return "block".equals(table) || "entity_container".equals(table) || "entity_interaction".equals(table);
    }

    static boolean hasActiveEntityReferencesBefore(Connection connection, String prefix, String table, long cutoffExclusive) throws SQLException {
        return hasActiveEntityReferencesInRange(connection, prefix, table, Long.MIN_VALUE, cutoffExclusive);
    }

    static boolean hasActiveEntityReferencesInRange(Connection connection, String prefix, String table, long fromInclusive, long toExclusive) throws SQLException {
        if ("block".equals(table)) {
            String sql = "SELECT 1 FROM ("
                    + "(SELECT 1 FROM " + prefix + "block b "
                    + "WHERE b.time >= ? AND b.time < ? "
                    + "AND EXISTS (SELECT 1 FROM " + prefix + "entity_spawn es WHERE es.removed = 0 "
                    + "AND es.block_rowid IS NOT NULL AND es.block_rowid = b.rowid) LIMIT 1) "
                    + "UNION ALL "
                    + "(SELECT 1 FROM " + prefix + "block b "
                    + "WHERE b.time >= ? AND b.time < ? "
                    + "AND b.action = " + LookupActions.ENTITY_KILL + " AND b.type <> 0 "
                    + "AND EXISTS (SELECT 1 FROM " + prefix + "entity_spawn es WHERE es.removed = 0 "
                    + "AND es.kill_rowid IS NOT NULL AND es.kill_rowid = b.data) LIMIT 1)"
                    + ") active_ref LIMIT 1";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, fromInclusive);
                ps.setLong(2, toExclusive);
                ps.setLong(3, fromInclusive);
                ps.setLong(4, toExclusive);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs != null && rs.next();
                }
            }
        }
        if ("entity_container".equals(table) || "entity_interaction".equals(table)) {
            String sql = "SELECT 1 FROM " + prefix + table + " t "
                    + "JOIN " + prefix + "entity_spawn es ON es.rowid = t.entity_spawn_rowid "
                    + "WHERE t.time >= ? AND t.time < ? AND es.removed = 0 LIMIT 1";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, fromInclusive);
                ps.setLong(2, toExclusive);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs != null && rs.next();
                }
            }
        }
        return false;
    }

    private static void checkCancelled(CancellationCheck check) throws InterruptedException {
        if (check != null) {
            check.check();
        }
    }
}

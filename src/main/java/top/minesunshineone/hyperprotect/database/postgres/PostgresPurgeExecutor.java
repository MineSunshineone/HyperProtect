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

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.model.action.LookupActions;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/**
 * Online PostgreSQL 17 and TimescaleDB purge executor.
 *
 * <ul>
 *   <li><b>TimescaleDB mode</b>: Executes {@code SELECT drop_chunks(table, older_than => cutoff)} online without
 *       pausing Consumer writes, and removes expired {@code co_rollback_state} rows in lockstep.</li>
 *   <li><b>Native PG 17 mode</b>: Discovers expired range partitions and executes
 *       {@code DETACH PARTITION} followed by {@code DROP TABLE}. Protected slices use transactional detach.</li>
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

    private static final Pattern RANGE_BOUND_PATTERN = Pattern.compile(
            "FOR\\s+VALUES\\s+FROM\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)\\s+TO\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFE_PG_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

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

    record ActiveEntitySpawnPresence(boolean hasAnyActive, boolean hasActiveBlockRef, boolean hasActiveKillRef) {
        static final ActiveEntitySpawnPresence ALL = new ActiveEntitySpawnPresence(true, true, true);
        static final ActiveEntitySpawnPresence NONE = new ActiveEntitySpawnPresence(false, false, false);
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

    private static final class OnlinePurgeCounters {
        long droppedSlices;
        long deletedRows;
        long protectedSlices;
    }

    /**
     * Executes an online purge without pausing the Consumer. Tracking writers can wait during a protected slice or batch.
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
        TimescaleVersionProfile tsProfile = databaseType.isTimescaleDB()
                ? DatabaseCatalogProbe.requireTimescaleProfile(connection)
                : null;
        OnlinePurgeCounters counters = new OnlinePurgeCounters();

        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            checkCancelled(cancellationCheck);
            String fullTable = p + table;
            String condition = buildEventTableDeleteCondition(filter, table, p, databaseType);
            if (databaseType.isTimescaleDB()) {
                List<TimescaleChunk> targeted = dropOrQueueTimescaleChunks(
                        connection, p, table, fullTable, cutoff, tsProfile, cancellationCheck, counters);
                deleteTargetedTimescaleChunks(
                        connection, p, table, fullTable, filter, condition, targeted, tsProfile, cancellationCheck, counters);
            }
            else {
                purgeNativeEventTable(connection, p, table, fullTable, filter, condition, cancellationCheck, counters);
            }
        }

        // Clean co_entity rows safely (excluding any row referenced by active co_entity_spawn)
        counters.deletedRows += deleteOptionalHeapRows(connection, p, "entity", filter, databaseType, cancellationCheck);

        // Clean co_skull rows older than cutoff
        counters.deletedRows += deleteOptionalHeapRows(connection, p, "skull", filter, databaseType, cancellationCheck);

        // Coordinate co_rollback_state cleanup with expired time cutoff
        checkCancelled(cancellationCheck);
        long rollbackStateDeleted = PostgresRollbackState.deleteAllBefore(connection, p, cutoff);

        return new PurgeSummary(counters.droppedSlices, counters.deletedRows, rollbackStateDeleted, counters.protectedSlices);
    }

    private static List<TimescaleChunk> dropOrQueueTimescaleChunks(
            Connection connection,
            String p,
            String table,
            String fullTable,
            long cutoff,
            TimescaleVersionProfile tsProfile,
            CancellationCheck cancellationCheck,
            OnlinePurgeCounters counters) throws SQLException, InterruptedException {
        List<TimescaleChunk> chunks = findTimescaleChunksBefore(connection, fullTable, cutoff);
        List<TimescaleChunk> targetedDeleteChunks = new ArrayList<>();
        for (TimescaleChunk chunk : chunks) {
            checkCancelled(cancellationCheck);
            if (chunk.toExclusive() <= cutoff) {
                String quotedChunk = quoteIdentifier(chunk.chunkSchema()) + "." + quoteIdentifier(chunk.chunkName());
                long dropped = dropIfUnreferenced(connection, p, table, quotedChunk,
                        chunk.fromInclusive(), chunk.toExclusive(),
                        () -> dropTimescaleChunk(connection, fullTable, chunk, tsProfile));
                if (dropped < 0) {
                    counters.protectedSlices++;
                    targetedDeleteChunks.add(chunk);
                }
                else {
                    counters.droppedSlices += dropped;
                }
            }
            else if (chunk.fromInclusive() < cutoff) {
                targetedDeleteChunks.add(chunk);
            }
        }
        return targetedDeleteChunks;
    }

    private static void deleteTargetedTimescaleChunks(
            Connection connection,
            String p,
            String table,
            String fullTable,
            PurgeFilter filter,
            String condition,
            List<TimescaleChunk> targetedDeleteChunks,
            TimescaleVersionProfile tsProfile,
            CancellationCheck cancellationCheck,
            OnlinePurgeCounters counters) throws SQLException, InterruptedException {
        long cutoff = filter.endTime();
        String trackingTable = requiresActiveEntitySpawnCheck(table) ? p + "entity_spawn" : null;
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
            long chunkDeleted = deleteBatched(connection, fullTable, sliceCondition, sliceFrom, sliceTo,
                    DEFAULT_DELETE_BATCH_SIZE, cancellationCheck, trackingTable);
            counters.deletedRows += chunkDeleted;
            if (chunk.compressed() && chunkDeleted > 0L) {
                recompressTimescaleChunkQuietly(connection, chunk, tsProfile);
            }
        }
    }

    private static void purgeNativeEventTable(
            Connection connection,
            String p,
            String table,
            String fullTable,
            PurgeFilter filter,
            String condition,
            CancellationCheck cancellationCheck,
            OnlinePurgeCounters counters) throws SQLException, InterruptedException {
        long cutoff = filter.endTime();
        List<PartitionRange> expired = findExpiredNativePartitions(connection, fullTable, cutoff);
        for (PartitionRange part : expired) {
            checkCancelled(cancellationCheck);
            String quotedPart = tryQuoteNativePartition(part.partitionName());
            if (quotedPart == null) {
                continue;
            }
            long dropped = dropIfUnreferenced(connection, p, table, quotedPart,
                    part.fromInclusive(), part.toExclusive(), () -> {
                        detachAndDropPartition(connection, fullTable, part.partitionName());
                        return 1L;
                    });
            if (dropped < 0) {
                counters.protectedSlices++;
            }
            else {
                counters.droppedSlices += dropped;
            }
        }
        // Drop only whole slices; finish the cutoff slice, default partition and retained
        // partitions through the parent. Correlated retention predicates name the parent.
        if (condition != null) {
            String trackingTable = requiresActiveEntitySpawnCheck(table) ? p + "entity_spawn" : null;
            counters.deletedRows += deleteBatched(connection, fullTable, condition, filter.startTime(), cutoff,
                    DEFAULT_DELETE_BATCH_SIZE, cancellationCheck, trackingTable);
        }
    }

    private static String tryQuoteNativePartition(String partitionName) {
        try {
            return PostgresSchema.quotePartitionIdentifier(partitionName);
        }
        catch (IllegalArgumentException invalidPart) {
            LOGGER.warning("Skipping expired native partition with unsupported SQL identifier: " + partitionName);
            return null;
        }
    }

    private static long deleteOptionalHeapRows(
            Connection connection,
            String p,
            String table,
            PurgeFilter filter,
            DatabaseType databaseType,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        checkCancelled(cancellationCheck);
        String condition = filter.deleteCondition(table, p, databaseType);
        if (condition == null) {
            return 0L;
        }
        return deleteBatchedByRowId(connection, p + table, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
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
        return executeScopedPurge(connection, DatabaseType.POSTGRESQL, prefix, filter, tables, cancellationCheck);
    }

    public static long executeScopedPurge(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            PurgeFilter filter,
            List<String> tables,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(filter, "filter");
        DatabaseType resolvedType = (databaseType != null && databaseType.isPostgreSQL()) ? databaseType : DatabaseType.POSTGRESQL;
        String p = PostgresSchema.validatePrefix(prefix);
        long totalRemoved = 0L;

        for (String table : tables) {
            checkCancelled(cancellationCheck);
            String condition = buildEventTableDeleteCondition(filter, table, p, resolvedType);
            if (condition == null) {
                continue;
            }
            if (table.equals("block") && filter.removesKills() && !filter.purgesEntitiesByTime()) {
                String entityKillWhere = filter.purgedKillEntityWhereCondition(resolvedType, p);
                totalRemoved += deleteBatchedByRowId(connection, p + "entity", entityKillWhere, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
            }
            if ("entity".equals(table) || "skull".equals(table)) {
                totalRemoved += deleteBatchedByRowId(connection, p + table, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
            }
            else {
                // The parent DELETE doesn't identify which chunks changed. Let the compression
                // policy handle them rather than locking every cold chunk in the time window.
                totalRemoved += deleteBatched(connection, p + table, condition, filter.startTime(), filter.endTime(), DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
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
        return deleteBatched(connection, fullTable, whereClause, 0L, 0L, batchSize, cancellationCheck);
    }

    /**
     * Batched PostgreSQL {@code DELETE} with explicit outer {@code time} bounds so PG17 declarative
     * partition pruning and TimescaleDB chunk exclusion prune the outer {@code DELETE} target statically.
     */
    public static long deleteBatched(
            Connection connection,
            String fullTable,
            String whereClause,
            long timeStartInclusive,
            long timeEndExclusive,
            int batchSize,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        return deleteBatched(connection, fullTable, whereClause, timeStartInclusive, timeEndExclusive, batchSize, cancellationCheck, null);
    }

    private static long deleteBatched(Connection connection, String fullTable, String whereClause, long timeStartInclusive,
            long timeEndExclusive, int batchSize, CancellationCheck cancellationCheck, String trackingTable) throws SQLException, InterruptedException {
        int limit = Math.max(1, batchSize);
        String outerTimeBound = buildOuterTimeBounds(timeStartInclusive, timeEndExclusive);
        String sql = "DELETE FROM " + fullTable + " WHERE "
                + (outerTimeBound.isEmpty() ? "" : outerTimeBound + " AND ")
                + "(time, rowid) IN (SELECT time, rowid FROM " + fullTable
                + " WHERE " + whereClause + " LIMIT " + limit + ")";
        long total = 0L;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (;;) {
                checkCancelled(cancellationCheck);
                int affected = trackingTable == null ? ps.executeUpdate()
                        : withReferenceLock(connection, trackingTable, null, ps::executeUpdate);
                total += affected;
                if (affected < limit) {
                    break;
                }
            }
        }
        return total;
    }

    static String buildOuterTimeBounds(long timeStartInclusive, long timeEndExclusive) {
        if (timeStartInclusive > 0L && timeEndExclusive > 0L) {
            return "time >= " + timeStartInclusive + " AND time < " + timeEndExclusive;
        }
        if (timeEndExclusive > 0L) {
            return "time < " + timeEndExclusive;
        }
        if (timeStartInclusive > 0L) {
            return "time >= " + timeStartInclusive;
        }
        return "";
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
                + " AND NOT EXISTS (SELECT 1 FROM " + p + "block b WHERE b.time >= " + filter.startTime()
                + " AND b.time < " + filter.endTime()
                + " AND b.time = " + entityTable + ".time"
                + " AND b.action = " + LookupActions.ENTITY_KILL + " AND b.type <> 0 AND b.data = " + entityTable + ".rowid)"
                + " AND NOT EXISTS (SELECT 1 FROM " + p + "entity_spawn es WHERE es.removed = 0"
                + " AND es.kill_rowid IS NOT NULL AND es.kill_rowid = " + entityTable + ".rowid)";
        return deleteBatchedByRowId(connection, entityTable, where, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
    }

    /**
     * Batched orphan GC for {@code <prefix>skull_profile_map} and {@code <prefix>item_meta_map}.
     * Must only be invoked while Consumer writes are paused so in-memory {@link DeduplicationStore} caches can be
     * cleared safely without racing concurrent {@code WriteDictionary} inserts.
     *
     * <p>On TimescaleDB hypertables that already have compressed cold chunks, {@code item_meta_map} GC is skipped
     * to prevent 4 unindexed full-hypertable {@code NOT EXISTS} scans from decompressing all cold chunks while
     * Consumer writes are paused.
     */
    public static long gcOrphanedDedupMaps(Connection connection, String prefix, CancellationCheck cancellationCheck)
            throws SQLException, InterruptedException {
        return gcOrphanedDedupMaps(connection, ConfigHandler.databaseType, prefix, cancellationCheck, Database.deduplicationStore()::clearCaches);
    }

    public static long gcOrphanedDedupMaps(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        return gcOrphanedDedupMaps(connection, databaseType, prefix, cancellationCheck, Database.deduplicationStore()::clearCaches);
    }

    static long gcOrphanedDedupMaps(
            Connection connection,
            String prefix,
            CancellationCheck cancellationCheck,
            Runnable clearDictionaryCaches) throws SQLException, InterruptedException {
        return gcOrphanedDedupMaps(connection, ConfigHandler.databaseType, prefix, cancellationCheck, clearDictionaryCaches);
    }

    static long gcOrphanedDedupMaps(
            Connection connection,
            DatabaseType databaseType,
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
            if (shouldSkipItemMetaGcForCompressedChunks(connection, databaseType, p)) {
                LOGGER.info("[HyperProtect] Skipping " + p + "item_meta_map orphan GC on TimescaleDB because compressed cold chunks exist "
                        + "(avoids 4 unindexed full-hypertable cold-chunk decompression scans while Consumer is paused).");
                return removed;
            }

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

    static boolean shouldSkipItemMetaGcForCompressedChunks(Connection connection, DatabaseType databaseType, String prefix) {
        if (databaseType == null || !databaseType.isTimescaleDB()) {
            return false;
        }
        String sql = "SELECT 1 FROM timescaledb_information.chunks "
                + "WHERE hypertable_schema = current_schema() "
                + "AND hypertable_name IN (?, ?, ?, ?) "
                + "AND COALESCE(is_compressed, false) = true LIMIT 1";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (ps == null) {
                return true;
            }
            String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
            ps.setString(1, lowerPrefix + "block");
            ps.setString(2, lowerPrefix + "container");
            ps.setString(3, lowerPrefix + "item");
            ps.setString(4, lowerPrefix + "entity_container");
            try (ResultSet rs = ps.executeQuery()) {
                return rs != null && rs.next();
            }
        }
        catch (SQLException e) {
            // Fail-safe: if chunk compression status cannot be verified on TimescaleDB, skip the cold-chunk scan.
            LOGGER.warning("[HyperProtect] Unable to inspect TimescaleDB chunk compression state before item_meta_map GC ("
                    + e.getMessage() + "); skipping item_meta_map GC to protect availability.");
            return true;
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
                String safeFullTable = TablePrefix.quoteIdentifier(p + table, DatabaseType.POSTGRESQL);
                stmt.execute(commandPrefix + safeFullTable);
                if (renewLock != null) {
                    renewLock.run();
                }
            }
        }
        // Only the explicit #optimize path requests this pass. A failed optional REPACK
        // must not turn an already completed purge/VACUUM into a reported purge failure.
        if (canVacuum && ConfigHandler.databaseType == DatabaseType.POSTGRESQL) {
            int limit = Config.getGlobal().POSTGRES_REPACK_MAX_MIB;
            if (limit > 0) {
                checkCancelled(cancellationCheck);
                try {
                    PostgresRepack.tryOne(connection, p, limit, cancellationCheck);
                }
                catch (SQLException failed) {
                    LOGGER.warning("Optional REPACK skipped after VACUUM: " + failed.getMessage());
                }
                if (renewLock != null) renewLock.run();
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

    private static final String PURGE_LOCK_TIMEOUT = "200ms";
    private static final int MAX_LOCK_RETRIES = 3;
    private static final long[] LOCK_RETRY_BACKOFF_MILLIS = { 200L, 500L, 1_000L };

    private static boolean isLockNotAvailable(SQLException e) {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if ("55P03".equals(state) || "40P01".equals(state)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static <T> T runWithAutocommitLockTimeout(Connection connection, SqlOperation<T> op) throws SQLException {
        if (!connection.getAutoCommit()) {
            return op.run();
        }
        boolean timeoutSet = false;
        try (Statement stmt = connection.createStatement()) {
            if (stmt != null) {
                stmt.execute("SET lock_timeout = '" + PURGE_LOCK_TIMEOUT + "'");
                timeoutSet = true;
            }
        }
        catch (SQLException ignored) {
        }
        try {
            return op.run();
        }
        finally {
            if (timeoutSet) {
                try (Statement stmt = connection.createStatement()) {
                    if (stmt != null) {
                        stmt.execute("RESET lock_timeout");
                    }
                }
                catch (SQLException ignored) {
                }
            }
        }
    }

    private static <T> T runWithLockTimeoutRetry(Connection connection, SqlOperation<T> op) throws SQLException {
        return retryLockNotAvailable(connection, () -> runWithAutocommitLockTimeout(connection, op));
    }

    private static <T> T retryLockNotAvailable(Connection connection, SqlOperation<T> op) throws SQLException {
        boolean canRetry = connection.getAutoCommit();
        SQLException lastLockError = null;
        int maxAttempts = canRetry ? MAX_LOCK_RETRIES + 1 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return op.run();
            }
            catch (SQLException e) {
                if (!canRetry || !isLockNotAvailable(e) || attempt >= MAX_LOCK_RETRIES) {
                    throw e;
                }
                lastLockError = e;
                try {
                    Thread.sleep(LOCK_RETRY_BACKOFF_MILLIS[Math.min(attempt, LOCK_RETRY_BACKOFF_MILLIS.length - 1)]);
                }
                catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(ie);
                    throw e;
                }
            }
        }
        throw lastLockError != null ? lastLockError : new SQLException("Lock retry exhausted", "55P03");
    }

    static long dropTimescaleChunk(Connection connection, String fullTable, TimescaleChunk chunk) throws SQLException {
        return dropTimescaleChunk(connection, fullTable, chunk,
                TimescaleVersionProfile.legacyDefault(PostgresSchema.timescaleExtensionPrefix(connection)));
    }

    static long dropTimescaleChunk(
            Connection connection,
            String fullTable,
            TimescaleChunk chunk,
            TimescaleVersionProfile profile) throws SQLException {
        TimescaleVersionProfile tsProfile = profile != null
                ? profile
                : TimescaleVersionProfile.legacyDefault(PostgresSchema.timescaleExtensionPrefix(connection));
        return runWithLockTimeoutRetry(connection, () -> {
            long dropped = 0L;
            if (chunk.fromInclusive() > Long.MIN_VALUE) {
                try (PreparedStatement ps = connection.prepareStatement(tsProfile.dropChunksWindowSql())) {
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
                dropped = dropTimescaleChunks(connection, fullTable, chunk.toExclusive(), tsProfile);
            }
            return dropped;
        });
    }

    static boolean hasMatchingRows(Connection connection, String fullTable, String whereClause) throws SQLException {
        String sql = "SELECT 1 FROM " + fullTable + " WHERE " + whereClause + " LIMIT 1";
        try (PreparedStatement ps = connection.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            return rs != null && rs.next();
        }
    }

    /**
     * Recompresses a TimescaleDB compressed chunk after targeted DML deletes so columnstore staging rows
     * do not accumulate unbounded bloat. Version-safe across TimescaleDB 2.17–2.32+; never fails the purge.
     */
    static boolean recompressTimescaleChunkQuietly(Connection connection, TimescaleChunk chunk) {
        if (connection == null || chunk == null) {
            return false;
        }
        TimescaleVersionProfile profile = DatabaseCatalogProbe.probeTimescaleProfile(connection);
        return recompressTimescaleChunkQuietly(connection, chunk, profile);
    }

    static boolean recompressTimescaleChunkQuietly(
            Connection connection,
            TimescaleChunk chunk,
            TimescaleVersionProfile profile) {
        if (connection == null || chunk == null) {
            return false;
        }
        if (chunk.chunkSchema() == null || chunk.chunkName() == null
                || !SAFE_PG_IDENTIFIER.matcher(chunk.chunkSchema()).matches()
                || !SAFE_PG_IDENTIFIER.matcher(chunk.chunkName()).matches()) {
            return false;
        }
        String qualifiedChunk = chunk.chunkSchema() + "." + chunk.chunkName();
        TimescaleVersionProfile effectiveProfile = profile != null
                ? profile
                : TimescaleVersionProfile.legacyDefault(PostgresSchema.timescaleExtensionPrefix(connection));
        for (String sql : effectiveProfile.recompressChunkCandidatesSql("?::regclass")) {
            try {
                boolean ok = Boolean.TRUE.equals(runWithAutocommitLockTimeout(connection,
                        () -> tryExecuteOptionalChunkSql(connection, sql, qualifiedChunk)));
                if (ok) {
                    return true;
                }
            }
            catch (SQLException ignored) {
            }
        }
        LOGGER.fine("Optional TimescaleDB chunk recompression skipped for " + qualifiedChunk);
        return false;
    }

    private static boolean tryExecuteOptionalChunkSql(Connection connection, String sql, String qualifiedChunk) {
        return Boolean.TRUE.equals(JdbcSavepoints.queryOptional(connection, "hp_recompress_chunk", () -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                if (ps == null) {
                    return Boolean.FALSE;
                }
                ps.setString(1, qualifiedChunk);
                ps.execute();
                return Boolean.TRUE;
            }
        }, Boolean.FALSE));
    }

    static long dropTimescaleChunks(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        return dropTimescaleChunks(connection, fullTable, cutoffEpochSeconds,
                TimescaleVersionProfile.legacyDefault(PostgresSchema.timescaleExtensionPrefix(connection)));
    }

    static long dropTimescaleChunks(
            Connection connection,
            String fullTable,
            long cutoffEpochSeconds,
            TimescaleVersionProfile profile) throws SQLException {
        TimescaleVersionProfile tsProfile = profile != null
                ? profile
                : TimescaleVersionProfile.legacyDefault(PostgresSchema.timescaleExtensionPrefix(connection));
        long dropped = 0L;
        try (PreparedStatement ps = connection.prepareStatement(tsProfile.dropChunksOlderThanSql())) {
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

    static List<PartitionRange> findExpiredNativePartitions(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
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
        // Both names are complete identifiers, not the shorter configured table prefix.
        String parent = TablePrefix.quoteIdentifier(parentTable, DatabaseType.POSTGRESQL);
        String child = PostgresSchema.quotePartitionIdentifier(childPartition);
        String detach = "ALTER TABLE " + parent + " DETACH PARTITION " + child;
        // Our parents have DEFAULT partitions, precluding DETACH CONCURRENTLY. Keep DETACH (or
        // FINALIZE for an interrupted legacy purge) and DROP in a single statement/transaction.
        // Failure rolls back both: a later purge can rediscover the child, and a standalone table
        // of the same name can never reach DROP because DETACH must succeed first.
        // In autocommit the local setting expires together with this DO; reference-locked callers
        // already set their transaction timeout. Never overwrite a maintenance session's settings.
        String localTimeout = connection.getAutoCommit() ? "SET LOCAL lock_timeout = '" + PURGE_LOCK_TIMEOUT + "'; " : "";
        String sql = "DO $purge$ BEGIN " + localTimeout + "IF EXISTS (SELECT FROM pg_inherits WHERE inhparent = '" + parent
                + "'::regclass AND inhrelid = '" + child + "'::regclass AND inhdetachpending) THEN "
                + detach + " FINALIZE; ELSE " + detach + "; END IF; DROP TABLE " + child + "; END $purge$";
        retryLockNotAvailable(connection, () -> {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute(sql);
            }
            return null;
        });
    }

    static boolean requiresActiveEntitySpawnCheck(String table) {
        return "block".equals(table) || "entity_container".equals(table) || "entity_interaction".equals(table);
    }

    @FunctionalInterface
    interface SqlOperation<T> {
        T run() throws SQLException;
    }

    private static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** Negative means the slice has a live reference and must use a filtered DELETE instead. */
    static long dropIfUnreferenced(Connection connection, String p, String table, String quotedSlice,
            long from, long to, SqlOperation<Long> drop) throws SQLException {
        if (!requiresActiveEntitySpawnCheck(table)) {
            return drop.run();
        }
        return withReferenceLock(connection, p + "entity_spawn", quotedSlice, () -> {
            ActiveEntitySpawnPresence presence = probeActiveEntitySpawnPresence(connection, p);
            return hasActiveEntityReferencesInRange(connection, p, table, from, to, presence) ? -1L : drop.run();
        });
    }

    // A restore updates entity_spawn; an insert can also add a new reference in the slice.
    // Both must serialize with the final check + DROP. For filtered DELETEs, the statement
    // already selects the exact event keys, so just stabilize the tracking rows for one batch.
    private static <T> T withReferenceLock(Connection c, String trackingTable, String quotedSlice, SqlOperation<T> op) throws SQLException {
        boolean own = c.getAutoCommit();
        if (!own) {
            if (c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new SQLException("Online reference checks require READ COMMITTED to see writers that committed while waiting for locks");
            }
            return JdbcSavepoints.runInSavepoint(c, "hp_ref_lock", () -> {
                acquireReferenceLocks(c, false, trackingTable, quotedSlice);
                return op.run();
            });
        }
        int maxAttempts = MAX_LOCK_RETRIES + 1;
        SQLException lastLockError = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            c.setAutoCommit(false);
            boolean ended = false;
            try {
                acquireReferenceLocks(c, true, trackingTable, quotedSlice);
                T result = op.run();
                c.commit();
                ended = true;
                return result;
            }
            catch (SQLException | RuntimeException | Error e) {
                try {
                    c.rollback();
                    ended = true;
                }
                catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                if (e instanceof SQLException sqlEx && isLockNotAvailable(sqlEx) && attempt < MAX_LOCK_RETRIES) {
                    lastLockError = sqlEx;
                }
                else {
                    throw e;
                }
            }
            finally {
                // Never implicitly commit an unrolled-back transaction on failure.
                if (ended) c.setAutoCommit(true);
            }
            try {
                Thread.sleep(LOCK_RETRY_BACKOFF_MILLIS[Math.min(attempt, LOCK_RETRY_BACKOFF_MILLIS.length - 1)]);
            }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (lastLockError != null) {
                    lastLockError.addSuppressed(ie);
                    throw lastLockError;
                }
                throw new SQLException("Interrupted while backing off after lock_timeout", "55P03", ie);
            }
        }
        throw lastLockError != null ? lastLockError : new SQLException("Lock retry exhausted", "55P03");
    }

    private static void acquireReferenceLocks(
            Connection connection,
            boolean setReadCommitted,
            String trackingTable,
            String quotedSlice) throws SQLException {
        try (Statement lock = connection.createStatement()) {
            if (setReadCommitted) {
                lock.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
            }
            lock.execute("SET LOCAL lock_timeout = '" + PURGE_LOCK_TIMEOUT + "'");
            lock.execute("LOCK TABLE " + trackingTable + " IN SHARE MODE");
            if (quotedSlice != null) {
                lock.execute("LOCK TABLE " + quotedSlice + " IN SHARE ROW EXCLUSIVE MODE");
            }
        }
    }

    static ActiveEntitySpawnPresence probeActiveEntitySpawnPresence(Connection connection, String prefix) throws SQLException {
        String sql = "SELECT "
                + "EXISTS (SELECT 1 FROM " + prefix + "entity_spawn WHERE removed = 0), "
                + "EXISTS (SELECT 1 FROM " + prefix + "entity_spawn WHERE removed = 0 AND block_rowid IS NOT NULL), "
                + "EXISTS (SELECT 1 FROM " + prefix + "entity_spawn WHERE removed = 0 AND kill_rowid IS NOT NULL)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (ps == null) {
                return ActiveEntitySpawnPresence.ALL;
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs != null && rs.next()) {
                    return new ActiveEntitySpawnPresence(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3));
                }
            }
        }
        return ActiveEntitySpawnPresence.ALL;
    }

    static boolean hasActiveEntityReferencesBefore(Connection connection, String prefix, String table, long cutoffExclusive) throws SQLException {
        return hasActiveEntityReferencesInRange(connection, prefix, table, Long.MIN_VALUE, cutoffExclusive, ActiveEntitySpawnPresence.ALL);
    }

    static boolean hasActiveEntityReferencesInRange(Connection connection, String prefix, String table, long fromInclusive, long toExclusive) throws SQLException {
        return hasActiveEntityReferencesInRange(connection, prefix, table, fromInclusive, toExclusive, ActiveEntitySpawnPresence.ALL);
    }

    static boolean hasActiveEntityReferencesInRange(
            Connection connection,
            String prefix,
            String table,
            long fromInclusive,
            long toExclusive,
            ActiveEntitySpawnPresence presence) throws SQLException {
        ActiveEntitySpawnPresence effective = presence != null ? presence : ActiveEntitySpawnPresence.ALL;
        if ("block".equals(table)) {
            if (effective.hasActiveBlockRef()) {
                String blockArmSql = "WITH active AS MATERIALIZED ("
                        + "SELECT block_rowid FROM " + prefix + "entity_spawn "
                        + "WHERE removed = 0 AND block_rowid IS NOT NULL) "
                        + "SELECT 1 FROM active a "
                        + "JOIN " + prefix + "block b ON b.rowid = a.block_rowid "
                        + "WHERE b.time >= ? AND b.time < ? "
                        + "AND b.action = " + LookupActions.ENTITY_SPAWN + " LIMIT 1";
                try (PreparedStatement ps = connection.prepareStatement(blockArmSql)) {
                    ps.setLong(1, fromInclusive);
                    ps.setLong(2, toExclusive);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs != null && rs.next()) {
                            return true;
                        }
                    }
                }
            }
            if (effective.hasActiveKillRef()) {
                String killArmSql = "WITH active AS MATERIALIZED ("
                        + "SELECT kill_rowid FROM " + prefix + "entity_spawn "
                        + "WHERE removed = 0 AND kill_rowid IS NOT NULL) "
                        + "SELECT 1 FROM active a "
                        + "JOIN " + prefix + "block b ON b.data = a.kill_rowid "
                        + "WHERE b.time >= ? AND b.time < ? "
                        + "AND b.action = " + LookupActions.ENTITY_KILL + " AND b.type <> 0 LIMIT 1";
                try (PreparedStatement ps = connection.prepareStatement(killArmSql)) {
                    ps.setLong(1, fromInclusive);
                    ps.setLong(2, toExclusive);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs != null && rs.next();
                    }
                }
            }
            return false;
        }
        if ("entity_container".equals(table) || "entity_interaction".equals(table)) {
            if (!effective.hasAnyActive()) {
                return false;
            }
            String sql = "WITH active AS MATERIALIZED ("
                    + "SELECT rowid FROM " + prefix + "entity_spawn WHERE removed = 0) "
                    + "SELECT 1 FROM active a "
                    + "JOIN " + prefix + table + " t ON t.entity_spawn_rowid = a.rowid "
                    + "WHERE t.time >= ? AND t.time < ? LIMIT 1";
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

package net.coreprotect.database;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.CommandSender;

import net.coreprotect.consumer.Queue;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupPage;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.lookup.LookupSummaryPage;
import net.coreprotect.model.lookup.LookupSummaryRow;
import net.coreprotect.model.rollback.RollbackRowSnapshot;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseServerVersion;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.MysqlDialectProfile;

public class Lookup extends Queue {

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, Collections.emptyList(), location, radius, rowData, startTime, endTime, restrictWorld, lookup);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, messageFilters, Collections.emptySet(), Collections.emptySet(), location, radius, rowData, startTime, endTime, restrictWorld, lookup);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, EntityActionFilter.DEFAULT, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, restrictWorld, lookup);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, restrictWorld, lookup, null);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, restrictWorld, lookup, entityContainerId, LookupRollbackState.ANY);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, 0);
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return countLookupRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, false);
    }

    public record TimeSlice(long startTime, long endTime) {
    }

    public record CountResult(long rows, boolean lowerBound) {
    }

    public record CountMilestone(long sliceStart, long cumulativeRows) {
    }

    @FunctionalInterface
    public interface SliceCountExecutor {
        long countSlice(TimeSlice slice, int remainingCap, int timeoutSeconds) throws java.sql.SQLException;
    }

    public static long countLookupRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        DatabaseType dbType = net.coreprotect.config.ConfigHandler.databaseType;
        if (dbType != null && dbType.isPostgreSQL()) {
            CountResult result = countLookupRowsPostgres(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                    excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData,
                    startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId,
                    0L, failOnError, false, null, null, LookupRaw.COUNT_CAP, null);
            return result.lowerBound() ? Math.max(result.rows(), (long) LookupRaw.COUNT_CAP + 1L) : result.rows();
        }
        return countLookupRowsSingle(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime,
                restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, failOnError);
    }

    /**
     * Resolves a fast capped total count for detail pagination.
     *
     * <p>On PostgreSQL/TimescaleDB, probes disjoint time slices from newest chunks outward
     * ({@code [5m ->] 24h -> 7d -> 30d -> 180d -> full}) stopping immediately as soon as
     * {@code COUNT_CAP} is exceeded, guarded by a short {@link QueryGuard#PAGINATION_COUNT_DEADLINE_MILLIS}
     * wall-clock safety deadline so adversarial queries gracefully fall back to a lower bound
     * instead of stalling Page 1.
     */
    public static CountResult countLookupRowsForPagination(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return countLookupRowsForPagination(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData,
                startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, null);
    }

    public static CountResult countLookupRowsForPagination(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache) {
        return countLookupRowsForPagination(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData,
                startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId,
                sharedEntitySpawnCache, null);
    }

    public static CountResult countLookupRowsForPagination(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache, List<CountMilestone> milestonesOut) {
        DatabaseType dbType = net.coreprotect.config.ConfigHandler.databaseType;
        if (dbType != null && dbType.isPostgreSQL()) {
            return countLookupRowsPostgres(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                    excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData,
                    startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId,
                    QueryGuard.PAGINATION_COUNT_DEADLINE_MILLIS, false, true, sharedEntitySpawnCache, null, LookupRaw.COUNT_CAP,
                    milestonesOut);
        }
        long rows = countLookupRowsSingle(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList,
                actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime,
                restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, false);
        if (rows > LookupRaw.COUNT_CAP) {
            return new CountResult(LookupRaw.COUNT_CAP, true);
        }
        return new CountResult(Math.max(0L, rows), false);
    }

    /**
     * Resolves a fast cursor-bounded continuation count strictly older than {@code cursor}, capped at
     * {@code Math.min(maxCount, LookupRaw.COUNT_CAP)} rows and guarded by
     * {@link QueryGuard#PAGINATION_COUNT_DEADLINE_MILLIS}. Used to auto-advance the pagination frontier
     * when a user lands on or beyond the current lower-bound page edge.
     */
    public static CountResult countLookupRowsAfterCursor(Statement statement, CommandSender user, List<String> checkUuids,
            List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList,
            List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters,
            EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime,
            boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState,
            int explicitWorldId, LookupCursor cursor, int maxCount, LookupRaw.EntitySpawnCache sharedEntitySpawnCache) {
        if (cursor == null || maxCount <= 0) {
            return new CountResult(0L, true);
        }
        int effectiveCap = Math.min(maxCount, LookupRaw.COUNT_CAP);
        DatabaseType dbType = net.coreprotect.config.ConfigHandler.databaseType;
        if (dbType != null && dbType.isPostgreSQL()) {
            return countLookupRowsPostgres(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                    excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, null,
                    startTime, endTime, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId,
                    QueryGuard.PAGINATION_COUNT_DEADLINE_MILLIS, false, true, sharedEntitySpawnCache, cursor, effectiveCap, null);
        }
        return new CountResult(0L, true);
    }

    private static long countLookupRowsSingle(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        long rows = 0L;

        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                ResultSet results = LookupRaw.rawLookupResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, null, startTime, endTime, -1, -1, restrictWorld, lookup, true, entityContainerId, rollbackState, explicitWorldId)) {
            if (!hasQueryResult(results, failOnError)) {
                return 0L;
            }
            while (results.next()) {
                int resultTable = results.getInt("tbl");
                long count = results.getLong("count");
                if (rowData != null && resultTable >= 0 && resultTable < rowData.length) {
                    rowData[resultTable] = count;
                }
                rows += count;
            }
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
        }

        return rows;
    }

    private static CountResult countLookupRowsPostgres(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId,
            long deadlineMillis, boolean failOnError, boolean bestEffort,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache, LookupCursor cursor, int cap,
            List<CountMilestone> milestonesOut) {
        DatabaseType dbType = net.coreprotect.config.ConfigHandler.databaseType;
        boolean useStepped = shouldUseSteppedPostgresCount(actionList, rollbackState, dbType);
        long effectiveEndTime = resolveCursorBoundedEndTime(endTime, cursor);
        List<TimeSlice> slices = buildPostgresCountSlices(useStepped, startTime, effectiveEndTime, actionList,
                checkUsers, restrictList, messageFilters, radius, restrictWorld, explicitWorldId,
                entityContainerId, rollbackState);
        LookupRaw.EntitySpawnCache entitySpawnCache = sharedEntitySpawnCache != null
                ? sharedEntitySpawnCache
                : new LookupRaw.EntitySpawnCache();
        long[] perTable = rowData != null ? new long[rowData.length] : null;
        int effectiveCap = Math.max(1, Math.min(cap, LookupRaw.COUNT_CAP));
        List<CountMilestone> effectiveMilestones = (useStepped && cursor == null) ? milestonesOut : null;

        try {
            CountResult result = executeSteppedCount(slices, effectiveCap, deadlineMillis, (slice, remainingCap, timeoutSeconds) -> {
                LookupCursor sliceCursor = resolveSliceCursor(slice, cursor);
                try (QueryGuard.Permit ignored = QueryGuard.acquire();
                        ResultSet results = LookupRaw.rawCountResultSet(statement, user, checkUuids, checkUsers,
                                restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters,
                                entityContext, location, radius, slice.startTime(), slice.endTime(), restrictWorld, lookup,
                                entityContainerId, rollbackState, explicitWorldId, remainingCap, timeoutSeconds, entitySpawnCache, sliceCursor)) {
                    return accumulateCountResults(results, perTable);
                }
            }, bestEffort, effectiveMilestones);
            copyPositiveTableCounts(perTable, rowData);
            return result;
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
            return new CountResult(0L, bestEffort);
        }
    }

    private static boolean shouldUseSteppedPostgresCount(List<Integer> actionList, LookupRollbackState rollbackState, DatabaseType dbType) {
        boolean rollbackStateDriven = rollbackState == LookupRollbackState.ROLLED_BACK
                && LookupRaw.useRollbackStateTable(dbType);
        return !rollbackStateDriven && !actionList.contains(LookupActions.USERNAME);
    }

    private static long resolveCursorBoundedEndTime(long endTime, LookupCursor cursor) {
        if (cursor == null || cursor.getTime() <= 0L) {
            return endTime;
        }
        return endTime > 0L ? Math.min(endTime, cursor.getTime()) : cursor.getTime();
    }

    private static List<TimeSlice> buildPostgresCountSlices(boolean useStepped, long startTime, long effectiveEndTime,
            List<Integer> actionList, List<String> checkUsers, List<Object> restrictList, List<String> messageFilters,
            Integer[] radius, boolean restrictWorld, int explicitWorldId, Integer entityContainerId,
            LookupRollbackState rollbackState) {
        if (!useStepped) {
            return List.of(new TimeSlice(startTime, effectiveEndTime));
        }
        boolean isGlobalUnfiltered = isGlobalUnfilteredProbe(actionList, checkUsers, restrictList, messageFilters,
                radius, restrictWorld, explicitWorldId, entityContainerId, rollbackState);
        long anchor = effectiveEndTime > 0L ? effectiveEndTime : (System.currentTimeMillis() / 1000L);
        return steppedCountSlices(startTime, effectiveEndTime, anchor, isGlobalUnfiltered);
    }

    private static LookupCursor resolveSliceCursor(TimeSlice slice, LookupCursor cursor) {
        if (cursor == null) {
            return null;
        }
        return (slice.endTime() == 0L || slice.endTime() >= cursor.getTime()) ? cursor : null;
    }

    private static long accumulateCountResults(ResultSet results, long[] perTable) throws SQLException {
        if (results == null) {
            return 0L;
        }
        long sliceRows = 0L;
        while (results.next()) {
            int resultTable = results.getInt("tbl");
            long count = results.getLong("count");
            if (perTable != null && resultTable >= 0 && resultTable < perTable.length) {
                perTable[resultTable] += count;
            }
            sliceRows += count;
        }
        return sliceRows;
    }

    private static void copyPositiveTableCounts(long[] perTable, Long[] rowData) {
        if (rowData == null || perTable == null) {
            return;
        }
        for (int i = 0; i < perTable.length; i++) {
            if (perTable[i] > 0L) {
                rowData[i] = perTable[i];
            }
        }
    }

    /**
     * Executes a capped count across disjoint newest-first time slices, stopping immediately once
     * {@code cap} is exceeded and enforcing an optional wall-clock safety deadline.
     */
    public static CountResult executeSteppedCount(List<TimeSlice> slices, int cap, long deadlineMillis,
            SliceCountExecutor executor, boolean bestEffort) throws java.sql.SQLException {
        return executeSteppedCount(slices, cap, deadlineMillis, executor, bestEffort, null);
    }

    public static CountResult executeSteppedCount(List<TimeSlice> slices, int cap, long deadlineMillis,
            SliceCountExecutor executor, boolean bestEffort, List<CountMilestone> milestonesOut) throws java.sql.SQLException {
        long deadlineNanos = deadlineMillis > 0L ? (System.nanoTime() + deadlineMillis * 1_000_000L) : 0L;
        int maxTimeoutSeconds = deadlineMillis > 0L
                ? (int) Math.max(1L, (deadlineMillis + 999L) / 1_000L)
                : -1;
        long total = 0L;
        for (int i = 0; i < slices.size(); i++) {
            int timeoutSeconds = resolveSliceTimeoutSeconds(deadlineNanos, maxTimeoutSeconds, i);
            if (timeoutSeconds == 0) {
                return new CountResult(Math.min(total, cap), true);
            }
            int remainingCap = (int) Math.min((long) cap + 1L, ((long) cap + 1L) - total);
            TimeSlice slice = slices.get(i);
            try {
                long sliceRows = executor.countSlice(slice, remainingCap, timeoutSeconds);
                if (sliceRows > 0L) {
                    total += sliceRows;
                }
                if (total > cap) {
                    return new CountResult(cap, true);
                }
                recordCountMilestone(milestonesOut, slice, total);
            }
            catch (QueryGuard.QueryBusyException busy) {
                return handleSteppedCountBusy(busy, total, cap, bestEffort);
            }
            catch (java.sql.SQLException sqlEx) {
                return handleSteppedCountSqlFailure(sqlEx, total, cap, bestEffort);
            }
        }
        return new CountResult(total, false);
    }

    private static int resolveSliceTimeoutSeconds(long deadlineNanos, int maxTimeoutSeconds, int sliceIndex) {
        if (deadlineNanos <= 0L) {
            return -1;
        }
        long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 0L || (sliceIndex > 0 && remainingMs < 50L)) {
            return 0;
        }
        return (int) Math.max(1L, Math.min(maxTimeoutSeconds, (remainingMs + 999L) / 1_000L));
    }

    private static CountResult handleSteppedCountBusy(QueryGuard.QueryBusyException busy, long total, int cap, boolean bestEffort) {
        if (!bestEffort) {
            throw busy;
        }
        return new CountResult(Math.min(total, cap), true);
    }

    private static CountResult handleSteppedCountSqlFailure(SQLException sqlEx, long total, int cap, boolean bestEffort) throws SQLException {
        if (!bestEffort) {
            throw sqlEx;
        }
        if (!QueryGuard.isTimeoutException(sqlEx)) {
            Database.reportDatabaseFailure(sqlEx);
        }
        return new CountResult(Math.min(total, cap), true);
    }

    private static void recordCountMilestone(List<CountMilestone> milestonesOut, TimeSlice slice, long total) {
        if (milestonesOut != null && slice.startTime() > 0L) {
            milestonesOut.add(new CountMilestone(slice.startTime(), total));
        }
    }

    /**
     * Returns the oldest {@code sliceStart} among {@code milestones} whose exact cumulative row count
     * is strictly less than {@code requiredRows}, or {@code 0L} if none proves a narrow tier insufficient.
     */
    public static long resolveSkipProbeAbove(List<CountMilestone> milestones, long requiredRows) {
        if (milestones == null || milestones.isEmpty() || requiredRows <= 0L) {
            return 0L;
        }
        long oldestInsufficient = 0L;
        for (CountMilestone milestone : milestones) {
            if (milestone != null && milestone.sliceStart() > 0L && milestone.cumulativeRows() < requiredRows) {
                if (oldestInsufficient == 0L || milestone.sliceStart() < oldestInsufficient) {
                    oldestInsufficient = milestone.sliceStart();
                }
            }
        }
        return oldestInsufficient;
    }

    public static long countSummaryRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, Integer entityContainerId) {
        return countSummaryRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, loadedEntityUuids, loadedEntityCandidates, location, radius, startTime, endTime, restrictWorld, entityContainerId, LookupRollbackState.ANY);
    }

    public static long countSummaryRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return countSummaryRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, restrictWorld, entityContainerId, rollbackState);
    }

    public static long countSummaryRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        return countSummaryRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, restrictWorld, entityContainerId, rollbackState, 0);
    }

    public static long countSummaryRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return countSummaryRows(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, restrictWorld, entityContainerId, rollbackState, explicitWorldId, false);
    }

    public static long countSummaryRows(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        if (!hasSummaryActions(actionList)) {
            return 0L;
        }

        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                ResultSet results = LookupRaw.rawSummaryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, -1, -1, restrictWorld, entityContainerId, true, rollbackState, explicitWorldId)) {
            return hasQueryResult(results, failOnError) && results.next() ? results.getLong("count") : 0L;
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
            return 0L;
        }
    }

    public static List<LookupSummaryRow> performSummaryLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId) {
        return performSummaryLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, loadedEntityUuids, loadedEntityCandidates, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, LookupRollbackState.ANY);
    }

    public static List<LookupSummaryRow> performSummaryLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return performSummaryLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState);
    }

    public static List<LookupSummaryRow> performSummaryLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        return performSummaryLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, 0);
    }

    public static List<LookupSummaryRow> performSummaryLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return performSummaryLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, explicitWorldId, false);
    }

    public static List<LookupSummaryRow> performSummaryLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        if (!hasSummaryActions(actionList)) {
            return Collections.emptyList();
        }

        List<LookupSummaryRow> rows = new ArrayList<>();
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                ResultSet results = LookupRaw.rawSummaryResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, false, rollbackState, explicitWorldId)) {
            if (!hasQueryResult(results, failOnError)) {
                return rows;
            }
            while (results.next()) {
                rows.add(summaryRow(results));
            }
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
        }
        return rows;
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId) {
        return performSummaryLookupPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, loadedEntityUuids, loadedEntityCandidates, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, LookupRollbackState.ANY);
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return performSummaryLookupPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState);
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState) {
        return performSummaryLookupPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, 0);
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return performSummaryLookupPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, explicitWorldId, false);
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        return performSummaryLookupPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, explicitWorldId, failOnError, null);
    }

    public static LookupSummaryPage performSummaryLookupPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError, long[] totalRecordRowsOut) {
        if (!hasSummaryActions(actionList)) {
            if (totalRecordRowsOut != null && totalRecordRowsOut.length > 0) {
                totalRecordRowsOut[0] = 0L;
            }
            return new LookupSummaryPage(0L, Collections.emptyList());
        }

        List<LookupSummaryRow> rows = new ArrayList<>();
        long totalRows = 0L;
        long totalRecordRows = 0L;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                ResultSet results = LookupRaw.rawSummaryPageResultSet(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, startTime, endTime, limitOffset, limitCount, restrictWorld, entityContainerId, rollbackState, explicitWorldId)) {
            if (!hasQueryResult(results, failOnError)) {
                return new LookupSummaryPage(0L, rows);
            }
            while (results.next()) {
                if (rows.isEmpty()) {
                    totalRows = results.getLong("total_count");
                    if (totalRecordRowsOut != null && totalRecordRowsOut.length > 0) {
                        totalRecordRows = results.getLong("total_record_rows");
                    }
                }
                rows.add(summaryRow(results));
            }
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
        }
        if (totalRecordRowsOut != null && totalRecordRowsOut.length > 0) {
            totalRecordRowsOut[0] = totalRecordRows;
        }
        return new LookupSummaryPage(totalRows, rows);
    }

    private static final int MAX_WINDOW_FUNCTION_CACHE_ENTRIES = 32;
    private static final ConcurrentHashMap<String, Boolean> WINDOW_FUNCTION_SUPPORT_CACHE = new ConcurrentHashMap<>();

    public static boolean supportsSummaryWindowFunctions(Statement statement) {
        if (statement == null) {
            return false;
        }
        try {
            return supportsSummaryWindowFunctions(statement.getConnection());
        }
        catch (Exception e) {
            return false;
        }
    }

    public static boolean supportsSummaryWindowFunctions(Connection connection) {
        if (connection == null) {
            return false;
        }
        try {
            String cacheKey = buildWindowFunctionCacheKey(connection);
            if (cacheKey != null) {
                Boolean cached = WINDOW_FUNCTION_SUPPORT_CACHE.get(cacheKey);
                if (cached != null) {
                    return cached.booleanValue();
                }
            }
            boolean supported = probeSummaryWindowFunctionSupport(connection);
            if (cacheKey != null) {
                if (WINDOW_FUNCTION_SUPPORT_CACHE.size() >= MAX_WINDOW_FUNCTION_CACHE_ENTRIES) {
                    WINDOW_FUNCTION_SUPPORT_CACHE.clear();
                }
                WINDOW_FUNCTION_SUPPORT_CACHE.put(cacheKey, Boolean.valueOf(supported));
            }
            return supported;
        }
        catch (Exception e) {
            return false;
        }
    }

    private static boolean probeSummaryWindowFunctionSupport(Connection connection) {
        DatabaseVendor vendor = DatabaseCatalogProbe.probeVendor(connection, null);
        if (vendor.isPostgreSQL()) {
            return true;
        }
        if (!vendor.isMySqlFamily()) {
            return false;
        }
        DatabaseServerVersion version = DatabaseCatalogProbe.probeServerVersion(connection, vendor);
        return MysqlDialectProfile.supportsWindowFunctions(vendor, version);
    }

    private static String buildWindowFunctionCacheKey(Connection connection) {
        try {
            DatabaseMetaData metadata = connection.getMetaData();
            if (metadata == null) {
                return null;
            }
            String product = safeMetaString(metadata::getDatabaseProductName);
            String productVersion = safeMetaString(metadata::getDatabaseProductVersion);
            String url = safeMetaString(metadata::getURL);
            String driver = safeMetaString(metadata::getDriverName);
            int major = safeMetaInt(metadata::getDatabaseMajorVersion);
            int minor = safeMetaInt(metadata::getDatabaseMinorVersion);
            if (!hasCacheableWindowMetadata(product, productVersion, url, driver, major)) {
                return null;
            }
            return nullToEmpty(url) + '|'
                    + nullToEmpty(driver) + '|'
                    + nullToEmpty(product) + '|'
                    + nullToEmpty(productVersion) + '|'
                    + major + '.' + minor;
        }
        catch (SQLException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean hasCacheableWindowMetadata(String product, String productVersion, String url, String driver, int major) {
        boolean hasIdentity = product != null || productVersion != null || url != null || driver != null || major > 0;
        if (!hasIdentity) {
            return false;
        }
        if (containsIgnoreCaseAscii(product, "postgres") || containsIgnoreCaseAscii(url, "postgres")) {
            return true;
        }
        return (productVersion != null && !productVersion.isBlank()) || major > 0;
    }

    private static boolean containsIgnoreCaseAscii(String value, String needleLower) {
        return value != null && value.toLowerCase(java.util.Locale.ROOT).contains(needleLower);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    @FunctionalInterface
    private interface MetaStringSupplier {
        String get() throws SQLException;
    }

    @FunctionalInterface
    private interface MetaIntSupplier {
        int get() throws SQLException;
    }

    private static String safeMetaString(MetaStringSupplier supplier) {
        try {
            return supplier.get();
        }
        catch (SQLException | AbstractMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static int safeMetaInt(MetaIntSupplier supplier) {
        try {
            return supplier.get();
        }
        catch (SQLException | AbstractMethodError | RuntimeException ignored) {
            return 0;
        }
    }

    private static LookupSummaryRow summaryRow(ResultSet results) throws Exception {
        return new LookupSummaryRow(results.getInt("user"), results.getInt("type"), results.getLong("removed_amount"), results.getLong("placed_amount"), results.getLong("amount"));
    }

    private static boolean hasSummaryActions(List<Integer> actionList) {
        if (actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER)) {
            return true;
        }
        if (actionList.contains(LookupActions.CHAT) || actionList.contains(LookupActions.COMMAND) || actionList.contains(LookupActions.SESSION) || actionList.contains(LookupActions.USERNAME) || actionList.contains(LookupActions.SIGN)) {
            return false;
        }
        return actionList.isEmpty() || actionList.contains(LookupActions.BLOCK_BREAK) || actionList.contains(LookupActions.BLOCK_PLACE) || actionList.contains(LookupActions.ITEM);
    }

    public static List<String[]> performLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup) {
        List<String[]> newList = new ArrayList<>();

        try {
            List<Object[]> lookupList = LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, location, radius, null, startTime, endTime, -1, -1, restrictWorld, lookup);
            newList = LookupConverter.convertRawLookup(statement, lookupList);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return newList;
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, Collections.emptyList(), location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, messageFilters, Collections.emptySet(), Collections.emptySet(), location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, EntityActionFilter.DEFAULT, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, null);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, LookupRollbackState.ANY);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        EntityLookupContext entityContext = EntityLookupContext.legacy(loadedEntityUuids, loadedEntityCandidates);
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, 0);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, explicitWorldId, false);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, int explicitWorldId, boolean failOnError) {
        return performPartialLookup(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, null, explicitWorldId, failOnError);
    }

    public static List<String[]> performPartialLookup(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int explicitWorldId, boolean failOnError) {
        List<String[]> newList = new ArrayList<>();

        try {
            List<Object[]> lookupList = LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, rollbackState, cursor, explicitWorldId);
            newList = hasQueryResult(lookupList, failOnError) ? LookupConverter.convertRawLookup(statement, lookupList) : null;
        }
        catch (Exception e) {
            handleQueryFailure(e, failOnError);
        }

        return newList;
    }

    public static final long[] GLOBAL_STEPPED_PROBE_WINDOWS_SECONDS = {
            300L,           // 5m
            86_400L,        // 24h
            7L * 86_400L,   // 7d
            30L * 86_400L,  // 30d
            180L * 86_400L  // 180d
    };

    public static final long[] DEFAULT_STEPPED_PROBE_WINDOWS_SECONDS = {
            86_400L,        // 24h
            7L * 86_400L,   // 7d
            30L * 86_400L,  // 30d
            180L * 86_400L  // 180d
    };

    /**
     * Computes strictly descending recent probe start timestamps ({@code [5m ->] 24h -> 7d -> 30d -> 180d})
     * that are strictly newer than {@code Math.max(0L, existingMinTime)}.
     *
     * <p>Callers iterate these lower bounds from narrowest to widest and fall back to {@code existingMinTime}
     * (unbounded / full requested range) if none of the recent windows satisfy the page/limit.
     */
    public static long[] steppedProbeStarts(long anchorSeconds, long existingMinTime, boolean includeFiveMinuteTier) {
        return steppedProbeStarts(anchorSeconds, existingMinTime, includeFiveMinuteTier, 0L);
    }

    public static long[] steppedProbeStarts(long anchorSeconds, long existingMinTime, boolean includeFiveMinuteTier, long skipAtOrAbove) {
        if (anchorSeconds <= 0L) {
            return new long[0];
        }
        long floor = Math.max(0L, existingMinTime);
        long[] windows = includeFiveMinuteTier ? GLOBAL_STEPPED_PROBE_WINDOWS_SECONDS : DEFAULT_STEPPED_PROBE_WINDOWS_SECONDS;
        long[] starts = new long[windows.length];
        int count = 0;
        for (long windowSeconds : windows) {
            long candidate = anchorSeconds - windowSeconds;
            if (candidate > floor && (skipAtOrAbove <= 0L || candidate < skipAtOrAbove)) {
                starts[count++] = candidate;
            }
        }
        return count == starts.length ? starts : java.util.Arrays.copyOf(starts, count);
    }

    /**
     * Partitions {@code (startTime, endTime]} (or {@code [startTime, +inf)} for inspectors) into
     * disjoint, newest-first time slices using {@link #steppedProbeStarts(long, long, boolean)} so
     * capped counts scan hot uncompressed chunks first with zero duplicate scanning across slices.
     */
    public static List<TimeSlice> steppedCountSlices(long startTime, long endTime, long anchorSeconds, boolean includeFiveMinuteTier) {
        long[] starts = steppedProbeStarts(anchorSeconds, startTime, includeFiveMinuteTier);
        if (starts.length == 0) {
            return List.of(new TimeSlice(startTime, endTime));
        }
        List<TimeSlice> slices = new ArrayList<>(starts.length + 1);
        slices.add(new TimeSlice(starts[0], endTime));
        for (int i = 1; i < starts.length; i++) {
            slices.add(new TimeSlice(starts[i], starts[i - 1]));
        }
        slices.add(new TimeSlice(startTime, starts[starts.length - 1]));
        return slices;
    }

    public static LookupPage detailPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actions,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, int offset, int size, boolean restrictWorld,
            Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int worldId, int page) {
        return detailPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actions,
                entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, offset, size,
                restrictWorld, entityContainerId, rollbackState, cursor, worldId, page, null);
    }

    public static LookupPage detailPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actions,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, int offset, int size, boolean restrictWorld,
            Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int worldId, int page,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache) {
        return detailPage(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actions,
                entityActionFilter, messageFilters, entityContext, location, radius, rowData, startTime, endTime, offset, size,
                restrictWorld, entityContainerId, rollbackState, cursor, 0, worldId, page, sharedEntitySpawnCache, 0L);
    }

    public static LookupPage detailPage(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actions,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext, Location location,
            Integer[] radius, Long[] rowData, long startTime, long endTime, int offset, int size, boolean restrictWorld,
            Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset, int worldId, int page,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache, long skipProbeAtOrAbove) {
        int[] source = {0};
        LookupRaw.EntitySpawnCache entitySpawnCache = sharedEntitySpawnCache != null
                ? sharedEntitySpawnCache
                : new LookupRaw.EntitySpawnCache();
        java.util.function.BiFunction<Long, Integer, List<Object[]>> fetch = (lowerBound, minWinners) -> LookupRaw.performLookupRawInternal(statement,
                user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actions, entityActionFilter,
                messageFilters, entityContext, location, radius, rowData, lowerBound.longValue(), endTime, offset, size + 1, restrictWorld,
                true, entityContainerId, rollbackState, cursor, cursorOffset, worldId, value -> source[0] = value, entitySpawnCache, minWinners.intValue());
        List<Object[]> raw = null;
        // Chronological top-N on partitioned PostgreSQL 17 / compressed TimescaleDB hypertables can lock
        // and scan all historical chunks even when the newest rows already fill the requested page. Probe
        // stepped recent suffixes first ([5m ->] 24h -> 7d -> 30d -> 180d -> full): a full page (> size rows,
        // even after OFFSET) is mathematically guaranteed to be the exact global top-N. Sparse/old areas
        // smoothly expand all the way to the original bounds while reusing pre-resolved entity spawns.
        // For 2-step hydration plans, pass minWinners = size + 1 so undersized probes skip hydration queries.
        DatabaseType dbType = net.coreprotect.config.ConfigHandler.databaseType;
        boolean rollbackStateDriven = rollbackState == LookupRollbackState.ROLLED_BACK
                && LookupRaw.useRollbackStateTable(dbType);
        if (dbType != null && dbType.isPostgreSQL()
                && !rollbackStateDriven
                && !actions.contains(LookupActions.USERNAME)) {
            boolean isGlobalUnfiltered = isGlobalUnfilteredProbe(actions, checkUsers, restrictList, messageFilters,
                    radius, restrictWorld, worldId, entityContainerId, rollbackState);
            long anchor = cursor != null ? cursor.getTime() : endTime > 0 ? endTime : System.currentTimeMillis() / 1000L;
            for (long probeStart : steppedProbeStarts(anchor, startTime, isGlobalUnfiltered, skipProbeAtOrAbove)) {
                source[0] = 0;
                raw = fetch.apply(probeStart, size + 1);
                hasQueryResult(raw, true);
                if (raw.size() > size) {
                    break;
                }
                raw = null;
            }
        }
        if (raw == null) {
            source[0] = 0;
            raw = fetch.apply(startTime, 0);
            hasQueryResult(raw, true);
        }
        LookupCursor next = null;
        long count = raw.isEmpty() ? 0L : (long) offset + raw.size(); // Lower bound for navigation, not an exact total.
        if (raw.size() > size) {
            raw.removeLast();
            Object[] last = raw.getLast();
            next = new LookupCursor(page, size, ((Number) last[1]).longValue(), source[0], ((Number) last[0]).longValue(),
                    true, count, LookupRaw.resolveLookupBranch(actions, entityContainerId, true));
        }
        return new LookupPage(count, LookupConverter.convertRawLookup(statement, raw), next);
    }

    static boolean isGlobalUnfilteredProbe(List<Integer> actions, List<String> checkUsers, List<Object> restrictList,
            List<String> messageFilters, Integer[] radius, boolean restrictWorld, int worldId,
            Integer entityContainerId, LookupRollbackState rollbackState) {
        if (radius != null || restrictWorld || worldId > 0 || entityContainerId != null) {
            return false;
        }
        if (isNonEmptyList(restrictList) || isNonEmptyList(messageFilters) || !isUnfilteredRollbackState(rollbackState)) {
            return false;
        }
        return areOnlyGlobalUsers(checkUsers) && areOnlyDefaultBlockActions(actions);
    }

    private static boolean isNonEmptyList(List<?> list) {
        return list != null && !list.isEmpty();
    }

    private static boolean isUnfilteredRollbackState(LookupRollbackState rollbackState) {
        return rollbackState == null
                || rollbackState == LookupRollbackState.ANY
                || rollbackState == LookupRollbackState.NOT_ROLLED_BACK;
    }

    private static boolean areOnlyGlobalUsers(List<String> checkUsers) {
        if (checkUsers == null) {
            return true;
        }
        for (String user : checkUsers) {
            if (!"#global".equals(user)) {
                return false;
            }
        }
        return true;
    }

    private static boolean areOnlyDefaultBlockActions(List<Integer> actions) {
        if (actions == null) {
            return true;
        }
        for (Integer action : actions) {
            if (action == null || (action != LookupActions.BLOCK_BREAK && action != LookupActions.BLOCK_PLACE)) {
                return false;
            }
        }
        return true;
    }

    static boolean hasQueryResult(Object result, boolean failOnError) {
        if (result == null && failOnError) {
            throw new QueryFailure(null);
        }
        return result != null;
    }

    private static void handleQueryFailure(Exception failure, boolean failOnError) {
        if (failure instanceof QueryFailure) {
            throw (QueryFailure) failure;
        }
        if (failOnError) {
            throw new QueryFailure(failure);
        }
        Database.reportDatabaseFailure(failure);
    }

    public static final class QueryFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        QueryFailure(Throwable cause) {
            super(cause);
        }
    }

    public static String whoPlaced(Statement statement, BlockState block) {
        return BlockLookup.whoPlaced(statement, block);
    }

    public static String whoPlacedCache(Block block) {
        return BlockLookup.whoPlacedCache(block);
    }

    public static String whoPlacedCache(BlockState block) {
        return BlockLookup.whoPlacedCache(block);
    }

    public static String whoRemovedCache(BlockState block) {
        return BlockLookup.whoRemovedCache(block);
    }

    // Maintain backward compatibility
    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, Collections.emptyList(), loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), loadedEntityUuids, loadedEntityCandidates, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId);
    }

    protected static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, LookupRollbackState.ANY);
    }

    public static List<Object[]> performLookupRaw(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData, long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup, Integer entityContainerId, RollbackRowSnapshot snapshot) {
        if (snapshot == null) {
            return performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId);
        }
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, Collections.emptyList(), entityContext, location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld, lookup, entityContainerId, snapshot);
    }

}

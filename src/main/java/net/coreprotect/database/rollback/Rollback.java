package net.coreprotect.database.rollback;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.LookupCommand;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.BlockLookup;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupConverter;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.thread.TickTimeMonitor;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

import top.minesunshineone.hyperprotect.rollback.ChunkRows;
import top.minesunshineone.hyperprotect.rollback.RollbackReadBudget;

public class Rollback extends RollbackUtil {

    static final long FOLIA_SLICE_BUDGET_NANOS = 6_000_000L;
    // Share the ceiling across simultaneous rollback commands as well as buckets of one command.
    private static final Map<Thread, FoliaRegionTickBudget> FOLIA_TICK_BUDGETS =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final long ROLLBACK_BATCH_BUDGET_BASELINE_NANOS = 12_000_000L;
    public static final long ROLLBACK_BATCH_BUDGET_FLOOR_NANOS = 6_000_000L;
    private static final long ROLLBACK_BATCH_BUDGET_CEILING_NANOS = 50_000_000L;
    private static final long ROLLBACK_BATCH_TICK_YIELD_NANOS = 25_000_000L;
    private static final int CHUNK_PREFETCH_DISTANCE = 8;

    public static List<String[]> performRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, final int preview) {
        return performRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, EntityActionFilter.DEFAULT, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, preview);
    }

    public static List<String[]> performRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, final int preview) {
        return performRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, preview, null);
    }

    public static List<String[]> performRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, final int preview, BooleanSupplier admission) {
        return performRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, preview, admission, null, null);
    }

    public static List<String[]> performRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, final int preview, BooleanSupplier admission, RollbackRowSnapshot replaySnapshot, RollbackRowSnapshot.Builder captureBuilder) {
        return performRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, entityActionFilter, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, preview, admission, replaySnapshot, captureBuilder, null);
    }

    public static List<String[]> performRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter, Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, final int preview, BooleanSupplier admission, RollbackRowSnapshot replaySnapshot, RollbackRowSnapshot.Builder captureBuilder, Runnable beforeCompletionOutput) {
        String userString = user == null ? "#server" : user.getName();
        RollbackDiagnostics diagnostics = new RollbackDiagnostics(userString, rollbackType, preview);
        RollbackSession session = new RollbackSession(
                statement, user, userString, checkUuids, checkUsers, timeString, restrictList, excludeList,
                excludeUserList, actionList, entityActionFilter, location, radius, startTime, endTime,
                restrictWorld, lookup, verbose, rollbackType, preview, admission, replaySnapshot,
                captureBuilder, beforeCompletionOutput, diagnostics
        );

        try (RollbackReadBudget budget = RollbackReadBudget.open()) {
            return executeRollbackSession(session, budget);
        }
        catch (RollbackReadBudget.Exceeded exceeded) {
            reportBudgetExceeded(user, exceeded);
        }
        catch (Exception e) {
            diagnostics.report("Rollback or restore execution failed", location, e);
        }
        finally {
            if (session.entitySpawnContext != null) {
                session.entitySpawnContext.close();
            }
        }

        return null;
    }

    private static List<String[]> executeRollbackSession(RollbackSession session, RollbackReadBudget budget) throws Exception {
        long timeStart = System.currentTimeMillis();
        if (session.replaySnapshot != null && session.replaySnapshot.isEmpty()) {
            return completeEmptyReplaySnapshot(session, timeStart);
        }

        ItemLookupPlan itemPlan = buildItemLookupPlan(session);
        List<Object[]> lookupList = loadPrimaryLookupList(session, itemPlan);
        if (lookupList == null) {
            sendAborted(session.user, "Unable to load rollback records from the database.");
            return null;
        }

        EntityRollbackData entityData = collectAndLoadEntityData(session, lookupList);
        List<Object[]> itemList = loadAndMergeItemLookupList(session, itemPlan, entityData);
        if (itemList == null) {
            sendAborted(session.user, "Unable to load container rollback records from the database.");
            return null;
        }

        loadEntityContainerTrackingRecords(session, entityData);
        ChunkPartition partition = partitionRollbackChunks(session, budget, lookupList, itemList, entityData);
        prepareSessionEntityContext(session, entityData, partition);
        return dispatchAndCompleteChunks(session, budget, lookupList, partition, entityData.inventoryRollback, timeStart);
    }

    private static List<String[]> completeEmptyReplaySnapshot(RollbackSession session, long timeStart) {
        if (session.preview == 0 && Consumer.isPersistenceHalted()) {
            session.diagnostics.report("Database persistence halted before rollback updates could be queued.", session.location, null);
            sendAborted(session.user);
            return null;
        }
        if (session.admission != null && !session.admission.getAsBoolean()) {
            return null;
        }
        emitCompletionOutput(session, timeStart, 0, 0, 0, 0);
        return new ArrayList<>();
    }

    private static void emitCompletionOutput(RollbackSession session, long timeStart, int chunkCount, int itemCount, int blockCount, int entityCount) {
        long timeFinish = System.currentTimeMillis();
        double totalSeconds = (timeFinish - timeStart) / 1000.0;
        if (session.beforeCompletionOutput != null) {
            session.beforeCompletionOutput.run();
        }
        if (session.user != null) {
            RollbackComplete.output(session.user, session.location, session.checkUsers, session.restrictList, session.excludeList, session.excludeUserList, session.actionList, session.timeString, chunkCount, totalSeconds, itemCount, blockCount, entityCount, session.rollbackType, session.radius, session.verbose, session.restrictWorld, session.preview);
        }
    }

    private static ItemLookupPlan buildItemLookupPlan(RollbackSession session) {
        Integer exactEntityContainerId = resolveExactEntityContainerId(session.replaySnapshot, session.actionList, session.user);
        List<Object> itemRestrictList = new ArrayList<>(session.restrictList);
        Map<Object, Boolean> itemExcludeList = new HashMap<>(session.excludeList);
        boolean rollbackContainerItems = hasPlacedContainerRestriction(session.actionList, session.restrictList, session.excludeList);
        if (rollbackContainerItems) {
            itemRestrictList.clear();
            itemExcludeList.clear();
        }
        boolean includeItemLookup = shouldIncludeItemLookup(session, exactEntityContainerId, rollbackContainerItems);
        return new ItemLookupPlan(exactEntityContainerId, itemRestrictList, itemExcludeList, includeItemLookup);
    }

    private static Integer resolveExactEntityContainerId(RollbackRowSnapshot replaySnapshot, List<Integer> actionList, CommandSender user) {
        if (!actionList.contains(5)) {
            return null;
        }
        if (replaySnapshot != null) {
            return (replaySnapshot.entityContainerRowIds().length > 0 && replaySnapshot.containerRowIds().length == 0) ? 0 : null;
        }
        return user == null ? null : LookupCommand.resolveContainerEntityId(user.getName());
    }

    private static boolean hasPlacedContainerRestriction(List<Integer> actionList, List<Object> restrictList, Map<Object, Boolean> excludeList) {
        if (!actionList.contains(LookupActions.BLOCK_PLACE)) {
            return false;
        }
        for (Object target : restrictList) {
            if (target instanceof Material && !excludeList.containsKey(target) && BlockGroup.CONTAINERS.contains(target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean shouldIncludeItemLookup(RollbackSession session, Integer exactEntityContainerId, boolean rollbackContainerItems) {
        if (exactEntityContainerId != null || !Config.getGlobal().ROLLBACK_ITEMS || session.checkUsers.contains("#container")) {
            return false;
        }
        boolean itemScope = session.actionList.isEmpty() || session.actionList.contains(LookupActions.CONTAINER) || rollbackContainerItems;
        return itemScope && session.preview == 0;
    }

    private static List<Object[]> loadPrimaryLookupList(RollbackSession session, ItemLookupPlan itemPlan) throws Exception {
        if (!shouldRunPrimaryLookup(session.actionList, session.checkUsers, itemPlan.exactEntityContainerId)) {
            return new ArrayList<>();
        }
        reconcilePrimaryEntityLocationsIfNeeded(session, itemPlan.includeItemLookup);
        if (session.replaySnapshot != null) {
            return Lookup.performLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, session.restrictList, session.excludeList, session.excludeUserList, session.actionList, session.entityActionFilter, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, itemPlan.exactEntityContainerId, session.replaySnapshot);
        }
        LookupRollbackState rollbackState = resolveRestoreLookupState(session.rollbackType, session.lookup, session.actionList, itemPlan.exactEntityContainerId, false);
        if (rollbackState == LookupRollbackState.ANY) {
            return Lookup.performLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, session.restrictList, session.excludeList, session.excludeUserList, session.actionList, session.entityActionFilter, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, itemPlan.exactEntityContainerId);
        }
        return BlockLookup.performRollbackLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, session.restrictList, session.excludeList, session.excludeUserList, session.actionList, session.entityActionFilter, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, itemPlan.exactEntityContainerId, rollbackState);
    }

    private static boolean shouldRunPrimaryLookup(List<Integer> actionList, List<String> checkUsers, Integer exactEntityContainerId) {
        if (exactEntityContainerId != null) {
            return true;
        }
        return !actionList.contains(LookupActions.CONTAINER) && !actionList.contains(5) && !checkUsers.contains("#container");
    }

    private static void reconcilePrimaryEntityLocationsIfNeeded(RollbackSession session, boolean includeItemLookup) throws Exception {
        boolean includeEntitySpawns = session.entityActionFilter.includesAnySpawn(session.actionList, Config.getGlobal().ROLLBACK_ENTITIES);
        if (session.replaySnapshot != null || session.lookup || session.rollbackType != 0 || session.radius == null || !includeEntitySpawns) {
            return;
        }
        session.entityContext = includeItemLookup
                ? EntitySpawnStatement.loadLookupContext(session.statement.getConnection(), session.location, session.radius)
                : EntitySpawnStatement.loadLookupContext(session.statement.getConnection(), session.location, session.radius, session.startTime, session.endTime);
        session.entityLocationsReconciled = true;
    }

    private static EntityRollbackData collectAndLoadEntityData(RollbackSession session, List<Object[]> lookupList) throws Exception {
        EntityRollbackData data = new EntityRollbackData(session.actionList.contains(LookupActions.ITEM));
        for (Object[] row : lookupList) {
            classifyPrimaryEntityRow(row, data);
        }
        data.entitySpawnRecords = EntitySpawnStatement.loadRecords(session.statement.getConnection(), data.entitySpawnRowIds);
        if (data.entitySpawnRecords.size() != data.entitySpawnRowIds.size()) {
            warnMissingEntityRows("Skipping entity spawn rows with missing tracking data", data.entitySpawnRowIds, data.entitySpawnRecords.keySet());
        }
        data.entityKillRecords = EntitySpawnStatement.loadRecordsByKillRowIds(session.statement.getConnection(), data.entityKillRowIds);
        if (!data.entityKillRecords.isEmpty()) {
            for (Object[] row : lookupList) {
                if (!entityContainer(row) && trackedKill(row, data.entityKillRecords)) {
                    data.trackedKillList.add(row);
                }
            }
        }
        loadTrackedKillDataIfNeeded(session, data);
        return data;
    }

    private static void classifyPrimaryEntityRow(Object[] row, EntityRollbackData data) {
        if (row.length > 15 && entityContainer(row)) {
            if (data.inventoryRollback) {
                data.entityContainerInventoryList.add(row);
            }
            else {
                data.entityContainerList.add(row);
                data.entityContainerTrackingRowIds.add((Integer) row[15]);
            }
        }
        else if ((Integer) row[8] == LookupActions.ENTITY_SPAWN) {
            data.spawnList.add(row);
            data.entitySpawnRowIds.add((Integer) row[7]);
        }
        else if ((Integer) row[8] == LookupActions.ENTITY_KILL && (Integer) row[7] > 0) {
            data.entityKillRowIds.add((Integer) row[7]);
        }
    }

    private static void loadTrackedKillDataIfNeeded(RollbackSession session, EntityRollbackData data) throws Exception {
        if (session.rollbackType != 0 || data.trackedKillList.isEmpty()) {
            return;
        }
        Set<Integer> requiredKillData = new HashSet<>();
        for (Object[] row : data.trackedKillList) {
            int killRowId = (Integer) row[7];
            EntitySpawnRecord record = data.entityKillRecords.get(killRowId);
            if (record != null && record.isRemoved() && MaterialUtils.rolledBack((Integer) row[9], false) == 0) {
                requiredKillData.add(killRowId);
            }
        }
        data.entityKillData.putAll(EntityStatement.loadData(session.statement.getConnection(), requiredKillData));
        if (data.entityKillData.size() != requiredKillData.size()) {
            warnMissingEntityRows("Skipping tracked entity kill rows with missing entity data", requiredKillData, data.entityKillData.keySet());
        }
    }

    private static List<Object[]> loadAndMergeItemLookupList(RollbackSession session, ItemLookupPlan itemPlan, EntityRollbackData entityData) throws Exception {
        List<Object[]> itemList = new ArrayList<>();
        if (itemPlan.includeItemLookup) {
            itemList = queryItemLookupRows(session, itemPlan, entityData.inventoryRollback);
            if (itemList == null) {
                return null;
            }
            if (!entityData.inventoryRollback) {
                for (Object[] row : itemList) {
                    if (entityContainer(row)) {
                        entityData.entityContainerList.add(row);
                        entityData.entityContainerTrackingRowIds.add((Integer) row[15]);
                    }
                }
            }
        }
        for (Object[] row : entityData.entityContainerInventoryList) {
            itemList.add(row);
        }
        return itemList;
    }

    private static List<Object[]> queryItemLookupRows(RollbackSession session, ItemLookupPlan itemPlan, boolean inventoryRollback) throws Exception {
        List<Integer> itemActionList = new ArrayList<>(session.actionList);
        if (!itemActionList.contains(LookupActions.CONTAINER)) {
            itemActionList.add(LookupActions.CONTAINER);
        }
        itemPlan.itemExcludeList.entrySet().removeIf(entry -> Boolean.TRUE.equals(entry.getValue()));
        if (session.replaySnapshot != null) {
            if (!hasReplayItemRows(session.replaySnapshot, inventoryRollback)) {
                return new ArrayList<>();
            }
            return Lookup.performLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, itemPlan.itemRestrictList, itemPlan.itemExcludeList, session.excludeUserList, itemActionList, EntityActionFilter.DEFAULT, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, null, session.replaySnapshot);
        }
        if (!session.lookup && session.radius != null && !session.entityLocationsReconciled) {
            session.entityContext = EntitySpawnStatement.loadLookupContext(session.statement.getConnection(), session.location, session.radius);
        }
        LookupRollbackState itemRollbackState = resolveRestoreLookupState(session.rollbackType, session.lookup, itemActionList, null, true);
        if (itemRollbackState == LookupRollbackState.ANY) {
            return Lookup.performLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, itemPlan.itemRestrictList, itemPlan.itemExcludeList, session.excludeUserList, itemActionList, EntityActionFilter.DEFAULT, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, null);
        }
        return BlockLookup.performRollbackLookupRaw(session.statement, session.user, session.checkUuids, session.checkUsers, itemPlan.itemRestrictList, itemPlan.itemExcludeList, session.excludeUserList, itemActionList, EntityActionFilter.DEFAULT, session.entityContext, session.location, session.radius, null, session.startTime, session.endTime, -1, -1, session.restrictWorld, session.lookup, null, itemRollbackState);
    }

    private static boolean hasReplayItemRows(RollbackRowSnapshot snapshot, boolean inventoryRollback) {
        if (snapshot.containerRowIds().length > 0 || snapshot.entityContainerRowIds().length > 0) {
            return true;
        }
        return inventoryRollback && (snapshot.itemRowIds().length > 0 || snapshot.blockRowIds().length > 0);
    }

    private static void loadEntityContainerTrackingRecords(RollbackSession session, EntityRollbackData entityData) throws Exception {
        if (entityData.entityContainerTrackingRowIds.isEmpty()) {
            return;
        }
        Map<Integer, EntitySpawnRecord> containerRecords = EntitySpawnStatement.loadRecords(session.statement.getConnection(), entityData.entityContainerTrackingRowIds);
        entityData.entitySpawnRecords.putAll(containerRecords);
        if (containerRecords.size() != entityData.entityContainerTrackingRowIds.size()) {
            warnMissingEntityRows("Skipping entity container rows with missing tracking data", entityData.entityContainerTrackingRowIds, containerRecords.keySet());
        }
    }

    private static ChunkPartition partitionRollbackChunks(RollbackSession session, RollbackReadBudget budget, List<Object[]> lookupList, List<Object[]> itemList, EntityRollbackData entityData) throws Exception {
        ChunkPartition partition = new ChunkPartition();
        Integer inventoryDispatchWorld = resolveInventoryDispatchWorld(entityData.inventoryRollback);
        scanChunkRows(session, budget, partition, entityData, lookupList, inventoryDispatchWorld, false);
        scanChunkRows(session, budget, partition, entityData, itemList, inventoryDispatchWorld, true);
        return partition;
    }

    private static Integer resolveInventoryDispatchWorld(boolean inventoryRollback) {
        if (!inventoryRollback) {
            return null;
        }
        List<World> loadedWorlds = Bukkit.getWorlds();
        return loadedWorlds.isEmpty() ? null : WorldUtils.getWorldId(loadedWorlds.get(0).getName());
    }

    private static void scanChunkRows(RollbackSession session, RollbackReadBudget budget, ChunkPartition partition, EntityRollbackData entityData, List<Object[]> scanList, Integer inventoryDispatchWorld, boolean itemPass) throws Exception {
        for (int rowIndex = 0; rowIndex < scanList.size(); rowIndex++) {
            Object[] result = scanList.get(rowIndex);
            if (shouldSkipPartitionRow(session, entityData, partition, result, itemPass)) {
                continue;
            }
            indexPartitionRow(session, budget, partition, entityData.inventoryRollback, scanList, rowIndex, result, inventoryDispatchWorld, itemPass);
        }
    }

    private static boolean shouldSkipPartitionRow(RollbackSession session, EntityRollbackData entityData, ChunkPartition partition, Object[] result, boolean itemPass) {
        if (itemPass) {
            return !entityData.inventoryRollback && entityContainer(result);
        }
        if (entityContainer(result) || (Integer) result[8] == LookupActions.ENTITY_SPAWN || trackedKill(result, entityData.entityKillRecords)) {
            return true;
        }
        if (isUnrolledLegacyEntityKill(session, result)) {
            partition.legacyKillIds.add((Integer) result[7]);
        }
        return false;
    }

    private static boolean isUnrolledLegacyEntityKill(RollbackSession session, Object[] result) {
        if (session.rollbackType != 0 || session.preview != 0) {
            return false;
        }
        return (Integer) result[8] == LookupActions.ENTITY_KILL && (Integer) result[7] > 0 && MaterialUtils.rolledBack((Integer) result[9], false) == 0;
    }

    private static void indexPartitionRow(RollbackSession session, RollbackReadBudget budget, ChunkPartition partition, boolean inventoryRollback, List<Object[]> scanList, int rowIndex, Object[] result, Integer inventoryDispatchWorld, boolean itemPass) throws Exception {
        int userId = (Integer) result[2];
        int rowX = (Integer) result[3];
        int rowZ = (Integer) result[5];
        int rowWorldId = (inventoryDispatchWorld != null && itemPass) ? inventoryDispatchWorld : (Integer) result[10];
        long chunkKey = inventoryRollback ? 0 : (((rowX >> 4) & 0xffffffffL) | (((rowZ >> 4) & 0xffffffffL) << 32));

        registerChunkDistanceIfAbsent(partition.chunkList, chunkKey, rowX, rowZ, session.location);
        warmKnownUserCache(session, partition.knownUsers, userId, inventoryRollback);

        partition.worldList.add(rowWorldId);
        HashMap<Integer, HashMap<Long, ChunkRows>> targetMap = itemPass ? partition.itemDataList : partition.dataList;
        appendChunkRowIndex(budget, targetMap, rowWorldId, chunkKey, scanList, rowIndex, session.rollbackType == 1);
    }

    private static void registerChunkDistanceIfAbsent(TreeMap<Long, Integer> chunkList, long chunkKey, int rowX, int rowZ, Location location) {
        if (chunkList.get(chunkKey) != null) {
            return;
        }
        int distance = 0;
        if (location != null) {
            distance = (int) Math.sqrt(Math.pow(rowX - location.getBlockX(), 2) + Math.pow(rowZ - location.getBlockZ(), 2));
        }
        chunkList.put(chunkKey, distance);
    }

    private static void warmKnownUserCache(RollbackSession session, Set<Integer> knownUsers, int userId, boolean inventoryRollback) throws Exception {
        if (!knownUsers.add(userId)) {
            return;
        }
        String rowUser = UserStatement.getName(session.statement.getConnection(), userId);
        if (inventoryRollback && rowUser != null && !rowUser.isEmpty()) {
            UserStatement.getUuid(session.statement.getConnection(), rowUser);
        }
    }

    private static void appendChunkRowIndex(RollbackReadBudget budget, HashMap<Integer, HashMap<Long, ChunkRows>> targetMap, int rowWorldId, long chunkKey, List<Object[]> scanList, int rowIndex, boolean restoreOrder) {
        HashMap<Long, ChunkRows> byChunk = targetMap.computeIfAbsent(rowWorldId, key -> new HashMap<>());
        ChunkRows rows = byChunk.get(chunkKey);
        if (rows == null) {
            budget.charge(384L);
            rows = new ChunkRows(scanList, restoreOrder);
            byChunk.put(chunkKey, rows);
        }
        rows.appendIndex(rowIndex);
    }

    private static void prepareSessionEntityContext(RollbackSession session, EntityRollbackData entityData, ChunkPartition partition) throws Exception {
        Integer[] effectiveRadius = session.replaySnapshot != null ? null : session.radius;
        RollbackRowSnapshot.Builder effectiveCapture = session.preview == 0 ? session.captureBuilder : null;
        session.entitySpawnContext = EntitySpawnRollbackHandler.prepare(
                entityData.spawnList, entityData.entitySpawnRecords, entityData.trackedKillList,
                entityData.entityKillRecords, entityData.entityKillData, entityData.entityContainerList,
                session.rollbackType, entityData.inventoryRollback, session.preview, session.userString,
                session.location, effectiveRadius, session.diagnostics, effectiveCapture
        );
        if (session.rollbackType == 1) {
            session.entitySpawnContext.reverseWork();
        }
        else if (session.preview == 0 && !partition.legacyKillIds.isEmpty()) {
            session.entitySpawnContext.setLegacyKillData(EntityStatement.loadData(session.statement.getConnection(), partition.legacyKillIds));
        }
        addEntitySpawnChunks(session.entitySpawnContext, partition.worldList, partition.chunkList, session.location);
    }

    private static List<String[]> dispatchAndCompleteChunks(RollbackSession session, RollbackReadBudget budget, List<Object[]> lookupList, ChunkPartition partition, boolean inventoryRollback, long timeStart) throws Exception {
        sendChunksFoundIfVerbose(session, partition.chunkList.size());
        RollbackBlockDataCache blockDataCache = new RollbackBlockDataCache();
        List<Entry<Long, Integer>> sortedChunks = DatabaseUtils.entriesSortedByValues(partition.chunkList);
        if (!preflightChunkExecution(session, budget)) {
            return null;
        }

        int chunkCount = executeChunkBatches(session, partition, sortedChunks, inventoryRollback, blockDataCache);
        if (!session.entitySpawnContext.completeDirectTransitions()) {
            session.entitySpawnContext.cancel();
        }

        partition.clear();
        if (session.entitySpawnContext.isCancelled()) {
            sendAborted(session.user);
            return null;
        }

        emitCompletionOutput(
                session, timeStart, chunkCount,
                session.entitySpawnContext.getItemCount(),
                session.entitySpawnContext.getBlockCount(),
                session.entitySpawnContext.getEntityCount()
        );
        return session.user == null ? LookupConverter.convertRawLookup(session.statement, lookupList) : Collections.emptyList();
    }

    private static void sendChunksFoundIfVerbose(RollbackSession session, Integer chunks) {
        if (session.user != null && session.verbose && session.preview == 0 && !session.actionList.contains(LookupActions.ITEM)) {
            Chat.sendMessage(session.user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ROLLBACK_CHUNKS_FOUND, chunks.toString(), (chunks == 1 ? Selector.FIRST : Selector.SECOND)));
        }
    }

    private static boolean preflightChunkExecution(RollbackSession session, RollbackReadBudget budget) {
        if (session.entitySpawnContext.isCancelled()) {
            sendAborted(session.user);
            return false;
        }
        if (session.preview == 0 && Consumer.isPersistenceHalted()) {
            session.entitySpawnContext.reportFailure("Database persistence halted before rollback updates could be queued.", null);
            session.entitySpawnContext.cancel();
            sendAborted(session.user);
            return false;
        }
        budget.verifyHeadroom();
        return session.admission == null || session.admission.getAsBoolean();
    }

    private static int executeChunkBatches(RollbackSession session, ChunkPartition partition, List<Entry<Long, Integer>> sortedChunks, boolean inventoryRollback, RollbackBlockDataCache blockDataCache) throws InterruptedException {
        try (RollbackSectionLoader sectionLoader = new RollbackSectionLoader(CoreProtect.getInstance())) {
            if (ConfigHandler.isFolia) {
                return processFoliaChunks(sortedChunks, partition.worldList, partition.dataList, partition.itemDataList, session.rollbackType, session.preview, session.userString, session.user, inventoryRollback, session.verbose, session.actionList, blockDataCache, session.entitySpawnContext, sectionLoader, session.diagnostics);
            }
            return processBukkitChunks(sortedChunks, partition.worldList, partition.dataList, partition.itemDataList, session.rollbackType, session.preview, session.userString, session.user, inventoryRollback, session.verbose, session.actionList, blockDataCache, session.entitySpawnContext, sectionLoader, session.diagnostics);
        }
    }

    private static final class RollbackSession {
        private final Statement statement;
        private final CommandSender user;
        private final String userString;
        private final List<String> checkUuids;
        private final List<String> checkUsers;
        private final String timeString;
        private final List<Object> restrictList;
        private final Map<Object, Boolean> excludeList;
        private final List<String> excludeUserList;
        private final List<Integer> actionList;
        private final EntityActionFilter entityActionFilter;
        private final Location location;
        private final Integer[] radius;
        private final long startTime;
        private final long endTime;
        private final boolean restrictWorld;
        private final boolean lookup;
        private final boolean verbose;
        private final int rollbackType;
        private final int preview;
        private final BooleanSupplier admission;
        private final RollbackRowSnapshot replaySnapshot;
        private final RollbackRowSnapshot.Builder captureBuilder;
        private final Runnable beforeCompletionOutput;
        private final RollbackDiagnostics diagnostics;
        private EntityLookupContext entityContext = EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet());
        private boolean entityLocationsReconciled;
        private EntitySpawnRollbackHandler.Context entitySpawnContext;

        private RollbackSession(
                Statement statement, CommandSender user, String userString, List<String> checkUuids,
                List<String> checkUsers, String timeString, List<Object> restrictList,
                Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
                EntityActionFilter entityActionFilter, Location location, Integer[] radius, long startTime,
                long endTime, boolean restrictWorld, boolean lookup, boolean verbose, int rollbackType,
                int preview, BooleanSupplier admission, RollbackRowSnapshot replaySnapshot,
                RollbackRowSnapshot.Builder captureBuilder, Runnable beforeCompletionOutput,
                RollbackDiagnostics diagnostics
        ) {
            this.statement = statement;
            this.user = user;
            this.userString = userString;
            this.checkUuids = checkUuids;
            this.checkUsers = checkUsers;
            this.timeString = timeString;
            this.restrictList = restrictList;
            this.excludeList = excludeList;
            this.excludeUserList = excludeUserList;
            this.actionList = actionList;
            this.entityActionFilter = entityActionFilter;
            this.location = location;
            this.radius = radius;
            this.startTime = startTime;
            this.endTime = endTime;
            this.restrictWorld = restrictWorld;
            this.lookup = lookup;
            this.verbose = verbose;
            this.rollbackType = rollbackType;
            this.preview = preview;
            this.admission = admission;
            this.replaySnapshot = replaySnapshot;
            this.captureBuilder = captureBuilder;
            this.beforeCompletionOutput = beforeCompletionOutput;
            this.diagnostics = diagnostics;
        }
    }

    private record ItemLookupPlan(
            Integer exactEntityContainerId,
            List<Object> itemRestrictList,
            Map<Object, Boolean> itemExcludeList,
            boolean includeItemLookup
    ) {
    }

    private static final class EntityRollbackData {
        private final boolean inventoryRollback;
        private final List<Object[]> spawnList = new ArrayList<>();
        private final List<Object[]> trackedKillList = new ArrayList<>();
        private final List<Object[]> entityContainerList = new ArrayList<>();
        private final List<Object[]> entityContainerInventoryList = new ArrayList<>();
        private final Set<Integer> entitySpawnRowIds = new HashSet<>();
        private final Set<Integer> entityKillRowIds = new HashSet<>();
        private final Set<Integer> entityContainerTrackingRowIds = new HashSet<>();
        private Map<Integer, EntitySpawnRecord> entitySpawnRecords;
        private Map<Integer, EntitySpawnRecord> entityKillRecords;
        private final Map<Integer, List<Object>> entityKillData = new HashMap<>();

        private EntityRollbackData(boolean inventoryRollback) {
            this.inventoryRollback = inventoryRollback;
        }
    }

    private static final class ChunkPartition {
        private final LinkedHashSet<Integer> worldList = new LinkedHashSet<>();
        private final TreeMap<Long, Integer> chunkList = new TreeMap<>();
        private final HashMap<Integer, HashMap<Long, ChunkRows>> dataList = new HashMap<>();
        private final HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList = new HashMap<>();
        private final Set<Integer> knownUsers = new HashSet<>();
        private final Set<Integer> legacyKillIds = new HashSet<>();

        private void clear() {
            this.chunkList.clear();
            this.dataList.clear();
            this.itemDataList.clear();
        }
    }

    /**
     * Resolves whether a rollback/restore query can safely drive from {@code hp_rollback_state}
     * ({@link LookupRollbackState#ROLLED_BACK}).
     *
     * <p>General block restores intentionally replay {@code rolled_back = 0} rows in {@link RollbackProcessor}
     * and MUST keep {@link LookupRollbackState#ANY}. Only container, entity_container, item/inventory,
     * sign, and entity-only restores strictly discard {@code rolled_back != 1} rows and can safely
     * restrict to {@link LookupRollbackState#ROLLED_BACK}.
     */
    public static LookupRollbackState resolveRestoreLookupState(int rollbackType, boolean lookup,
            List<Integer> actionList, Integer exactEntityContainerId, boolean itemLookupPass) {
        if (rollbackType != 1 || lookup) {
            return LookupRollbackState.ANY;
        }
        if (itemLookupPass || exactEntityContainerId != null) {
            return LookupRollbackState.ROLLED_BACK;
        }
        if (actionList == null || actionList.isEmpty()) {
            return LookupRollbackState.ANY;
        }
        if (containsStrictRolledBackAction(actionList) || isEntityOnlyActionList(actionList)) {
            return LookupRollbackState.ROLLED_BACK;
        }
        return LookupRollbackState.ANY;
    }

    private static boolean containsStrictRolledBackAction(List<Integer> actionList) {
        return actionList.contains(LookupActions.SIGN)
                || actionList.contains(LookupActions.ITEM)
                || actionList.contains(LookupActions.CONTAINER)
                || actionList.contains(LookupActions.INSPECT_CONTAINER);
    }

    private static boolean isEntityOnlyActionList(List<Integer> actionList) {
        for (Integer action : actionList) {
            if (!isEntityKillOrSpawnAction(action)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isEntityKillOrSpawnAction(Integer action) {
        return action != null && (action.intValue() == LookupActions.ENTITY_KILL || action.intValue() == LookupActions.ENTITY_SPAWN);
    }

    private static void addEntitySpawnChunks(EntitySpawnRollbackHandler.Context context, LinkedHashSet<Integer> worldList, TreeMap<Long, Integer> chunkList, Location origin) {
        for (EntitySpawnRollbackHandler.Work work : context.getWork()) {
            Location location = work.getLocation();
            int worldId = WorldUtils.getWorldId(location.getWorld().getName());
            int chunkX = location.getBlockX() >> 4;
            int chunkZ = location.getBlockZ() >> 4;
            long chunkKey = chunkX & 0xffffffffL | (chunkZ & 0xffffffffL) << 32;
            if (!chunkList.containsKey(chunkKey)) {
                int distance = origin == null ? 0 : (int) Math.sqrt(Math.pow(location.getBlockX() - origin.getBlockX(), 2) + Math.pow(location.getBlockZ() - origin.getBlockZ(), 2));
                chunkList.put(chunkKey, distance);
            }
            worldList.add(worldId);
        }
    }

    private static void warnMissingEntityRows(String message, Set<Integer> requiredRowIds, Set<Integer> loadedRowIds) {
        List<Integer> missingRowIds = new ArrayList<>();
        for (Integer rowId : requiredRowIds) {
            if (!loadedRowIds.contains(rowId)) {
                missingRowIds.add(rowId);
            }
        }
        warnSkippedEntityRows(message, missingRowIds);
    }

    static void warnSkippedEntityRows(String message, Collection<Integer> skippedRowIds) {
        List<Integer> sortedRowIds = new ArrayList<>(skippedRowIds);
        Collections.sort(sortedRowIds);
        StringBuilder rowIds = new StringBuilder();
        int displayLimit = Math.min(sortedRowIds.size(), 10);
        for (int index = 0; index < displayLimit; index++) {
            if (index > 0) {
                rowIds.append(", ");
            }
            rowIds.append(sortedRowIds.get(index));
        }
        if (sortedRowIds.size() > displayLimit) {
            rowIds.append(" and ").append(sortedRowIds.size() - displayLimit).append(" more");
        }
        Chat.console(message + " (rowid: " + rowIds + ").");
    }

    protected static void reportBudgetExceeded(CommandSender user) {
        reportBudgetExceeded(user, null);
    }

    protected static void reportBudgetExceeded(CommandSender user, RollbackReadBudget.Exceeded failure) {
        String message = Phrase.build(failure != null && failure.heapLimited()
                ? Phrase.ROLLBACK_HEAP_PRESSURE : Phrase.ROLLBACK_MEMORY_LIMIT);
        if (user == null) Chat.console(message);
        else Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }

    protected static void sendAborted(CommandSender user) {
        if (user == null) {
            Chat.console(Phrase.build(Phrase.ROLLBACK_ABORTED));
        }
        else {
            Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ROLLBACK_ABORTED));
        }
    }

    protected static void sendAborted(CommandSender user, String reason) {
        Chat.console("Rollback/restore for " + (user == null ? "#server" : user.getName()) + " aborted: " + reason);
        sendAborted(user);
    }

    /**
     * Folia parallel region-grouped rollback scheduler: groups chunks by {@code (worldId, chunkX >> 3, chunkZ >> 3)}
     * (8x8 chunk Folia region buckets) and dispatches all independent regions concurrently instead of serial chunk-by-chunk await.
     */
    private static int processFoliaChunks(List<Entry<Long, Integer>> sortedChunks, LinkedHashSet<Integer> worldList, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics) throws InterruptedException {
        List<FoliaChunkWork> allWork = buildFoliaChunkWork(sortedChunks, worldList, dataList, itemDataList, entitySpawnContext);
        AtomicInteger completedChunks = new AtomicInteger(0);
        int totalChunks = sortedChunks.size();

        Map<RegionBucketKey, List<FoliaChunkWork>> regionBuckets = new LinkedHashMap<>();
        Set<World> allWorlds = new LinkedHashSet<>();
        for (FoliaChunkWork item : allWork) {
            if (item.world == null) {
                if (item.lastWorldForChunk) {
                    int count = completedChunks.incrementAndGet();
                    completeChunk(count, totalChunks, verbose, user, preview, actionList);
                }
                continue;
            }
            allWorlds.add(item.world);
            RegionBucketKey key = new RegionBucketKey(item.worldId, item.chunkX >> 3, item.chunkZ >> 3);
            regionBuckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
        }

        if (regionBuckets.isEmpty()) {
            return completedChunks.get();
        }

        List<CompletableFuture<Boolean>> regionFutures = new ArrayList<>(regionBuckets.size());
        // C5: Share a single 6ms per-tick budget across all buckets executing on the same Folia region thread
        // (Folia dynamically merges nearby active 32x32 regions, so per-bucket budgets can otherwise stack to N * 6ms).
        for (List<FoliaChunkWork> bucketWork : regionBuckets.values()) {
            FoliaRollbackBatchState bucketState = new FoliaRollbackBatchState(bucketWork, totalChunks, completedChunks);
            CompletableFuture<Boolean> regionFuture = new CompletableFuture<>();
            WorldBatch<Boolean> worldBatch = new WorldBatch<>(regionFuture, allWorlds, diagnostics, entitySpawnContext::isCancelled);
            regionFutures.add(regionFuture);
            scheduleFoliaRegionChain(bucketState, regionFuture, worldBatch, sectionLoader, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, diagnostics, 0);
        }

        if (!awaitChunkTasks(regionFutures, preview, entitySpawnContext, null, diagnostics)
                || !awaitChunkTasks(entitySpawnContext.drainPending(), preview, entitySpawnContext, null, diagnostics)) {
            Chat.console(Phrase.build(Phrase.ROLLBACK_ABORTED));
            entitySpawnContext.cancel();
        }

        return completedChunks.get();
    }

    private static void scheduleFoliaRegionChain(FoliaRollbackBatchState batchState, CompletableFuture<Boolean> completion, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackDiagnostics diagnostics, int delay) {
        if (!batchState.hasNext()) {
            completion.complete(true);
            return;
        }
        FoliaChunkWork firstWork = batchState.peek();
        Location chunkLocation = new Location(firstWork.world, (firstWork.chunkX << 4), 0, (firstWork.chunkZ << 4));

        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(),
                () -> runFoliaRegionTick(batchState, firstWork, chunkLocation, completion, worldBatch, sectionLoader, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, diagnostics),
                chunkLocation, delay);
    }

    private static void runFoliaRegionTick(FoliaRollbackBatchState batchState, FoliaChunkWork firstWork, Location chunkLocation, CompletableFuture<Boolean> completion, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackDiagnostics diagnostics) {
        if (completion.isDone() || isBatchStopped(entitySpawnContext, worldBatch)) {
            completion.complete(false);
            return;
        }
        try {
            // C5: Share the 6ms per-tick ceiling across all buckets running on this Folia region thread.
            long now = System.nanoTime();
            FoliaRegionTickBudget regionBudget = FOLIA_TICK_BUDGETS.computeIfAbsent(
                    Thread.currentThread(), ignored -> new FoliaRegionTickBudget());
            // Folia implements Bukkit.getCurrentTick() using the current region's tick counter.
            long remainingBudget = regionBudget.remainingBudgetNanos(Bukkit.getCurrentTick(), firstWork.world, firstWork.chunkX, firstWork.chunkZ, FOLIA_SLICE_BUDGET_NANOS);
            if (remainingBudget <= 0L) {
                scheduleFoliaRegionChain(batchState, completion, worldBatch, sectionLoader, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, diagnostics, 1);
                return;
            }
            long batchStart = now;
            long deadline = batchStart + remainingBudget;
            try {
                if (!executeFoliaRegionSlice(batchState, batchStart, remainingBudget, deadline, worldBatch, sectionLoader, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, diagnostics)) {
                    completion.complete(false);
                    return;
                }
            }
            finally {
                regionBudget.recordSpent(System.nanoTime() - batchStart);
            }

            if (isBatchStopped(entitySpawnContext, worldBatch)) {
                completion.complete(false);
                return;
            }
            if (batchState.hasNext()) {
                scheduleFoliaRegionChain(batchState, completion, worldBatch, sectionLoader, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, diagnostics, 1);
            }
            else {
                completion.complete(true);
            }
        }
        catch (Exception e) {
            entitySpawnContext.cancel();
            diagnostics.report("Folia rollback region task failed", chunkLocation, e);
            completion.complete(false);
        }
    }

    private static boolean executeFoliaRegionSlice(FoliaRollbackBatchState batchState, long batchStart, long remainingBudget, long deadline, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackDiagnostics diagnostics) {
        prefetchUpcomingFoliaChunks(batchState, inventoryRollback, sectionLoader, deadline);
        do {
            FoliaChunkWork work = batchState.peek();
            if (shouldWaitForFoliaChunkPrefetch(batchState, work, inventoryRollback, sectionLoader)) {
                batchState.chunkWaitTicks++;
                break;
            }
            batchState.chunkWaitTicks = 0;
            RollbackProcessor.ChunkSliceResult sliceResult = processChunkWorldSlice(work.chunkX, work.chunkZ, work.chunkKey, work.worldId, work.blockList, work.itemList, rollbackType, preview, userString, user, work.world, inventoryRollback, blockDataCache, entitySpawnContext, sectionLoader, diagnostics, deadline);
            if (sliceResult == RollbackProcessor.ChunkSliceResult.FAILED) {
                return false;
            }
            if (sliceResult == RollbackProcessor.ChunkSliceResult.YIELDED) {
                break;
            }
            advanceCompletedFoliaWork(batchState, work, sectionLoader, verbose, user, preview, actionList);
        }
        while (canContinueFoliaBatch(batchState, batchStart, remainingBudget, worldBatch));
        return true;
    }

    private static boolean shouldWaitForFoliaChunkPrefetch(FoliaRollbackBatchState batchState, FoliaChunkWork work, boolean inventoryRollback, RollbackSectionLoader sectionLoader) {
        return !inventoryRollback && sectionLoader != null
                && sectionLoader.isPrefetchInFlight(work.world, work.chunkX, work.chunkZ)
                && batchState.chunkWaitTicks < MAX_ASYNC_CHUNK_WAIT_TICKS;
    }

    private static void advanceCompletedFoliaWork(FoliaRollbackBatchState batchState, FoliaChunkWork work, RollbackSectionLoader sectionLoader, boolean verbose, CommandSender user, int preview, List<Integer> actionList) {
        if (sectionLoader != null) {
            sectionLoader.releasePrefetch(work.world, work.chunkX, work.chunkZ);
        }
        batchState.next();
        if (work.lastWorldForChunk) {
            int count = batchState.sharedChunkCount.incrementAndGet();
            completeChunk(count, batchState.totalChunks, verbose, user, preview, actionList);
        }
    }

    private static boolean isBatchStopped(EntitySpawnRollbackHandler.Context entitySpawnContext, WorldBatch<Boolean> worldBatch) {
        return entitySpawnContext.isCancelled() || (worldBatch != null && !worldBatch.canRun());
    }

    private static List<FoliaChunkWork> buildFoliaChunkWork(List<Entry<Long, Integer>> sortedChunks, LinkedHashSet<Integer> worldList, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, EntitySpawnRollbackHandler.Context entitySpawnContext) {
        List<FoliaChunkWork> work = new ArrayList<>();
        HashMap<Integer, World> worldMap = getRollbackWorlds(worldList);
        List<Entry<Integer, World>> rollbackWorlds = new ArrayList<>(worldMap.entrySet());

        for (Entry<Long, Integer> entry : sortedChunks) {
            long chunkKey = entry.getKey();
            int chunkX = getChunkX(entry);
            int chunkZ = getChunkZ(entry);

            List<Entry<Integer, World>> chunkWorlds = new ArrayList<>();
            for (Entry<Integer, World> rollbackWorld : rollbackWorlds) {
                if (hasChunkWork(rollbackWorld.getKey(), chunkKey, dataList, itemDataList, entitySpawnContext)) {
                    chunkWorlds.add(rollbackWorld);
                }
            }

            if (chunkWorlds.isEmpty()) {
                work.add(new FoliaChunkWork(chunkKey, chunkX, chunkZ, -1, null, null, null, true));
                continue;
            }

            for (int index = 0; index < chunkWorlds.size(); index++) {
                Entry<Integer, World> rollbackWorld = chunkWorlds.get(index);
                int rollbackWorldId = rollbackWorld.getKey();
                World world = rollbackWorld.getValue();
                HashMap<Long, ChunkRows> blockList = dataList.get(rollbackWorldId);
                HashMap<Long, ChunkRows> itemList = itemDataList.get(rollbackWorldId);
                work.add(new FoliaChunkWork(chunkKey, chunkX, chunkZ, rollbackWorldId, world, blockList, itemList, index == chunkWorlds.size() - 1));
            }
        }

        return work;
    }

    private static int processBukkitChunks(List<Entry<Long, Integer>> sortedChunks, LinkedHashSet<Integer> worldList, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics) throws InterruptedException {
        HashMap<Integer, World> worldMap = getRollbackWorlds(worldList);
        RollbackBatchState batchState = new RollbackBatchState(sortedChunks);
        if (!batchState.hasNext()) {
            return 0;
        }

        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        WorldBatch<Boolean> worldBatch = new WorldBatch<>(completion, worldMap.values(), diagnostics, entitySpawnContext::isCancelled);
        scheduleChunkBatchTask(batchState, worldMap, dataList, itemDataList, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, worldBatch, sectionLoader, diagnostics, completion, 0);
        if (!awaitRollbackCompletion(completion, batchState, preview, entitySpawnContext, worldBatch, diagnostics) || !awaitChunkTasks(entitySpawnContext.drainPending(), preview, entitySpawnContext, null, diagnostics)) {
            Chat.console(Phrase.build(Phrase.ROLLBACK_ABORTED));
            entitySpawnContext.cancel();
        }

        return batchState.chunkCount;
    }

    private static void scheduleChunkBatchTask(RollbackBatchState batchState, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics, CompletableFuture<Boolean> completion, int delay) {
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(),
                () -> runChunkBatchTick(batchState, worldMap, dataList, itemDataList, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, worldBatch, sectionLoader, diagnostics, completion),
                delay);
    }

    private static void runChunkBatchTick(RollbackBatchState batchState, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics, CompletableFuture<Boolean> completion) {
        if (completion.isDone()) {
            return;
        }
        try {
            if (isBatchStopped(entitySpawnContext, worldBatch)) {
                completion.complete(false);
                return;
            }
            long batchBudget = adaptiveBatchBudgetNanos();
            long batchStart = System.nanoTime();
            long deadline = batchStart + batchBudget;
            BukkitSliceOutcome outcome = executeBukkitBatchSlice(batchState, batchStart, batchBudget, deadline, worldMap, dataList, itemDataList, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, worldBatch, sectionLoader, diagnostics);
            if (outcome == BukkitSliceOutcome.FAILED || (worldBatch != null && !worldBatch.canRun())) {
                completion.complete(false);
                return;
            }
            if (batchState.hasNext()) {
                int nextDelay = computeNextBukkitBatchDelay(batchState, System.nanoTime() - batchStart, outcome == BukkitSliceOutcome.WAITING_ON_ASYNC_CHUNK);
                scheduleChunkBatchTask(batchState, worldMap, dataList, itemDataList, rollbackType, preview, userString, user, inventoryRollback, verbose, actionList, blockDataCache, entitySpawnContext, worldBatch, sectionLoader, diagnostics, completion, nextDelay);
            }
            else {
                completion.complete(true);
            }
        }
        catch (Exception e) {
            entitySpawnContext.cancel();
            diagnostics.report("Rollback chunk task failed", e);
            completion.complete(false);
        }
    }

    private static BukkitSliceOutcome executeBukkitBatchSlice(RollbackBatchState batchState, long batchStart, long batchBudget, long deadline, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, boolean verbose, List<Integer> actionList, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, WorldBatch<Boolean> worldBatch, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics) {
        do {
            prefetchUpcomingChunks(batchState, worldMap, dataList, itemDataList, entitySpawnContext, inventoryRollback, sectionLoader, deadline);
            Entry<Long, Integer> entry = batchState.peek();
            if (shouldWaitForBukkitChunkPrefetch(batchState, entry, worldMap, dataList, itemDataList, entitySpawnContext, inventoryRollback, sectionLoader)) {
                batchState.chunkWaitTicks++;
                return BukkitSliceOutcome.WAITING_ON_ASYNC_CHUNK;
            }
            batchState.chunkWaitTicks = 0;
            RollbackProcessor.ChunkSliceResult sliceResult = processChunkEntrySlice(entry, worldMap, dataList, itemDataList, rollbackType, preview, userString, user, inventoryRollback, blockDataCache, entitySpawnContext, sectionLoader, diagnostics, deadline);
            if (sliceResult == RollbackProcessor.ChunkSliceResult.FAILED) {
                return BukkitSliceOutcome.FAILED;
            }
            if (sliceResult == RollbackProcessor.ChunkSliceResult.YIELDED) {
                break;
            }
            batchState.next();
            batchState.chunkCount++;
            completeChunk(batchState.chunkCount, batchState.totalChunks(), verbose, user, preview, actionList);
        }
        while (canContinueBukkitBatch(batchState, batchStart, batchBudget, worldBatch));
        return BukkitSliceOutcome.OK;
    }

    private static boolean shouldWaitForBukkitChunkPrefetch(RollbackBatchState batchState, Entry<Long, Integer> entry, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, EntitySpawnRollbackHandler.Context entitySpawnContext, boolean inventoryRollback, RollbackSectionLoader sectionLoader) {
        return !inventoryRollback && sectionLoader != null
                && isEntryPrefetchInFlight(entry, worldMap, dataList, itemDataList, entitySpawnContext, sectionLoader)
                && batchState.chunkWaitTicks < MAX_ASYNC_CHUNK_WAIT_TICKS;
    }

    private static boolean canContinueBukkitBatch(RollbackBatchState batchState, long batchStart, long batchBudget, WorldBatch<Boolean> worldBatch) {
        return batchState.hasNext() && (System.nanoTime() - batchStart) < batchBudget && (worldBatch == null || worldBatch.canRun());
    }

    private static int computeNextBukkitBatchDelay(RollbackBatchState batchState, long elapsedNanos, boolean waitingOnAsyncChunk) {
        batchState.nanosSinceTickYield += elapsedNanos;
        int nextDelay = waitingOnAsyncChunk ? 1 : 0;
        if (batchState.nanosSinceTickYield >= ROLLBACK_BATCH_TICK_YIELD_NANOS) {
            batchState.nanosSinceTickYield = 0;
            nextDelay = 1;
        }
        return nextDelay;
    }

    private enum BukkitSliceOutcome {
        OK, WAITING_ON_ASYNC_CHUNK, FAILED
    }

    private static boolean awaitRollbackCompletion(CompletableFuture<Boolean> completion, RollbackBatchState batchState, int preview, EntitySpawnRollbackHandler.Context context) throws InterruptedException {
        return awaitRollbackCompletion(completion, batchState, preview, context, null, null);
    }

    private static boolean awaitRollbackCompletion(CompletableFuture<Boolean> completion, RollbackBatchState batchState, int preview, EntitySpawnRollbackHandler.Context context, WorldBatch<Boolean> worldBatch, RollbackDiagnostics diagnostics) throws InterruptedException {
        if (worldBatch != null) {
            return awaitWorldBatchRollbackCompletion(completion, batchState, context, worldBatch, diagnostics);
        }
        return pollRollbackCompletion(completion, batchState, preview, context);
    }

    private static boolean awaitWorldBatchRollbackCompletion(CompletableFuture<Boolean> completion, RollbackBatchState batchState, EntitySpawnRollbackHandler.Context context, WorldBatch<Boolean> worldBatch, RollbackDiagnostics diagnostics) throws InterruptedException {
        try {
            Boolean result = worldBatch.await(300_000L, () -> batchState.chunkCount);
            return Boolean.TRUE.equals(result);
        }
        catch (CancellationException cancelled) {
            return false;
        }
        catch (TimeoutException timeout) {
            String message = "Rollback chunk processing made no progress for 300 seconds (chunk " + batchState.chunkCount + " of " + batchState.totalChunks() + ").";
            reportTaskTimeout(message, timeout, context, diagnostics);
            completion.complete(false);
            return false;
        }
        catch (ExecutionException e) {
            reportTaskException("A scheduled rollback chunk task completed exceptionally.", e, context, diagnostics);
            return false;
        }
    }

    private static boolean pollRollbackCompletion(CompletableFuture<Boolean> completion, RollbackBatchState batchState, int preview, EntitySpawnRollbackHandler.Context context) throws InterruptedException {
        int delay = preview == 1 ? 1 : 5;
        int lastChunkCount = -1;
        long stalledTime = 0;

        while (!completion.isDone()) {
            int chunkCount = batchState.chunkCount;
            if (chunkCount != lastChunkCount) {
                lastChunkCount = chunkCount;
                stalledTime = 0;
            }
            stalledTime += delay;
            if (stalledTime > 300000) {
                context.reportFailure("Rollback chunk processing made no progress for 300 seconds (chunk " + chunkCount + " of " + batchState.totalChunks() + ").", null);
                completion.complete(false);
                return false;
            }
            Thread.sleep(delay);
        }

        try {
            return Boolean.TRUE.equals(completion.getNow(Boolean.FALSE));
        }
        catch (Exception e) {
            context.reportFailure("A scheduled rollback chunk task completed exceptionally.", null);
            ErrorReporter.report(e);
            return false;
        }
    }

    static long adaptiveBatchBudgetNanos() {
        double averageTickTime = PaperAdapter.ADAPTER.getAverageTickTime(Bukkit.getServer());
        if (averageTickTime <= 0.0D) {
            averageTickTime = TickTimeMonitor.getEstimatedTickTime();
        }

        return batchBudgetNanos(averageTickTime);
    }

    public static long batchBudgetNanos(double averageTickTime) {
        if (averageTickTime <= 0.0D) {
            return ROLLBACK_BATCH_BUDGET_BASELINE_NANOS;
        }

        // Scale linearly from the 50ms ceiling on an idle server down to the 20ms floor on an overloaded one, so rollbacks mostly expand into idle tick time
        long tickTimeNanos = (long) (averageTickTime * 1_000_000.0D);
        long budgetNanos = ROLLBACK_BATCH_BUDGET_BASELINE_NANOS + ROLLBACK_BATCH_BUDGET_CEILING_NANOS - tickTimeNanos;
        return Math.max(ROLLBACK_BATCH_BUDGET_FLOOR_NANOS, Math.min(ROLLBACK_BATCH_BUDGET_CEILING_NANOS, budgetNanos));
    }

    private static boolean canContinueFoliaBatch(FoliaRollbackBatchState batchState, long batchStart, long batchBudget, WorldBatch<Boolean> worldBatch) {
        if (!batchState.hasNext() || (System.nanoTime() - batchStart) >= batchBudget
                || (worldBatch != null && !worldBatch.canRun())) {
            return false;
        }

        FoliaChunkWork nextWork = batchState.peek();
        return nextWork.world != null && PaperAdapter.ADAPTER.isOwnedByCurrentRegion(nextWork.world, nextWork.chunkX, nextWork.chunkZ);
    }

    private static RollbackProcessor.ChunkSliceResult processChunkEntrySlice(Entry<Long, Integer> entry, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, int rollbackType, int preview, String userString, CommandSender user, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics, long deadlineNanos) {
        long chunkKey = entry.getKey();
        int chunkX = getChunkX(entry);
        int chunkZ = getChunkZ(entry);

        for (Entry<Integer, World> rollbackWorlds : worldMap.entrySet()) {
            int rollbackWorldId = rollbackWorlds.getKey();
            World bukkitRollbackWorld = rollbackWorlds.getValue();
            HashMap<Long, ChunkRows> blockList = dataList.get(rollbackWorldId);
            HashMap<Long, ChunkRows> itemList = itemDataList.get(rollbackWorldId);

            if (!hasChunkWork(rollbackWorldId, chunkKey, dataList, itemDataList, entitySpawnContext)) {
                continue;
            }
            boolean releasePrefetch = true;
            try {
                RollbackProcessor.ChunkSliceResult result = processChunkWorldSlice(chunkX, chunkZ, chunkKey, rollbackWorldId, blockList, itemList, rollbackType, preview, userString, user, bukkitRollbackWorld, inventoryRollback, blockDataCache, entitySpawnContext, sectionLoader, diagnostics, deadlineNanos);
                if (result == RollbackProcessor.ChunkSliceResult.YIELDED) {
                    releasePrefetch = false;
                    return RollbackProcessor.ChunkSliceResult.YIELDED;
                }
                if (result == RollbackProcessor.ChunkSliceResult.FAILED) {
                    return RollbackProcessor.ChunkSliceResult.FAILED;
                }
            }
            finally {
                if (releasePrefetch && sectionLoader != null) {
                    sectionLoader.releasePrefetch(bukkitRollbackWorld, chunkX, chunkZ);
                }
            }
        }

        return RollbackProcessor.ChunkSliceResult.COMPLETED;
    }

    private static final int MAX_ASYNC_CHUNK_WAIT_TICKS = 40;

    private static boolean isEntryPrefetchInFlight(Entry<Long, Integer> entry, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackSectionLoader sectionLoader) {
        int chunkX = getChunkX(entry);
        int chunkZ = getChunkZ(entry);
        for (Entry<Integer, World> worldEntry : worldMap.entrySet()) {
            int worldId = worldEntry.getKey();
            if (!hasChunkWork(worldId, entry.getKey(), dataList, itemDataList, entitySpawnContext)) {
                continue;
            }
            if (sectionLoader.isPrefetchInFlight(worldEntry.getValue(), chunkX, chunkZ)) {
                return true;
            }
        }
        return false;
    }

    private static void prefetchUpcomingFoliaChunks(FoliaRollbackBatchState batchState, boolean inventoryRollback, RollbackSectionLoader sectionLoader, long deadlineNanos) {
        if (inventoryRollback || sectionLoader == null) {
            return;
        }
        int prefetchLimit = Math.min(batchState.index + CHUNK_PREFETCH_DISTANCE, batchState.work.size());
        while (batchState.prefetchIndex < prefetchLimit) {
            if (batchState.prefetchIndex > batchState.index && System.nanoTime() >= deadlineNanos) {
                break;
            }
            FoliaChunkWork work = batchState.work.get(batchState.prefetchIndex);
            if (work.world != null) {
                sectionLoader.prefetchAndPin(work.world, work.chunkX, work.chunkZ);
            }
            batchState.prefetchIndex++;
        }
    }

    private static void prefetchUpcomingChunks(RollbackBatchState batchState, HashMap<Integer, World> worldMap, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, EntitySpawnRollbackHandler.Context entitySpawnContext, boolean inventoryRollback, RollbackSectionLoader sectionLoader, long deadlineNanos) {
        if (inventoryRollback) {
            return;
        }

        int prefetchLimit = Math.min(batchState.index + CHUNK_PREFETCH_DISTANCE, batchState.totalChunks());
        while (batchState.prefetchIndex < prefetchLimit) {
            if (batchState.prefetchIndex > batchState.index && System.nanoTime() >= deadlineNanos) {
                break;
            }
            Entry<Long, Integer> entry = batchState.sortedChunks.get(batchState.prefetchIndex);
            int chunkX = getChunkX(entry);
            int chunkZ = getChunkZ(entry);
            for (Entry<Integer, World> worldEntry : worldMap.entrySet()) {
                int worldId = worldEntry.getKey();
                boolean standardWork = containsChunk(dataList.get(worldId), entry.getKey()) || containsChunk(itemDataList.get(worldId), entry.getKey());
                List<EntitySpawnRollbackHandler.Work> entityWork = entitySpawnContext.getWork(worldId, entry.getKey());
                if (standardWork || EntitySpawnRollbackHandler.requiresChunk(entitySpawnContext, entityWork)) {
                    if (sectionLoader != null) {
                        sectionLoader.prefetchAndPin(worldEntry.getValue(), chunkX, chunkZ);
                    }
                    else {
                        PaperAdapter.ADAPTER.prefetchChunk(worldEntry.getValue(), chunkX, chunkZ);
                    }
                }
            }
            batchState.prefetchIndex++;
        }
    }

    private static int getChunkX(Entry<Long, Integer> entry) {
        return (int) (long) entry.getKey();
    }

    private static int getChunkZ(Entry<Long, Integer> entry) {
        return (int) (entry.getKey() >> 32);
    }

    private static HashMap<Integer, World> getRollbackWorlds(LinkedHashSet<Integer> worldList) {
        HashMap<Integer, World> worldMap = new HashMap<>();
        for (int rollbackWorldId : worldList) {
            String rollbackWorld = WorldUtils.getWorldName(rollbackWorldId);
            if (rollbackWorld.length() == 0) {
                continue;
            }

            World bukkitRollbackWorld = Bukkit.getServer().getWorld(rollbackWorld);
            if (bukkitRollbackWorld == null) {
                continue;
            }

            worldMap.put(rollbackWorldId, bukkitRollbackWorld);
        }

        return worldMap;
    }

    private static boolean hasChunkWork(int worldId, long chunkKey, HashMap<Integer, HashMap<Long, ChunkRows>> dataList, HashMap<Integer, HashMap<Long, ChunkRows>> itemDataList, EntitySpawnRollbackHandler.Context entitySpawnContext) {
        return containsChunk(dataList.get(worldId), chunkKey) || containsChunk(itemDataList.get(worldId), chunkKey) || !entitySpawnContext.getWork(worldId, chunkKey).isEmpty();
    }

    private static List<Object[]> rowsFor(HashMap<Long, ChunkRows> chunks, long key) {
        ChunkRows rows = chunks == null ? null : chunks.get(key);
        return rows == null ? Collections.emptyList() : rows;
    }

    private static boolean entityContainer(Object[] row) {
        return row[14] instanceof Integer source && source == InventorySources.ENTITY_CONTAINER;
    }

    private static boolean trackedKill(Object[] row, Map<Integer, EntitySpawnRecord> records) {
        return (Integer) row[8] == LookupActions.ENTITY_KILL && records.containsKey((Integer) row[7]);
    }

    private static boolean containsChunk(HashMap<Long, ChunkRows> data, long chunkKey) {
        List<Object[]> rows = data == null ? null : data.get(chunkKey);
        return rows != null && !rows.isEmpty();
    }

    private static void completeChunk(Integer chunkCount, int totalChunks, boolean verbose, CommandSender user, int preview, List<Integer> actionList) {
        if (verbose && user != null && preview == 0 && !actionList.contains(LookupActions.ITEM)) {
            Integer chunks = totalChunks;
            Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ROLLBACK_CHUNKS_MODIFIED, chunkCount.toString(), chunks.toString(), (chunks == 1 ? Selector.FIRST : Selector.SECOND)));
        }
    }

    private static RollbackProcessor.ChunkSliceResult processChunkWorldSlice(int chunkX, int chunkZ, long chunkKey, int worldId, HashMap<Long, ChunkRows> blockList, HashMap<Long, ChunkRows> itemList, int rollbackType, int preview, String userString, CommandSender user, World world, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackSectionLoader sectionLoader, RollbackDiagnostics diagnostics, long deadlineNanos) {
        if (preview == 0 && Consumer.isPersistenceHalted()) {
            entitySpawnContext.reportFailure("Database persistence halted during rollback chunk processing.", null);
            return RollbackProcessor.ChunkSliceResult.FAILED;
        }
        List<Object[]> blockData = rowsFor(blockList, chunkKey);
        List<Object[]> itemData = rowsFor(itemList, chunkKey);
        List<EntitySpawnRollbackHandler.Work> entitySpawnWork = entitySpawnContext.getWork(worldId, chunkKey);
        RollbackSectionLoader.Pin chunkPin = (!inventoryRollback && sectionLoader != null) ? sectionLoader.pin(world, chunkX, chunkZ) : null;
        CompletableFuture<Boolean> entitySpawnFuture = null;
        try {
            entitySpawnFuture = dispatchEntitySpawnChunkWork(entitySpawnContext, world, worldId, chunkX, chunkZ, chunkKey, entitySpawnWork);
            if (isFailedCompletedFuture(entitySpawnFuture)) {
                return RollbackProcessor.ChunkSliceResult.FAILED;
            }
            if (blockData.isEmpty() && itemData.isEmpty()) {
                return RollbackProcessor.ChunkSliceResult.COMPLETED;
            }
            return executeChunkBlockAndItemSlice(chunkX, chunkZ, chunkKey, blockData, itemData, rollbackType, preview, userString, user, world, inventoryRollback, blockDataCache, entitySpawnContext, diagnostics, deadlineNanos);
        }
        finally {
            releaseChunkPin(chunkPin, entitySpawnFuture);
        }
    }

    private static CompletableFuture<Boolean> dispatchEntitySpawnChunkWork(EntitySpawnRollbackHandler.Context entitySpawnContext, World world, int worldId, int chunkX, int chunkZ, long chunkKey, List<EntitySpawnRollbackHandler.Work> entitySpawnWork) {
        if (entitySpawnWork.isEmpty() || !entitySpawnContext.claimChunkWork(worldId, chunkKey)) {
            return null;
        }
        CompletableFuture<Boolean> future = EntitySpawnRollbackHandler.processChunk(entitySpawnContext, world, chunkX, chunkZ, entitySpawnWork);
        entitySpawnContext.addPending(future);
        return future;
    }

    private static boolean isFailedCompletedFuture(CompletableFuture<Boolean> future) {
        return future != null && future.isDone() && !Boolean.TRUE.equals(future.getNow(Boolean.FALSE));
    }

    private static RollbackProcessor.ChunkSliceResult executeChunkBlockAndItemSlice(int chunkX, int chunkZ, long chunkKey, List<Object[]> blockData, List<Object[]> itemData, int rollbackType, int preview, String userString, CommandSender user, World world, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context entitySpawnContext, RollbackDiagnostics diagnostics, long deadlineNanos) {
        Player rollbackPlayer = user instanceof Player ? (Player) user : null;
        if (!entitySpawnContext.beginMutation()) {
            return RollbackProcessor.ChunkSliceResult.FAILED;
        }
        RollbackCounters counters = new RollbackCounters();
        try {
            return RollbackProcessor.processChunkSlice(chunkX, chunkZ, chunkKey, blockData, itemData, rollbackType, preview, userString, rollbackPlayer, world, inventoryRollback, blockDataCache, entitySpawnContext, counters, entitySpawnContext.snapshotBuilder(), diagnostics, deadlineNanos);
        }
        finally {
            entitySpawnContext.addChunkCounts(counters);
            entitySpawnContext.endMutation();
        }
    }

    private static void releaseChunkPin(RollbackSectionLoader.Pin chunkPin, CompletableFuture<Boolean> entitySpawnFuture) {
        if (chunkPin == null) {
            return;
        }
        if (entitySpawnFuture != null && !entitySpawnFuture.isDone()) {
            entitySpawnFuture.whenComplete((ignored, error) -> chunkPin.close());
        }
        else {
            chunkPin.close();
        }
    }

    private static final class RegionBucketKey {
        private final int worldId;
        private final int regionX;
        private final int regionZ;

        private RegionBucketKey(int worldId, int regionX, int regionZ) {
            this.worldId = worldId;
            this.regionX = regionX;
            this.regionZ = regionZ;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RegionBucketKey)) {
                return false;
            }
            RegionBucketKey other = (RegionBucketKey) o;
            return worldId == other.worldId && regionX == other.regionX && regionZ == other.regionZ;
        }

        @Override
        public int hashCode() {
            int result = worldId;
            result = 31 * result + regionX;
            result = 31 * result + regionZ;
            return result;
        }
    }

    private static final class RollbackBatchState {
        private final List<Entry<Long, Integer>> sortedChunks;
        private int index = 0;
        private int prefetchIndex = 0;
        private int chunkWaitTicks = 0;
        private long nanosSinceTickYield = 0L;
        private volatile int chunkCount = 0;

        private RollbackBatchState(List<Entry<Long, Integer>> sortedChunks) {
            this.sortedChunks = sortedChunks;
        }

        private boolean hasNext() {
            return index < sortedChunks.size();
        }

        private Entry<Long, Integer> peek() {
            return sortedChunks.get(index);
        }

        private Entry<Long, Integer> next() {
            return sortedChunks.get(index++);
        }

        private int totalChunks() {
            return sortedChunks.size();
        }
    }

    static final class FoliaRegionTickBudget {
        private int tick;
        private java.util.UUID anchorWorldId;
        private int anchorX, anchorZ;
        private long spentNanos;

        long remainingBudgetNanos(int currentTick, World world, int chunkX, int chunkZ, long ceilingNanos) {
            // A worker may tick multiple regions with coincident local tick numbers. Reuse its budget
            // only when the previous anchor still belongs to this region in the same tick.
            if (anchorWorldId == null || !anchorWorldId.equals(world.getUID()) || currentTick != tick
                    || !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(world, anchorX, anchorZ)) {
                tick = currentTick;
                anchorWorldId = world.getUID();
                anchorX = chunkX;
                anchorZ = chunkZ;
                spentNanos = 0L;
            }
            return Math.max(0L, ceilingNanos - spentNanos);
        }

        void recordSpent(long elapsedNanos) {
            if (elapsedNanos > 0L) {
                spentNanos += elapsedNanos;
            }
        }
    }

    private static final class FoliaRollbackBatchState {
        private final List<FoliaChunkWork> work;
        private final int totalChunks;
        private final AtomicInteger sharedChunkCount;
        private int index = 0;
        private int prefetchIndex = 0;
        private int chunkWaitTicks = 0;

        private FoliaRollbackBatchState(List<FoliaChunkWork> work, int totalChunks, AtomicInteger sharedChunkCount) {
            this.work = work;
            this.totalChunks = totalChunks;
            this.sharedChunkCount = sharedChunkCount;
        }

        private boolean hasNext() {
            return index < work.size();
        }

        private FoliaChunkWork next() {
            return work.get(index++);
        }

        private FoliaChunkWork peek() {
            return work.get(index);
        }
    }

    private static final class FoliaChunkWork {
        private final long chunkKey;
        private final int chunkX;
        private final int chunkZ;
        private final int worldId;
        private final World world;
        private final HashMap<Long, ChunkRows> blockList;
        private final HashMap<Long, ChunkRows> itemList;
        private final boolean lastWorldForChunk;

        private FoliaChunkWork(long chunkKey, int chunkX, int chunkZ, int worldId, World world, HashMap<Long, ChunkRows> blockList, HashMap<Long, ChunkRows> itemList, boolean lastWorldForChunk) {
            this.chunkKey = chunkKey;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.worldId = worldId;
            this.world = world;
            this.blockList = blockList;
            this.itemList = itemList;
            this.lastWorldForChunk = lastWorldForChunk;
        }
    }

    private static boolean awaitChunkTasks(List<CompletableFuture<Boolean>> futures, int preview, EntitySpawnRollbackHandler.Context context) throws InterruptedException {
        return awaitChunkTasks(futures, preview, context, null, null);
    }

    private static boolean awaitChunkTasks(List<CompletableFuture<Boolean>> futures, int preview, EntitySpawnRollbackHandler.Context context, WorldBatch<Boolean> worldBatch, RollbackDiagnostics diagnostics) throws InterruptedException {
        if (futures.isEmpty()) {
            return true;
        }
        if (worldBatch != null && futures.size() == 1) {
            return awaitSingleWorldBatchTask(worldBatch, context, diagnostics);
        }
        if (!waitForAllChunkFutures(futures, context, diagnostics)) {
            return false;
        }
        return allChunkFuturesSucceeded(futures, context, diagnostics);
    }

    private static boolean awaitSingleWorldBatchTask(WorldBatch<Boolean> worldBatch, EntitySpawnRollbackHandler.Context context, RollbackDiagnostics diagnostics) throws InterruptedException {
        try {
            return Boolean.TRUE.equals(worldBatch.await(300_000L, null));
        }
        catch (CancellationException cancelled) {
            return false;
        }
        catch (TimeoutException timeout) {
            reportTaskTimeout("Timed out after 300 seconds waiting for scheduled rollback tasks.", timeout, context, diagnostics);
            return false;
        }
        catch (ExecutionException e) {
            reportTaskException("A scheduled rollback task completed exceptionally.", e, context, diagnostics);
            return false;
        }
    }

    private static boolean waitForAllChunkFutures(List<CompletableFuture<Boolean>> futures, EntitySpawnRollbackHandler.Context context, RollbackDiagnostics diagnostics) throws InterruptedException {
        CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(300L);
        while (!all.isDone()) {
            if (context != null && context.isCancelled()) {
                return false;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                reportTaskTimeout("Timed out after 300 seconds waiting for scheduled rollback tasks.", null, context, diagnostics);
                return false;
            }
            try {
                all.get(Math.min(WorldBatch.WATCHDOG_INTERVAL_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))), TimeUnit.MILLISECONDS);
            }
            catch (TimeoutException ignored) {
                // Re-check cancellation and remaining budget on each watchdog interval.
            }
            catch (ExecutionException ignored) {
                break;
            }
        }
        return true;
    }

    private static boolean allChunkFuturesSucceeded(List<CompletableFuture<Boolean>> futures, EntitySpawnRollbackHandler.Context context, RollbackDiagnostics diagnostics) {
        for (CompletableFuture<Boolean> future : futures) {
            Boolean result;
            try {
                result = future.getNow(Boolean.FALSE);
            }
            catch (Exception e) {
                reportTaskException("A scheduled rollback task completed exceptionally.", e, context, diagnostics);
                return false;
            }
            if (!Boolean.TRUE.equals(result)) {
                return false;
            }
        }
        return true;
    }

    private static void reportTaskTimeout(String message, TimeoutException timeout, EntitySpawnRollbackHandler.Context context, RollbackDiagnostics diagnostics) {
        if (diagnostics != null) {
            diagnostics.report(message, timeout);
        }
        else if (context != null) {
            context.reportFailure(message, null);
        }
    }

    private static void reportTaskException(String message, Exception exception, EntitySpawnRollbackHandler.Context context, RollbackDiagnostics diagnostics) {
        if (diagnostics != null) {
            diagnostics.report(message, exception);
            return;
        }
        if (context != null) {
            context.reportFailure(message, null);
        }
        ErrorReporter.report(exception);
    }

}

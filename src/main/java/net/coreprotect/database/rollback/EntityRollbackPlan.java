package net.coreprotect.database.rollback;

import static top.minesunshineone.hyperprotect.rollback.EntityReplayRows.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.entity.EntityType;

import net.coreprotect.database.rollback.EntitySpawnRollbackHandler.NoWorldTransition;
import net.coreprotect.database.rollback.EntitySpawnRollbackHandler.Work;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.utility.EntitySpawnTracking;

/** Resolves composite spawn/kill pairs before assigning the remaining inventory transactions. */
final class EntityRollbackPlan {
    private final int rollbackType;
    private final int preview;
    private final Map<Integer, List<Object[]>> containerRowsByTrackingId;
    final List<Work> scheduledWork = new ArrayList<>();
    final List<NoWorldTransition> directTransitions = new ArrayList<>();
    final Set<Integer> requiredRows = new HashSet<>();
    private final Set<Integer> pairedKillRows = new HashSet<>();
    private final Set<Integer> compositeSpawnRows = new HashSet<>();
    private final Set<Integer> skippedCompositeRows = new HashSet<>();

    private EntityRollbackPlan(int rollbackType, int preview, Map<Integer, List<Object[]>> containerRowsByTrackingId) {
        this.rollbackType = rollbackType;
        this.preview = preview;
        this.containerRowsByTrackingId = containerRowsByTrackingId;
    }

    private List<Object[]> getTransactions(int trackingRowId) {
        return containerRowsByTrackingId.getOrDefault(trackingRowId, Collections.emptyList());
    }

    private void consumeTrackingRow(int trackingRowId) {
        containerRowsByTrackingId.remove(trackingRowId);
        if (preview == 0) {
            requiredRows.add(trackingRowId);
        }
    }

    static EntityRollbackPlan build(List<Object[]> rows, Map<Integer, EntitySpawnRecord> records,
            List<Object[]> killRows, Map<Integer, EntitySpawnRecord> killRecords, Map<Integer, List<Object>> killData,
            List<Object[]> containerRows, int rollbackType, boolean inventoryRollback, int preview) {
        Map<Integer, List<Object[]>> containerRowsByTrackingId = groupContainerRows(containerRows, rollbackType, inventoryRollback);
        EntityRollbackPlan plan = new EntityRollbackPlan(rollbackType, preview, containerRowsByTrackingId);
        Map<Integer, Object[]> killRowsById = indexEligibleKillRows(killRows, rollbackType);

        plan.prepareCompositeRows(rows, records, killRowsById, killRecords, killData);
        plan.prepareSpawnRows(rows, records);
        plan.prepareKillRows(killRows, killRecords, killData);
        plan.prepareContainerRows(records);

        if (!plan.skippedCompositeRows.isEmpty()) {
            Rollback.warnSkippedEntityRows("Skipping tracked entity spawn rows with missing kill data", plan.skippedCompositeRows);
        }

        return plan;
    }

    private static Map<Integer, Object[]> indexEligibleKillRows(List<Object[]> killRows, int rollbackType) {
        Map<Integer, Object[]> killRowsById = new HashMap<>();
        for (Object[] row : killRows) {
            int killRowId = (Integer) row[7];
            if (isEligible(row, rollbackType)) {
                killRowsById.put(killRowId, row);
            }
        }
        return killRowsById;
    }

    private void prepareCompositeRows(List<Object[]> rows, Map<Integer, EntitySpawnRecord> records,
            Map<Integer, Object[]> killRowsById, Map<Integer, EntitySpawnRecord> killRecords, Map<Integer, List<Object>> killData) {
        for (Object[] row : rows) {
            EntitySpawnRecord record = records.get((Integer) row[7]);
            if (record != null && record.isRemoved() && record.getKillRowId() > 0 && isEligible(row, rollbackType)) {
                prepareCompositeRow(row, record, killRowsById, killRecords, killData);
            }
        }
    }

    private void prepareCompositeRow(Object[] row, EntitySpawnRecord record,
            Map<Integer, Object[]> killRowsById, Map<Integer, EntitySpawnRecord> killRecords, Map<Integer, List<Object>> killData) {
        int killRowId = record.getKillRowId();
        Object[] killRow = killRowsById.get(killRowId);
        EntitySpawnRecord killRecord = killRecords.get(killRowId);
        if (killRow == null || killRecord == null || killRecord.getRowId() != record.getRowId()) {
            return;
        }

        List<Object[]> transactions = getTransactions(record.getRowId());
        if (rollbackType == 0) {
            prepareCompositeRollback(row, killRow, record, killData.get(killRowId), transactions);
        }
        else if (rollbackType == 1) {
            pairedKillRows.add(killRowId);
            compositeSpawnRows.add(record.getRowId());
            directTransitions.add(NoWorldTransition.compositeRestore(
                    record, (Long) row[0], (Long) killRow[0], rowTime(row), rowTime(killRow), transactions));
            consumeTrackingRow(record.getRowId());
        }
    }

    private void prepareCompositeRollback(Object[] row, Object[] killRow,
            EntitySpawnRecord record, List<Object> data, List<Object[]> transactions) {
        int rowId = record.getRowId();
        pairedKillRows.add(record.getKillRowId());
        EntityType type = EntitySpawnTracking.resolveKillType((Integer) killRow[6], data);
        Location location = resolveKillRestoreLocation(killRow, type, data);
        if (data == null || location == null || !isValidEntityType(type)) {
            skippedCompositeRows.add(rowId);
            return;
        }

        long spawnBlockRowId = (Long) row[0];
        long killBlockRowId = (Long) killRow[0];
        long spawnBlockRowTime = rowTime(row);
        long killBlockRowTime = rowTime(killRow);
        compositeSpawnRows.add(rowId);
        if (transactions.isEmpty() && EntitySpawnTracking.isPlacedEntityType(type)) {
            byte[] state = serializeKillState(data);
            if (state == null) {
                skippedCompositeRows.add(rowId);
                return;
            }
            directTransitions.add(NoWorldTransition.compositeRollback(
                    record, spawnBlockRowId, killBlockRowId, spawnBlockRowTime, killBlockRowTime, location, state));
        }
        else {
            scheduledWork.add(Work.compositeRollback(
                    spawnBlockRowId, killBlockRowId, spawnBlockRowTime, killBlockRowTime,
                    record.getKillRowId(), record, type, location, data, transactions));
        }
        consumeTrackingRow(rowId);
    }

    private void prepareSpawnRows(List<Object[]> rows, Map<Integer, EntitySpawnRecord> records) {
        for (Object[] row : rows) {
            EntitySpawnRecord record = records.get((Integer) row[7]);
            if (record == null || compositeSpawnRows.contains(record.getRowId()) || !isEligible(row, rollbackType)) {
                continue;
            }
            Work work = createSpawnWork(row, record);
            if (work != null) {
                scheduledWork.add(work);
                consumeTrackingRow(record.getRowId());
            }
        }
    }

    private Work createSpawnWork(Object[] row, EntitySpawnRecord record) {
        long blockRowId = (Long) row[0];
        long blockRowTime = rowTime(row);
        List<Object[]> transactions = getTransactions(record.getRowId());
        if (rollbackType == 0) {
            if (record.isRemoved()) {
                return null;
            }
            Location location = getRemovalLocation(record);
            return location == null ? null : Work.spawnRemoval(blockRowId, blockRowTime, record, location, transactions);
        }

        Location location = record.getLocation();
        EntityType type = EntitySpawnTracking.resolveSpawnType((Integer) row[6], record.getState());
        if (record.getState() == null || location == null || !isValidEntityType(type)) {
            return null;
        }
        return Work.spawnRestore(blockRowId, blockRowTime, record, type, location, transactions);
    }

    private void prepareKillRows(List<Object[]> killRows,
            Map<Integer, EntitySpawnRecord> killRecords, Map<Integer, List<Object>> killData) {
        for (Object[] row : killRows) {
            int killRowId = (Integer) row[7];
            EntitySpawnRecord record = killRecords.get(killRowId);
            if (record == null || pairedKillRows.contains(killRowId) || !isEligible(row, rollbackType)) {
                continue;
            }
            Work work = createKillWork(row, killRowId, record, killData);
            if (work != null) {
                scheduledWork.add(work);
                consumeTrackingRow(record.getRowId());
            }
        }
    }

    private Work createKillWork(Object[] row, int killRowId,
            EntitySpawnRecord record, Map<Integer, List<Object>> killData) {
        long blockRowId = (Long) row[0];
        long blockRowTime = rowTime(row);
        List<Object[]> transactions = getTransactions(record.getRowId());
        if (rollbackType == 0) {
            List<Object> data = killData.get(killRowId);
            EntityType type = EntitySpawnTracking.resolveKillType((Integer) row[6], data);
            Location location = resolveKillRestoreLocation(row, type, data);
            if (!record.isRemoved() || data == null || location == null || !isValidEntityType(type)) {
                return null;
            }
            return Work.killRollback(blockRowId, blockRowTime, killRowId, record, type, location, data, transactions);
        }
        if (record.isRemoved()) {
            return null;
        }
        Location location = getRemovalLocation(record);
        return location == null ? null : Work.killRestore(blockRowId, blockRowTime, killRowId, record, location, transactions);
    }

    private void prepareContainerRows(Map<Integer, EntitySpawnRecord> records) {
        for (Map.Entry<Integer, List<Object[]>> entry : containerRowsByTrackingId.entrySet()) {
            EntitySpawnRecord record = records.get(entry.getKey());
            if (record == null || record.isRemoved()) {
                continue;
            }
            Location location = getRemovalLocation(record);
            if (location == null) {
                continue;
            }
            scheduledWork.add(Work.container(record, location, entry.getValue(), rollbackType));
            if (preview == 0) {
                requiredRows.add(record.getRowId());
            }
        }
    }

    private static Location resolveKillRestoreLocation(Object[] killRow, EntityType type, List<Object> data) {
        Location location = getRowLocation(killRow);
        if (location != null && EntitySpawnTracking.isPlacedEntityType(type)) {
            Location exactLocation = EntitySpawnTracking.getKillRestoreLocation(location.getWorld(), data);
            if (exactLocation != null) {
                return exactLocation;
            }
        }
        return location;
    }

    private static boolean isValidEntityType(EntityType type) {
        return type != null && type != EntityType.UNKNOWN;
    }

    private static Location getRemovalLocation(EntitySpawnRecord record) {
        Location cached = EntitySpawnTracking.getCachedLocation(record.getUuid());
        return cached == null ? record.getLocation() : cached;
    }
}

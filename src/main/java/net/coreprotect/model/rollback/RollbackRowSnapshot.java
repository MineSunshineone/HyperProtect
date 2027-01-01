package net.coreprotect.model.rollback;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrays;

public final class RollbackRowSnapshot {

    public static final int DEFAULT_BATCH_SIZE = 500;
    public static final RollbackRowSnapshot EMPTY = new RollbackRowSnapshot(
            TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, 0L, 0L, false);

    private final TableRows blockRows;
    private final TableRows containerRows;
    private final TableRows itemRows;
    private final TableRows entityContainerRows;
    private final TableRows signRows;
    private final long minTime;
    private final long maxTime;
    private final boolean hasTimeBounds;

    private RollbackRowSnapshot(TableRows blockRows, TableRows containerRows, TableRows itemRows,
            TableRows entityContainerRows, TableRows signRows, long minTime, long maxTime, boolean hasTimeBounds) {
        this.blockRows = blockRows;
        this.containerRows = containerRows;
        this.itemRows = itemRows;
        this.entityContainerRows = entityContainerRows;
        this.signRows = signRows;
        this.minTime = minTime;
        this.maxTime = maxTime;
        this.hasTimeBounds = hasTimeBounds;
    }

    public boolean isEmpty() {
        return blockRows.isEmpty()
                && containerRows.isEmpty()
                && itemRows.isEmpty()
                && entityContainerRows.isEmpty()
                && signRows.isEmpty();
    }

    public int totalRowCount() {
        return blockRows.size()
                + containerRows.size()
                + itemRows.size()
                + entityContainerRows.size()
                + signRows.size();
    }

    public long[] blockRowIds() {
        return blockRows.rowIds();
    }

    public long[] containerRowIds() {
        return containerRows.rowIds();
    }

    public long[] itemRowIds() {
        return itemRows.rowIds();
    }

    public long[] entityContainerRowIds() {
        return entityContainerRows.rowIds();
    }

    public long[] signRowIds() {
        return signRows.rowIds();
    }

    public TableRows blockRows() {
        return blockRows;
    }

    public TableRows containerRows() {
        return containerRows;
    }

    public TableRows itemRows() {
        return itemRows;
    }

    public TableRows entityContainerRows() {
        return entityContainerRows;
    }

    public TableRows signRows() {
        return signRows;
    }

    public boolean hasTimeBounds() {
        return hasTimeBounds;
    }

    public long minTime() {
        return minTime;
    }

    public long maxTime() {
        return maxTime;
    }

    public List<String> batchedBlockIds() {
        return batchIdLists(blockRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedContainerIds() {
        return batchIdLists(containerRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedItemIds() {
        return batchIdLists(itemRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedEntityContainerIds() {
        return batchIdLists(entityContainerRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedSignIds() {
        return batchIdLists(signRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public static final class TableRows {
        public static final TableRows EMPTY = new TableRows(new long[0], new long[0], new long[0], new long[0]);

        private final long[] allRowIds;
        private final long[] timedRowIds;
        private final long[] timedRowTimes;
        private final long[] untimedRowIds;

        private TableRows(long[] allRowIds, long[] timedRowIds, long[] timedRowTimes, long[] untimedRowIds) {
            this.allRowIds = allRowIds;
            this.timedRowIds = timedRowIds;
            this.timedRowTimes = timedRowTimes;
            this.untimedRowIds = untimedRowIds;
        }

        public boolean isEmpty() {
            return allRowIds.length == 0;
        }

        public int size() {
            return allRowIds.length;
        }

        public long[] rowIds() {
            return allRowIds.clone();
        }

        public boolean hasTimedPairs() {
            return timedRowIds.length > 0;
        }

        public long[] timedRowIds() {
            return timedRowIds.clone();
        }

        public long[] timedRowTimes() {
            return timedRowTimes.clone();
        }

        public long[] untimedRowIds() {
            return untimedRowIds.clone();
        }

        /** Only the current batch is copied. Callers never receive the snapshot's backing arrays. */
        public record Batch(long[] ids, long[] times) {}

        private static int batches(int length) {
            return Math.ceilDiv(length, DEFAULT_BATCH_SIZE);
        }

        public int batchCount(boolean paired) {
            return paired ? batches(timedRowIds.length) + batches(untimedRowIds.length) : batches(size());
        }

        public Batch batch(int index, boolean paired) {
            Objects.checkIndex(index, batchCount(paired));
            int timed = paired ? batches(timedRowIds.length) : 0;
            boolean hasTimes = index < timed;
            long[] ids = paired ? untimedRowIds : allRowIds;
            if (hasTimes) ids = timedRowIds;
            int start = (hasTimes ? index : index - timed) * DEFAULT_BATCH_SIZE;
            int end = start + Math.min(DEFAULT_BATCH_SIZE, ids.length - start);
            return new Batch(Arrays.copyOfRange(ids, start, end),
                    hasTimes ? Arrays.copyOfRange(timedRowTimes, start, end) : null);
        }
    }

    public static List<String> batchIdLists(long[] ids, int batchSize) {
        if (ids == null || ids.length == 0) {
            return Collections.emptyList();
        }
        int effectiveBatchSize = Math.max(1, batchSize);
        List<String> batches = new ArrayList<>((ids.length + effectiveBatchSize - 1) / effectiveBatchSize);
        for (int start = 0; start < ids.length; start += effectiveBatchSize) {
            int end = Math.min(start + effectiveBatchSize, ids.length);
            StringJoiner joiner = new StringJoiner(",");
            for (int index = start; index < end; index++) {
                joiner.add(Long.toString(ids[index]));
            }
            batches.add(joiner.toString());
        }
        return batches;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Long2LongOpenHashMap blockRows = new Long2LongOpenHashMap();
        private final Long2LongOpenHashMap containerRows = new Long2LongOpenHashMap();
        private final Long2LongOpenHashMap itemRows = new Long2LongOpenHashMap();
        private final Long2LongOpenHashMap entityContainerRows = new Long2LongOpenHashMap();
        private final Long2LongOpenHashMap signRows = new Long2LongOpenHashMap();
        private long minTime = Long.MAX_VALUE;
        private long maxTime = Long.MIN_VALUE;

        // Folia regions publish concurrently. Keep the ID/time pair and its bounds under one lock.
        public synchronized void record(int target, long rowId, long time) {
            if (rowId <= 0L) return;
            Long2LongOpenHashMap rows = switch (target) {
                case RollbackUpdateTargets.BLOCK, RollbackUpdateTargets.BLOCK_INVENTORY -> blockRows;
                case RollbackUpdateTargets.CONTAINER, RollbackUpdateTargets.INVENTORY_CONTAINER -> containerRows;
                case RollbackUpdateTargets.INVENTORY_ITEM -> itemRows;
                case RollbackUpdateTargets.ENTITY_CONTAINER -> entityContainerRows;
                case RollbackUpdateTargets.SIGN -> signRows;
                default -> null;
            };
            if (rows == null) return;
            // An untimed legacy entry can be upgraded once. Keep the first known timestamp.
            long previous = rows.putIfAbsent(rowId, time >= 0 ? time : -1L);
            if (time >= 0) {
                if (previous == -1L) rows.put(rowId, time);
                minTime = Math.min(minTime, time);
                maxTime = Math.max(maxTime, time);
            }
        }

        public void recordRow(int target, Object[] row) {
            if (row == null || row.length == 0 || !(row[0] instanceof Number)) {
                return;
            }
            long rowId = ((Number) row[0]).longValue();
            long time = row.length > 1 && row[1] instanceof Number ? ((Number) row[1]).longValue() : -1L;
            record(target, rowId, time);
        }

        public void recordRows(int target, Collection<Object[]> rows) {
            if (rows == null || rows.isEmpty()) {
                return;
            }
            for (Object[] row : rows) {
                recordRow(target, row);
            }
        }

        public synchronized RollbackRowSnapshot build() {
            TableRows blocks = toTableRows(blockRows);
            TableRows containers = toTableRows(containerRows);
            TableRows items = toTableRows(itemRows);
            TableRows entityContainers = toTableRows(entityContainerRows);
            TableRows signs = toTableRows(signRows);
            if (blocks.isEmpty() && containers.isEmpty() && items.isEmpty()
                    && entityContainers.isEmpty() && signs.isEmpty()) {
                return EMPTY;
            }
            boolean hasBounds = minTime <= maxTime;
            return new RollbackRowSnapshot(blocks, containers, items, entityContainers, signs,
                    hasBounds ? minTime : 0L, hasBounds ? maxTime : 0L, hasBounds);
        }

        private static TableRows toTableRows(Long2LongOpenHashMap rows) {
            if (rows.isEmpty()) return TableRows.EMPTY;
            int known = 0;
            for (var times = rows.values().iterator(); times.hasNext();) {
                if (times.nextLong() >= 0) known++;
            }
            long[] timedIds = new long[known];
            long[] times = new long[known];
            long[] untimed = new long[rows.size() - known];
            int t = 0, u = 0;
            for (var entries = rows.long2LongEntrySet().fastIterator(); entries.hasNext();) {
                var entry = entries.next();
                if (entry.getLongValue() < 0) {
                    untimed[u++] = entry.getLongKey();
                }
                else {
                    times[t] = entry.getLongValue();
                    timedIds[t++] = entry.getLongKey();
                }
            }
            Arrays.sort(untimed);
            if (known == 0) return new TableRows(untimed, timedIds, times, untimed);
            LongArrays.radixSort(times, timedIds);
            // Chronological inserts usually have increasing IDs: share the immutable array in that case.
            long[] all = timedIds;
            if (u > 0 || !increasing(timedIds)) {
                all = Arrays.copyOf(timedIds, rows.size());
                System.arraycopy(untimed, 0, all, known, u);
                Arrays.sort(all);
            }
            return new TableRows(all, timedIds, times, untimed);
        }

        private static boolean increasing(long[] ids) {
            for (int i = 1; i < ids.length; i++) {
                if (ids[i] < ids[i - 1]) return false;
            }
            return true;
        }
    }
}

package net.coreprotect.consumer;

import java.nio.file.Path;
import java.util.function.Consumer;

import top.minesunshineone.hyperprotect.config.MemoryPolicy;
import top.minesunshineone.hyperprotect.ingest.AuditIngestQueue;
import top.minesunshineone.hyperprotect.ingest.SpillCodec;

/**
 * Bounded ingestion queue. Normal records retain FIFO order across memory, disk and
 * live-object overflow; only explicit priority retries may bypass older events.
 * Under hard exhaustion machine events are shed and critical publications fail explicitly.
 */
public final class BoundedDiskSpillQueue {

    public static final double DEFAULT_QUEUE_MEMORY_PERCENT = MemoryPolicy.AUTO_QUEUE_FRACTION;
    public static final int DEFAULT_MIN_MEMORY_MB = MemoryPolicy.AUTO_QUEUE_MIN_MIB;
    public static final int DEFAULT_MAX_MEMORY_MB = MemoryPolicy.AUTO_QUEUE_MAX_MIB;
    private static final int ESTIMATED_BYTES_PER_RECORD = 512;
    private static final int MIN_CAPACITY = 4096;
    private static final int MAX_CAPACITY = 1 << 20; // 1,048,576
    public enum OfferOutcome {
        ENQUEUED_MEMORY,
        ENQUEUED_PRIORITY,
        SPILLED_DISK,
        DROPPED_MACHINE_OVERLOAD
    }

    private final AuditIngestQueue queue;

    public BoundedDiskSpillQueue(Path spillDirectory) {
        this(computeHeapScaledCapacity(Runtime.getRuntime().maxMemory(), DEFAULT_QUEUE_MEMORY_PERCENT, DEFAULT_MIN_MEMORY_MB, DEFAULT_MAX_MEMORY_MB),
                spillDirectory,
                computeHeapScaledMemoryBytes(Runtime.getRuntime().maxMemory(), DEFAULT_QUEUE_MEMORY_PERCENT, DEFAULT_MIN_MEMORY_MB, DEFAULT_MAX_MEMORY_MB) * MemoryPolicy.AUTO.spillMultiplier());
    }

    public BoundedDiskSpillQueue(int maxInMemoryCapacity, Path spillDirectory, long maxSpillBytes) {
        queue = new AuditIngestQueue(clampPow2(maxInMemoryCapacity, 16, MAX_CAPACITY), spillDirectory, maxSpillBytes);
    }

    public static long computeHeapScaledMemoryBytes(long maxHeapBytes, double percent, int minMb, int maxMb) {
        long minBytes = Math.max(1L, minMb) * 1024L * 1024L;
        long maxBytes = Math.max(minBytes, Math.max(1L, maxMb) * 1024L * 1024L);
        long computed = Math.round(Math.max(0L, maxHeapBytes) * Math.max(0.0, percent));
        return Math.max(minBytes, Math.min(maxBytes, computed));
    }

    public static int computeCapacityFromBytes(long memBytes) {
        long safeBytes = Math.max(1L, memBytes);
        long records = safeBytes / ESTIMATED_BYTES_PER_RECORD;
        int bounded = (int) Math.min(MAX_CAPACITY, Math.max(MIN_CAPACITY, records));
        return Math.max(MIN_CAPACITY, Integer.highestOneBit(bounded));
    }

    public static int computeHeapScaledCapacity(long maxHeapBytes, double percent, int minMb, int maxMb) {
        long memBytes = computeHeapScaledMemoryBytes(maxHeapBytes, percent, minMb, maxMb);
        return computeCapacityFromBytes(memBytes);
    }

    public OfferOutcome offer(ConsumerRecord record, boolean priorityFirst, boolean critical) {
        return queue.offer(record, priorityFirst, critical);
    }

    public int drainTo(Consumer<ConsumerRecord> sink, int maxBatch) { return queue.drainTo(sink, maxBatch); }
    int drainToBuffer(Consumer<ConsumerRecord> sink, int maxBatch) { return queue.drainToBuffer(sink, maxBatch); }
    void afterAttempt(int processId, int firstSize, int secondSize) { queue.afterAttempt(processId, firstSize, secondSize); }
    public AuditIngestQueue.Load loadSnapshot() { return queue.loadSnapshot(); }
    boolean hasSpillDirectory() { return queue.hasSpillDirectory(); }
    public long maxSpillBytes() { return queue.maxSpillBytes(); }
    public void setMaxSpillBytes(long size) { queue.setMaxSpillBytes(size); }
    public int inMemorySize() { return queue.inMemorySize(); }
    public long spilledSize() { return queue.spilledSize(); }
    public long totalPendingCount() { return queue.totalPendingCount(); }
    public long droppedMachineCount() { return queue.droppedMachineCount(); }
    public long corruptRecordCount() { return queue.corruptRecordCount(); }
    public long recoveredCount() { return queue.recoveredCount(); }
    public int maxInMemoryCapacity() { return queue.maxInMemoryCapacity(); }
    public long currentSpillBytes() { return queue.currentSpillBytes(); }

    public long estimatedResidentBytes() {
        AuditIngestQueue.Load load = queue.loadSnapshot();
        // Retrying rows are a subset of buffered, not a separate allocation.
        return ((long) load.mainUsed() + load.reserve()) * ESTIMATED_BYTES_PER_RECORD + queue.residentFrameBytes();
    }
    public boolean isEmpty() { return queue.isEmpty(); }
    public void clear() { queue.clear(); }

    static byte[] encodeRecord(ConsumerRecord record) { return SpillCodec.encodeRecord(record); }
    static ConsumerRecord decodeRecord(byte[] bytes) { return SpillCodec.decodeRecord(bytes); }

    private static int clampPow2(int value, int min, int max) {
        int clamped = Math.max(min, Math.min(max, value));
        int pow2 = Integer.highestOneBit(clamped);
        if (pow2 < clamped) {
            pow2 <<= 1;
        }
        return Math.max(min, Math.min(max, pow2));
    }
}

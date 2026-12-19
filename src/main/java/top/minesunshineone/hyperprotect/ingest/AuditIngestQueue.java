package top.minesunshineone.hyperprotect.ingest;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.jctools.queues.MpscChunkedArrayQueue;

import net.coreprotect.consumer.BoundedDiskSpillQueue.OfferOutcome;
import net.coreprotect.consumer.ConsumerRecord;

/** Bounded admission, priority retries, disk fences and consumer-side capacity accounting. */
public final class AuditIngestQueue {
    // Unsupported live payloads must retain their concrete type until the consumer handles them.
    private record LiveEntry(long diskFence, ConsumerRecord record) {}
    private long diskOffers;
    private final Deque<LiveEntry> overflow = new ArrayDeque<>();
    private final MpscChunkedArrayQueue<ConsumerRecord> mpscQueue;
    private final Deque<ConsumerRecord> priorityQueue = new ArrayDeque<>();
    private final int maxInMemoryCapacity;

    private final Path spillDirectory;
    private volatile long maxSpillBytes;
    private final SpillStore store;
    private final Object drainLock = new Object();
    private long diskReads;
    // Records in the consumer's retry buffers still own their admission slots.
    private int retained;
    private final int[] retry = new int[2];

    public record Load(int queued, int buffered, int retrying, int reserve, int capacity) {
        public int mainUsed() { return queued + buffered; }
    }

    public synchronized Load loadSnapshot() {
        return new Load(mpscQueue.size(), retained, retry[0] + retry[1], (int) priorityCount.get(), maxInMemoryCapacity);
    }

    // Count only rows that survived a processing attempt. A new batch is in flight, not a retry.
    public synchronized void afterAttempt(int processId, int firstSize, int secondSize) {
        retained = firstSize + secondSize;
        retry[0] = processId == 0 ? firstSize : Math.min(retry[0], firstSize);
        retry[1] = processId == 1 ? secondSize : Math.min(retry[1], secondSize);
    }

    public synchronized void reconcileBuffered(int size) {
        retained = Math.max(0, size);
        retry[0] = retry[1] = 0;
    }

    private boolean memoryAvailable() {
        return retained == 0 || mpscQueue.size() < maxInMemoryCapacity - retained;
    }
    private final AtomicLong spilledCount = new AtomicLong();
    private final AtomicLong recoveredCount = new AtomicLong();
    private final AtomicLong droppedMachineCount = new AtomicLong();
    private final AtomicLong priorityCount = new AtomicLong();
    private final AtomicInteger inFlightOffers = new AtomicInteger();
    private final AtomicLong corruptRecordCount = new AtomicLong();

    public AuditIngestQueue(int maxInMemoryCapacity, Path spillDirectory, long maxSpillBytes) {
        int clampedMax = maxInMemoryCapacity;
        int initialChunk = Math.min(clampedMax / 2, Math.max(8, clampedMax / 16));
        this.maxInMemoryCapacity = clampedMax;
        this.mpscQueue = new MpscChunkedArrayQueue<>(initialChunk, clampedMax);
        this.spillDirectory = spillDirectory;
        this.store = new SpillStore(spillDirectory, Math.clamp((long) clampedMax * 64L, 256L << 10, 8L << 20));
        this.maxSpillBytes = Math.max(0L, maxSpillBytes);
    }

    public boolean hasSpillDirectory() { return spillDirectory != null; }

    public long maxSpillBytes() {
        return maxSpillBytes;
    }

    public void setMaxSpillBytes(long maxSpillBytes) {
        this.maxSpillBytes = Math.max(0L, maxSpillBytes);
    }

    /**
     * Chooses the admission tier atomically with respect to draining.
     *
     * @param record         the consumer record
     * @param priorityFirst  whether this record must bypass normal FIFO order (e.g. rollback retry)
     * @param critical       true for rollback publications or player events that must never be dropped
     */
    public OfferOutcome offer(ConsumerRecord record, boolean priorityFirst, boolean critical) {
        Objects.requireNonNull(record, "record");
        synchronized (this) {
            if (priorityFirst) {
                checkOverflowBudget();
                priorityQueue.addFirst(record);
                priorityCount.incrementAndGet();
                return OfferOutcome.ENQUEUED_PRIORITY;
            }
            if (offerMemory(record)) return OfferOutcome.ENQUEUED_MEMORY;
            inFlightOffers.incrementAndGet();
        }
        try {
            // The linearization point for a slow offer is admission below, not the first failed offer.
            // No Bukkit callback, serialization or filesystem work under the admission monitor.
            byte[] frame = spillDirectory != null && maxSpillBytes > 0 ? SpillCodec.encodeRecord(record) : null;
            synchronized (this) {
                if (offerMemory(record)) return OfferOutcome.ENQUEUED_MEMORY;
                if (frame != null && store.append(frame, maxSpillBytes, critical)) {
                    diskOffers++;
                    spilledCount.incrementAndGet();
                    return OfferOutcome.SPILLED_DISK;
                }
                if (!critical && record.isMachineEvent()) {
                    droppedMachineCount.incrementAndGet();
                    return OfferOutcome.DROPPED_MACHINE_OVERLOAD;
                }
                checkOverflowBudget();
                overflow.addLast(new LiveEntry(diskOffers, record));
                priorityCount.incrementAndGet();
                return OfferOutcome.ENQUEUED_PRIORITY;
            }
        }
        finally {
            inFlightOffers.decrementAndGet();
        }
    }

    private boolean offerMemory(ConsumerRecord record) {
        return overflow.isEmpty() && diskOffers == diskReads && memoryAvailable() && mpscQueue.offer(record);
    }

    public int drainTo(Consumer<ConsumerRecord> sink, int maxBatch) {
        return drain(sink, maxBatch, false);
    }

    public int drainToBuffer(Consumer<ConsumerRecord> sink, int maxBatch) {
        return drain(sink, maxBatch, true);
    }

    private int drain(Consumer<ConsumerRecord> sink, int maxBatch, boolean transfer) {
        Objects.requireNonNull(sink, "sink");
        if (maxBatch <= 0) return 0;
        synchronized (drainLock) {
            int total = 0;
            var chunk = new java.util.ArrayList<ConsumerRecord>(Math.min(maxBatch, 64));
            while (total < maxBatch) {
                int limit = Math.min(64, maxBatch - total);
                synchronized (this) {
                    while (chunk.size() < limit && !priorityQueue.isEmpty()) {
                        chunk.add(priorityQueue.removeFirst());
                        priorityCount.decrementAndGet();
                    }
                    if (chunk.size() < limit) mpscQueue.drain(chunk::add, limit - chunk.size());
                    // Quarantine may pass several fences in one step. Drain every now-eligible live
                    // entry in FIFO order before moving on to the next good segment.
                    while (chunk.size() < limit && !overflow.isEmpty() && overflow.peekFirst().diskFence <= diskReads) {
                        chunk.add(overflow.removeFirst().record());
                        priorityCount.decrementAndGet();
                    }
                    if (chunk.isEmpty() && diskReads == diskOffers) break;
                    if (transfer) retained += chunk.size();
                }
                if (chunk.isEmpty()) {
                    // Keep the disk fence in place until the frame is decoded or quarantined.
                    SpillStore.ReadOutcome outcome = store.readOutcome();
                    if (outcome.record() == null) {
                        int skipped = outcome.skippedCorruptFrames();
                        synchronized (this) {
                            diskReads += skipped;
                            spilledCount.addAndGet(-skipped);
                            corruptRecordCount.addAndGet(skipped);
                        }
                        continue;
                    }
                    ConsumerRecord recovered = outcome.record();
                    synchronized (this) {
                        if (transfer) retained++;
                        diskReads++;
                        spilledCount.decrementAndGet();
                        recoveredCount.incrementAndGet();
                    }
                    chunk.add(recovered);
                }
                for (ConsumerRecord record : chunk) sink.accept(record);
                total += chunk.size();
                chunk.clear();
            }
            return total;
        }
    }

    private void checkOverflowBudget() {
        if (priorityCount.get() >= maxInMemoryCapacity) {
            throw new IllegalStateException("Audit ingestion overloaded: memory and disk budgets exhausted; record not accepted");
        }
    }

    public int inMemorySize() {
        return mpscQueue.size() + (int) Math.max(0L, priorityCount.get());
    }

    public long spilledSize() {
        return Math.max(0L, spilledCount.get());
    }

    public long totalPendingCount() {
        return inFlightOffers.get() + (long) inMemorySize() + spilledSize();
    }

    public long droppedMachineCount() {
        return droppedMachineCount.get();
    }

    public long corruptRecordCount() { return corruptRecordCount.get(); }

    public long recoveredCount() {
        return recoveredCount.get();
    }

    public int maxInMemoryCapacity() {
        return maxInMemoryCapacity;
    }

    public long currentSpillBytes() { return store.bytes(); }
    public long residentFrameBytes() { return store.residentFrameBytes(); }

    public boolean isEmpty() {
        return inFlightOffers.get() == 0 && priorityCount.get() == 0 && mpscQueue.isEmpty() && spilledCount.get() == 0;
    }

    public void clear() {
        List<Path> files;
        synchronized (drainLock) {
            synchronized (this) {
                overflow.clear();
                priorityQueue.clear();
                priorityCount.set(0);
                mpscQueue.clear();
                files = store.retire();
                spilledCount.set(0);
                diskOffers = diskReads = 0;
                retained = 0;
                retry[0] = retry[1] = 0;
            }
        }
        files.forEach(SpillStore::delete);
    }
}

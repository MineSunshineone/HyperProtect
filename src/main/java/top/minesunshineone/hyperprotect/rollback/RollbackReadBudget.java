package top.minesunshineone.hyperprotect.rollback;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import net.coreprotect.config.MemoryConfig;
import net.coreprotect.model.rollback.SignRollbackChange;

/** Accounts for both SELECTs of one command (including undo/restore). No world task is
 * submitted until loading succeeds. This is a conservative estimate, not a JVM heap limit. */
public final class RollbackReadBudget implements AutoCloseable {
    private static final ThreadLocal<RollbackReadBudget> ACTIVE = new ThreadLocal<>();
    private static final long SAMPLE_BYTES = 4L * MemoryConfig.MIB;
    private static final long UNDO_BYTES_PER_ROW = 72L;
    private static final Set<AtomicLong> ACTIVE_CHARGES = ConcurrentHashMap.newKeySet();
    private final AtomicLong sampledBytes = new AtomicLong();
    private final RollbackReadBudget previous;
    private final LongSupplier heapAllowance;
    private final long windowBytes;
    private final boolean elastic;
    private long remaining;
    private long untilSample;
    private long sampleWindow;
    private long rows;

    private RollbackReadBudget(long bytes, boolean elastic, LongSupplier heapAllowance) {
        this.windowBytes = bytes;
        this.remaining = bytes;
        this.elastic = elastic;
        this.heapAllowance = heapAllowance;
        previous = ACTIVE.get();
        sampleHeap(0);
    }

    // A snapshot of headroom for the next allocation, not a lifetime cap on the operation.
    // Reserve space for other plugins and region dispatch; never force a collection.
    public static long effectiveLimit(long configured, long maxHeap, long usedHeap) {
        long reserve = Math.clamp(maxHeap / 32, 8L * MemoryConfig.MIB, 256L * MemoryConfig.MIB);
        long free = Math.max(0L, maxHeap - Math.max(0L, usedHeap) - reserve);
        return Math.min(configured, free);
    }

    private static long availableHeapBudget() {
        Runtime runtime = Runtime.getRuntime();
        return effectiveLimit(Long.MAX_VALUE, runtime.maxMemory(), runtime.totalMemory() - runtime.freeMemory());
    }

    public static RollbackReadBudget open() {
        MemoryConfig config = MemoryConfig.active();
        return open(config.rollbackBytes(), config.elasticRollback(), RollbackReadBudget::availableHeapBudget);
    }

    static RollbackReadBudget open(long bytes) {
        return open(bytes, false, RollbackReadBudget::availableHeapBudget);
    }

    static RollbackReadBudget open(long bytes, LongSupplier heapAllowance) {
        return open(bytes, false, heapAllowance);
    }

    static RollbackReadBudget open(long bytes, boolean elastic, LongSupplier heapAllowance) {
        RollbackReadBudget scope = new RollbackReadBudget(bytes, elastic, heapAllowance);
        ACTIVE_CHARGES.add(scope.sampledBytes);
        ACTIVE.set(scope);
        return scope;
    }

    static RollbackReadBudget current() {
        RollbackReadBudget scope = ACTIVE.get();
        if (scope != null) return scope;
        MemoryConfig config = MemoryConfig.active();
        return new RollbackReadBudget(config.rollbackBytes(), config.elasticRollback(), RollbackReadBudget::availableHeapBudget);
    }

    private long sampleHeap(long needed) {
        long available = heapAllowance.getAsLong();
        if (available <= 0L || needed > available) throw new Exceeded(true);
        // A transient low sample shortens the next check interval, not the whole plan.
        // Publish only at existing heap checkpoints and the final pre-dispatch check.
        // No global counters or atomic updates in the per-row charge path.
        sampledBytes.lazySet(sampledBytes.get() + sampleWindow - untilSample);
        sampleWindow = Math.min(SAMPLE_BYTES, available);
        untilSample = sampleWindow;
        return available;
    }

    /** Final check after grouping/metadata loads, before any region task is scheduled. */
    public void verifyHeadroom() {
        verifyHeadroom(false);
    }

    public void verifyHeadroom(boolean captureUndo) {
        // At 75% load a growing primitive ID/time map can use ~43 B/row, plus 24 B for
        // sorted IDs and time pairs. Check live headroom before any world changes.
        verifyWorkspace(captureUndo ? rows * UNDO_BYTES_PER_ROW : 0L);
    }

    void verifyWorkspace(long bytes) {
        sampleHeap(bytes);
    }

    void charge(Object[] row) {
        long cost = 192L; // primitive page + chunk index + bookkeeping and rollback marker
        if (row[12] instanceof byte[] meta) cost += 24L + meta.length;
        if (row[13] instanceof byte[] state) cost += 24L + state.length;
        if (row[14] instanceof SignRollbackChange sign) {
            cost += 1024;
            for (int i = 0; i < 8; i++) {
                String line = sign.getAfter().getLine(i);
                if (line != null) cost += 2L * line.length();
            }
        }
        charge(cost);
        rows++;
    }

    public void charge(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("Negative rollback charge");
        if (bytes > remaining) {
            if (!elastic) throw new Exceeded(false);
            // Renew only against fresh headroom. A single large payload can span a window;
            // previously materialized pages are already included in the heap measurement.
            long available = sampleHeap(bytes);
            remaining = Math.min(available, Math.max(windowBytes, bytes));
        }
        else if (bytes >= untilSample) {
            sampleHeap(bytes);
        }
        remaining -= bytes;
        untilSample -= bytes;
    }

    public static long activeSampledBytes() {
        long total = 0L;
        for (AtomicLong bytes : ACTIVE_CHARGES) total += bytes.get();
        return total;
    }

    @Override public void close() {
        ACTIVE_CHARGES.remove(sampledBytes);
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
    }

    public static final class Exceeded extends RuntimeException {
        private final boolean heapLimited;

        private Exceeded(boolean heapLimited) {
            super(heapLimited ? "Insufficient JVM heap headroom for rollback" : "Rollback read budget exceeded");
            this.heapLimited = heapLimited;
        }

        public boolean heapLimited() { return heapLimited; }
    }
}

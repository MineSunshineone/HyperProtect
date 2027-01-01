package net.coreprotect.consumer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MemoryConfig;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.services.CoreProtectRuntime;

import top.minesunshineone.hyperprotect.ingest.BatchCommitPolicy;
import top.minesunshineone.hyperprotect.ingest.WriterPause;

/** Runtime-owned queues. No spill files or background threads are created by constructing a runtime. */
public final class ConsumerState {
    final CoreProtectRuntime runtime;
    final WriterPause pause = new WriterPause();
    final AtomicBoolean sleeping = new AtomicBoolean();
    final AtomicBoolean lingering = new AtomicBoolean();
    final AtomicInteger recordIds = new AtomicInteger(1);
    final Map<String, Object> rollbackTokens = new HashMap<>();
    final ThreadLocal<Consumer.RollbackClaim> lastClaim = new ThreadLocal<>();
    private final Map<String, Boolean> activeRollbacks = new ConcurrentHashMap<>();
    private final BatchCommitPolicy.Retries retries = new BatchCommitPolicy.Retries();
    private final Buffers buffers = new Buffers();
    private volatile int lockUpdateTime;
    private final ThreadLocal<Integer> writeDepth = new ThreadLocal<>();
    private volatile BoundedDiskSpillQueue ingest;
    volatile RollbackWriter rollbackWriter;
    volatile boolean halted;
    volatile boolean backgroundPurgePausesPersistence;
    volatile boolean reloadPaused;
    volatile boolean reloadRunning;
    volatile boolean shutdownBlocked;
    CompletableFuture<Void> shutdownSignal = new CompletableFuture<>();
    volatile boolean pauseAcknowledged;
    long pendingPublications; // guarded by the same rollback/purge gate as admission

    public ConsumerState(CoreProtectRuntime owner) {
        this.runtime = Objects.requireNonNull(owner);
        this.rollbackWriter = new RollbackWriter(this);
    }

    public static ConsumerState active() {
        return CoreProtectRuntime.active().consumerState();
    }

    public boolean halted() { return halted; }
    public boolean reloadPaused() { return reloadPaused; }
    public boolean reloadRunning() { return reloadRunning; }
    public Map<String, Boolean> activeRollbacks() { return activeRollbacks; }

    // The compatibility view is the monitor callers use when iterating. Always mutate the captured owner.
    public void markRollback(String user) {
        synchronized (ConfigHandler.activeRollbacks) { activeRollbacks.put(user, true); }
    }

    public void clearRollback(String user) {
        synchronized (ConfigHandler.activeRollbacks) { activeRollbacks.remove(user); }
    }

    void clearRollbacks() {
        synchronized (ConfigHandler.activeRollbacks) { activeRollbacks.clear(); }
    }

    public BatchCommitPolicy.Retries retries() { return retries; }
    public Buffers buffers() { return buffers; }

    public int lastLockUpdate() { return lockUpdateTime; }

    public void recordLockUpdate(int time) {
        lockUpdateTime = time;
        if (runtime == CoreProtectRuntime.installed()) Process.lastLockUpdate = time;
    }

    public boolean tryPause() { return pause.tryAcquire(); }
    public void releasePause() { pause.release(); }
    public boolean inWriteScope() { return writeDepth.get() != null; }

    public void enterWriteScope() {
        Integer depth = writeDepth.get();
        writeDepth.set(depth == null ? 1 : depth + 1);
    }

    public void exitWriteScope() {
        int remaining = writeDepth.get() - 1;
        if (remaining <= 0) writeDepth.remove();
        else writeDepth.set(remaining);
    }

    BoundedDiskSpillQueue queue() {
        BoundedDiskSpillQueue existing = ingest;
        if (existing != null) return existing;
        synchronized (this) {
            if (ingest == null) ingest = Consumer.createIngestQueue(MemoryConfig.active(), false);
            return ingest;
        }
    }

    synchronized void useQueue(BoundedDiskSpillQueue queue) {
        ingest = Objects.requireNonNull(queue, "queue");
    }

    synchronized void configure(MemoryConfig memory, boolean running) {
        if (ingest == null || memory == null) return;
        ingest.setMaxSpillBytes(memory.diskSpillBytes());
        if (!running && ingest.totalPendingCount() == 0L
                && (ingest.maxInMemoryCapacity() != memory.queueCapacity() || !ingest.hasSpillDirectory())) {
            ingest.clear();
            ingest = Consumer.createIngestQueue(memory, false);
        }
    }

    synchronized void clearQueue() {
        if (ingest != null) ingest.clear();
    }

    void closeStorage() {
        try { clearQueue(); }
        finally { runtime.closeDatabaseResources(); }
    }

    synchronized void initializeQueue() {
        clearQueue();
        ingest = Consumer.createIngestQueue(MemoryConfig.active(), true);
    }

    /** The same two buffers are seen by the writer, queue lookup and deferred retry handlers. */
    public static final class Buffers {
        public final ConcurrentHashMap<Integer, ArrayList<Object[]>> rows = new ConcurrentHashMap<>(4, 0.75f, 2);
        public final Map<Integer, Integer[]> reservations = Collections.synchronizedMap(new HashMap<>());
        public final ConcurrentHashMap<Integer, Map<Integer, String[]>> users = new ConcurrentHashMap<>(4, 0.75f, 2);
        public final ConcurrentHashMap<Integer, Map<Integer, Object>> objects = new ConcurrentHashMap<>(4, 0.75f, 2);
        public volatile int active;
        public volatile int processing;

        public Buffers() {
            reset();
        }

        public void resetIfDrained(int id, ArrayList<Object[]> batch) {
            if (batch == null || !batch.isEmpty()) return;
            synchronized (reservations) {
                Integer[] state = reservations.get(id);
                if (state == null || state[1] == 0) reservations.put(id, new Integer[] { 0, 0 });
            }
        }

        void reset() {
            synchronized (reservations) {
                active = 0;
                processing = 0;
                for (int id = 0; id < 2; id++) {
                    rows.put(id, new ArrayList<>());
                    reservations.put(id, new Integer[] { 0, 0 });
                    users.put(id, Collections.synchronizedMap(new HashMap<>()));
                    objects.put(id, Collections.synchronizedMap(new HashMap<>()));
                }
            }
        }
    }
}

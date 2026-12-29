package net.coreprotect.consumer;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MemoryConfig;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.language.Phrase;
import net.coreprotect.model.rollback.RollbackUpdateTargets;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.ingest.WriterPause;

public class Consumer extends Process implements Runnable, Thread.UncaughtExceptionHandler {

    public enum OperationStartResult {
        STARTED,
        PURGE_RUNNING,
        ROLLBACK_RUNNING,
        RELOAD_RUNNING,
        PERSISTENCE_HALTED,
        INTERRUPTED
    }

    private static volatile Thread consumerThread = null;
    private static volatile Thread deferredStorageClose;
    private static Thread finishedConsumer;
    private static final WriterPause writerPause = new WriterPause();
    private static final ReentrantReadWriteLock databaseLifecycle = new ReentrantReadWriteLock(true);
    private static final Object rollbackPurgeGate = new Object();
    private static final Map<String, Object> activeRollbackTokens = new HashMap<>();
    private static final ThreadLocal<RollbackClaim> LAST_CLAIMED_ROLLBACK = new ThreadLocal<>();
    private static final AtomicBoolean consumerSleeping = new AtomicBoolean(false);
    private static final AtomicBoolean consumerLingering = new AtomicBoolean(false);
    private static final long COALESCE_LINGER_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private static final int COALESCE_IMMEDIATE_THRESHOLD = 256;
    private static final AtomicInteger RECORD_ID_SEQ = new AtomicInteger(1);
    private static final int MAX_INGEST_DRAIN_PER_CYCLE = 16_384;
    private static volatile BoundedDiskSpillQueue ingestQueue = createDefaultIngestQueue();
    private static long pendingRollbackPublications = 0;
    private static volatile boolean backgroundPurgePausesPersistence = false;
    private static volatile boolean databaseReloadPaused = false;
    private static volatile boolean databaseReloadRunning = false;
    private static volatile boolean databaseReloadBlockedForShutdown = false;
    private static CompletableFuture<Void> databaseReloadShutdownSignal = new CompletableFuture<>();
    public static volatile int currentConsumer = 0;
    /** Legacy observation only; state transitions are owned by WriterPause. */
    public static volatile boolean isPaused = false;
    public static volatile boolean transacting = false;
    public static volatile boolean interrupt = false;
    protected static volatile boolean pausedSuccess = false;
    private static volatile boolean persistenceHalted = false;

    private static final int ROLLBACK_UPDATE_BATCH_SIZE = 1000;
    private static final Object rollbackQueueAdmissionLock = new Object();
    private static final Set<RollbackUpdateEntry> registeredTypedRollbackEntries = Collections.newSetFromMap(new IdentityHashMap<RollbackUpdateEntry, Boolean>());
    private static volatile boolean consumerStopped = false;
    private static volatile InMemoryRollbackUpdateQueue rollbackUpdateQueue = new InMemoryRollbackUpdateQueue();
    private static volatile ConsumerBatch<RollbackUpdateEntry> rollbackUpdateBatch = createRollbackUpdateBatch(rollbackUpdateQueue);

    public static ConcurrentHashMap<Integer, ArrayList<Object[]>> consumer = new ConcurrentHashMap<>(4, 0.75f, 2);
    public static Map<Integer, Integer[]> consumer_id = Collections.synchronizedMap(new HashMap<>());
    public static ConcurrentHashMap<Integer, Map<Integer, String[]>> consumerUsers = new ConcurrentHashMap<>(4, 0.75f, 2);
    public static ConcurrentHashMap<Integer, Map<Integer, Object>> consumerObjects = new ConcurrentHashMap<>(4, 0.75f, 2);

    private static boolean shouldCoalesceTrickleBatch(int processId) {
        if (!ConfigHandler.serverRunning || isShutdownDrainStopped()) {
            return false;
        }
        if (rollbackUpdateQueue.size() > 0) {
            return false;
        }
        synchronized (rollbackPurgeGate) {
            if (pendingRollbackPublications > 0L) {
                return false;
            }
        }
        int buffered = getConsumerSize(processId);
        if (buffered <= 0) {
            return false;
        }
        BoundedDiskSpillQueue queue = ingestQueue;
        long total = buffered + (queue == null ? 0L : queue.totalPendingCount());
        return total < COALESCE_IMMEDIATE_THRESHOLD;
    }

    private static void errorDelay() {
        try {
            Thread.sleep(30000); // 30 seconds
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    public static int nextRecordId() {
        return RECORD_ID_SEQ.getAndIncrement();
    }

    private static BoundedDiskSpillQueue createDefaultIngestQueue() {
        return createIngestQueue(MemoryConfig.active());
    }

    private static BoundedDiskSpillQueue createIngestQueue(MemoryConfig memoryConfig) {
        Path spillDir;
        try {
            CoreProtect plugin = CoreProtect.getInstance();
            if (plugin != null && plugin.getDataFolder() != null) {
                spillDir = plugin.getDataFolder().toPath().resolve("spill");
                top.minesunshineone.hyperprotect.ingest.SpillStore.cleanOrphanedFiles(spillDir);
            }
            else {
                spillDir = null;
            }
        }
        catch (Throwable ignored) {
            spillDir = null;
        }
        MemoryConfig memory = memoryConfig == null ? MemoryConfig.active() : memoryConfig;
        return new BoundedDiskSpillQueue(memory.queueCapacity(), spillDir, memory.diskSpillBytes());
    }

    public static void applyMemoryConfig(MemoryConfig memoryConfig) {
        if (memoryConfig == null) {
            return;
        }
        BoundedDiskSpillQueue current = ingestQueue;
        if (current != null) {
            current.setMaxSpillBytes(memoryConfig.diskSpillBytes());
            if (!isRunning() && current.totalPendingCount() == 0L && (current.maxInMemoryCapacity() != memoryConfig.queueCapacity() || !current.hasSpillDirectory())) {
                current.clear();
                ingestQueue = createIngestQueue(memoryConfig);
            }
        }
    }

    public static BoundedDiskSpillQueue getIngestQueue() {
        return ingestQueue;
    }

    /**
     * Releases any temporary disk spill segments and buffered queue state after consumer shutdown.
     */
    public static void shutdownCleanup() {
        if (isRunning()) {
            return;
        }
        BoundedDiskSpillQueue queue = ingestQueue;
        if (queue != null) {
            queue.clear();
        }
    }

    /** Called after shutdown has closed admission and stopped the drain. Never close a pool under a live JDBC write. */
    public static void closeStorageAfterShutdown() {
        Thread worker = consumerThread;
        if (worker != null && worker.isAlive() && worker != Thread.currentThread()) {
            worker.interrupt();
            try { worker.join(2000L); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        synchronized (Consumer.class) {
            if (worker != null && worker.isAlive() && worker != finishedConsumer) {
                deferredStorageClose = worker;
                return;
            }
            closeStoppedStorage();
        }
    }

    public static boolean storageClosePending() { return deferredStorageClose != null; }

    private static void closeStoppedStorage() {
        try { if (ingestQueue != null) ingestQueue.clear(); }
        finally { Database.closeConnection(); }
    }

    static void setIngestQueue(BoundedDiskSpillQueue queue) {
        ingestQueue = Objects.requireNonNull(queue, "queue");
    }

    public static long getPendingQueueSize() {
        BoundedDiskSpillQueue q = ingestQueue;
        long ingest = q == null ? 0L : q.totalPendingCount();
        return ingest + getConsumerSize(0) + getConsumerSize(1);
    }

    public static long getSpilledQueueSize() {
        BoundedDiskSpillQueue q = ingestQueue;
        return q == null ? 0L : q.spilledSize();
    }

    /**
     * Bounded MPSC publication entry point used by {@link Queue}.
     */
    static boolean enqueueRecord(ConsumerRecord record, boolean priorityFirst, boolean rollbackPublication) {
        if (isPersistenceHalted()) {
            if (rollbackPublication) {
                throw new IllegalStateException("Database persistence halted before rollback state could be queued");
            }
            return false;
        }
        if (rollbackPublication) {
            registerRollbackPublications(1);
        }
        BoundedDiskSpillQueue queue = ingestQueue;
        boolean critical = rollbackPublication || !record.isMachineEvent();
        BoundedDiskSpillQueue.OfferOutcome outcome;
        try {
            outcome = queue.offer(record, priorityFirst, critical);
        }
        catch (RuntimeException | Error failure) {
            if (rollbackPublication) {
                completeRollbackPublications(1);
                haltPersistence(); // Do not admit another rollback against an unmarked world change.
            }
            ErrorReporter.report(failure, false); // No queue monitor held while logging overload.
            throw failure;
        }
        if (outcome == BoundedDiskSpillQueue.OfferOutcome.DROPPED_MACHINE_OVERLOAD) {
            if (rollbackPublication) {
                completeRollbackPublications(1);
            }
            return false;
        }
        if (priorityFirst || rollbackPublication || !ConfigHandler.serverRunning
                || queue.inMemorySize() >= COALESCE_IMMEDIATE_THRESHOLD) {
            signalPriorityDataAvailable();
        }
        else if (consumerSleeping.get()) {
            signalDataAvailable();
        }
        return true;
    }

    static void signalDataAvailable() {
        if (consumerSleeping.compareAndSet(true, false)) {
            LockSupport.unpark(consumerThread);
        }
    }

    public static void signalPriorityDataAvailable() {
        boolean wakeSleep = consumerSleeping.compareAndSet(true, false);
        boolean wakeLinger = consumerLingering.compareAndSet(true, false);
        if (wakeSleep || wakeLinger) {
            LockSupport.unpark(consumerThread);
        }
    }

    static int drainIngestToConsumerBuffer(int processId) {
        BoundedDiskSpillQueue queue = ingestQueue;
        if (queue == null || queue.isEmpty()) {
            return 0;
        }
        ArrayList<Object[]> targetList = consumer.get(processId);
        Map<Integer, String[]> targetUsers = consumerUsers.get(processId);
        Map<Integer, Object> targetObjects = consumerObjects.get(processId);
        if (targetList == null || targetUsers == null || targetObjects == null) {
            return 0;
        }
        // Do not refill a retained batch or let the other buffer overtake it after an outage.
        // Explicit rollback publications already in the buffers are always processed independently.
        int available;
        synchronized (Queue.class) {
            if (getConsumerSize(1 - processId) != 0) return 0;
            available = Math.min(MAX_INGEST_DRAIN_PER_CYCLE, queue.maxInMemoryCapacity()) - targetList.size();
        }
        if (available <= 0) return 0;
        ArrayList<Object[]> drainedRows = new ArrayList<>(Math.min(256, available));
        try {
            return queue.drainToBuffer(record -> {
                int cid = record.id();
                Object[] row = record.data();
                if (row != null && row.length > 0) {
                    row[0] = cid;
                }
                targetUsers.put(cid, record.user());
                targetObjects.put(cid, record.object());
                drainedRows.add(row);
            }, available);
        }
        finally {
            // A later interrupted/failed disk read must not orphan earlier successfully moved rows.
            if (!drainedRows.isEmpty()) {
                synchronized (Queue.class) {
                    targetList.addAll(drainedRows);
                }
            }
        }
    }

    protected static long reserveConsumer() {
        return reserveConsumers(1);
    }

    protected static long reserveConsumers(int count) {
        synchronized (Consumer.consumer_id) {
            int consumer = Consumer.currentConsumer;
            Integer[] state = Consumer.consumer_id.get(consumer);
            int id = RECORD_ID_SEQ.getAndAdd(count);
            Consumer.consumer_id.put(consumer, new Integer[] { state[0] + count, state[1] + count });
            return ((long) consumer << 32) | (id & 0xffffffffL);
        }
    }

    protected static void completeReservation(long reservation, int count) {
        int consumer = (int) (reservation >>> 32);
        synchronized (Consumer.consumer_id) {
            Integer[] state = Consumer.consumer_id.get(consumer);
            if (count <= 0 || state == null || state[1] < count) {
                throw new IllegalStateException("Invalid consumer reservation completion");
            }
            Consumer.consumer_id.put(consumer, new Integer[] { state[0], state[1] - count });
        }
        signalPriorityDataAvailable();
    }

    public static int getConsumerSize(int id) {
        if (id != 0 && id != 1) {
            return 0;
        }
        synchronized (Queue.class) {
            ArrayList<Object[]> records = consumer.get(id);
            return records == null ? 0 : records.size();
        }
    }

    public static int getPendingRollbackUpdateCount() {
        return rollbackUpdateQueue.size();
    }

    static InMemoryRollbackUpdateQueue rollbackUpdateQueue() {
        return rollbackUpdateQueue;
    }

    public static CompletableFuture<Void> queueRollbackUpdate(int table, List<Long> rowIds, int rolledBack) {
        return queueRollbackUpdate(table, rolledBack, rowIds, rolledBack, 0L);
    }

    public static CompletableFuture<Void> queueRollbackUpdate(int table, List<Long> rowIds, int rolledBack, long eventTime) {
        return queueRollbackUpdate(table, rolledBack, rowIds, rolledBack, eventTime);
    }

    public static CompletableFuture<Void> queueRollbackUpdate(int table, int action, List<Long> rowIds, int rolledBack) {
        return queueRollbackUpdate(table, action, rowIds, rolledBack, 0L);
    }

    public static CompletableFuture<Void> queueRollbackUpdate(int table, int action, List<Long> rowIds, int rolledBack, long eventTime) {
        if (rowIds == null || rowIds.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return queueRollbackUpdate(new RollbackUpdateEntry(table, action, rowIds, rolledBack, eventTime));
    }

    public static CompletableFuture<Void> queueRollbackUpdate(RollbackUpdateEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (entry.rowIds().isEmpty()) {
            entry.complete();
            return entry.completionFuture();
        }
        boolean rejectedUnavailable = false;
        synchronized (rollbackQueueAdmissionLock) {
            if (isPersistenceHalted() || isShutdownDrainStopped() || consumerStopped) {
                entry.markTerminal();
                rejectedUnavailable = true;
            }
            else if (!entry.isTerminal() && !rollbackUpdateQueue.isOutstanding(entry)) {
                if (registeredTypedRollbackEntries.add(entry)) {
                    registerRollbackPublications(1);
                    try {
                        if (!rollbackUpdateQueue.enqueueIfAbsent(entry)) {
                            releaseTypedRollbackEntryLocked(entry);
                        }
                    }
                    catch (RuntimeException | Error failure) {
                        releaseTypedRollbackEntryLocked(entry);
                        throw failure;
                    }
                }
            }
        }
        if (!rejectedUnavailable) {
            signalPriorityDataAvailable();
        }
        if (rejectedUnavailable) {
            entry.completeExceptionally(new RollbackUpdateQueue.PersistencePendingException(
                    new IllegalStateException("HyperProtect persistence is unavailable")));
        }
        return entry.completionFuture();
    }

    public static void failPendingPublications(Throwable reason) {
        List<RollbackUpdateEntry> toFail;
        synchronized (rollbackQueueAdmissionLock) {
            toFail = drainPendingPublicationsLocked();
        }
        if (!toFail.isEmpty()) {
            Throwable failure = InMemoryRollbackUpdateQueue.failureOrDefault(reason);
            for (RollbackUpdateEntry entry : toFail) {
                entry.completeExceptionally(failure);
            }
        }
    }

    private static List<RollbackUpdateEntry> drainPendingPublicationsLocked() {
        InMemoryRollbackUpdateQueue queue = rollbackUpdateQueue;
        List<RollbackUpdateEntry> toFail = queue != null ? queue.drainPendingForFailure() : Collections.emptyList();
        int released = registeredTypedRollbackEntries.size();
        registeredTypedRollbackEntries.clear();
        if (released > 0) {
            completeRollbackPublications(released);
        }
        return toFail;
    }

    private static void releaseTypedRollbackEntry(RollbackUpdateEntry entry) {
        if (entry == null) {
            return;
        }
        synchronized (rollbackQueueAdmissionLock) {
            releaseTypedRollbackEntryLocked(entry);
        }
    }

    private static void releaseTypedRollbackEntries(List<RollbackUpdateEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        synchronized (rollbackQueueAdmissionLock) {
            int released = 0;
            for (RollbackUpdateEntry entry : entries) {
                if (entry != null && registeredTypedRollbackEntries.remove(entry)) {
                    released++;
                }
            }
            if (released > 0) {
                completeRollbackPublications(released);
            }
        }
    }

    private static void releaseTypedRollbackEntryLocked(RollbackUpdateEntry entry) {
        if (registeredTypedRollbackEntries.remove(entry)) {
            completeRollbackPublications(1);
        }
    }

    public static boolean hasPendingConsumerData() {
        BoundedDiskSpillQueue q = ingestQueue;
        if (q != null && !q.isEmpty()) {
            return true;
        }
        synchronized (Queue.class) {
            synchronized (consumer_id) {
                for (int id = 0; id < 2; id++) {
                    Integer[] state = consumer_id.get(id);
                    ArrayList<Object[]> data = consumer.get(id);
                    if ((state != null && state[1] > 0) || (data != null && !data.isEmpty())) {
                        return true;
                    }
                }
            }
            InMemoryRollbackUpdateQueue queue = rollbackUpdateQueue;
            return queue != null && (queue.size() > 0 || queue.hasOutstandingUpdates());
        }
    }

    public static void initialize() {
        synchronized (rollbackPurgeGate) {
            persistenceHalted = false;
            pendingRollbackPublications = 0;
            activeRollbackTokens.clear();
            LAST_CLAIMED_ROLLBACK.remove();
            databaseReloadBlockedForShutdown = false;
            databaseReloadShutdownSignal.complete(null);
            databaseReloadShutdownSignal = new CompletableFuture<>();
            rollbackPurgeGate.notifyAll();
        }
        writerPause.reset();
        BoundedDiskSpillQueue previousIngest = ingestQueue;
        if (previousIngest != null) {
            previousIngest.clear();
        }
        ingestQueue = createDefaultIngestQueue();
        databaseReloadPaused = false;
        databaseReloadRunning = false;
        backgroundPurgePausesPersistence = false;
        CoreProtectRuntime.active().clearLegacyShutdownForInitialize();
        resetPreparationFailures();
        synchronized (Queue.class) {
            Consumer.consumer.put(0, new ArrayList<>());
            Consumer.consumer.put(1, new ArrayList<>());
            synchronized (Consumer.consumer_id) {
                Consumer.consumer_id.put(0, new Integer[] { 0, 0 });
                Consumer.consumer_id.put(1, new Integer[] { 0, 0 });
            }
            Consumer.consumerUsers.put(0, Collections.synchronizedMap(new HashMap<>()));
            Consumer.consumerUsers.put(1, Collections.synchronizedMap(new HashMap<>()));
            Consumer.consumerObjects.put(0, Collections.synchronizedMap(new HashMap<>()));
            Consumer.consumerObjects.put(1, Collections.synchronizedMap(new HashMap<>()));
            synchronized (rollbackQueueAdmissionLock) {
                consumerStopped = false;
                registeredTypedRollbackEntries.clear();
                rollbackUpdateQueue = new InMemoryRollbackUpdateQueue();
                rollbackUpdateBatch = createRollbackUpdateBatch(rollbackUpdateQueue);
            }
        }
    }

    public static boolean isConsumerThread() {
        return Thread.currentThread() == consumerThread;
    }

    public static boolean isRunning() {
        return consumerThread != null && consumerThread.isAlive();
    }

    public static boolean isPersistenceHalted() {
        return persistenceHalted || CoreProtectRuntime.active().isPersistenceHalted();
    }

    public static boolean isLegacyPersistenceHalted() {
        return persistenceHalted;
    }

    public static boolean isLegacyDatabaseReloadPaused() {
        return databaseReloadPaused;
    }

    public static boolean isLegacyDatabaseReloadRunning() {
        return databaseReloadRunning;
    }

    public static boolean isLegacyBackgroundPurgeRunning() {
        return CoreProtectRuntime.active().isBackgroundPurgeRunning();
    }

    public static void notifyConfigReloaded() {
        LockSupport.unpark(consumerThread);
    }

    /**
     * Retained for API/source compatibility; MVCC backends (MySQL/PostgreSQL/TimescaleDB)
     * perform concurrent reads without pausing the Consumer write pipeline.
     */
    public static boolean claimLookupPause() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        return !isPersistenceHalted();
    }

    public static boolean tryClaimConsumerPause() {
        return writerPause.tryAcquire();
    }

    public static void releaseOperationPause() {
        writerPause.release();
    }

    public static void setMaintenancePaused(boolean paused) {
        writerPause.maintenance(paused);
    }

    public static boolean isPauseAcknowledged() {
        return pausedSuccess;
    }

    public static void lockDatabaseAccess() {
        databaseLifecycle.readLock().lock();
    }

    public static boolean tryLockDatabaseAccess() {
        if (isDatabaseReloadBlocked() || !databaseLifecycle.readLock().tryLock()) {
            return false;
        }
        if (isDatabaseReloadBlocked()) {
            unlockDatabaseAccess();
            return false;
        }
        return true;
    }

    public static void unlockDatabaseAccess() {
        databaseLifecycle.readLock().unlock();
    }

    public static void lockDatabaseMaintenance() {
        databaseLifecycle.writeLock().lock();
    }

    public static void lockDatabaseMaintenanceInterruptibly() throws InterruptedException {
        databaseLifecycle.writeLock().lockInterruptibly();
    }

    public static void unlockDatabaseMaintenance() {
        databaseLifecycle.writeLock().unlock();
    }

    public static boolean isDatabaseReloadBlocked() {
        return (databaseReloadPaused || CoreProtectRuntime.active().isLegacyReloadBlocked())
                && !databaseLifecycle.isWriteLockedByCurrentThread();
    }

    public static boolean isWriteLockedByCurrentThread() {
        return databaseLifecycle.isWriteLockedByCurrentThread();
    }

    public static boolean isDatabaseReloadPaused() {
        return databaseReloadPaused;
    }

    public static boolean isDatabaseReloadRunning() {
        return databaseReloadRunning || CoreProtectRuntime.active().isDatabaseReloadRunning();
    }

    public static boolean trySetManualPause(boolean paused) {
        synchronized (rollbackPurgeGate) {
            if (databaseReloadPaused || persistenceHalted || ConfigHandler.converterRunning || ConfigHandler.migrationRunning || ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                return false;
            }
            if (!CoreProtectRuntime.active().trySetManualPause(paused)) {
                return false;
            }
            ConfigHandler.pauseConsumer = paused;
            return true;
        }
    }

    public static boolean isBackgroundPurgeRunning() {
        return CoreProtectRuntime.active().isBackgroundPurgeRunning();
    }

    public static void requireDatabaseReload() {
        synchronized (rollbackPurgeGate) {
            databaseReloadPaused = true;
            CoreProtectRuntime.active().requireDatabaseReopen();
        }
    }

    public static void clearDatabaseReloadPause() {
        boolean notifyConsumer = false;
        synchronized (rollbackPurgeGate) {
            if (!isPersistenceHalted() && !CoreProtectRuntime.active().isDatabaseReopenRequired()) {
                databaseReloadPaused = false;
                if (!ConfigHandler.converterRunning) {
                    setMaintenancePaused(false);
                }
                notifyConsumer = true;
            }
        }
        if (notifyConsumer) {
            LockSupport.unpark(consumerThread);
        }
    }

    public static OperationStartResult beginDatabaseReload() {
        return beginDatabaseReload(false);
    }

    public static OperationStartResult beginDatabaseRecovery() {
        return beginDatabaseReload(true);
    }

    private static OperationStartResult beginDatabaseReload(boolean allowActiveRollbacks) {
        synchronized (rollbackPurgeGate) {
            if (databaseReloadBlockedForShutdown) {
                return OperationStartResult.INTERRUPTED;
            }
            if (persistenceHalted) {
                return OperationStartResult.PERSISTENCE_HALTED;
            }
            if (databaseReloadRunning) {
                return OperationStartResult.RELOAD_RUNNING;
            }
            if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                return OperationStartResult.PURGE_RUNNING;
            }
            if (!allowActiveRollbacks && ConfigHandler.activeRollbacks.isEmpty() && pendingRollbackPublications > 0 && isRunning()) {
                long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (pendingRollbackPublications > 0 && ConfigHandler.activeRollbacks.isEmpty()
                        && !databaseReloadBlockedForShutdown && !persistenceHalted && !databaseReloadRunning
                        && !ConfigHandler.purgeRunning && !isBackgroundPurgeRunning() && isRunning()) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        break;
                    }
                    long waitMillis = Math.min(50L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    try {
                        rollbackPurgeGate.wait(waitMillis);
                    }
                    catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        return OperationStartResult.INTERRUPTED;
                    }
                }
                if (databaseReloadBlockedForShutdown) {
                    return OperationStartResult.INTERRUPTED;
                }
                if (persistenceHalted) {
                    return OperationStartResult.PERSISTENCE_HALTED;
                }
                if (databaseReloadRunning) {
                    return OperationStartResult.RELOAD_RUNNING;
                }
                if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                    return OperationStartResult.PURGE_RUNNING;
                }
            }
            if (!allowActiveRollbacks && (!ConfigHandler.activeRollbacks.isEmpty() || pendingRollbackPublications > 0)) {
                return OperationStartResult.ROLLBACK_RUNNING;
            }
            OperationStartResult runtimeResult = CoreProtectRuntime.active().beginLegacyReload(allowActiveRollbacks);
            if (runtimeResult != OperationStartResult.STARTED) {
                return runtimeResult;
            }
            databaseReloadRunning = true;
            databaseReloadPaused = true;
        }
        return OperationStartResult.STARTED;
    }

    public static void blockDatabaseReloadForShutdown() {
        synchronized (rollbackPurgeGate) {
            databaseReloadBlockedForShutdown = true;
            databaseReloadShutdownSignal.complete(null);
            CoreProtectRuntime.active().beginShutdown();
            rollbackPurgeGate.notifyAll();
        }
    }

    public static CompletableFuture<Void> databaseReloadShutdownSignal() {
        synchronized (rollbackPurgeGate) {
            return databaseReloadShutdownSignal.copy();
        }
    }

    public static void lockDatabaseReload() {
        databaseLifecycle.writeLock().lock();
    }

    public static boolean lockDatabaseReload(long timeoutMillis) throws InterruptedException {
        return databaseLifecycle.writeLock().tryLock(Math.max(0L, timeoutMillis), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public static void endDatabaseReload(boolean resumePersistence) {
        try {
            if (databaseLifecycle.isWriteLockedByCurrentThread()) {
                databaseLifecycle.writeLock().unlock();
            }
        }
        finally {
            boolean notifyConsumer = false;
            synchronized (rollbackPurgeGate) {
                if (resumePersistence && !isPersistenceHalted()) {
                    databaseReloadPaused = false;
                    if (!ConfigHandler.converterRunning) {
                        setMaintenancePaused(false);
                    }
                    notifyConsumer = true;
                }
                databaseReloadRunning = false;
                CoreProtectRuntime.active().endLegacyReload(resumePersistence);
            }
            if (notifyConsumer) {
                LockSupport.unpark(consumerThread);
            }
        }
    }

    public static void haltPersistence() {
        synchronized (rollbackPurgeGate) {
            if (persistenceHalted) {
                return;
            }
            persistenceHalted = true;
            CoreProtectRuntime.active().haltPersistence();
            rollbackPurgeGate.notifyAll();
        }
        failPendingPublications(new RollbackUpdateQueue.PersistencePendingException(
                new IllegalStateException("Database persistence halted before confirming rollback persistence")));
        ConfigHandler.databaseReachable = false;
        warnPersistenceHalted(Phrase.DATABASE_PERSISTENCE_HALTED);
        warnPersistenceHalted(Phrase.DATABASE_QUEUE_LOSS);
    }

    private static void warnPersistenceHalted(Phrase phrase) {
        String message = Phrase.build(phrase);
        try {
            Chat.sendConsoleMessage(Color.RED + "[HyperProtect] " + message);
        }
        catch (RuntimeException unavailable) {
            java.util.logging.Logger.getLogger("HyperProtect").severe(message);
        }
    }

    public static OperationStartResult claimPurge() {
        return claimPurge(false, false);
    }

    private static OperationStartResult claimPurge(boolean background, boolean pausePersistence) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (true) {
            boolean waitForReadDrain = false;
            synchronized (rollbackPurgeGate) {
                if (databaseReloadBlockedForShutdown) {
                    return OperationStartResult.INTERRUPTED;
                }
                if (isPersistenceHalted()) {
                    return OperationStartResult.PERSISTENCE_HALTED;
                }
                if (databaseReloadPaused) {
                    return OperationStartResult.RELOAD_RUNNING;
                }
                if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                    return OperationStartResult.PURGE_RUNNING;
                }
                if (ConfigHandler.activeRollbacks.isEmpty() && pendingRollbackPublications > 0 && isRunning()
                        && !ConfigHandler.pauseConsumer && !isShutdownDrainStopped()) {
                    while (pendingRollbackPublications > 0 && ConfigHandler.activeRollbacks.isEmpty()
                            && !databaseReloadBlockedForShutdown && !isPersistenceHalted() && !databaseReloadPaused
                            && !ConfigHandler.purgeRunning && !isBackgroundPurgeRunning()
                            && !ConfigHandler.pauseConsumer && !isShutdownDrainStopped() && isRunning()) {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0L) {
                            break;
                        }
                        long waitMillis = Math.min(50L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                        try {
                            rollbackPurgeGate.wait(waitMillis);
                        }
                        catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            return OperationStartResult.INTERRUPTED;
                        }
                    }
                    if (databaseReloadBlockedForShutdown) {
                        return OperationStartResult.INTERRUPTED;
                    }
                    if (isPersistenceHalted()) {
                        return OperationStartResult.PERSISTENCE_HALTED;
                    }
                    if (databaseReloadPaused) {
                        return OperationStartResult.RELOAD_RUNNING;
                    }
                    if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                        return OperationStartResult.PURGE_RUNNING;
                    }
                }
                if (!ConfigHandler.activeRollbacks.isEmpty() || pendingRollbackPublications > 0) {
                    return OperationStartResult.ROLLBACK_RUNNING;
                }
                CoreProtectRuntime runtime = CoreProtectRuntime.active();
                OperationStartResult runtimeResult = runtime.beginLegacyPurge(background, 0L);
                if (runtimeResult == OperationStartResult.STARTED) {
                    if (!background) {
                        ConfigHandler.purgeRunning = true;
                        return OperationStartResult.STARTED;
                    }
                    backgroundPurgePausesPersistence = pausePersistence;
                    break;
                }
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (runtimeResult == OperationStartResult.RELOAD_RUNNING
                        && remainingMillis > 0L
                        && runtime.isLegacyPurgeBlockedOnlyByReads()) {
                    waitForReadDrain = true;
                }
                else {
                    return runtimeResult;
                }
            }
            if (waitForReadDrain) {
                long remainingMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                OperationStartResult drainResult = CoreProtectRuntime.active().awaitPurgeReadDrain(remainingMillis);
                if (drainResult != OperationStartResult.STARTED) {
                    return drainResult;
                }
            }
        }
        return lockBackgroundPurge(pausePersistence);
    }

    public static void releasePurge() {
        synchronized (rollbackPurgeGate) {
            ConfigHandler.purgeRunning = false;
            CoreProtectRuntime.active().endLegacyPurge(false);
        }
    }

    public static OperationStartResult claimBackgroundPurge() {
        return claimBackgroundPurge(false);
    }

    public static OperationStartResult claimBackgroundPurge(boolean pausePersistence) {
        return claimPurge(true, pausePersistence);
    }

    private static OperationStartResult lockBackgroundPurge(boolean pausePersistence) {
        if (pausePersistence) {
            try {
                databaseLifecycle.writeLock().lockInterruptibly();
            }
            catch (InterruptedException exception) {
                synchronized (rollbackPurgeGate) {
                    backgroundPurgePausesPersistence = false;
                    CoreProtectRuntime.active().endLegacyPurge(true);
                }
                Thread.currentThread().interrupt();
                return OperationStartResult.INTERRUPTED;
            }
            synchronized (rollbackPurgeGate) {
                if (persistenceHalted) {
                    databaseLifecycle.writeLock().unlock();
                    backgroundPurgePausesPersistence = false;
                    CoreProtectRuntime.active().endLegacyPurge(true);
                    return OperationStartResult.PERSISTENCE_HALTED;
                }
            }
        }
        return OperationStartResult.STARTED;
    }

    public static void releaseBackgroundPurge() {
        synchronized (rollbackPurgeGate) {
            if (!isBackgroundPurgeRunning()) {
                return;
            }
            if (backgroundPurgePausesPersistence) {
                databaseLifecycle.writeLock().unlock();
            }
            backgroundPurgePausesPersistence = false;
            CoreProtectRuntime.active().endLegacyPurge(true);
        }
    }

    public static OperationStartResult claimRollback(String user) {
        return claimRollback(user, true);
    }

    public static OperationStartResult claimRollback(String user, boolean requiresPersistence) {
        synchronized (rollbackPurgeGate) {
            LAST_CLAIMED_ROLLBACK.remove();
            if (requiresPersistence && persistenceHalted) {
                return OperationStartResult.PERSISTENCE_HALTED;
            }
            if (databaseReloadPaused) {
                return OperationStartResult.RELOAD_RUNNING;
            }
            if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                return OperationStartResult.PURGE_RUNNING;
            }
            if (!ConfigHandler.activeRollbacks.isEmpty() || pendingRollbackPublications > 0) {
                return OperationStartResult.ROLLBACK_RUNNING;
            }
            CoreProtectRuntime.ClaimOutcome runtimeOutcome = CoreProtectRuntime.active().claimLegacyRollback(user, requiresPersistence);
            if (!runtimeOutcome.isStarted()) {
                return runtimeOutcome.result();
            }
            Object token = new Object();
            activeRollbackTokens.put(user, token);
            ConfigHandler.activeRollbacks.put(user, true);
            LAST_CLAIMED_ROLLBACK.set(new RollbackClaim(user, token, runtimeOutcome.claim()));
            return OperationStartResult.STARTED;
        }
    }

    public static RollbackClaim consumeRollbackClaim(String user) {
        RollbackClaim claim = LAST_CLAIMED_ROLLBACK.get();
        LAST_CLAIMED_ROLLBACK.remove();
        if (claim != null && Objects.equals(claim.user, user)) {
            return claim;
        }
        return null;
    }

    public static RollbackClaim claimRollbackHandle(String user, boolean requiresPersistence) {
        OperationStartResult result = claimRollback(user, requiresPersistence);
        if (result != OperationStartResult.STARTED) {
            LAST_CLAIMED_ROLLBACK.remove();
            return null;
        }
        return consumeRollbackClaim(user);
    }

    public static void releaseRollback(String user) {
        synchronized (rollbackPurgeGate) {
            activeRollbackTokens.remove(user);
            ConfigHandler.activeRollbacks.remove(user);
            CoreProtectRuntime.active().endLegacyRollback(user);
        }
    }

    public static final class RollbackClaim {

        private final String user;
        private final Object token;
        private final CoreProtectRuntime.OperationClaim runtimeClaim;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private RollbackClaim(String user, Object token, CoreProtectRuntime.OperationClaim runtimeClaim) {
            this.user = user;
            this.token = token;
            this.runtimeClaim = runtimeClaim;
        }

        public void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (rollbackPurgeGate) {
                if (activeRollbackTokens.get(user) == token) {
                    activeRollbackTokens.remove(user);
                    ConfigHandler.activeRollbacks.remove(user);
                }
                if (runtimeClaim != null) {
                    runtimeClaim.close();
                }
                else {
                    CoreProtectRuntime.active().endLegacyRollback(user);
                }
            }
        }
    }

    public static void registerRollbackPublications(int count) {
        if (count <= 0) {
            return;
        }
        synchronized (rollbackPurgeGate) {
            pendingRollbackPublications += count;
            CoreProtectRuntime.active().registerRollbackPublications(count);
        }
    }

    public static void completeRollbackPublications(int count) {
        if (count <= 0) {
            return;
        }
        synchronized (rollbackPurgeGate) {
            if (pendingRollbackPublications < count) {
                throw new IllegalStateException("Invalid rollback publication completion");
            }
            pendingRollbackPublications -= count;
            CoreProtectRuntime.active().completeRollbackPublications(count);
            if (pendingRollbackPublications == 0) {
                rollbackPurgeGate.notifyAll();
            }
        }
    }

    public static boolean awaitPendingRollbackPublications(long timeoutMs, BooleanSupplier abortCheck) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (rollbackPurgeGate) {
            while (pendingRollbackPublications > 0) {
                if (isPersistenceHalted() || databaseReloadPaused || ConfigHandler.pauseConsumer || isShutdownDrainStopped()
                        || !isRunning() || (abortCheck != null && abortCheck.getAsBoolean())) {
                    return pendingRollbackPublications == 0;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long waitMillis = Math.min(50L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                try {
                    rollbackPurgeGate.wait(waitMillis);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    public static boolean isShutdownDrainStopped() {
        return databaseReloadBlockedForShutdown && !ConfigHandler.shutdownDrainRunning;
    }

    private static boolean pauseConsumer(int process_id) throws InterruptedException {
        try {
            while (Consumer.consumer_id.get(process_id)[1] > 0 || Consumer.isPaused
                    || ((ConfigHandler.serverRunning || ConfigHandler.converterRunning || ConfigHandler.migrationRunning) && (ConfigHandler.pauseConsumer || ConfigHandler.purgeRunning))) {
                if (persistenceHalted || isShutdownDrainStopped()) {
                    return false;
                }
                pausedSuccess = true;
                Thread.sleep(100);
            }
            return !persistenceHalted && !isShutdownDrainStopped();
        }
        finally {
            pausedSuccess = false;
        }
    }

    private static boolean lockConsumerDatabase(Lock lock) throws InterruptedException {
        while (!persistenceHalted && !isShutdownDrainStopped()) {
            if (lock.tryLock(100L, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }

    static void processConsumerBatch(int processId, boolean lastRun) throws InterruptedException {
        processConsumerBatchWithDeferredUntil(processId, lastRun);
    }

    private static long processConsumerBatchWithDeferredUntil(int processId, boolean lastRun) throws InterruptedException {
        Lock databaseLock = databaseLifecycle.readLock();
        if (!lockConsumerDatabase(databaseLock)) {
            return -1L;
        }
        long deferredReadyAtMillis = -1L;
        try {
            if (databaseReloadPaused || isPaused || persistenceHalted || isShutdownDrainStopped()) {
                return -1L;
            }
            if (getConsumerSize(processId) == 0) drainIngestToConsumerBuffer(processId);
            try {
                deferredReadyAtMillis = Process.processConsumerWithDeferredUntil(processId, lastRun);
            }
            finally {
                synchronized (Queue.class) {
                    ingestQueue.afterAttempt(processId, getConsumerSize(0), getConsumerSize(1));
                }
            }
            if (!databaseReloadPaused && !isPaused && !isPersistenceHalted() && !isShutdownDrainStopped()) {
                flushRollbackUpdatesOnce();
            }
        }
        finally {
            if (databaseLock != null) {
                databaseLock.unlock();
            }
        }
        return deferredReadyAtMillis;
    }

    public static int flushRollbackUpdatesOnce() {
        return flushRollbackUpdatesOnce(ROLLBACK_UPDATE_BATCH_SIZE, 0L);
    }

    public static int flushRollbackUpdatesOnce(int maxBatchSize, long shutdownDeadlineMillis) {
        if (maxBatchSize <= 0 || isPersistenceHalted() || isShutdownDrainStopped() || databaseReloadPaused || isPaused) {
            return 0;
        }
        ConsumerBatch<RollbackUpdateEntry> batch = rollbackUpdateBatch;
        if (batch == null) {
            return 0;
        }
        return batch.flush(new ArrayList<RollbackUpdateEntry>(), maxBatchSize, shutdownDeadlineMillis, () -> isPersistenceHalted() || isShutdownDrainStopped());
    }

    private static ConsumerBatch<RollbackUpdateEntry> createRollbackUpdateBatch(RollbackUpdateQueue queue) {
        return new ConsumerBatch<>(
                queue,
                () -> ConfigHandler.databaseType,
                entries -> processRollbackUpdateEntries(queue, entries),
                (entry, failure) -> rejectRollbackUpdateEntry(queue, entry, failure),
                Consumer::reportRollbackUpdateFailure,
                failure -> false,
                Database::isLockOwnershipFailure,
                failure -> false,
                () -> false,
                Consumer::isPersistenceHalted,
                Thread::sleep);
    }

    private static void processRollbackUpdateEntries(RollbackUpdateQueue queue, List<RollbackUpdateEntry> entries) throws Exception {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        if (Database.isRelationalLockLost()) {
            haltPersistence();
            throw new SQLException("Database lock ownership lost");
        }
        boolean pauseClaimed = false;
        Connection connection = null;
        Statement statement = null;
        ConsumerWriteBatch writeBatch = null;
        boolean committed = false;
        boolean handledAmbiguous = false;
        try {
            connection = Database.getConnection(false, 500);
            if (connection == null) {
                throw new SQLException("Database connection is unavailable");
            }
            pauseClaimed = tryClaimConsumerPause();
            if (!pauseClaimed) {
                throw new TransientPauseException();
            }
            statement = connection.createStatement();
            writeBatch = Database.openConsumerWriteBatch(connection);
            writeBatch.begin();
            for (RollbackUpdateEntry entry : entries) {
                if (entry == null || entry.rowIds().isEmpty()) {
                    continue;
                }
                try {
                    applyRollbackUpdateEntry(writeBatch, entry);
                }
                catch (Exception e) {
                    throw new EventPreparationException(entry, e);
                }
            }
            boolean batchCommitted = writeBatch.commit();
            if (batchCommitted) {
                committed = true;
                completeRollbackUpdateEntries(queue, entries);
                return;
            }
            Throwable failure = writeBatch.getCommitFailure();
            if (Database.isLockOwnershipFailure(failure)) {
                haltPersistence();
            }
            if (failure == null) {
                failure = new SQLException("Rollback update transaction commit failed");
            }
            if (writeBatch.wasCommitAttempted() && !writeBatch.wasCommitDefinitelyRejected()) {
                handledAmbiguous = true;
                for (RollbackUpdateEntry entry : new ArrayList<>(entries)) {
                    rejectRollbackUpdateEntry(queue, entry, failure);
                }
                entries.clear();
                reportRollbackUpdateFailure(failure);
                return;
            }
            if (failure instanceof Exception) {
                throw (Exception) failure;
            }
            throw new SQLException("Rollback update transaction commit failed", failure);
        }
        catch (Exception e) {
            if (!committed && !handledAmbiguous && writeBatch != null && transacting) {
                writeBatch.rollback();
            }
            if (Database.isLockOwnershipFailure(e)) {
                haltPersistence();
            }
            throw e;
        }
        finally {
            if (statement != null) {
                try {
                    statement.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (writeBatch != null) {
                try {
                    writeBatch.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (connection != null) {
                try {
                    connection.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (pauseClaimed) {
                releaseOperationPause();
            }
        }
    }

    public static void applyRollbackUpdateEntry(ConsumerWriteBatch writeBatch, RollbackUpdateEntry entry) throws Exception {
        if (entry == null || entry.rowIds().isEmpty()) {
            return;
        }
        int target = resolveRollbackTarget(entry.table());
        long eventTime = entry.eventTime();
        if (eventTime > 0L) {
            List<Object[]> rows = new ArrayList<>(entry.rowIds().size());
            for (Long rowId : entry.rowIds()) {
                rows.add(new Object[] { rowId, eventTime });
            }
            writeBatch.updateRolledBackRows(target, entry.rolledBack(), rows);
        }
        else {
            writeBatch.updateRolledBack(target, entry.rolledBack(), entry.rowIds());
        }
    }

    private static void completeRollbackUpdateEntries(RollbackUpdateQueue queue, List<RollbackUpdateEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        if (queue instanceof InMemoryRollbackUpdateQueue) {
            List<RollbackUpdateEntry> toComplete = ((InMemoryRollbackUpdateQueue) queue).markCompleted(entries);
            releaseTypedRollbackEntries(entries);
            for (RollbackUpdateEntry entry : toComplete) {
                entry.complete();
            }
            return;
        }
        releaseTypedRollbackEntries(entries);
        if (queue != null) {
            queue.complete(entries);
        }
    }

    private static void rejectRollbackUpdateEntry(RollbackUpdateQueue queue, RollbackUpdateEntry entry, Throwable failure) {
        if (entry == null) {
            return;
        }
        Throwable effectiveFailure = InMemoryRollbackUpdateQueue.failureOrDefault(failure);
        if (queue instanceof InMemoryRollbackUpdateQueue) {
            boolean shouldFail = ((InMemoryRollbackUpdateQueue) queue).markRejected(entry);
            releaseTypedRollbackEntry(entry);
            if (shouldFail) {
                entry.completeExceptionally(effectiveFailure);
            }
            return;
        }
        releaseTypedRollbackEntry(entry);
        if (queue != null) {
            queue.reject(entry, effectiveFailure);
        }
    }

    private static void reportRollbackUpdateFailure(Throwable failure) {
        if (failure != null && !(failure instanceof TransientPauseException)) {
            Database.reportDatabaseFailure(failure);
        }
    }

    static int resolveRollbackTarget(int table) {
        switch (table) {
            case RollbackUpdateTargets.BLOCK:
            case RollbackUpdateTargets.CONTAINER:
            case RollbackUpdateTargets.INVENTORY_ITEM:
            case RollbackUpdateTargets.INVENTORY_CONTAINER:
            case RollbackUpdateTargets.BLOCK_INVENTORY:
            case RollbackUpdateTargets.ENTITY_CONTAINER:
            case RollbackUpdateTargets.SIGN:
                return table;
            case Process.ROLLBACK_UPDATE:
                return RollbackUpdateTargets.BLOCK;
            case Process.CONTAINER_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.CONTAINER;
            case Process.INVENTORY_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.INVENTORY_ITEM;
            case Process.INVENTORY_CONTAINER_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.INVENTORY_CONTAINER;
            case Process.BLOCK_INVENTORY_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.BLOCK_INVENTORY;
            case Process.ENTITY_CONTAINER_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.ENTITY_CONTAINER;
            case Process.SIGN_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.SIGN;
            default:
                throw new IllegalArgumentException("Unsupported rollback update target: " + table);
        }
    }

    @Override
    public void run() {
        boolean lastRun = false;
        boolean[] drained = { true, true };
        boolean[] stalled = { false, false };
        long deferredReadyAtMillis = -1L;

        synchronized (rollbackQueueAdmissionLock) {
            if (!isPersistenceHalted() && !isShutdownDrainStopped()) {
                consumerStopped = false;
            }
        }

        try {
            while (!isShutdownDrainStopped()
                    && (ConfigHandler.serverRunning || ConfigHandler.converterRunning || !lastRun || hasPendingConsumerData())) {
                if (!ConfigHandler.serverRunning && !ConfigHandler.converterRunning) {
                    lastRun = true;
                }
                if (lastRun
                        && databaseReloadBlockedForShutdown
                        && !isDatabaseReloadRunning()
                        && (databaseReloadPaused || CoreProtectRuntime.active().isLegacyReloadBlocked())) {
                    haltPersistence();
                    break;
                }
                if (persistenceHalted) {
                    if (lastRun) {
                        break;
                    }
                    if (databaseReloadBlockedForShutdown) {
                        LockSupport.parkNanos(100_000_000L);
                    }
                    else {
                        errorDelay();
                    }
                    continue;
                }
                try {
                    int process_id = 0;
                    synchronized (Consumer.consumer_id) {
                        if (currentConsumer == 0) {
                            currentConsumer = 1;
                        }
                        else {
                            process_id = 1;
                            currentConsumer = 0;
                        }
                    }
                    boolean hasBacklog = lastRun || !drained[0] || !drained[1] || hasPendingConsumerData();
                    boolean isStalled = stalled[0] || stalled[1];
                    long delayMillis = consumerDelay(hasBacklog, isStalled);
                    if (hasBacklog && deferredReadyAtMillis > 0L) {
                        long remainingMillis = deferredReadyAtMillis - System.currentTimeMillis();
                        long boundedDeferredDelay = remainingMillis <= 0L ? 0L : Math.min(delayMillis, remainingMillis + 5L);
                        delayMillis = Math.min(delayMillis, boundedDeferredDelay);
                    }
                    if (delayMillis > 0L) {
                        if (isStalled || deferredReadyAtMillis > 0L) {
                            // Back off even when pending data exists so a failing/deferred batch cannot spin-loop.
                            if (!isShutdownDrainStopped()) {
                                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(delayMillis));
                                if (Thread.interrupted()) throw new InterruptedException();
                            }
                        }
                        else {
                            consumerSleeping.set(true);
                            try {
                                if (!isShutdownDrainStopped() && !hasPendingConsumerData()) {
                                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(delayMillis));
                                    if (Thread.interrupted()) throw new InterruptedException();
                                }
                            }
                            finally {
                                consumerSleeping.set(false);
                            }
                        }
                    }
                    if (!pauseConsumer(process_id)) {
                        continue;
                    }
                    // Read work only once per cycle. Do not reacquire JDBC for an empty alternate
                    // buffer while the other side has a failed and uncommitted batch.
                    if (getConsumerSize(process_id) == 0 && getConsumerSize(1 - process_id) > 0
                            && stalled[1 - process_id] && rollbackUpdateQueue.size() == 0) continue;
                    if (getConsumerSize(process_id) == 0) drainIngestToConsumerBuffer(process_id);
                    if (!lastRun && !isStalled && deferredReadyAtMillis <= 0L
                            && shouldCoalesceTrickleBatch(process_id)) {
                        consumerLingering.set(true);
                        try {
                            if (!isShutdownDrainStopped() && shouldCoalesceTrickleBatch(process_id)) {
                                LockSupport.parkNanos(COALESCE_LINGER_NANOS);
                                if (Thread.interrupted()) throw new InterruptedException();
                            }
                        }
                        finally {
                            consumerLingering.set(false);
                        }
                        drainIngestToConsumerBuffer(process_id);
                    }
                    int beforeSize = getConsumerSize(process_id);
                    int beforeRollbackSize = rollbackUpdateQueue.size();
                    long batchDeferredReadyAtMillis = -1L;
                    try {
                        batchDeferredReadyAtMillis = processConsumerBatchWithDeferredUntil(process_id, lastRun);
                    }
                    finally {
                        int afterSize = getConsumerSize(process_id);
                        int afterRollbackSize = rollbackUpdateQueue.size();
                        drained[process_id] = afterSize == 0 && afterRollbackSize == 0;
                        boolean deferredOnly = batchDeferredReadyAtMillis > 0L;
                        boolean batchMadeProgress = beforeSize > 0 && afterSize < beforeSize && !deferredOnly;
                        boolean rollbackMadeProgress = beforeRollbackSize > 0 && afterRollbackSize < beforeRollbackSize;
                        boolean madeProgress = batchMadeProgress || rollbackMadeProgress;
                        if (madeProgress) {
                            stalled[0] = false;
                            stalled[1] = false;
                            deferredReadyAtMillis = -1L;
                        }
                        else {
                            stalled[process_id] = (beforeSize > 0 && (afterSize >= beforeSize || deferredOnly))
                                    || (beforeRollbackSize > 0 && afterRollbackSize >= beforeRollbackSize);
                            deferredReadyAtMillis = deferredOnly ? batchDeferredReadyAtMillis : -1L;
                        }
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                catch (Exception e) {
                    stalled[0] = true;
                    stalled[1] = true;
                    ErrorReporter.report(e);
                    if (ConfigHandler.serverRunning || ConfigHandler.converterRunning) {
                        errorDelay();
                    }
                }
            }
        }
        finally {
            List<RollbackUpdateEntry> toFail = Collections.emptyList();
            synchronized (rollbackQueueAdmissionLock) {
                consumerStopped = true;
                InMemoryRollbackUpdateQueue queue = rollbackUpdateQueue;
                if ((queue != null && (queue.size() > 0 || queue.hasOutstandingUpdates()))
                        || !registeredTypedRollbackEntries.isEmpty()) {
                    toFail = drainPendingPublicationsLocked();
                }
            }
            if (!toFail.isEmpty()) {
                Throwable failure = new RollbackUpdateQueue.PersistencePendingException(
                        new IllegalStateException("HyperProtect stopped before confirming rollback persistence"));
                for (RollbackUpdateEntry entry : toFail) {
                    entry.completeExceptionally(failure);
                }
            }
            synchronized (Consumer.class) {
                finishedConsumer = Thread.currentThread();
                if (deferredStorageClose == finishedConsumer) {
                    try { closeStoppedStorage(); }
                    finally { deferredStorageClose = null; }
                }
            }
        }
    }

    private static final class TransientPauseException extends SQLTransientException {

        private static final long serialVersionUID = 1L;

        private TransientPauseException() {
            super("Consumer paused while flushing rollback updates");
        }
    }

    @Override
    public void uncaughtException(Thread thread, Throwable e) {
        haltPersistence();
        ErrorReporter.report(e);
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin != null) {
            Scheduler.runTask(plugin, () -> Bukkit.getPluginManager().disablePlugin(plugin));
        }
    }

    public static synchronized void startConsumer() {
        if (!isRunning()) {
            synchronized (rollbackQueueAdmissionLock) {
                consumerStopped = false;
            }
            consumerThread = new Thread(new Consumer());
            consumerThread.setUncaughtExceptionHandler(new Consumer());
            consumerThread.start();
        }
    }
}

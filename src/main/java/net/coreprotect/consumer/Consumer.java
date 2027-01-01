package net.coreprotect.consumer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

public class Consumer extends Process implements Runnable, Thread.UncaughtExceptionHandler {

    public enum OperationStartResult {
        STARTED,
        PURGE_RUNNING,
        ROLLBACK_RUNNING,
        RELOAD_RUNNING,
        PERSISTENCE_HALTED,
        INTERRUPTED
    }

    private static final ConsumerWorkerSlot WORKER = new ConsumerWorkerSlot();
    private static final ReentrantReadWriteLock databaseLifecycle = new ReentrantReadWriteLock(true);
    private static final Object rollbackPurgeGate = new Object();
    private static final long COALESCE_LINGER_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private static final int COALESCE_IMMEDIATE_THRESHOLD = 256;
    private static final int MAX_INGEST_DRAIN_PER_CYCLE = 16_384;
    public static volatile int currentConsumer = 0;
    /** Legacy observation only; state transitions are owned by WriterPause. */
    public static volatile boolean isPaused = false;
    /** Compatibility only; transaction decisions use Database.isTransactionActive() on the owning thread. */
    public static volatile boolean transacting = false;
    public static volatile boolean interrupt = false;
    protected static volatile boolean pausedSuccess = false;

    private static final int ROLLBACK_UPDATE_BATCH_SIZE = 1000;

    private static ConsumerState state() {
        return ConsumerState.active();
    }

    public static ConsumerState.Buffers buffers() {
        return state().buffers();
    }

    // Compatibility mirrors for plugins which still read the original double buffers directly.
    // The writer and queue lookups use the captured runtime buffers, never these replaceable fields.
    public static volatile ConcurrentHashMap<Integer, ArrayList<Object[]>> consumer = buffers().rows;
    public static volatile Map<Integer, Integer[]> consumer_id = buffers().reservations;
    public static volatile ConcurrentHashMap<Integer, Map<Integer, String[]>> consumerUsers = buffers().users;
    public static volatile ConcurrentHashMap<Integer, Map<Integer, Object>> consumerObjects = buffers().objects;

    private static boolean shouldCoalesceTrickleBatch(int processId) {
        if (!ConfigHandler.serverRunning || isShutdownDrainStopped()) {
            return false;
        }
        if (state().rollbackWriter.queue.size() > 0) {
            return false;
        }
        synchronized (rollbackPurgeGate) {
            if (state().pendingPublications > 0L) {
                return false;
            }
        }
        int buffered = getConsumerSize(processId);
        if (buffered <= 0) {
            return false;
        }
        BoundedDiskSpillQueue queue = getIngestQueue();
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
        return state().recordIds.getAndIncrement();
    }

    static BoundedDiskSpillQueue createIngestQueue(MemoryConfig memoryConfig, boolean startup) {
        Path spillDir;
        try {
            CoreProtect plugin = CoreProtect.getInstance();
            if (plugin != null && plugin.getDataFolder() != null) {
                spillDir = plugin.getDataFolder().toPath().resolve("spill");
                if (startup) top.minesunshineone.hyperprotect.ingest.SpillStore.cleanOrphanedFiles(spillDir);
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
        state().configure(memoryConfig, WORKER.occupied());
    }

    public static BoundedDiskSpillQueue getIngestQueue() {
        return state().queue();
    }

    /**
     * Releases any temporary disk spill segments and buffered queue state after consumer shutdown.
     */
    public static void shutdownCleanup() {
        if (isRunning()) {
            return;
        }
        state().clearQueue();
    }

    /** Called after shutdown has closed admission and stopped the drain. Never close a pool under a live JDBC write. */
    public static void closeStorageAfterShutdown() {
        closeStorageAfterShutdown(state());
    }

    public static void closeStorageAfterShutdown(ConsumerState owner) {
        WORKER.closeAfterShutdown(owner);
    }

    public static boolean storageClosePending() { return WORKER.closePending(); }

    static void setIngestQueue(BoundedDiskSpillQueue queue) {
        state().useQueue(queue);
    }

    public static long getPendingQueueSize() {
        BoundedDiskSpillQueue q = getIngestQueue();
        long ingest = q == null ? 0L : q.totalPendingCount();
        return ingest + getConsumerSize(0) + getConsumerSize(1);
    }

    public static long getSpilledQueueSize() {
        BoundedDiskSpillQueue q = getIngestQueue();
        return q == null ? 0L : q.spilledSize();
    }

    /**
     * Bounded MPSC publication entry point used by {@link Queue}.
     */
    static boolean enqueueRecord(ConsumerRecord record, boolean priorityFirst, boolean rollbackPublication) {
        ConsumerState owner = state();
        if (owner.halted || owner.runtime.isPersistenceHalted()) {
            if (rollbackPublication) {
                throw new IllegalStateException("Database persistence halted before rollback state could be queued");
            }
            return false;
        }
        BoundedDiskSpillQueue queue = owner.queue();
        if (rollbackPublication) {
            registerRollbackPublications(owner, 1);
        }
        boolean critical = rollbackPublication || !record.isMachineEvent();
        BoundedDiskSpillQueue.OfferOutcome outcome;
        try {
            outcome = queue.offer(record, priorityFirst, critical);
        }
        catch (RuntimeException | Error failure) {
            if (rollbackPublication) {
                completeRollbackPublications(owner, 1);
                haltPersistence(owner); // Do not admit another rollback against an unmarked world change.
            }
            ErrorReporter.report(failure, false); // No queue monitor held while logging overload.
            throw failure;
        }
        if (outcome == BoundedDiskSpillQueue.OfferOutcome.DROPPED_MACHINE_OVERLOAD) {
            if (rollbackPublication) {
                completeRollbackPublications(owner, 1);
            }
            return false;
        }
        if (priorityFirst || rollbackPublication || !ConfigHandler.serverRunning
                || queue.inMemorySize() >= COALESCE_IMMEDIATE_THRESHOLD) {
            signalPriorityDataAvailable();
        }
        else if (owner.sleeping.get()) {
            signalDataAvailable();
        }
        return true;
    }

    static void signalDataAvailable() {
        if (state().sleeping.compareAndSet(true, false)) {
            WORKER.wake(state());
        }
    }

    public static void signalPriorityDataAvailable() {
        var owner = state();
        boolean wakeSleep = owner.sleeping.compareAndSet(true, false);
        boolean wakeLinger = owner.lingering.compareAndSet(true, false);
        if (wakeSleep || wakeLinger) {
            WORKER.wake(owner);
        }
    }

    static int drainIngestToConsumerBuffer(int processId) {
        BoundedDiskSpillQueue queue = getIngestQueue();
        if (queue == null || queue.isEmpty()) {
            return 0;
        }
        var buffers = buffers();
        ArrayList<Object[]> targetList = buffers.rows.get(processId);
        Map<Integer, String[]> targetUsers = buffers.users.get(processId);
        Map<Integer, Object> targetObjects = buffers.objects.get(processId);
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
        ConsumerState owner = state();
        var buffers = owner.buffers();
        synchronized (buffers.reservations) {
            int consumer = buffers.active;
            Integer[] state = buffers.reservations.get(consumer);
            int id = owner.recordIds.getAndAdd(count);
            buffers.reservations.put(consumer, new Integer[] { state[0] + count, state[1] + count });
            return ((long) consumer << 32) | (id & 0xffffffffL);
        }
    }

    protected static void completeReservation(long reservation, int count) {
        int consumer = (int) (reservation >>> 32);
        var reservations = buffers().reservations;
        synchronized (reservations) {
            Integer[] state = reservations.get(consumer);
            if (count <= 0 || state == null || state[1] < count) {
                throw new IllegalStateException("Invalid consumer reservation completion");
            }
            reservations.put(consumer, new Integer[] { state[0], state[1] - count });
        }
        signalPriorityDataAvailable();
    }

    public static int getConsumerSize(int id) {
        if (id != 0 && id != 1) {
            return 0;
        }
        synchronized (Queue.class) {
            ArrayList<Object[]> records = buffers().rows.get(id);
            return records == null ? 0 : records.size();
        }
    }

    public static int getPendingRollbackUpdateCount() {
        return state().rollbackWriter.queue.size();
    }

    static InMemoryRollbackUpdateQueue rollbackUpdateQueue() {
        return state().rollbackWriter.queue;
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
        return state().rollbackWriter.enqueue(entry);
    }

    public static void failPendingPublications(Throwable reason) {
        state().rollbackWriter.failPendingPublications(reason);
    }

    public static boolean hasPendingConsumerData() {
        ConsumerState owner = state();
        var buffers = owner.buffers();
        BoundedDiskSpillQueue q = owner.queue();
        if (q != null && !q.isEmpty()) {
            return true;
        }
        synchronized (Queue.class) {
            synchronized (buffers.reservations) {
                for (int id = 0; id < 2; id++) {
                    Integer[] state = buffers.reservations.get(id);
                    ArrayList<Object[]> data = buffers.rows.get(id);
                    if ((state != null && state[1] > 0) || (data != null && !data.isEmpty())) {
                        return true;
                    }
                }
            }
            InMemoryRollbackUpdateQueue queue = owner.rollbackWriter.queue;
            return queue != null && (queue.size() > 0 || queue.hasOutstandingUpdates());
        }
    }

    public static synchronized void initialize() {
        ConsumerState owner = state();
        if (WORKER.occupied() || storageClosePending()) {
            throw new IllegalStateException("Cannot replace consumer queues while the previous writer is running");
        }
        owner.rollbackWriter.stop();
        synchronized (rollbackPurgeGate) {
            owner.halted = false;
            owner.pendingPublications = 0;
            owner.rollbackTokens.clear();
            owner.clearRollbacks();
            owner.lastClaim.remove();
            owner.shutdownBlocked = false;
            owner.shutdownSignal.complete(null);
            owner.shutdownSignal = new CompletableFuture<>();
            rollbackPurgeGate.notifyAll();
        }
        owner.recordLockUpdate(0);
        owner.pause.reset();
        owner.initializeQueue();
        owner.reloadPaused = false;
        owner.reloadRunning = false;
        owner.backgroundPurgePausesPersistence = false;
        owner.runtime.clearLegacyShutdownForInitialize();
        resetPreparationFailures();
        synchronized (Queue.class) {
            ConsumerState.Buffers buffers = owner.buffers();
            buffers.reset();
            consumer = buffers.rows;
            consumer_id = buffers.reservations;
            consumerUsers = buffers.users;
            consumerObjects = buffers.objects;
            currentConsumer = buffers.active;
            owner.rollbackWriter = new RollbackWriter(owner);
        }
    }

    public static boolean isConsumerThread() {
        return WORKER.isWorker();
    }

    public static boolean isRunning() {
        return WORKER.running(state());
    }

    public static boolean isPersistenceHalted() {
        var owner = state();
        return owner.halted || owner.runtime.isPersistenceHalted();
    }

    public static boolean isLegacyPersistenceHalted() {
        return state().halted;
    }

    public static boolean isLegacyDatabaseReloadPaused() {
        return state().reloadPaused;
    }

    public static boolean isLegacyDatabaseReloadRunning() {
        return state().reloadRunning;
    }

    public static boolean isLegacyBackgroundPurgeRunning() {
        return CoreProtectRuntime.active().isBackgroundPurgeRunning();
    }

    public static void notifyConfigReloaded() {
        WORKER.wake(state());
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
        return state().tryPause();
    }

    public static void releaseOperationPause() {
        state().releasePause();
    }

    public static void setMaintenancePaused(boolean paused) {
        state().pause.maintenance(paused);
    }

    public static boolean isPauseAcknowledged() {
        return state().pauseAcknowledged;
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
        return (state().reloadPaused || CoreProtectRuntime.active().isLegacyReloadBlocked())
                && !databaseLifecycle.isWriteLockedByCurrentThread();
    }

    public static boolean isWriteLockedByCurrentThread() {
        return databaseLifecycle.isWriteLockedByCurrentThread();
    }

    public static boolean isDatabaseReloadPaused() {
        return state().reloadPaused;
    }

    public static boolean isDatabaseReloadRunning() {
        return state().reloadRunning || CoreProtectRuntime.active().isDatabaseReloadRunning();
    }

    public static boolean trySetManualPause(boolean paused) {
        synchronized (rollbackPurgeGate) {
            if (state().reloadPaused || state().halted || ConfigHandler.converterRunning || ConfigHandler.migrationRunning || ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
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
            state().reloadPaused = true;
            CoreProtectRuntime.active().requireDatabaseReopen();
        }
    }

    public static void clearDatabaseReloadPause() {
        boolean notifyConsumer = false;
        synchronized (rollbackPurgeGate) {
            if (!isPersistenceHalted() && !CoreProtectRuntime.active().isDatabaseReopenRequired()) {
                state().reloadPaused = false;
                if (!ConfigHandler.converterRunning) {
                    setMaintenancePaused(false);
                }
                notifyConsumer = true;
            }
        }
        if (notifyConsumer) {
            WORKER.wake(state());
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
            OperationStartResult blocker = checkReloadBlockersLocked();
            if (blocker != null) {
                return blocker;
            }
            if (!allowActiveRollbacks) {
                OperationStartResult waitBlocker = awaitReloadPublicationsLocked();
                if (waitBlocker != null) {
                    return waitBlocker;
                }
                if (!state().activeRollbacks().isEmpty() || state().pendingPublications > 0) {
                    return OperationStartResult.ROLLBACK_RUNNING;
                }
            }
            OperationStartResult runtimeResult = CoreProtectRuntime.active().beginLegacyReload(allowActiveRollbacks);
            if (runtimeResult != OperationStartResult.STARTED) {
                return runtimeResult;
            }
            state().reloadRunning = true;
            state().reloadPaused = true;
        }
        return OperationStartResult.STARTED;
    }

    private static OperationStartResult checkReloadBlockersLocked() {
        if (state().shutdownBlocked) {
            return OperationStartResult.INTERRUPTED;
        }
        if (state().halted) {
            return OperationStartResult.PERSISTENCE_HALTED;
        }
        if (state().reloadRunning) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
            return OperationStartResult.PURGE_RUNNING;
        }
        return null;
    }

    private static OperationStartResult awaitReloadPublicationsLocked() {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (canWaitForReloadPublicationsLocked()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            if (!waitOnRollbackPurgeGateLocked(remainingNanos)) {
                return OperationStartResult.INTERRUPTED;
            }
        }
        return checkReloadBlockersLocked();
    }

    private static boolean canWaitForReloadPublicationsLocked() {
        return state().pendingPublications > 0
                && state().activeRollbacks().isEmpty()
                && isRunning()
                && checkReloadBlockersLocked() == null;
    }

    private static boolean waitOnRollbackPurgeGateLocked(long remainingNanos) {
        long waitMillis = Math.min(50L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        try {
            rollbackPurgeGate.wait(waitMillis);
            return true;
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static void blockDatabaseReloadForShutdown() {
        blockDatabaseReloadForShutdown(state());
    }

    public static void blockDatabaseReloadForShutdown(ConsumerState owner) {
        synchronized (rollbackPurgeGate) {
            owner.shutdownBlocked = true;
            owner.shutdownSignal.complete(null);
            owner.runtime.beginShutdown();
            rollbackPurgeGate.notifyAll();
        }
    }

    public static CompletableFuture<Void> databaseReloadShutdownSignal() {
        synchronized (rollbackPurgeGate) {
            return state().shutdownSignal.copy();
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
                    state().reloadPaused = false;
                    if (!ConfigHandler.converterRunning) {
                        setMaintenancePaused(false);
                    }
                    notifyConsumer = true;
                }
                state().reloadRunning = false;
                CoreProtectRuntime.active().endLegacyReload(resumePersistence);
            }
            if (notifyConsumer) {
                WORKER.wake(state());
            }
        }
    }

    public static void haltPersistence() {
        haltPersistence(state());
    }

    /** A retiring lock heartbeat can only halt and fail publications on its original owner. */
    public static void haltPersistence(ConsumerState owner) {
        synchronized (rollbackPurgeGate) {
            if (owner.halted) return;
            owner.halted = true;
            owner.runtime.haltPersistence();
            rollbackPurgeGate.notifyAll();
        }
        owner.rollbackWriter.failPendingPublications(new RollbackUpdateQueue.PersistencePendingException(
                new IllegalStateException("Database persistence halted before confirming rollback persistence")));
        if (owner.runtime == CoreProtectRuntime.installed()) {
            ConfigHandler.databaseReachable = false;
            warnPersistenceHalted(Phrase.DATABASE_PERSISTENCE_HALTED);
            warnPersistenceHalted(Phrase.DATABASE_QUEUE_LOSS);
        }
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
        return claimPurge(state(), background, pausePersistence);
    }

    public static OperationStartResult claimPurge(ConsumerState owner, boolean background, boolean pausePersistence) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (true) {
            OperationStartResult gateResult;
            synchronized (rollbackPurgeGate) {
                gateResult = tryClaimPurgeLocked(owner, background, pausePersistence, deadlineNanos);
            }
            if (gateResult != null) {
                return background && gateResult == OperationStartResult.STARTED
                        ? lockBackgroundPurge(pausePersistence)
                        : gateResult;
            }
            long remainingMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            OperationStartResult drainResult = owner.runtime.awaitPurgeReadDrain(remainingMillis);
            if (drainResult != OperationStartResult.STARTED) {
                return drainResult;
            }
        }
    }

    private static OperationStartResult tryClaimPurgeLocked(ConsumerState owner, boolean background, boolean pausePersistence, long deadlineNanos) {
        OperationStartResult blocker = awaitPurgePublicationsLocked(deadlineNanos);
        if (blocker != null) {
            return blocker;
        }
        if (owner != state()) return OperationStartResult.INTERRUPTED;
        if (!owner.activeRollbacks().isEmpty() || owner.pendingPublications > 0) {
            return OperationStartResult.ROLLBACK_RUNNING;
        }
        CoreProtectRuntime runtime = owner.runtime;
        OperationStartResult runtimeResult = runtime.beginLegacyPurge(background, 0L);
        if (runtimeResult == OperationStartResult.STARTED) {
            if (background) {
                owner.backgroundPurgePausesPersistence = pausePersistence;
            }
            else {
                ConfigHandler.purgeRunning = true;
            }
            return OperationStartResult.STARTED;
        }
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (runtimeResult == OperationStartResult.RELOAD_RUNNING && remainingMillis > 0L && runtime.isLegacyPurgeBlockedOnlyByReads()) {
            return null;
        }
        return runtimeResult;
    }

    private static OperationStartResult checkPurgeBlockersLocked() {
        if (state().shutdownBlocked) {
            return OperationStartResult.INTERRUPTED;
        }
        if (isPersistenceHalted()) {
            return OperationStartResult.PERSISTENCE_HALTED;
        }
        if (state().reloadPaused) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
            return OperationStartResult.PURGE_RUNNING;
        }
        return null;
    }

    private static OperationStartResult awaitPurgePublicationsLocked(long deadlineNanos) {
        while (canWaitForPurgePublicationsLocked()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            if (!waitOnRollbackPurgeGateLocked(remainingNanos)) {
                return OperationStartResult.INTERRUPTED;
            }
        }
        return checkPurgeBlockersLocked();
    }

    private static boolean canWaitForPurgePublicationsLocked() {
        return state().pendingPublications > 0
                && state().activeRollbacks().isEmpty()
                && !ConfigHandler.pauseConsumer
                && !isShutdownDrainStopped()
                && isRunning()
                && checkPurgeBlockersLocked() == null;
    }

    public static void releasePurge() {
        releasePurge(state(), false);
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
                    state().backgroundPurgePausesPersistence = false;
                    CoreProtectRuntime.active().endLegacyPurge(true);
                }
                Thread.currentThread().interrupt();
                return OperationStartResult.INTERRUPTED;
            }
            synchronized (rollbackPurgeGate) {
                if (state().halted) {
                    databaseLifecycle.writeLock().unlock();
                    state().backgroundPurgePausesPersistence = false;
                    CoreProtectRuntime.active().endLegacyPurge(true);
                    return OperationStartResult.PERSISTENCE_HALTED;
                }
            }
        }
        return OperationStartResult.STARTED;
    }

    public static void releaseBackgroundPurge() {
        releasePurge(state(), true);
    }

    public static void releasePurge(ConsumerState owner, boolean background) {
        synchronized (rollbackPurgeGate) {
            if (background) {
                if (!owner.runtime.isBackgroundPurgeRunning()) return;
                if (owner.backgroundPurgePausesPersistence) databaseLifecycle.writeLock().unlock();
                owner.backgroundPurgePausesPersistence = false;
            }
            else if (owner.runtime == CoreProtectRuntime.installed()) {
                ConfigHandler.purgeRunning = false;
            }
            owner.runtime.endLegacyPurge(background);
        }
    }

    public static OperationStartResult claimRollback(String user) {
        return claimRollback(user, true);
    }

    public static OperationStartResult claimRollback(String user, boolean requiresPersistence) {
        ConsumerState owner = state();
        synchronized (rollbackPurgeGate) {
            owner.lastClaim.remove();
            if (requiresPersistence && owner.halted) {
                return OperationStartResult.PERSISTENCE_HALTED;
            }
            if (owner.reloadPaused) {
                return OperationStartResult.RELOAD_RUNNING;
            }
            if (ConfigHandler.purgeRunning || isBackgroundPurgeRunning()) {
                return OperationStartResult.PURGE_RUNNING;
            }
            if (!owner.activeRollbacks().isEmpty() || owner.pendingPublications > 0) {
                return OperationStartResult.ROLLBACK_RUNNING;
            }
            CoreProtectRuntime.ClaimOutcome runtimeOutcome = owner.runtime.claimLegacyRollback(user, requiresPersistence);
            if (!runtimeOutcome.isStarted()) {
                return runtimeOutcome.result();
            }
            Object token = new Object();
            owner.rollbackTokens.put(user, token);
            owner.markRollback(user);
            owner.lastClaim.set(new RollbackClaim(owner, user, token, runtimeOutcome.claim()));
            return OperationStartResult.STARTED;
        }
    }

    public static RollbackClaim consumeRollbackClaim(String user) {
        var owner = state();
        RollbackClaim claim = owner.lastClaim.get();
        owner.lastClaim.remove();
        if (claim != null && Objects.equals(claim.user, user)) {
            return claim;
        }
        return null;
    }

    public static RollbackClaim claimRollbackHandle(String user, boolean requiresPersistence) {
        OperationStartResult result = claimRollback(user, requiresPersistence);
        if (result != OperationStartResult.STARTED) {
            state().lastClaim.remove();
            return null;
        }
        return consumeRollbackClaim(user);
    }

    public static void releaseRollback(String user) {
        var owner = state();
        synchronized (rollbackPurgeGate) {
            owner.rollbackTokens.remove(user);
            owner.clearRollback(user);
            owner.runtime.endLegacyRollback(user);
        }
    }

    public static final class RollbackClaim {

        private final ConsumerState owner;
        private final String user;
        private final Object token;
        private final CoreProtectRuntime.OperationClaim runtimeClaim;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private RollbackClaim(ConsumerState owner, String user, Object token, CoreProtectRuntime.OperationClaim runtimeClaim) {
            this.owner = owner;
            this.user = user;
            this.token = token;
            this.runtimeClaim = runtimeClaim;
        }

        public void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (rollbackPurgeGate) {
                if (owner.rollbackTokens.get(user) == token) {
                    owner.rollbackTokens.remove(user);
                    owner.clearRollback(user);
                }
                if (runtimeClaim != null) {
                    runtimeClaim.close();
                }
                else {
                    owner.runtime.endLegacyRollback(user);
                }
            }
        }
    }

    public static void registerRollbackPublications(int count) {
        registerRollbackPublications(state(), count);
    }

    static void registerRollbackPublications(ConsumerState owner, int count) {
        if (count <= 0) return;
        synchronized (rollbackPurgeGate) {
            owner.pendingPublications += count;
            owner.runtime.registerRollbackPublications(count);
        }
    }

    public static void completeRollbackPublications(int count) {
        completeRollbackPublications(state(), count);
    }

    static void completeRollbackPublications(ConsumerState owner, int count) {
        if (count <= 0) return;
        synchronized (rollbackPurgeGate) {
            if (owner.pendingPublications < count) {
                throw new IllegalStateException("Invalid rollback publication completion");
            }
            owner.pendingPublications -= count;
            owner.runtime.completeRollbackPublications(count);
            if (owner.pendingPublications == 0) rollbackPurgeGate.notifyAll();
        }
    }

    public static boolean awaitPendingRollbackPublications(long timeoutMs, BooleanSupplier abortCheck) {
        ConsumerState owner = state();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (rollbackPurgeGate) {
            while (owner.pendingPublications > 0) {
                if (owner != state() || isPersistenceHalted() || owner.reloadPaused || ConfigHandler.pauseConsumer || isShutdownDrainStopped()
                        || !isRunning() || (abortCheck != null && abortCheck.getAsBoolean())) {
                    return owner.pendingPublications == 0;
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
        var owner = state();
        return owner.shutdownBlocked && (!ConfigHandler.shutdownDrainRunning || owner.runtime != CoreProtectRuntime.installed());
    }

    private static boolean pauseConsumer(int process_id) throws InterruptedException {
        try {
            while (buffers().reservations.get(process_id)[1] > 0 || state().pause.isPaused()
                    || ((ConfigHandler.serverRunning || ConfigHandler.converterRunning || ConfigHandler.migrationRunning) && (ConfigHandler.pauseConsumer || ConfigHandler.purgeRunning))) {
                if (state().halted || isShutdownDrainStopped()) {
                    return false;
                }
                state().pauseAcknowledged = pausedSuccess = true;
                Thread.sleep(100);
            }
            return !state().halted && !isShutdownDrainStopped();
        }
        finally {
            state().pauseAcknowledged = pausedSuccess = false;
        }
    }

    private static boolean lockConsumerDatabase(Lock lock) throws InterruptedException {
        while (!state().halted && !isShutdownDrainStopped()) {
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
            if (state().reloadPaused || state().pause.isPaused() || state().halted || isShutdownDrainStopped()) {
                return -1L;
            }
            if (getConsumerSize(processId) == 0) drainIngestToConsumerBuffer(processId);
            try {
                deferredReadyAtMillis = Process.processConsumerWithDeferredUntil(processId, lastRun);
            }
            finally {
                synchronized (Queue.class) {
                    getIngestQueue().afterAttempt(processId, getConsumerSize(0), getConsumerSize(1));
                }
            }
            if (!state().reloadPaused && !state().pause.isPaused() && !isPersistenceHalted() && !isShutdownDrainStopped()) {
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
        var owner = state();
        if (maxBatchSize <= 0 || isPersistenceHalted() || isShutdownDrainStopped() || owner.reloadPaused || owner.pause.isPaused()) {
            return 0;
        }
        return owner.rollbackWriter.flush(maxBatchSize, shutdownDeadlineMillis);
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
        ConsumerRunLoopState state = new ConsumerRunLoopState();

        try {
            while (state.shouldContinue()) {
                state.markLastRunIfServerStopping();
                if (shouldHaltForBlockedShutdownReload(state.lastRun)) {
                    haltPersistence();
                    break;
                }
                if (state().halted) {
                    if (state.lastRun) {
                        break;
                    }
                    waitWhilePersistenceHalted();
                    continue;
                }
                try {
                    runConsumerCycle(state);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                catch (Exception e) {
                    handleConsumerCycleException(state, e);
                }
            }
        }
        finally {
            state().rollbackWriter.stop();
        }
    }

    private static final class ConsumerRunLoopState {
        private boolean lastRun = false;
        private final boolean[] drained = { true, true };
        private final boolean[] stalled = { false, false };
        private long deferredReadyAtMillis = -1L;

        private boolean shouldContinue() {
            return !isShutdownDrainStopped()
                    && (ConfigHandler.serverRunning || ConfigHandler.converterRunning || !lastRun || hasPendingConsumerData());
        }

        private void markLastRunIfServerStopping() {
            if (!ConfigHandler.serverRunning && !ConfigHandler.converterRunning) {
                lastRun = true;
            }
        }

        private boolean isStalled() {
            return stalled[0] || stalled[1];
        }

        private boolean hasBacklog() {
            return lastRun || !drained[0] || !drained[1] || hasPendingConsumerData();
        }
    }

    private static boolean shouldHaltForBlockedShutdownReload(boolean lastRun) {
        return lastRun
                && state().shutdownBlocked
                && !isDatabaseReloadRunning()
                && (state().reloadPaused || CoreProtectRuntime.active().isLegacyReloadBlocked());
    }

    private static void waitWhilePersistenceHalted() {
        if (state().shutdownBlocked) {
            LockSupport.parkNanos(100_000_000L);
        }
        else {
            errorDelay();
        }
    }

    private static void runConsumerCycle(ConsumerRunLoopState state) throws InterruptedException {
        int processId = switchActiveConsumerBuffer();
        parkBeforeCycleIfNeeded(state);
        if (!pauseConsumer(processId) || shouldSkipEmptyAlternateBuffer(processId, state)) {
            return;
        }
        if (getConsumerSize(processId) == 0) {
            drainIngestToConsumerBuffer(processId);
        }
        coalesceTrickleBatchIfEligible(processId, state);

        int beforeSize = getConsumerSize(processId);
        int beforeRollbackSize = state().rollbackWriter.queue.size();
        long batchDeferredReadyAtMillis = -1L;
        try {
            batchDeferredReadyAtMillis = processConsumerBatchWithDeferredUntil(processId, state.lastRun);
        }
        finally {
            recordCycleProgress(state, processId, beforeSize, beforeRollbackSize, batchDeferredReadyAtMillis);
        }
    }

    private static int switchActiveConsumerBuffer() {
        ConsumerState.Buffers buffers = buffers();
        synchronized (buffers.reservations) {
            int previous = buffers.active;
            buffers.active = 1 - previous;
            currentConsumer = buffers.active;
            return previous;
        }
    }

    private static long computeCycleDelayMillis(ConsumerRunLoopState state) {
        boolean hasBacklog = state.hasBacklog();
        long delayMillis = consumerDelay(hasBacklog, state.isStalled());
        if (hasBacklog && state.deferredReadyAtMillis > 0L) {
            long remainingMillis = state.deferredReadyAtMillis - System.currentTimeMillis();
            long boundedDeferredDelay = remainingMillis <= 0L ? 0L : Math.min(delayMillis, remainingMillis + 5L);
            delayMillis = Math.min(delayMillis, boundedDeferredDelay);
        }
        return delayMillis;
    }

    private static void parkBeforeCycleIfNeeded(ConsumerRunLoopState state) throws InterruptedException {
        long delayMillis = computeCycleDelayMillis(state);
        if (delayMillis <= 0L) {
            return;
        }
        if (state.isStalled() || state.deferredReadyAtMillis > 0L) {
            if (!isShutdownDrainStopped()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(delayMillis));
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
            }
            return;
        }
        state().sleeping.set(true);
        try {
            if (!isShutdownDrainStopped() && !hasPendingConsumerData()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(delayMillis));
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
            }
        }
        finally {
            state().sleeping.set(false);
        }
    }

    private static boolean shouldSkipEmptyAlternateBuffer(int processId, ConsumerRunLoopState state) {
        return getConsumerSize(processId) == 0
                && getConsumerSize(1 - processId) > 0
                && state.stalled[1 - processId]
                && state().rollbackWriter.queue.size() == 0;
    }

    private static void coalesceTrickleBatchIfEligible(int processId, ConsumerRunLoopState state) throws InterruptedException {
        if (state.lastRun || state.isStalled() || state.deferredReadyAtMillis > 0L || !shouldCoalesceTrickleBatch(processId)) {
            return;
        }
        state().lingering.set(true);
        try {
            if (!isShutdownDrainStopped() && shouldCoalesceTrickleBatch(processId)) {
                LockSupport.parkNanos(COALESCE_LINGER_NANOS);
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
            }
        }
        finally {
            state().lingering.set(false);
        }
        drainIngestToConsumerBuffer(processId);
    }

    private static void recordCycleProgress(ConsumerRunLoopState state, int processId, int beforeSize,
            int beforeRollbackSize, long batchDeferredReadyAtMillis) {
        int afterSize = getConsumerSize(processId);
        int afterRollbackSize = state().rollbackWriter.queue.size();
        state.drained[processId] = afterSize == 0 && afterRollbackSize == 0;
        boolean deferredOnly = batchDeferredReadyAtMillis > 0L;
        boolean batchMadeProgress = beforeSize > 0 && afterSize < beforeSize && !deferredOnly;
        boolean rollbackMadeProgress = beforeRollbackSize > 0 && afterRollbackSize < beforeRollbackSize;
        if (batchMadeProgress || rollbackMadeProgress) {
            state.stalled[0] = false;
            state.stalled[1] = false;
            state.deferredReadyAtMillis = -1L;
            return;
        }
        state.stalled[processId] = isCycleStalled(beforeSize, afterSize, beforeRollbackSize, afterRollbackSize, deferredOnly);
        state.deferredReadyAtMillis = deferredOnly ? batchDeferredReadyAtMillis : -1L;
    }

    private static boolean isCycleStalled(int beforeSize, int afterSize, int beforeRollbackSize, int afterRollbackSize, boolean deferredOnly) {
        if (beforeSize > 0 && (afterSize >= beforeSize || deferredOnly)) {
            return true;
        }
        return beforeRollbackSize > 0 && afterRollbackSize >= beforeRollbackSize;
    }

    private static void handleConsumerCycleException(ConsumerRunLoopState state, Exception e) {
        state.stalled[0] = true;
        state.stalled[1] = true;
        ErrorReporter.report(e);
        if (ConfigHandler.serverRunning || ConfigHandler.converterRunning) {
            errorDelay();
        }
    }

    @Override
    public void uncaughtException(Thread thread, Throwable e) {
        haltPersistence();
        ErrorReporter.report(e);
        if (CoreProtectRuntime.active() != CoreProtectRuntime.installed()) return;
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin != null) {
            Scheduler.runTask(plugin, () -> Bukkit.getPluginManager().disablePlugin(plugin));
        }
    }

    public static synchronized void startConsumer() {
        WORKER.start(state(), new Consumer());
    }
}

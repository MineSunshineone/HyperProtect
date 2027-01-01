package net.coreprotect.consumer;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;

/** One generation of typed rollback writes. Callbacks always settle the ledger that accepted the entry. */
final class RollbackWriter {
    private final ConsumerState owner;
    private final Object admission = new Object();
    private final Set<RollbackUpdateEntry> outstanding = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean stopped;
    final InMemoryRollbackUpdateQueue queue = new InMemoryRollbackUpdateQueue();
    private final ConsumerBatch<RollbackUpdateEntry> batch;

    RollbackWriter(ConsumerState owner) {
        this.owner = owner;
        this.batch = createRollbackUpdateBatch();
    }

    void start() {
        synchronized (admission) {
            if (!Consumer.isPersistenceHalted() && !Consumer.isShutdownDrainStopped()) stopped = false;
        }
    }

    void stop() {
        List<RollbackUpdateEntry> pending;
        synchronized (admission) {
            stopped = true;
            pending = drainPendingPublicationsLocked();
        }
        if (!pending.isEmpty()) {
            Throwable failure = new RollbackUpdateQueue.PersistencePendingException(
                    new IllegalStateException("HyperProtect stopped before confirming rollback persistence"));
            for (RollbackUpdateEntry entry : pending) entry.completeExceptionally(failure);
        }
    }

    int flush(int limit, long deadline) {
        if (owner != ConsumerState.active() || owner.rollbackWriter != this) return 0;
        return batch.flush(new ArrayList<>(), limit, deadline, () -> Consumer.isPersistenceHalted() || Consumer.isShutdownDrainStopped());
    }

    CompletableFuture<Void> enqueue(RollbackUpdateEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (entry.rowIds().isEmpty()) {
            entry.complete();
            return entry.completionFuture();
        }
        boolean rejectedUnavailable = false;
        synchronized (admission) {
            if (owner != ConsumerState.active() || owner.rollbackWriter != this || stopped
                    || Consumer.isPersistenceHalted() || Consumer.isShutdownDrainStopped()) {
                entry.markTerminal();
                rejectedUnavailable = true;
            }
            else if (!entry.isTerminal() && !queue.isOutstanding(entry)) {
                if (outstanding.add(entry)) {
                    Consumer.registerRollbackPublications(owner, 1);
                    try {
                        if (!queue.enqueueIfAbsent(entry)) {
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
            Consumer.signalPriorityDataAvailable();
        }
        if (rejectedUnavailable) {
            entry.completeExceptionally(new RollbackUpdateQueue.PersistencePendingException(
                    new IllegalStateException("HyperProtect persistence is unavailable")));
        }
        return entry.completionFuture();
    }

    void failPendingPublications(Throwable reason) {
        List<RollbackUpdateEntry> toFail;
        synchronized (admission) {
            toFail = drainPendingPublicationsLocked();
        }
        if (!toFail.isEmpty()) {
            Throwable failure = InMemoryRollbackUpdateQueue.failureOrDefault(reason);
            for (RollbackUpdateEntry entry : toFail) {
                entry.completeExceptionally(failure);
            }
        }
    }

    private List<RollbackUpdateEntry> drainPendingPublicationsLocked() {
        List<RollbackUpdateEntry> toFail = queue.drainPendingForFailure();
        int released = outstanding.size();
        outstanding.clear();
        if (released > 0) {
            Consumer.completeRollbackPublications(owner, released);
        }
        return toFail;
    }

    private void releaseTypedRollbackEntry(RollbackUpdateEntry entry) {
        if (entry == null) {
            return;
        }
        synchronized (admission) {
            releaseTypedRollbackEntryLocked(entry);
        }
    }

    private void releaseTypedRollbackEntries(List<RollbackUpdateEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        synchronized (admission) {
            int released = 0;
            for (RollbackUpdateEntry entry : entries) {
                if (entry != null && outstanding.remove(entry)) {
                    released++;
                }
            }
            if (released > 0) {
                Consumer.completeRollbackPublications(owner, released);
            }
        }
    }

    private void releaseTypedRollbackEntryLocked(RollbackUpdateEntry entry) {
        if (outstanding.remove(entry)) {
            Consumer.completeRollbackPublications(owner, 1);
        }
    }

    private ConsumerBatch<RollbackUpdateEntry> createRollbackUpdateBatch() {
        return new ConsumerBatch<>(
                queue,
                () -> ConfigHandler.databaseType,
                this::processRollbackUpdateEntries,
                this::rejectRollbackUpdateEntry,
                RollbackWriter::reportRollbackUpdateFailure,
                failure -> false,
                Database::isLockOwnershipFailure,
                failure -> false,
                () -> false,
                Consumer::isPersistenceHalted,
                Thread::sleep);
    }

    private void processRollbackUpdateEntries(List<RollbackUpdateEntry> entries) throws Exception {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        if (Database.isRelationalLockLost()) {
            Consumer.haltPersistence(owner);
            throw new SQLException("Database lock ownership lost");
        }
        boolean pauseClaimed = false;
        Connection connection = null;
        ConsumerWriteBatch writeBatch = null;
        boolean committed = false;
        boolean handledAmbiguous = false;
        try {
            connection = Database.getConnection(false, 500);
            if (connection == null) {
                throw new SQLException("Database connection is unavailable");
            }
            pauseClaimed = owner.pause.tryAcquire();
            if (!pauseClaimed) {
                throw new TransientPauseException();
            }
            writeBatch = Database.openConsumerWriteBatch(connection);
            writeBatch.begin();
            writeRollbackUpdateBatch(writeBatch, entries);
            if (writeBatch.commit()) {
                committed = true;
                completeRollbackUpdateEntries(entries);
                return;
            }
            Throwable failure = normalizeRollbackCommitFailure(writeBatch);
            if (isAmbiguousRollbackCommit(writeBatch)) {
                handledAmbiguous = true;
                rejectAmbiguousRollbackUpdates(entries, failure);
                return;
            }
            throw asRollbackCommitException(failure);
        }
        catch (Exception e) {
            rollbackAbortedUpdateBatch(writeBatch, committed, handledAmbiguous, e);
            throw e;
        }
        finally {
            closeRollbackUpdateResources(writeBatch, connection, pauseClaimed);
        }
    }

    private static void writeRollbackUpdateBatch(ConsumerWriteBatch writeBatch, List<RollbackUpdateEntry> entries) throws EventPreparationException {
        for (RollbackUpdateEntry entry : entries) {
            if (entry == null || entry.rowIds().isEmpty()) {
                continue;
            }
            try {
                Consumer.applyRollbackUpdateEntry(writeBatch, entry);
            }
            catch (Exception e) {
                throw new EventPreparationException(entry, e);
            }
        }
    }

    private static boolean isAmbiguousRollbackCommit(ConsumerWriteBatch writeBatch) {
        return writeBatch.wasCommitAttempted() && !writeBatch.wasCommitDefinitelyRejected();
    }

    private Throwable normalizeRollbackCommitFailure(ConsumerWriteBatch writeBatch) {
        Throwable failure = writeBatch.getCommitFailure();
        if (Database.isLockOwnershipFailure(failure)) {
            Consumer.haltPersistence(owner);
        }
        return failure != null ? failure : new SQLException("Rollback update transaction commit failed");
    }

    private static Exception asRollbackCommitException(Throwable failure) {
        if (failure instanceof Exception exception) {
            return exception;
        }
        return new SQLException("Rollback update transaction commit failed", failure);
    }

    private void rejectAmbiguousRollbackUpdates(List<RollbackUpdateEntry> entries, Throwable failure) {
        for (RollbackUpdateEntry entry : new ArrayList<>(entries)) {
            rejectRollbackUpdateEntry(entry, failure);
        }
        entries.clear();
        reportRollbackUpdateFailure(failure);
    }

    private void rollbackAbortedUpdateBatch(ConsumerWriteBatch writeBatch, boolean committed, boolean handledAmbiguous, Exception e) {
        if (!committed && !handledAmbiguous && writeBatch != null && Database.isTransactionActive()) {
            writeBatch.rollback();
        }
        if (Database.isLockOwnershipFailure(e)) {
            Consumer.haltPersistence(owner);
        }
    }

    private void closeRollbackUpdateResources(ConsumerWriteBatch writeBatch, Connection connection, boolean pauseClaimed) {
        closeReportingDatabaseFailure(writeBatch);
        closeReportingDatabaseFailure(connection);
        if (pauseClaimed) {
            owner.pause.release();
        }
    }

    private static void closeReportingDatabaseFailure(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
    }

    private void completeRollbackUpdateEntries(List<RollbackUpdateEntry> entries) {
        List<RollbackUpdateEntry> toComplete = queue.markCompleted(entries);
        releaseTypedRollbackEntries(entries);
        for (RollbackUpdateEntry entry : toComplete) entry.complete();
    }

    private void rejectRollbackUpdateEntry(RollbackUpdateEntry entry, Throwable failure) {
        if (entry == null) return;
        boolean shouldFail = queue.markRejected(entry);
        releaseTypedRollbackEntry(entry);
        if (shouldFail) entry.completeExceptionally(InMemoryRollbackUpdateQueue.failureOrDefault(failure));
    }

    private static void reportRollbackUpdateFailure(Throwable failure) {
        if (failure != null && !(failure instanceof TransientPauseException)) {
            Database.reportDatabaseFailure(failure);
        }
    }

    private static final class TransientPauseException extends SQLTransientException {

        private static final long serialVersionUID = 1L;

        private TransientPauseException() {
            super("Consumer paused while flushing rollback updates");
        }
    }
}

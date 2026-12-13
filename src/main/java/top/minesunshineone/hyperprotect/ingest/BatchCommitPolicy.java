package top.minesunshineone.hyperprotect.ingest;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.EventPreparationException;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.utility.ErrorReporter;

/** Commit ambiguity, bounded retries and isolation of permanently bad events. */
public final class BatchCommitPolicy {
    private BatchCommitPolicy() {}

    private static final Map<Object[], UUID> fallbackStorageTokens = Collections.synchronizedMap(new IdentityHashMap<>());

    public static UUID resolveStorageToken(Object[] data) {
        if (data == null) {
            return null;
        }
        synchronized (fallbackStorageTokens) {
            UUID existing = fallbackStorageTokens.get(data);
            if (existing != null) {
                return existing;
            }
            UUID created = UUID.randomUUID();
            fallbackStorageTokens.put(data, created);
            return created;
        }
    }

    public static UUID removeStorageToken(Object[] data) {
        if (data == null) {
            return null;
        }
        return fallbackStorageTokens.remove(data);
    }

    private static final Map<Integer, Integer> retrySubbatchLimits = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> transactionFailures = new ConcurrentHashMap<>();
    private static final int MAX_TRANSACTION_FAILURES = 3;
    public enum TransactionOutcome {
        COMMITTED,
        RETRY,
        RETAINED,
        DISCARDED
    }

    private static int countNonNullEntries(List<Object[]> data, int fromIndex, int toIndex) {
        int count = 0;
        for (int index = fromIndex; index < toIndex; index++) {
            if (data.get(index) != null) {
                count++;
            }
        }
        return count;
    }

    private static Object[] firstNonNullEntry(List<Object[]> data, int fromIndex, int toIndex) {
        for (int index = fromIndex; index < toIndex; index++) {
            Object[] event = data.get(index);
            if (event != null) {
                return event;
            }
        }
        return null;
    }

    private static TransactionOutcome failedCommitOutcome(ConsumerWriteBatch batch) {
        return !batch.wasCommitAttempted() || batch.wasCommitDefinitelyRejected() ? TransactionOutcome.RETAINED : TransactionOutcome.DISCARDED;
    }

    public static CommitResult commitChecked(ConsumerWriteBatch batch) {
        try {
            boolean committed = batch.commit();
            if (committed) {
                return CommitResult.committed();
            }
            Throwable failure = batch.getCommitFailure();
            if (Database.isLockOwnershipFailure(failure)) {
                Consumer.haltPersistence();
            }
            return new CommitResult(failedCommitOutcome(batch), failure, null);
        }
        catch (Exception e) {
            if (Database.isLockOwnershipFailure(e)) {
                Consumer.haltPersistence();
            }
            Database.reportDatabaseFailure(e);
            batch.rollback();
            return new CommitResult(failedCommitOutcome(batch), e, null);
        }
    }

    public static CommitResult commitSubbatch(int processId, ConsumerWriteBatch batch, List<Object[]> data, int fromIndex, int toIndex) {
        CommitResult result = commitChecked(batch);
        return applySubbatchBisection(processId, data, fromIndex, toIndex, result);
    }

    public static CommitResult failDeferredFlushSubbatch(int processId, ConsumerWriteBatch batch, List<Object[]> data, int fromIndex, int toIndex, Throwable failure) {
        if (Database.isLockOwnershipFailure(failure)) {
            Consumer.haltPersistence();
        }
        if (Consumer.transacting) {
            batch.rollback();
        }
        Database.reportDatabaseFailure(failure);
        CommitResult result = new CommitResult(TransactionOutcome.RETAINED, failure, null);
        return applySubbatchBisection(processId, data, fromIndex, toIndex, result);
    }

    private static CommitResult applySubbatchBisection(int processId, List<Object[]> data, int fromIndex, int toIndex, CommitResult result) {
        if (result.outcome == TransactionOutcome.RETAINED
                && !Consumer.isPersistenceHalted()
                && !Database.isLockOwnershipFailure(result.failure)
                && EventPreparationException.shouldLimitRetries(result.failure, ConfigHandler.databaseType)) {
            int subbatchCount = countNonNullEntries(data, fromIndex, toIndex);
            if (subbatchCount > 1) {
                retrySubbatchLimits.put(processId, Math.max(1, subbatchCount / 2));
                return result;
            }
            Object[] isolatedEvent = firstNonNullEntry(data, fromIndex, toIndex);
            UUID isolatedToken = resolveStorageToken(isolatedEvent);
            if (isolatedEvent != null && isolatedToken != null
                    && transactionFailures.merge(isolatedToken, 1, Integer::sum) >= MAX_TRANSACTION_FAILURES) {
                ErrorReporter.report(new IllegalStateException("Dropped consumer record after " + MAX_TRANSACTION_FAILURES
                        + " failed transaction attempts", result.failure));
                return new CommitResult(TransactionOutcome.DISCARDED, result.failure, isolatedEvent);
            }
        }
        return result;
    }

    public static final class CommitResult {

        public final TransactionOutcome outcome;
        public final Throwable failure;
        public final Object[] isolatedPoisonEntry;

        private CommitResult(TransactionOutcome outcome, Throwable failure, Object[] isolatedPoisonEntry) {
            this.outcome = outcome;
            this.failure = failure;
            this.isolatedPoisonEntry = isolatedPoisonEntry;
        }

        private static CommitResult committed() {
            return new CommitResult(TransactionOutcome.COMMITTED, null, null);
        }
    }

    public static int retryLimit(int processId) { return retrySubbatchLimits.getOrDefault(processId, 0); }
    public static void finished(int processId) { retrySubbatchLimits.remove(processId); }
    public static void forget(UUID token) { transactionFailures.remove(token); }
    public static void reset() {
        transactionFailures.clear();
        fallbackStorageTokens.clear();
        retrySubbatchLimits.clear();
    }
}

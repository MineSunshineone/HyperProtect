package top.minesunshineone.hyperprotect.ingest;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ConsumerState;
import net.coreprotect.consumer.EventPreparationException;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.utility.ErrorReporter;

/** Commit ambiguity, bounded retries and isolation of permanently bad events. */
public final class BatchCommitPolicy {
    private BatchCommitPolicy() {}

    /** Preparation failures and commit failures use separate budgets but the same event token. */
    public static final class Retries {
        private final Map<Object[], UUID> tokens = Collections.synchronizedMap(new IdentityHashMap<>());
        private final Map<Integer, Integer> limits = new ConcurrentHashMap<>();
        private final Map<UUID, Integer> commits = new ConcurrentHashMap<>();
        private final Map<UUID, Integer> preparations = new ConcurrentHashMap<>();

        public int preparationFailed(UUID token) {
            return preparations.merge(token, 1, Integer::sum);
        }

        private UUID token(Object[] row) {
            return row == null ? null : tokens.computeIfAbsent(row, ignored -> UUID.randomUUID());
        }

        private void forget(UUID token) {
            preparations.remove(token);
            commits.remove(token);
        }

        private void clear() {
            commits.clear();
            preparations.clear();
            tokens.clear();
            limits.clear();
        }
    }

    private static Retries retries() {
        return ConsumerState.active().retries();
    }

    public static UUID resolveStorageToken(Object[] data) {
        return retries().token(data);
    }

    public static UUID removeStorageToken(Object[] data) {
        return data == null ? null : retries().tokens.remove(data);
    }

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
        Retries owner = retries();
        CommitResult result = commitChecked(batch);
        return applySubbatchBisection(owner, processId, data, fromIndex, toIndex, result);
    }

    public static CommitResult failDeferredFlushSubbatch(int processId, ConsumerWriteBatch batch, List<Object[]> data, int fromIndex, int toIndex, Throwable failure) {
        Retries owner = retries();
        if (Database.isLockOwnershipFailure(failure)) {
            Consumer.haltPersistence();
        }
        if (Database.isTransactionActive()) {
            batch.rollback();
        }
        Database.reportDatabaseFailure(failure);
        CommitResult result = new CommitResult(TransactionOutcome.RETAINED, failure, null);
        return applySubbatchBisection(owner, processId, data, fromIndex, toIndex, result);
    }

    private static CommitResult applySubbatchBisection(Retries owner, int processId, List<Object[]> data, int fromIndex, int toIndex, CommitResult result) {
        if (result.outcome == TransactionOutcome.RETAINED
                && !Consumer.isPersistenceHalted()
                && !Database.isLockOwnershipFailure(result.failure)
                && EventPreparationException.shouldLimitRetries(result.failure, ConfigHandler.databaseType)) {
            int subbatchCount = countNonNullEntries(data, fromIndex, toIndex);
            if (subbatchCount > 1) {
                owner.limits.put(processId, Math.max(1, subbatchCount / 2));
                return result;
            }
            Object[] isolatedEvent = firstNonNullEntry(data, fromIndex, toIndex);
            UUID isolatedToken = owner.token(isolatedEvent);
            if (isolatedEvent != null && isolatedToken != null
                    && owner.commits.merge(isolatedToken, 1, Integer::sum) >= MAX_TRANSACTION_FAILURES) {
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

    public static int retryLimit(int processId) { return retries().limits.getOrDefault(processId, 0); }
    public static void finished(int processId) { retries().limits.remove(processId); }
    public static void forget(UUID token) { retries().forget(token); }
    public static void reset() { retries().clear(); }
}

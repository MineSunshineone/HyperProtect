package net.coreprotect.database;

import net.coreprotect.consumer.Consumer;
import net.coreprotect.services.CoreProtectRuntime;

/** The consumer and maintenance workers can own distinct transactions on the same runtime. */
final class TransactionState {
    private enum Phase { ACTIVE, ROLLBACK_ONLY, ACKNOWLEDGED }

    private final ThreadLocal<Phase> phase = new ThreadLocal<>();
    private int openTransactions;

    synchronized void begin() {
        if (phase.get() == null) openTransactions++;
        phase.set(Phase.ACTIVE);
        publishActivity();
    }

    synchronized void end() {
        if (phase.get() != null) {
            phase.remove();
            openTransactions--;
        }
        publishActivity();
    }

    private void publishActivity() {
        // A delayed close on the old worker must not reset flags for the replacement worker.
        if (CoreProtectRuntime.installed().databaseResources().transactions != this) return;
        Consumer.transacting = openTransactions > 0;
        if (openTransactions == 0) Consumer.interrupt = false;
    }

    boolean active() { return phase.get() != null; }

    synchronized void markRollbackOnly() {
        if (phase.get() == null) openTransactions++;
        phase.set(Phase.ROLLBACK_ONLY);
        publishActivity();
    }

    void acknowledge() {
        if (rollbackOnly()) phase.set(Phase.ACKNOWLEDGED);
    }

    boolean rollbackOnly() {
        Phase current = phase.get();
        return current == Phase.ROLLBACK_ONLY || current == Phase.ACKNOWLEDGED;
    }

    boolean acknowledged() { return phase.get() == Phase.ACKNOWLEDGED; }
}

package net.coreprotect.database.rollback;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Row claims survive queue handoff, but never cross the owning entity session. */
public final class EntityRollbackState {
    static final long CHUNK_STEP_BUDGET_NANOS = 2_000_000L;
    static final long TRANSACTION_BUDGET_WINDOW_NANOS = 50_000_000L;
    static final int MAX_CHUNK_MUTATIONS_PER_STEP = 16;

    private final long session;
    private final Set<Integer> activeRows = ConcurrentHashMap.newKeySet();
    private long windowStart = System.nanoTime();
    private long usedNanos;
    private int mutations;
    private boolean stepActive;

    public EntityRollbackState(long session) {
        this.session = session;
    }

    public long session() {
        return session;
    }

    boolean claim(int rowId) {
        return activeRows.add(rowId);
    }

    public void release(int rowId) {
        activeRows.remove(rowId);
    }

    record Budget(int mutations, long nanos) {}

    synchronized Budget beginStep(long now) {
        if (stepActive) return null;
        if (now - windowStart >= TRANSACTION_BUDGET_WINDOW_NANOS) {
            windowStart = now;
            usedNanos = 0;
            mutations = 0;
        }
        if (mutations >= MAX_CHUNK_MUTATIONS_PER_STEP || usedNanos >= CHUNK_STEP_BUDGET_NANOS) return null;
        stepActive = true;
        return new Budget(MAX_CHUNK_MUTATIONS_PER_STEP - mutations, CHUNK_STEP_BUDGET_NANOS - usedNanos);
    }

    synchronized void endStep(int processed, long nanos) {
        mutations += processed;
        usedNanos += Math.max(0L, nanos);
        stepActive = false;
    }
}

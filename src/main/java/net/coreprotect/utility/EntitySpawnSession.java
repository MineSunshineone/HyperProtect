package net.coreprotect.utility;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import net.coreprotect.database.rollback.EntityRollbackState;
import net.coreprotect.services.CoreProtectRuntime;

/** The sequence only allocates unique tokens. Each runtime owns its commit lock and tracking data. */
public final class EntitySpawnSession {
    private static final AtomicLong IDS = new AtomicLong();
    volatile EntityTracker tracker = new EntityTracker(IDS.incrementAndGet(), 0L);

    static EntitySpawnSession active() {
        return CoreProtectRuntime.active().entitySession();
    }

    public static long current() {
        return active().tracker.session;
    }

    public static EntityRollbackState rollback() {
        return active().tracker.rollback;
    }

    public synchronized void reset() {
        tracker = new EntityTracker(IDS.incrementAndGet(), tracker.verificationEpoch.get() + 1);
    }

    public static boolean tryCommit(long expectedSession, BooleanSupplier action) {
        EntitySpawnSession owner = active();
        synchronized (owner) {
            return owner.tracker.session == expectedSession && action.getAsBoolean();
        }
    }

    public static void applyCommit(long expectedSession, Runnable action) {
        EntitySpawnSession owner = active();
        synchronized (owner) {
            if (owner.tracker.session == expectedSession) action.run();
        }
    }
}

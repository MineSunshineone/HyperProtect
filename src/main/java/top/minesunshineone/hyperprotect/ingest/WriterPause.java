package top.minesunshineone.hyperprotect.ingest;

import net.coreprotect.consumer.Consumer;

/** Ownership and maintenance are independent: releasing one must never clear the other. */
public final class WriterPause {
    private Thread owner;
    private boolean maintenance;

    public synchronized boolean isPaused() {
        return maintenance || owner != null;
    }

    public synchronized void reset() {
        owner = null;
        maintenance = false;
        Consumer.isPaused = false;
    }

    public synchronized boolean tryAcquire() {
        if (owner != null || maintenance || Consumer.isLegacyPersistenceHalted()) return false;
        owner = Thread.currentThread();
        Consumer.isPaused = true;
        return true;
    }

    public synchronized void release() {
        if (owner != Thread.currentThread()) return;
        owner = null;
        Consumer.isPaused = maintenance;
    }

    public synchronized void maintenance(boolean paused) {
        maintenance = paused;
        Consumer.isPaused = paused || owner != null;
    }
}

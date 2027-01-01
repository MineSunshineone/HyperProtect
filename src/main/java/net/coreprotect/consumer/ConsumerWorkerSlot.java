package net.coreprotect.consumer;

import java.util.concurrent.locks.LockSupport;

/**
 * Two consumers cannot safely own the same spill directory. Retain the retiring owner until
 * the last JDBC operation has left the run loop, even when shutdown cannot wait for it.
 */
final class ConsumerWorkerSlot {
    private record Worker(ConsumerState owner, Thread thread) {}
    private volatile Worker active;
    private volatile boolean closePending;

    boolean occupied() { return active != null; }
    boolean closePending() { return closePending; }

    boolean running(ConsumerState owner) {
        Worker worker = active;
        return worker != null && worker.owner == owner && worker.thread.isAlive();
    }

    boolean isWorker() {
        Worker worker = active;
        return worker != null && worker.thread == Thread.currentThread();
    }

    void wake(ConsumerState owner) {
        Worker worker = active;
        if (worker != null && worker.owner == owner) LockSupport.unpark(worker.thread);
    }

    synchronized void start(ConsumerState owner, Consumer task) {
        if (active != null || closePending) return;
        Thread thread = owner.runtime.newPersistenceWorker(() -> {
            try {
                task.run();
            }
            catch (Throwable failure) {
                task.uncaughtException(Thread.currentThread(), failure);
            }
            finally {
                finish(owner);
            }
        }, "HyperProtect-Consumer");
        active = new Worker(owner, thread);
        try {
            owner.rollbackWriter.start();
            thread.start();
        }
        catch (RuntimeException | Error failure) {
            active = null;
            owner.rollbackWriter.stop();
            throw failure;
        }
    }

    void closeAfterShutdown(ConsumerState owner) {
        Worker worker = active;
        if (worker != null && worker.owner == owner && worker.thread != Thread.currentThread()) {
            worker.thread.interrupt();
            try {
                worker.thread.join(2000L);
            }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            if (active != null && active.owner == owner) {
                closePending = true;
                return;
            }
            owner.closeStorage();
        }
    }

    private synchronized void finish(ConsumerState owner) {
        try {
            if (closePending) owner.closeStorage();
        }
        finally {
            closePending = false;
            active = null;
        }
    }
}

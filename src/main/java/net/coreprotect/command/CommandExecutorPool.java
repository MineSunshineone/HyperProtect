package net.coreprotect.command;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.command.CommandSender;

import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

/**
 * Bounded command executor pools replacing unbounded {@code new Thread().start()} spawns.
 * Isolates status rendering, database lookups and rollback/restore maintenance tasks. Fails
 * fast with {@code DATABASE_BUSY} under saturation.
 */
public final class CommandExecutorPool {

    private static final int DEFAULT_LOOKUP_QUEUE_CAPACITY = 64;
    private static final int DEFAULT_ROLLBACK_QUEUE_CAPACITY = 16;

    private static final Object LIFECYCLE_LOCK = new Object();
    private static ThreadPoolExecutor statusExecutor;
    private static volatile ThreadPoolExecutor lookupExecutor;
    private static volatile ThreadPoolExecutor rollbackExecutor;
    private static final AtomicLong REJECTED_LOOKUP_TASKS = new AtomicLong(0);
    private static final AtomicLong REJECTED_ROLLBACK_TASKS = new AtomicLong(0);

    private CommandExecutorPool() {
    }

    public static boolean submitLookup(Runnable task) {
        Objects.requireNonNull(task, "task");
        try {
            getOrCreateLookupExecutor().execute(task);
            return true;
        }
        catch (RejectedExecutionException rejected) {
            REJECTED_LOOKUP_TASKS.incrementAndGet();
            return false;
        }
    }

    public static boolean submitLookup(CommandSender sender, Runnable task) {
        if (submitLookup(task)) {
            return true;
        }
        if (sender != null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.POOL_BUSY));
        }
        return false;
    }

    public static boolean submitStatus(CommandSender sender, Runnable task) {
        // Status must remain available even when every lookup worker is waiting on JDBC.
        ThreadPoolExecutor executor;
        synchronized (LIFECYCLE_LOCK) {
            if (statusExecutor == null) {
                statusExecutor = createExecutor("HyperProtect-Status", 1, 1, 16);
            }
            executor = statusExecutor;
        }
        try {
            executor.execute(task);
            return true;
        }
        catch (RejectedExecutionException busy) {
            if (sender != null) {
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.POOL_BUSY));
            }
            return false;
        }
    }

    public static boolean submitRollback(Runnable task) {
        Objects.requireNonNull(task, "task");
        try {
            getOrCreateRollbackExecutor().execute(task);
            return true;
        }
        catch (RejectedExecutionException rejected) {
            REJECTED_ROLLBACK_TASKS.incrementAndGet();
            return false;
        }
    }

    public static boolean submitRollback(CommandSender sender, Runnable task) {
        if (submitRollback(task)) {
            return true;
        }
        if (sender != null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.POOL_BUSY));
        }
        return false;
    }

    public static void shutdown() {
        synchronized (LIFECYCLE_LOCK) {
            shutdownExecutor(statusExecutor);
            statusExecutor = null;
            shutdownExecutor(lookupExecutor);
            lookupExecutor = null;
            shutdownExecutor(rollbackExecutor);
            rollbackExecutor = null;
            DatabaseCommand.reset();
        }
    }

    public static long rejectedLookupTasks() {
        return REJECTED_LOOKUP_TASKS.get();
    }

    public static long rejectedRollbackTasks() {
        return REJECTED_ROLLBACK_TASKS.get();
    }

    public static int activeLookupTasks() {
        ThreadPoolExecutor executor = lookupExecutor;
        return executor == null ? 0 : executor.getActiveCount();
    }

    public static int queuedLookupTasks() {
        ThreadPoolExecutor executor = lookupExecutor;
        return executor == null ? 0 : executor.getQueue().size();
    }

    public static void configureLookupPoolForTesting(int corePoolSize, int maxPoolSize, int queueCapacity) {
        synchronized (LIFECYCLE_LOCK) {
            shutdownExecutor(lookupExecutor);
            int core = Math.max(1, corePoolSize);
            int max = Math.max(core, maxPoolSize);
            int queue = Math.max(1, queueCapacity);
            lookupExecutor = createExecutor("HyperProtect-Query", core, max, queue);
            REJECTED_LOOKUP_TASKS.set(0);
        }
    }

    public static void resetForTesting() {
        shutdown();
        REJECTED_LOOKUP_TASKS.set(0);
        REJECTED_ROLLBACK_TASKS.set(0);
    }

    private static ThreadPoolExecutor getOrCreateLookupExecutor() {
        ThreadPoolExecutor current = lookupExecutor;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (lookupExecutor == null || lookupExecutor.isShutdown()) {
                int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
                int core = Math.max(2, Math.min(4, cores / 2));
                int max = Math.max(4, Math.min(8, cores));
                lookupExecutor = createExecutor("HyperProtect-Query", core, max, DEFAULT_LOOKUP_QUEUE_CAPACITY);
            }
            return lookupExecutor;
        }
    }

    private static ThreadPoolExecutor getOrCreateRollbackExecutor() {
        ThreadPoolExecutor current = rollbackExecutor;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (rollbackExecutor == null || rollbackExecutor.isShutdown()) {
                rollbackExecutor = createExecutor("HyperProtect-Rollback", 1, 2, DEFAULT_ROLLBACK_QUEUE_CAPACITY);
            }
            return rollbackExecutor;
        }
    }

    private static ThreadPoolExecutor createExecutor(String threadPrefix, int coreSize, int maxSize, int queueCapacity) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                coreSize,
                maxSize,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                namedDaemonFactory(threadPrefix),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ThreadFactory namedDaemonFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static void shutdownExecutor(ThreadPoolExecutor executor) {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(2L, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

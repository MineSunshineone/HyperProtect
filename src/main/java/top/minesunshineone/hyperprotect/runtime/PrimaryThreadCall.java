package top.minesunshineone.hyperprotect.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** A reload may time out while queued or parsing. Only the final publication races cancellation. */
public final class PrimaryThreadCall<T> implements Runnable {
    private final CompletableFuture<Void> shutdown;
    private final CompletableFuture<T> result = new CompletableFuture<>();
    private final Supplier<T> prepare;
    private final Consumer<T> publish;

    public PrimaryThreadCall(CompletableFuture<Void> shutdown, Supplier<T> prepare, Consumer<T> publish) {
        this.shutdown = shutdown;
        this.prepare = prepare;
        this.publish = publish;
    }

    @Override
    public void run() {
        if (result.isDone() || shutdown.isDone()) return;
        try {
            T value = prepare.get();
            synchronized (this) {
                if (result.isDone() || shutdown.isDone()) return;
                publish.accept(value);
                result.complete(value);
            }
        }
        catch (Throwable failure) {
            result.completeExceptionally(failure);
            if (failure instanceof Error fatal) throw fatal;
        }
    }

    private synchronized void cancel(String reason) {
        result.completeExceptionally(new CancellationException(reason));
    }

    public void retire() {
        cancel("Configuration reload task retired");
    }

    public T await(long timeout, TimeUnit unit) {
        try {
            CompletableFuture.anyOf(result, shutdown).get(timeout, unit);
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cancel("Configuration reload interrupted");
        }
        catch (TimeoutException timeoutFailure) {
            cancel("Configuration reload timed out waiting for global thread");
        }
        catch (ExecutionException failure) {
            // Preserve the original failure via result.join() below.
        }
        if (shutdown.isDone()) cancel("Configuration reload cancelled for shutdown");
        return result.join();
    }
}

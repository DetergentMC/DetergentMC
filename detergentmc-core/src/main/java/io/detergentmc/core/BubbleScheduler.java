package io.detergentmc.core;

import io.detergentmc.api.ScheduledTask;
import io.detergentmc.api.Scheduler;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * バブル1つ分のスケジューラ。専用デーモンスレッドで実行し、
 * {@link #close()}（バブル無効化時）で全タスクをキャンセルする。
 */
public final class BubbleScheduler implements Scheduler {

    private final Logger logger;
    private final ScheduledExecutorService executor;
    private final Set<ScheduledFuture<?>> futures = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public BubbleScheduler(String bubbleId) {
        this.logger = Logger.getLogger("DetergentMC." + bubbleId);
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "detergentmc-bubble-" + bubbleId);
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public ScheduledTask runLater(Duration delay, Runnable task) {
        ensureOpen();
        ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
        holder[0] = executor.schedule(() -> {
            futures.remove(holder[0]);
            runSafely(task);
        }, Math.max(0, delay.toMillis()), TimeUnit.MILLISECONDS);
        futures.add(holder[0]);
        return handle(holder[0]);
    }

    @Override
    public ScheduledTask runRepeating(Duration initialDelay, Duration period, Runnable task) {
        ensureOpen();
        if (period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("period must be positive");
        }
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(
                () -> runSafely(task),
                Math.max(0, initialDelay.toMillis()), period.toMillis(), TimeUnit.MILLISECONDS);
        futures.add(future);
        return handle(future);
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable task) {
        ensureOpen();
        return CompletableFuture.runAsync(task, executor);
    }

    @Override
    public <T> CompletableFuture<T> supplyAsync(Supplier<T> task) {
        ensureOpen();
        return CompletableFuture.supplyAsync(task, executor);
    }

    /** 全タスクをキャンセルしてスレッドを止める（バブル無効化時に呼ばれる）。 */
    public void close() {
        closed = true;
        futures.forEach(future -> future.cancel(false));
        futures.clear();
        executor.shutdownNow();
    }

    private ScheduledTask handle(ScheduledFuture<?> future) {
        return new ScheduledTask() {
            @Override
            public boolean cancel() {
                futures.remove(future);
                return future.cancel(false);
            }

            @Override
            public boolean isPending() {
                return !future.isDone() && !future.isCancelled();
            }
        };
    }

    private void runSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable e) {
            logger.log(Level.WARNING, "Scheduled Bubble task failed", e);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("scheduler is closed (Bubble disabled)");
        }
    }
}

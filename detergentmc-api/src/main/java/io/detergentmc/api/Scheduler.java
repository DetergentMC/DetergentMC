package io.detergentmc.api;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * バブル専用のスケジューラ。タスクはサーバーのメインスレッドではなく
 * 専用スレッドで実行されるため、共有データはスレッドセーフにすること。
 * バブルが無効化されると、そのバブルのタスクは自動でキャンセルされる。
 */
public interface Scheduler {

    /** delay 後に1回だけ実行する。 */
    ScheduledTask runLater(Duration delay, Runnable task);

    /** initialDelay 後から period ごとに繰り返し実行する。 */
    ScheduledTask runRepeating(Duration initialDelay, Duration period, Runnable task);

    /**
     * 非同期で実行し、完了を表す CompletableFuture を返す。
     * 既定実装は共通プールを使う。コア実装はバブル専用スレッドで
     * 実行し、無効化後は新規実行を受け付けない。
     */
    default CompletableFuture<Void> runAsync(Runnable task) {
        return CompletableFuture.runAsync(task);
    }

    /** 非同期で値を計算する。 */
    default <T> CompletableFuture<T> supplyAsync(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task);
    }
}

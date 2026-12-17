package io.detergentmc.api;

import java.time.Duration;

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
}

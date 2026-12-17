package io.detergentmc.api;

/**
 * キャンセル可能なイベント。ハンドラが {@link #setCancelled(boolean)} で
 * true を設定すると、コアはその動作（コマンド実行など）を行わない。
 * チャットのようにバニラが配信済みのものはキャンセル対象にしない。
 */
public interface Cancellable {

    boolean isCancelled();

    void setCancelled(boolean cancelled);
}

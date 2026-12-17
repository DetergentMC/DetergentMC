package io.detergentmc.api;

/** スケジュール済みタスクのハンドル。 */
public interface ScheduledTask {

    /** タスクをキャンセルする。実行済み・キャンセル済みなら false。 */
    boolean cancel();

    /** まだ実行（または次回実行）が予定されているか。 */
    boolean isPending();
}

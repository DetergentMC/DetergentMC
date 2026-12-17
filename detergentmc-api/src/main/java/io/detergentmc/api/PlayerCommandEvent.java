package io.detergentmc.api;

/**
 * プレイヤーが DetergentMC コマンドを実行しようとしたときに発火する。
 * キャンセルするとコマンドは実行されない（バニラ側の表示は変わらない）。
 * commandLine は先頭の "/" を除いた文字列（例: "dice 20"）。
 */
public final class PlayerCommandEvent implements Event, Cancellable {

    private final Player player;
    private final String commandLine;
    private boolean cancelled;

    public PlayerCommandEvent(Player player, String commandLine) {
        this.player = player;
        this.commandLine = commandLine;
    }

    public Player player() {
        return player;
    }

    public String commandLine() {
        return commandLine;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }
}

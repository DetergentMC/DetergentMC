package io.detergentmc.api;

import java.util.Locale;
import java.util.UUID;

/** A connected player, seen through the version-independent API. */
public interface Player {

    String name();

    UUID uuid();

    /** The player's preferred locale (from the client settings). */
    Locale locale();

    /** Sends a chat message to this player. */
    void sendMessage(String message);

    /**
     * このプレイヤーが現在接続中か。退出イベント後は false になる。
     * 接続管理を持たない実装では true を返す。
     */
    default boolean isOnline() {
        return true;
    }

    /**
     * 理由を表示してプレイヤーを切断する（バニラの kick コマンド経由）。
     * 対応していない実装では UnsupportedOperationException。
     */
    default void kick(String reason) {
        throw new UnsupportedOperationException("kick is not supported by this Player implementation");
    }
}

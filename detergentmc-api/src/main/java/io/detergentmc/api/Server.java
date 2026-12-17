package io.detergentmc.api;

import java.util.List;
import java.util.Optional;

/** A version-independent view of the running DetergentMC server. */
public interface Server {

    /** DetergentMC version, e.g. {@code "0.1.0"}. */
    String detergentVersion();

    /** Minecraft version this server build runs, e.g. {@code "1.20.4"}. */
    String minecraftVersion();

    /** Minecraft protocol version, e.g. {@code 765} for 1.20.4. */
    int protocolVersion();

    /** The version adapter that maps the unified API onto this version. */
    VersionAdapter adapter();

    /**
     * 現在接続中のプレイヤー一覧（スナップショット）。参加/退出イベントと
     * 同じ接続管理に基づく。内部サーバー起動前は空。
     */
    default List<Player> onlinePlayers() {
        return List.of();
    }

    /** 名前で接続中プレイヤーを探す（大文字小文字を区別しない）。 */
    default Optional<Player> getPlayer(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return onlinePlayers().stream()
                .filter(player -> player.name().equalsIgnoreCase(name))
                .findFirst();
    }

    /** 接続中の全プレイヤーへメッセージを送る。 */
    default void broadcastMessage(String message) {
        if (message == null) {
            return;
        }
        onlinePlayers().forEach(player -> player.sendMessage(message));
    }
}

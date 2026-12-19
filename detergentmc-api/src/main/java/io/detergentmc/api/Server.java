package io.detergentmc.api;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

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

    /**
     * ワールド（ディメンション）一覧。バニラの標準3ディメンションを返す。
     * カスタムディメンションは現時点では列挙できない。
     */
    default List<World> worlds() {
        return List.of();
    }

    /** 名前（ディメンションID）でワールドを引く。 */
    default Optional<World> world(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return worlds().stream().filter(w -> w.name().equals(name)).findFirst();
    }

    /** オーバーワールド。 */
    default Optional<World> overworld() {
        return world(Location.OVERWORLD);
    }

    /**
     * バニラコンソールへコマンドを1行実行する（先頭の / は付けない）。
     * 応答は返らない（バニラログに出るだけ）。内部サーバー未起動時は
     * UnsupportedOperationException。コマンド構文は内部サーバーの
     * バージョン依存である点に注意（版非依存にしたい場合は
     * Player/World の各APIを使うこと）。
     */
    default void dispatchCommand(String vanillaCommand) {
        throw new UnsupportedOperationException("dispatchCommand is not supported by this Server implementation");
    }

    /**
     * バニラコマンドを実行して応答文字列を受け取る（RCON経由）。
     * 先頭の / は付けない。RCONは1.0.0〜26.3の全バージョンに
     * 存在するが、コマンド構文と応答形式は内部サーバーの
     * バージョン依存。内部サーバー未起動時やRCON無効時は
     * UnsupportedOperationException で失敗する。
     * 応答が無いコマンドでは空文字が返る。
     */
    default CompletableFuture<String> queryCommandAsync(String vanillaCommand) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "queryCommandAsync is not supported by this Server implementation"));
    }

    /** 取得系APIのこのバージョンでの対応範囲。 */
    default QuerySupport querySupport() {
        return QuerySupport.forVersion(minecraftVersion());
    }

    /** サーバーリストに表示されるMOTD。不明なら空文字。 */
    default String motd() {
        return "";
    }

    /** 最大プレイヤー数。不明なら -1。 */
    default int maxPlayers() {
        return -1;
    }
}

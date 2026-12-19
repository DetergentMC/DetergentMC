package io.detergentmc.api;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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

    /**
     * 指定地点へテレポートする（バニラ tp コマンド経由）。
     * ディメンション移動は1.16以降の内部サーバーで効く。
     */
    default void teleport(Location location) {
        throw new UnsupportedOperationException("teleport is not supported by this Player implementation");
    }

    /** アイテムを渡す（バニラ give コマンド経由）。 */
    default void giveItem(ItemStack item) {
        throw new UnsupportedOperationException("giveItem is not supported by this Player implementation");
    }

    /**
     * タイトルを表示する（1.8以降）。subtitle は null 可。
     * それ以前の内部サーバーでは UnsupportedOperationException。
     */
    default void sendTitle(String title, String subtitle) {
        throw new UnsupportedOperationException("sendTitle is not supported by this Player implementation");
    }

    /** アクションバーに表示する（1.11以降）。 */
    default void sendActionBar(String message) {
        throw new UnsupportedOperationException("sendActionBar is not supported by this Player implementation");
    }

    /**
     * 効果音を鳴らす（playsound、1.9以降）。soundId は
     * {@code "minecraft:entity.player.levelup"} 形式。
     */
    default void playSound(String soundId, float volume, float pitch) {
        throw new UnsupportedOperationException("playSound is not supported by this Player implementation");
    }

    /** ゲームモードを設定する（gamemode コマンド経由）。 */
    default void setGameMode(GameMode mode) {
        throw new UnsupportedOperationException("setGameMode is not supported by this Player implementation");
    }

    /**
     * 体力を設定する（1.13以降、data modify 経由。20が満タン）。
     * 取得は {@link #healthAsync()}（RCON経由）。
     */
    default void setHealth(double health) {
        throw new UnsupportedOperationException("setHealth is not supported by this Player implementation");
    }

    /** 空腹度を設定する（1.13以降、0〜20）。 */
    default void setFoodLevel(int foodLevel) {
        throw new UnsupportedOperationException("setFoodLevel is not supported by this Player implementation");
    }

    // ---- 取得系（RCON経由、非同期） ----
    // 対応範囲は QuerySupport 参照。1.13未満の内部サーバーでは
    // UnsupportedOperationException で失敗する。値は照会時点のもの。

    /** 現在位置（ワールド・座標・向き）。1.13以降。 */
    default CompletableFuture<Location> locationAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "locationAsync is not supported by this Player implementation"));
    }

    /** 現在の体力（20が満タン）。1.13以降。 */
    default CompletableFuture<Double> healthAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "healthAsync is not supported by this Player implementation"));
    }

    /** 現在の空腹度（0〜20）。1.13以降。 */
    default CompletableFuture<Integer> foodLevelAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "foodLevelAsync is not supported by this Player implementation"));
    }

    /** 現在のゲームモード。1.13以降。 */
    default CompletableFuture<GameMode> gameModeAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "gameModeAsync is not supported by this Player implementation"));
    }
}

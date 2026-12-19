package io.detergentmc.api;

import java.util.concurrent.CompletableFuture;

/**
 * ワールド（ディメンション）への操作。
 *
 * <p>DetergentMCの土台はバニラサーバーであり、ワールドの実体は
 * バニラが持つ。設定系はバニラコンソールコマンド経由、取得系
 * （時刻・ブロック）は応答が返るRCON経由で実際に効くものだけを
 * 提供する。対応範囲は {@link QuerySupport} 参照（設計書
 * docs/API.md）。ダミー値を返すAPIは作らない。
 *
 * <p>ディメンション指定（ネザー/エンドへの設置・召喚）は
 * {@code execute in} が使える1.16以降の内部サーバーで効く。
 * それ以前でオーバーワールド以外を指定すると
 * UnsupportedOperationException。
 */
public interface World {

    /** ディメンションID、例: {@code "minecraft:overworld"}。 */
    String name();

    /** 時刻を設定する（tick: 0=朝、6000=昼、13000=夜）。 */
    default void setTime(long ticks) {
        throw new UnsupportedOperationException("setTime is not supported by this World implementation");
    }

    /** 天候を設定する。durationSeconds が0以下ならバニラ既定の長さ。 */
    default void setWeather(Weather weather, int durationSeconds) {
        throw new UnsupportedOperationException("setWeather is not supported by this World implementation");
    }

    default void setWeather(Weather weather) {
        setWeather(weather, 0);
    }

    /** 指定座標にブロックを設置する（setblock）。 */
    default void setBlock(BlockPos pos, BlockType type) {
        throw new UnsupportedOperationException("setBlock is not supported by this World implementation");
    }

    /** 指定座標のブロックを空気に戻す。 */
    default void clearBlock(BlockPos pos) {
        setBlock(pos, BlockType.AIR);
    }

    /**
     * エンティティを召喚する（summon）。名前空間ID形式が使える
     * 1.11以降の内部サーバーで効く。
     */
    default void summon(EntityType type, Location location) {
        throw new UnsupportedOperationException("summon is not supported by this World implementation");
    }

    /**
     * 指定種別のエンティティを全て除去する（kill セレクタ経由）。
     * プレイヤーは対象にならない種別だけを指定すること。
     */
    default void killEntities(EntityType type) {
        throw new UnsupportedOperationException("killEntities is not supported by this World implementation");
    }

    // ---- 取得系（RCON経由、非同期） ----

    /**
     * 現在の昼夜tick（0=朝、6000=昼、13000=夜、0〜23999）。
     * {@code time query} が使える1.8以降の内部サーバーで効く。
     * 時刻はワールド全体で共通（26.1以降はオーバーワールドの時計）の
     * ため、どのディメンションの World から呼んでも同じ値を返す。
     */
    default CompletableFuture<Long> timeAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "timeAsync is not supported by this World implementation"));
    }

    /**
     * 現在の天候。天候を照会するバニラコマンドが全バージョンに
     * 存在しないため、現時点では常に
     * UnsupportedOperationException で失敗する（ダミー値は返さない。
     * パケット観測での取得は次段階。docs/API.md）。
     */
    default CompletableFuture<Weather> weatherAsync() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "weather query is not available: vanilla has no weather query command"));
    }

    /**
     * 指定座標のブロック種別を取得する。1.7.2以降の内部サーバーで
     * 効く。特定できる範囲と限界は {@link BlockInfo} 参照。
     * ディメンション指定は1.16以降（それ以前でオーバーワールド
     * 以外を指定すると失敗する）。
     */
    default CompletableFuture<BlockInfo> getBlockAsync(BlockPos pos) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "getBlockAsync is not supported by this World implementation"));
    }
}

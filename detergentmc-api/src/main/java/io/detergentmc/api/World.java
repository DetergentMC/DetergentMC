package io.detergentmc.api;

/**
 * ワールド（ディメンション）への操作。
 *
 * <p>DetergentMCの土台はバニラサーバーであり、ワールドの実体は
 * バニラが持つ。ここでの操作はバニラコンソールコマンド経由で
 * 実際に効く「設定系」だけを提供する。ブロックや時刻の「取得」は、
 * バニラからの応答を確実に受け取る経路が現時点で無いため提供しない
 * （設計書 docs/API.md 参照。ダミー値を返すAPIは作らない）。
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
}

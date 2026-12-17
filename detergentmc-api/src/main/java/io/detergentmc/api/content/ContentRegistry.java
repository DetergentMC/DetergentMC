package io.detergentmc.api.content;

import io.detergentmc.api.Location;
import io.detergentmc.api.NamespacedKey;
import io.detergentmc.api.Player;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * カスタムコンテンツ（アイテム/ブロック/mob）の登録と操作。
 *
 * <p>バブルは onEnable で {@code context.content()} から登録する。
 * 登録内容からはリソースパックzipが自動生成される
 * （{@link #resourcePackPath()}。リソースパックが存在しない
 * 1.6.1未満の内部サーバーでは生成されない）。
 * 重複idは IllegalArgumentException。バブル無効化時にそのバブルの
 * 登録は自動解除され、パックも再生成される。
 *
 * <p>操作は1.0.0〜26.2の全バージョンで同じコードで成立し、
 * 版による再現度の差は例外ではなく {@link ContentResult} で返す。
 * 物理的に不可能な場合だけ {@link ContentResult#UNSUPPORTED} となり、
 * コマンドは送られない。仕組みと限界は docs/CONTENT.md 参照。
 */
public interface ContentRegistry {

    void registerItem(CustomItem item);

    void registerBlock(CustomBlock block);

    void registerMob(CustomMob mob);

    Optional<CustomItem> item(NamespacedKey id);

    Optional<CustomBlock> block(NamespacedKey id);

    Optional<CustomMob> mob(NamespacedKey id);

    List<CustomItem> items();

    List<CustomBlock> blocks();

    List<CustomMob> mobs();

    /** 内部サーバーのバージョンに対する対応レベル（{@link ContentSupport}）。 */
    ContentSupport support();

    /** リソースパックが存在する版か（1.6.1以降）。 */
    default boolean resourcePackSupported() {
        return support().resourcePackSupported();
    }

    /** カスタムアイテムをプレイヤーへ渡す（give。全バージョンで成立）。 */
    ContentResult give(Player player, NamespacedKey itemId, int amount);

    /**
     * カスタムブロックを設置する。1.7.2未満は setblock が無く
     * {@link ContentResult#UNSUPPORTED}。重ね表示の手段は版による。
     */
    ContentResult placeBlock(Location location, NamespacedKey blockId);

    /**
     * カスタムmobを召喚する。1.7.2以降は summon、
     * 1.4.2〜1.6.4 はスポーンエッグ配布、それ未満は
     * {@link ContentResult#UNSUPPORTED}。
     */
    ContentResult spawnMob(Location location, NamespacedKey mobId);

    /**
     * 生成されたリソースパックzipのパス
     * （作業フォルダの resourcepacks/detergentmc-content.zip）。
     * 配信は自動では行わない。サーバー所有者がホスティングして
     * server.properties の resource-pack に設定するか、
     * クライアントへ手動で入れてもらう（docs/CONTENT.md）。
     * 1.6.1未満ではパック自体が存在せず、ファイルは生成されない。
     */
    Path resourcePackPath();

    /**
     * リソースパックを現在の登録内容で再生成し、パスを返す。
     * リソースパックが存在しない版（1.6.1未満）では
     * IllegalStateException。
     */
    Path rebuildResourcePack();

    /**
     * Bedrock Edition用パック（.mcpack）のパス。定義は1つでよく、
     * Java用パックとBE用パックの両方が同じ登録から自動生成される。
     * BEではJavaのCustomModelData相当が無いため、BEプレイヤーには
     * ベース素材＋表示名で成立する（壊れた表示にはならない）。
     * 配信は自動では行わない（docs/CONTENT.md）。
     */
    default Path bedrockPackPath() {
        Path java = resourcePackPath();
        return java.resolveSibling("detergentmc-content.mcpack");
    }
}

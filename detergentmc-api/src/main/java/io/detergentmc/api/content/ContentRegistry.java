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
 * （{@link #resourcePackPath()}）。重複idは
 * IllegalArgumentException。バブル無効化時にそのバブルの登録は
 * 自動解除され、パックも再生成される。
 *
 * <p>操作はバニラコマンド経由で実際に効くものだけを提供し、
 * 版による再現度の差は {@link ContentResult} で返す。
 * 仕組みと限界は docs/CONTENT.md 参照。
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

    /** カスタムアイテムをプレイヤーへ渡す（give）。 */
    ContentResult give(Player player, NamespacedKey itemId, int amount);

    /** カスタムブロックを設置する（setblock＋1.19.4以降はdisplay重ね）。 */
    ContentResult placeBlock(Location location, NamespacedKey blockId);

    /** カスタムmobを召喚する（summon＋エフェクト付与）。1.11以降。 */
    ContentResult spawnMob(Location location, NamespacedKey mobId);

    /**
     * 生成されたリソースパックzipのパス
     * （作業フォルダの resourcepacks/detergentmc-content.zip）。
     * 配信は自動では行わない。サーバー所有者がホスティングして
     * server.properties の resource-pack に設定するか、
     * クライアントへ手動で入れてもらう（docs/CONTENT.md）。
     */
    Path resourcePackPath();

    /** リソースパックを現在の登録内容で再生成し、パスを返す。 */
    Path rebuildResourcePack();
}

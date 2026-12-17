# カスタムコンテンツ（新しいブロック・アイテム・mob）

最終更新: 2026-12-17

## 正直な前提

DetergentMCの土台はバニラサーバー＋プロキシ層であり、**本物の新しい
ブロックID・アイテムID・mob型は追加できない**。Forge/Magmaのように
Modとして新しい実体をゲームに登録する仕組みとは違う。

代わりに、既存技術の組み合わせで「新しいブロック/アイテム/mobとして
使える」形をAPIで包む:

| 種類 | 実体 | 見た目 |
|---|---|---|
| アイテム | ベース素材＋CustomModelData（1.14〜1.21.3）/ item_model（1.21.4〜） | リソースパックのモデル/テクスチャ |
| ブロック | ベースブロック（当たり判定・硬さ・ドロップはベースのもの） | 1.19.4以降は item_display 重ね＋パック。以前はベースの見た目 |
| mob | ベースmob＋名前/体力/速度/装備/エフェクト/発光/サイズ | 名前と装備が主。テクスチャ上書きはその種全体に効く |

当たり判定・AI・ドロップ・レシピ等はベースのものであり、
カスタム化できない。破壊時にカスタムアイテムをドロップさせる等の
挙動は、ブロック破壊イベントが未実装のため現時点ではできない。

## 版ごとの可否

内部サーバーのバージョンで決まる。効かない部分は黙って無効化せず、
`ContentResult` で結果を返すか、例外で失敗する。

| 機能 | 1.13未満 | 1.13 | 1.14〜1.20.4 | 1.20.5〜1.21.3 | 1.21.4以降 |
|---|---|---|---|---|---|
| アイテム見た目 | ベースのみ（BASE_ONLY） | 名前/loreのみ（NAME_ONLY） | CustomModelData（FULL） | custom_model_data部品（FULL） | item_model部品（FULL） |
| ブロック設置 | ベースのみ | ベースのみ | ベースのみ | 1.19.4以降display重ね | display重ね |
| mob召喚 | 1.11以降で可（名前は平文） | 可 | 可 | 可（装備は部品形式） | 可 |
| mobエフェクト | 不可（例外） | 可 | 可 | 可 | 可 |
| 装備の見た目 | ベース素材のみ | ベース素材のみ | CustomModelData | 部品形式 | item_model |

mob召喚自体は名前空間ID形式が使える1.11以降。ディメンション指定
（ネザー/エンド）は1.16以降。リソースパックの pack_format は
内部サーバーの版に合わせて自動生成される。

## 使い方（チュートリアル）

バブルの onEnable で登録するだけ。登録するとリソースパックzipが
作業フォルダの `resourcepacks/detergentmc-content.zip` に自動生成され、
SHA-1も `.sha1` ファイルに書かれる。

```java
ContentRegistry content = context.content();

content.registerItem(CustomItem.builder(NamespacedKey.of("my-bubble", "ruby_sword"))
        .displayName("ルビーの剣")
        .baseMaterial(Material.DIAMOND_SWORD)
        .customModelData(3001)              // ベース素材ごとに一意に
        .baseModelParent("minecraft:item/handheld")
        .textureResource("assets/my-bubble/textures/item/ruby_sword.png")
        .build());

content.registerBlock(CustomBlock.builder(NamespacedKey.of("my-bubble", "ruby_block"))
        .displayName("ルビーブロック")
        .baseBlockId("minecraft:red_concrete")
        .customModelData(3002)
        .build());                          // テクスチャ省略時は自動生成

content.registerMob(CustomMob.builder(NamespacedKey.of("my-bubble", "ruby_zombie"))
        .displayName("ルビーゾンビ")
        .baseEntity(EntityType.ZOMBIE)
        .maxHealth(40)
        .equipment(new CustomMob.Equipment("my-bubble:ruby_sword",
                null, null, null, null, null))
        .build());

// 操作（結果は ContentResult で返る）
content.give(player, NamespacedKey.of("my-bubble", "ruby_sword"), 1);
content.placeBlock(Location.overworld(0, 64, 0),
        NamespacedKey.of("my-bubble", "ruby_block"));
content.spawnMob(Location.overworld(0, 64, 0),
        NamespacedKey.of("my-bubble", "ruby_zombie"));
```

- 重複idの登録は IllegalArgumentException。
- バブル無効化時に、そのバブルの登録は自動解除されパックも再生成される。
- テクスチャは `texturePng(byte[])`（コード生成等）か
  `textureResource(パス)`（バブルjar内のPNG）で指定。省略時は
  idから決まる単色＋泡模様のプレースホルダが生成される。

## リソースパックの配信

生成zipの配信は自動では行わない。既存の25567番配信は
プロトコルごとのデモパック専用で、カスタムコンテンツ用パックとは
別系統である（統合は今後の課題）。現時点の手順:

1. `resourcepacks/detergentmc-content.zip` をHTTPSで公開できる場所に置く
   （公開HTTPS置き場はプロジェクトとして未決定。各自のサーバー等を使う）
2. バニラ側 `server.properties` の `resource-pack` にURL、
   `resource-pack-sha1` に `.sha1` ファイルの値を設定する
3. またはクライアントの resourcepacks フォルダへ手動で入れてもらう

パック未適用のクライアントでは、アイテムはベース素材の見た目、
ブロックはベースブロック（＋display重ねのベースアイテム形）に見える。
名前・属性・装備・エフェクトはパックなしでも効く。

## 実演バブル AwaContent

公式バブル7種目として同梱。アイテム3種（泡の剣・石鹸・泡の杖）、
ブロック2種（泡ブロック・石鹸ブロック）、mob2種（泡スライム・
石鹸ゴーレム）を登録し、`/awacontent give|place|summon|list`
（権限 `awa.content.admin`）で試せる。テクスチャはコード生成PNG。

## 限界と今後

- 本物の新ID追加は不可（土台がバニラのため）。Magma/Forgeとの
  決定的な違いであり、ここは埋まらない。
- ブロックのドロップ・硬さ・当たり判定のカスタム化は不可。
  破壊イベント実装後に「ドロップ差し替え」程度は可能になる見込み。
- mobのAI・当たり判定・ドロップはベースのもの。
- パック配信の25567統合（プロトコル別パックへのマージ）が次段階。
- 実クライアントでの見た目確認は未実施（検証はコマンド文字列と
  パック構造のハーネスまで）。

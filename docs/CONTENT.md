# カスタムコンテンツ（新しいブロック・アイテム・mob）

最終更新: 2026-12-17（全バージョン対応）

## 正直な前提

DetergentMCの土台はバニラサーバー＋プロキシ層であり、**本物の新しい
ブロックID・アイテムID・mob型は追加できない**。Forge/Magmaのように
Modとして新しい実体をゲームに登録する仕組みとは違う。

代わりに、既存技術の組み合わせで「新しいブロック/アイテム/mobとして
使える」形をAPIで包む。**同じバブルコードが1.0.0〜26.2の
103バージョンすべてで成立し**、版ごとに使える最大限の手段へ
自動フォールバックする。再現度の差は例外ではなく
`ContentResult` で返り、機械判定は `ContentSupport.forVersion(...)`
（対応バージョン一覧 `ContentSupport.SUPPORTED_VERSIONS` 103件）でできる。

| 種類 | 実体 | 見た目 |
|---|---|---|
| アイテム | ベース素材＋見た目切替の印（版別） | リソースパックのモデル/テクスチャ |
| ブロック | ベースブロック（当たり判定・硬さ・ドロップはベースのもの） | 重ね表示（版別）＋パック |
| mob | ベースmob＋名前/体力/速度/装備/エフェクト/発光/サイズ | 名前と装備が主。テクスチャ上書きはその種全体に効く |

当たり判定・AI・ドロップ・レシピ等はベースのものであり、
カスタム化できない。破壊時にカスタムアイテムをドロップさせる等の
挙動は、ブロック破壊イベントが未実装のため現時点ではできない。

## 版ごとの対応（103バージョン）

内部サーバーのバージョンで決まる。ベース素材/ブロック/mobがその版に
存在しない場合は、作者指定の代替（`fallbackBaseMaterialId` 等）→
内蔵の代替表の順で差し替わり、結果は `FALLBACK_BASE` /
`MOB_FALLBACK` で返る。

### アイテム（give。全103版で成立）

| 版 | 版数 | 手段 | 結果 |
|---|---|---|---|
| 1.21.4〜26.2 | 12 | item_model部品＋パック | FULL |
| 1.20.5〜1.21.3 | 6 | custom_model_data部品＋パック | FULL |
| 1.14〜1.20.4 | 29 | CustomModelData NBT＋パック | FULL |
| 1.9〜1.13.2 | 17 | 耐久値モデルoverride（damage predicate＋Unbreakable）＋パック。器に耐久が必要（無い場合は代替素材を器にできる） | DAMAGE_MODEL（器が無ければ NAME_ONLY） |
| 1.7.2〜1.8.9 | 19 | 表示名/lore（平文NBT）＋染色（革装備）＋光沢（1.8〜） | NAME_ONLY |
| 1.0.0〜1.6.4 | 20 | 数値IDの give のみ（名前もNBTも付けられない） | BASE_ONLY |

give構文の版差（数値ID→名前ID＋データ値＋NBT→JSONテキスト名→
データコンポーネント）はブリッジが吸収する。

### ブロック（placeBlock）

| 版 | 版数 | 手段 | 結果 |
|---|---|---|---|
| 1.19.4〜26.2 | 24 | setblock＋item_display重ね | BLOCK_WITH_OVERLAY |
| 1.14〜1.19.3 | 23 | setblock＋防具立ての頭アイテム重ね（大きさ・位置は近似） | BLOCK_WITH_OVERLAY |
| 1.8〜1.13.2 | 27 | setblock（旧名＋データ値）＋不可視防具立ての名前プレート | BLOCK_NAMEPLATE |
| 1.7.2〜1.7.10 | 9 | setblock のみ | BASE_BLOCK_ONLY |
| 1.0.0〜1.6.4 | 20 | **setblock自体が無く設置不可能** | UNSUPPORTED（何も送らない） |

### mob（spawnMob）

| 版 | 版数 | 手段 | 結果 |
|---|---|---|---|
| 1.7.2〜26.2 | 83 | summon（旧エンティティ名/名前空間ID、属性名・装備形式・エフェクト付与は版別変換。1.13未満のエフェクトは ActiveEffects 数値ID） | FULL（発光・オフハンド等が効かない版は PARTIAL） |
| 1.4.2〜1.6.4 | 11 | summonが無いため最寄りプレイヤーへスポーンエッグ配布 | SPAWN_EGG_ONLY |
| 1.0.0〜1.3.2 | 9 | **セレクタもsummonも無く不可能** | UNSUPPORTED（何も送らない） |

ディメンション指定（ネザー/エンド）は1.16以降のみ可能で、
それ以前の版で指定した場合は間違った場所へ置かないため
UNSUPPORTED になる（オーバーワールドは全版可）。

### リソースパック

- pack_format は内部サーバーの版に合わせて自動生成
  （1.6.1〜1.8.9=1、1.9〜1.10.2=2、1.11〜1.12.2=3、1.13〜1.14.4=4、
  以降も版表どおり最新まで）。
- モデル形式も世代別に生成する: items定義（1.21.4〜）、
  CustomModelData override（1.14〜1.21.3）、damage predicate
  override（1.9〜1.13.2、1.13未満は textures/items 形式）、
  モデルのみ（1.8〜1.8.9、overrideが無いため見た目は切り替わらない）、
  mobテクスチャ上書きのみ（1.6.1〜1.7.10、モデル自体が無い）。
- **1.6.1未満（17版）はリソースパック自体が存在しない**
  （テクスチャパック時代でサーバー配布の仕組みが無い）ため
  パックは生成されず、`rebuildResourcePack()` は理由付きで失敗する。
  登録と操作自体は成立する。

## 物理的に不可能な範囲と理由

- ブロック設置 1.0.0〜1.6.4（20版）: setblock（1.7.2導入）も
  summon（同）も無く、コンソールからブロックを置く手段が無い。
- mob召喚 1.0.0〜1.3.2（9版）: summon（1.7.2）もターゲット
  セレクタ（1.4.2）も無く、対象を特定して渡す手段が無い。
  スポーンエッグ自体は1.1からあるが、渡す相手を指定できない。
- 見た目モデル 1.8.9以前: モデルoverride（1.9導入）が無く、
  アイテムごとの見た目切替ができない。1.6.1未満はパック自体が無い。
- 本物の新ID・AI・当たり判定・ドロップのカスタム化は全版で不可
  （土台がバニラのため）。

## 使い方（チュートリアル）

バブルの onEnable で登録するだけ。登録するとリソースパックzipが
作業フォルダの `resourcepacks/detergentmc-content.zip` に自動生成され、
SHA-1も `.sha1` ファイルに書かれる（1.6.1未満では生成されない）。

```java
ContentRegistry content = context.content();

// この版での再現度を事前に知ることもできる
ContentSupport support = content.support();

content.registerItem(CustomItem.builder(NamespacedKey.of("my-bubble", "ruby_sword"))
        .displayName("ルビーの剣")
        .baseMaterial(Material.DIAMOND_SWORD)
        .customModelData(3001)              // ベース素材ごとに一意に
        .baseModelParent("minecraft:item/handheld")
        .glint(true)                        // 光沢（1.8以降）
        .textureResource("assets/my-bubble/textures/item/ruby_sword.png")
        .build());

content.registerItem(CustomItem.builder(NamespacedKey.of("my-bubble", "ruby"))
        .displayName("ルビー")
        .baseMaterialId("minecraft:diamond")
        // 1.9〜1.13.2 は耐久のある器で見た目切替、素材が無い版の代替も兼ねる
        .fallbackBaseMaterialId("minecraft:iron_sword")
        .customModelData(3002)
        .build());

content.registerBlock(CustomBlock.builder(NamespacedKey.of("my-bubble", "ruby_block"))
        .displayName("ルビーブロック")
        .baseBlockId("minecraft:red_concrete")
        .fallbackBaseBlockId("minecraft:red_wool")  // 1.12未満の代替
        .customModelData(3003)
        .build());                          // テクスチャ省略時は自動生成

content.registerMob(CustomMob.builder(NamespacedKey.of("my-bubble", "ruby_zombie"))
        .displayName("ルビーゾンビ")
        .baseEntity(EntityType.ZOMBIE)
        .maxHealth(40)
        .equipment(new CustomMob.Equipment("my-bubble:ruby_sword",
                null, null, null, null, null))
        .build());

// 操作（結果は ContentResult で返る。例外にはならない）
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
- 革装備ベースには `dyeColor(0xRRGGBB)` で染色できる（1.7.2以降）。
  見た目モデルが使えない旧版での差別化手段。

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
ブロックはベースブロック（＋重ね表示のベースアイテム形）に見える。
名前・属性・装備・エフェクトはパックなしでも効く。

## 実演バブル AwaContent

公式バブル7種目として同梱。アイテム3種（泡の剣・石鹸・泡の杖）、
ブロック2種（泡ブロック・石鹸ブロック）、mob2種（泡スライム・
石鹸ゴーレム）を登録し、`/awacontent give|place|summon|list`
（権限 `awa.content.admin`）で試せる。代替ベース指定済みのため
全バージョンで成立し、`list` でその版の対応レベルも表示する。
テクスチャはコード生成PNG。

## 定義は1つ、Java/BE両方に自動変換

バブルは CustomItem/CustomBlock/CustomMob を1回登録するだけ。
同じ定義・同じテクスチャPNGから内部変換で両形式のパックを
自動生成する（1.0.0サーバーでも生成は走る。Java用パックが
存在しない1.6.1未満ではBE用のみ生成）:

| 対象 | Java側 | BE側 | 落ちるもの |
|---|---|---|---|
| アイテム | CMD/item_model/耐久値override＋モデルJSON | item_texture.json＋textures/items/ | BEにCMD相当が無いため見た目差し替えは効かず、ベース素材＋表示名で成立（壊れない） |
| ブロック | ベースブロック＋display/防具立て重ね | terrain_texture.json＋textures/blocks/、重ねは不可視化 | BEではベースブロックの見た目 |
| mob | ベースmob＋名前/属性/装備/発光 | 名前・装備・発光は翻訳、textures/entity/同梱 | mobテクスチャ差し替えは未結線 |
| パック | resourcepacks/detergentmc-content.zip | resourcepacks/detergentmc-content.mcpack（manifest.json含む） | どちらも配信は手動（BEへJavaパックは誤配信されない。BE側は空パック情報のみ） |

BEプレイヤーが入っても壊れない保証: カスタムアイテムはベース素材
として見え名前が付く。display entityはBEで防具立てに写るため
翻訳側で強制不可視化した（浮いた防具立てにならない）。
逆方向（BEパックのみ→Java）はテクスチャ・名前レベルの手動移植のみで、
自動変換は未実装。BEパックの自動配信も未実装（生成＋手動導入まで）。
実BEクライアントでの確認は未実施。

## 限界と今後

- 本物の新ID追加は不可（土台がバニラのため）。Magma/Forgeとの
  決定的な違いであり、ここは埋まらない。
- ブロックのドロップ・硬さ・当たり判定のカスタム化は不可。
  破壊イベント実装後に「ドロップ差し替え」程度は可能になる見込み。
- mobのAI・当たり判定・ドロップはベースのもの。
- 防具立て重ね（1.14〜1.19.3）の大きさ・位置は近似で、
  フルキューブにはならない。
- パック配信の25567統合（プロトコル別パックへのマージ）が次段階。
- 実クライアントでの見た目確認は未実施（特に旧版。検証は
  全103版のコマンド生成・パック構造のハーネスまで）。

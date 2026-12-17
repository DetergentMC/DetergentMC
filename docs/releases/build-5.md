# DetergentMC ビルド5（草案・未公開）

API第2弾＋カスタムコンテンツAPIと公式バブル7種同梱。1.0.0〜26.2の103バージョン分jar
（中身は全バージョン共通の1ファイル）。

## API第2弾

- 値型: Vector / BlockPos / Location / ItemStack（表示名・lore）/
  Material / EntityType / BlockType拡充 / GameMode / Weather /
  NamespacedKey
- World: setTime / setWeather / setBlock / summon / killEntities
  （バニラコマンド経由。ディメンション指定は1.16以降など、
  対応範囲はjavadocと docs/API.md に明記）
- Player: teleport / giveItem / sendTitle / sendActionBar /
  playSound / setGameMode / setHealth / setFoodLevel
- Server: worlds / dispatchCommand / motd / maxPlayers
- ServiceRegistry（バブル間連携）、非同期スケジューラー
  （runAsync / supplyAsync）
- 権限グループとワイルドカード対応

## 公式バブル

泡占い・AwaMemo・AwaMail・AwaSeen・AwaDice・AwaEssentials に
AwaContent（カスタムアイテム/ブロック/mobの実演、
/awacontent give|place|summon|list）を追加し、計7種を同梱。初回起動時に
bubbles/ へ自動展開（削除したバブルは復活しません）。

## 注意

- ブロックや体力などの「取得」系APIは未実装です
  （バニラからの応答経路が無いため。docs/API.md 参照）。
- 本物のゲームクライアントでの確認はまだ行っていません。
  検証はプロトコルレベル＋ローダー/コマンド翻訳ハーネスです。
- バニラサーバーjarは含まれません。初回起動時にMojangから取得します。

## カスタムコンテンツAPI

- 新しいアイテム/ブロック/mobを定義・登録できる
  （CustomItem / CustomBlock / CustomMob、ContentRegistry）。
  実体はベース素材＋CustomModelData/item_model＋リソースパック等の
  組み合わせで、本物の新ID追加ではない（docs/CONTENT.md に
  仕組み・版ごとの可否・限界を明記）。
- 登録内容からリソースパックzipを自動生成
  （resourcepacks/detergentmc-content.zip）。配信は手動設定。

# DetergentMC ビルド5（草案・未公開）

API第2弾＋カスタムコンテンツAPI（全バージョン対応）と公式バブル7種同梱。
1.0.0〜26.2の103バージョン分jar（中身は全バージョン共通の1ファイル）。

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

## カスタムコンテンツAPI（全バージョン対応）

- 新しいアイテム/ブロック/mobを定義・登録できる
  （CustomItem / CustomBlock / CustomMob、ContentRegistry）。
  実体はベース素材＋リソースパック等の組み合わせで、
  本物の新ID追加ではない（docs/CONTENT.md）。
- **同じバブルコードが1.0.0〜26.2の103バージョンすべてで成立**し、
  見た目の手段は版ごとに自動で切り替わる:
  アイテムは item_model（1.21.4〜）/ CustomModelData（1.14〜）/
  耐久値モデル（1.9〜1.13.2）/ 名前・染色・光沢（1.7.2〜）/
  数値ID（〜1.6.4）、ブロックは display重ね/防具立て頭重ね/
  名前プレート、mobは summon（旧形式へ自動変換）/
  スポーンエッグ配布（1.4.2〜1.6.4）。
  ベースが無い版では代替素材へ差し替わる。
  再現度は ContentResult / ContentSupport で確認できる。
- 物理的に不可能な範囲は正直に返る: ブロック設置は1.7.2未満、
  mob召喚は1.4.2未満、リソースパックは1.6.1未満では使えない。
- 定義1つからJava用パックとBE用パック（.mcpack）の両方を自動生成
  （1.0.0含む全103バージョン対象。BEではベース素材＋表示名で成立し、
  display重ねはBEで不可視化。BEパック自動配信は未実装）
- 登録内容からリソースパックzipを自動生成
  （resourcepacks/detergentmc-content.zip、pack_formatとモデル形式は
  世代別）。配信は手動設定。

## 公式バブル

泡占い・AwaMemo・AwaMail・AwaSeen・AwaDice・AwaEssentials に
AwaContent（カスタムアイテム/ブロック/mobの実演、
/awacontent give|place|summon|list）を追加し、計7種を同梱。初回起動時に
bubbles/ へ自動展開（削除したバブルは復活しません）。

## 注意

- ブロックや体力などの「取得」系APIは未実装です
  （バニラからの応答経路が無いため。docs/API.md 参照）。
- 本物のゲームクライアントでの確認はまだ行っていません
  （特に旧版のカスタムコンテンツの見た目）。
  検証はプロトコルレベル＋全103版のコマンド生成/パック構造ハーネスです。
- バニラサーバーjarは含まれません。初回起動時にMojangから取得します。

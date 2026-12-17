# DetergentMC API 設計書

最終更新: 2026-12-17（API第2弾＋カスタムコンテンツ（定義1つからJava/BE両パック自動生成、1.0.0含む）全バージョン対応）

## 正直な前提

「Paperに勝てるAPI」は一朝一夕には作れない。Paper/Spigotは十数年の
蓄積と巨大なプラグイン資産があり、サーバー内部（NMS）へ直接触れる。
DetergentMCの土台はバニラサーバー＋プロキシ層であり、ワールドの
実体はバニラが持つ。したがって当面の勝ち筋は表面積の競争ではなく、
**他に無い軸**で戦うことである。

## DetergentMCだけの強み

1. **全バージョン同一API**: 1.0.0〜26.2のどの内部サーバーでも、
   バブルは同じAPIで書ける。コマンド構文やパケット形式の版差は
   ブリッジ（`VanillaCommands`）とアダプターが吸収する。
   Paperは「そのバージョン用」に書く前提で、旧版対応は別ビルドが要る。
2. **新しいAPIを古いバージョンへ**: 新素材・新機能は `since` 付きで
   列挙し、古い内部サーバーでは代替へ差し替えるか、
   「存在しない」ことを正直に返す。カスタムコンテンツは
   103バージョンすべてで同じコードが成立する（docs/CONTENT.md）。
3. **日本語ファースト**: メッセージ・ドキュメント・設定が日本語前提、
   多言語切替（Translator）内蔵。

## 比較（事実ベース、2026-12時点）

| 項目 | Paper/Spigot | Sponge | Magma | DetergentMC |
|---|---|---|---|---|
| 土台 | バニラ改変（NMS直接） | バニラ/Forge上 | Forge+Bukkit | バニラ＋プロキシ |
| 対応版 | 最新中心、旧版は別ビルド | 版ごとにAPI世代交代 | 特定版のみ | 1.0.0〜26.2同一API |
| ワールド/ブロック取得 | 完全 | 完全 | 完全 | **未実装**（応答経路なし） |
| ブロック設置・時刻・天候 | 完全 | 完全 | 完全 | コマンド経由で実装済み |
| イベント（移動/設置等） | 完全・キャンセル可 | 完全 | Bukkit互換分 | 参加/退出/チャット/コマンドのみ |
| インベントリ操作 | 完全 | 完全 | Bukkit互換分 | give のみ |
| プラグイン資産 | 巨大 | 中 | Bukkit資産流用 | 公式7種のみ |
| Mod併用 | 不可 | Forge版で可 | 可（本命） | 不可 |
| カスタムアイテム/ブロック/mob | NMS経由で疑似追加可 | データ駆動で可 | 本物のMod追加可 | 疑似追加（ベース＋パック）。103版すべてで同じコードが成立し、再現度は版別に自動フォールバック（docs/CONTENT.md） |
| 型安全なキー/サービス | NamespacedKey | Key＋ServiceManager | Bukkit準拠 | NamespacedKey＋ServiceRegistry |
| 非同期 | スケジューラ（メインスレッド中心） | 非同期タスク | Bukkit準拠 | バブル専用スレッド＋CompletableFuture |

## 設計原則

- **ダミーを出さない**: 実装できないものはAPIとして出さないか、
  UnsupportedOperationException＋javadocで対応範囲を明記する。
  常に空・常にfalseを返す「表面だけ」のAPIは禁止。
- **版差はブリッジで吸収**: API表面は版非依存。吸収できない版は
  例外で正直に失敗させる（効かないコマンドを黙って送らない）。
  カスタムコンテンツ操作は例外の代わりに、その版で使える最大限の
  手段へフォールバックし、再現度を `ContentResult` で返す。
- **後方互換**: 既存バブルがそのまま動くこと。追加はdefaultメソッド中心。
- **非同期安全**: スケジューラはバブル専用スレッド、無効化で自動停止。
  共有状態はConcurrent系コレクションで持つ。
- **型安全**: Material/EntityType/BlockType/GameMode/Weather は列挙、
  キーは NamespacedKey、連携は ServiceRegistry。

## 実装済み（第1弾・ビルド4）

- Server: onlinePlayers / getPlayer / broadcastMessage
- Scheduler: runLater / runRepeating / cancel（無効化で自動キャンセル）
- Player: isOnline / kick、CommandSender: isPlayer / player / hasPermission
- 権限: permissions.ops＋default
- Config: set / save / reload
- イベント: 参加/退出/チャット/PlayerCommandEvent（キャンセル可）

## 実装済み（第2弾）

- 値型: Vector / BlockPos / Location / ItemStack（表示名・lore）/
  Material（65種）/ EntityType（40種）/ BlockType拡充 / GameMode /
  Weather / NamespacedKey
- World: 一覧（標準3ディメンション）、setTime / setWeather /
  setBlock / clearBlock / summon / killEntities
  （ディメンション指定は1.16以降、summonは1.11以降、
  killEntitiesは1.13以降）
- Player: teleport / giveItem（表示名・loreは1.13以降、
  1.20.5以降はデータコンポーネントへ自動変換）/ sendTitle（1.8以降）/
  sendActionBar（1.11以降）/ playSound（1.9以降）/ setGameMode /
  setHealth・setFoodLevel（1.13以降）
- Server: worlds / world / overworld / dispatchCommand / motd / maxPlayers
- ServiceRegistry（バブル間連携、無効化で自動解除）
- Scheduler: runAsync / supplyAsync（CompletableFuture）
- 権限: グループ（permissions.groups.*）、プレイヤー所属
  （permissions.players.*）、ワイルドカード（`awa.*`、`*`）
- 公式バブル AwaEssentials 追加（/tp /give /time /weather /gamemode
  /heal /feed /title、権限付き）。同梱は計6種。

## 実装済み（カスタムコンテンツ）

- CustomItem / CustomBlock / CustomMob の定義・登録
  （ContentRegistry、重複id検出、無効化で自動解除）
- **1.0.0〜26.2の103バージョンすべてで同じコードが成立**。
  アイテム見た目は item_model（1.21.4〜）/ custom_model_data部品
  （1.20.5〜）/ CustomModelData（1.14〜）/ 耐久値モデルoverride
  （1.9〜1.13.2）/ 名前・染色・光沢（1.7.2〜）/ 数値ID（〜1.6.4）と
  自動で切り替わり、ブロックは display重ね/防具立て頭重ね/
  名前プレート、mobは summon（旧名・NBT・属性・装備・エフェクト
  版別変換）/ スポーンエッグ配布へフォールバックする。
  物理的に不可能な範囲（ブロック設置1.7.2未満、mob1.4.2未満、
  パック1.6.1未満）は ContentResult.UNSUPPORTED 等で正直に返す。
- 版ごとの再現度は `ContentSupport.forVersion(...)` で機械判定可能。
- リソースパック自動生成（pack_format・モデル形式は世代別）。
  配信は手動（docs/CONTENT.md）。
- 公式バブル AwaContent 追加。同梱は計7種。

## 未実装と理由・実現条件

| 機能 | 理由 | 実現条件 |
|---|---|---|
| ブロック/時刻/体力などの取得 | バニラコンソールは一方向で、応答を確実に受け取る経路が無い | RCON応答 or ログ応答の相関付け、またはプロキシ側ワールド状態の保持 |
| 移動/ブロック設置/破壊イベント | プロキシは翻訳専用で、版ごとのパケット解釈とキャンセル意味論が未整備 | 対象パケットの版横断デコード＋転送抑止の設計 |
| インベントリ取得/操作 | 同上（状態保持なし） | プロキシ側インベントリ追跡 |
| エンティティ取得/操作（summon/kill以外） | 実体参照を持てない | セレクタ＋UUID応答経路 |
| カスタムディメンション列挙 | バニラ設定の読み取り未実装 | ワールドフォルダ/データパック走査 |
| Spigot/Paper/Sponge互換層 | 別途設計済み（互換設計メモ）で未着手 | 第1段階（読み込み・コマンド・イベント）から |

## ロードマップ

1. **第3弾（取得系の解錠）**: RCONまたはログ相関で「取得」を可能にし、
   getBlock / getTime / getHealth / location を実装する。
2. **第4弾（イベント拡充）**: プロキシのパケット観測で
   移動・設置・破壊イベント（まず通知のみ、キャンセルは後段）。
3. **互換層**: Spigot/Spongeプラグインの読み込み・コマンド・
   参加/チャットイベント（設計メモの第1段階）。
4. **配布基盤**: バブルの配布・更新の仕組み（現在は同梱展開のみ）。
5. **カスタムコンテンツ配信統合**: 生成リソースパックを25567の
   プロトコル別パックへマージし、自動配信する（現状は生成のみ、
   docs/CONTENT.md）。カスタムコンテンツAPI自体は全バージョン対応済み。

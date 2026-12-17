# DetergentMC ビルド4（103バージョン＋公式バブル5種）

Minecraft のバージョンごとに名前を分けた jar 103個です。
ビルド3からの主な変更は「APIの充実」と「公式バブル5種の同梱」です。

- 対象: 1.0.0〜26.2 の103版名（ビルド3と同じ範囲。26.3 はビルド2のみ）
- 103個とも中身は同じ全対応 fat jar の別名コピーです
  （SHA256 は `SHA256SUMS.txt` を参照。全103個とも同一です）

## 公式バブル5種を同梱

初回起動時に `bubbles/` へ自動で展開されます。
既にあるファイルは上書きせず、削除したバブルは再起動で復活しません
（展開済みは `bubbles/.official-bubbles.properties` に記録）。

- 泡占い AwaFortune: `/awa` 今日の占い、来訪カウンター
- AwaMemo: `/memo add|list|clear` プレイヤーごとのメモ（定期リマインド付き）
- AwaMail: `/mail send <相手> <本文>`、参加時に未読を配送
- AwaSeen: `/seen <名前>`、`/playtime` 最終ログインと累計プレイ時間
- AwaDice: `/dice [面数]`、`/coin`、`/janken <グー|チョキ|パー>`

各バブルの設定は `data/<バブルID>/config.yml` に置かれ、編集できます。

## APIの拡張（後方互換あり）

既存バブルはそのまま動きます。追加されたAPI:

- `Server.onlinePlayers()` / `getPlayer(name)` / `broadcastMessage(message)`
- `BubbleContext.scheduler()`: `runLater` / `runRepeating` / キャンセル
  （バブル無効化時に自動キャンセル）
- `Player.isOnline()` / `kick(reason)`
- `CommandSender.isPlayer()` / `player()` / `hasPermission(permission)`
  （権限は detergentmc.yml の `permissions.ops` と `permissions.default`）
- `Config.set(key, value)` / `save()` / `reload()`
- `PlayerCommandEvent`（キャンセル可能。キャンセルするとコマンドは実行されません）
- チャットはバニラが配信済みのためキャンセル対象にしていません

ワールド／ブロック／インベントリ／テレポートのAPIは今回も含まれません。
内部バニラとのブリッジ設計が別途必要なためです。

## 注意

- 本物のゲームクライアントでの参加確認はまだ行っていません
  （プロトコルレベルの検証、AdapterDiscoveryTest、公式バブル5種の
  ローダー経由ハーネス検証まで）
- バニラサーバー jar は含まれません。初回起動時に公式から取得します

package io.detergentmc.api;

import io.detergentmc.api.content.ContentSupport;

/**
 * 取得系APIのバージョン別対応表（機械判定用）。
 *
 * <p>取得系は内部バニラへのRCON接続（応答が返る唯一の公式経路）を
 * 使う。RCON自体は1.0.0から全バージョンに存在するが、応答を返す
 * 照会コマンドの有無は版で違う:
 * <ul>
 *   <li>プレイヤーデータ（位置・体力・空腹度・ゲームモード）:
 *       {@code data get entity} が使える1.13以降（51バージョン）。
 *       それ以前はプレイヤーのNBTを読む公式コマンドが無い。</li>
 *   <li>時刻: {@code time query} が使える1.8以降（75バージョン）。
 *       26.1以降は {@code time query daytime} が廃止され
 *       {@code time query day} が昼夜tickを返すため内部で切り替える。</li>
 *   <li>ブロック種別: {@code testforblock}（1.7.2〜1.12.2、失敗応答に
 *       実際のブロックIDが含まれる）または
 *       {@code execute if block}（1.13以降、候補を順に照合）の
 *       どちらかが使える1.7.2以降（84バージョン）。</li>
 *   <li>天候: 照会コマンドが全バージョンに存在しないため未提供。
 *       パケット観測での取得は次段階（docs/API.md）。</li>
 * </ul>
 *
 * <p>対応していない版では、取得系メソッドはダミー値を返さず
 * UnsupportedOperationException で失敗した {@link java.util.concurrent.CompletableFuture}
 * を返す。
 */
public record QuerySupport(
        String version,
        boolean rcon,
        boolean playerData,
        boolean timeQuery,
        boolean blockQuery,
        boolean weatherQuery) {

    /** 指定バージョンの取得系対応。 */
    public static QuerySupport forVersion(String version) {
        return new QuerySupport(
                version,
                true,
                ContentSupport.atLeast(version, "1.13"),
                ContentSupport.atLeast(version, "1.8"),
                ContentSupport.atLeast(version, "1.7.2"),
                false);
    }
}

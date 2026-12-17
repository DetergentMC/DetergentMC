package io.detergentmc.api.content;

/**
 * カスタムコンテンツ操作の結果。版によって見た目の再現度が変わるため、
 * 「何が実際に効いたか」を呼び出し側へ正直に返す。黙って無効化はしない。
 */
public enum ContentResult {
    /** 意図した見た目・属性がそのまま効く（リソースパック適用が前提）。 */
    FULL,
    /** 見た目モデルは効かず、表示名/loreだけのフォールバック（1.13〜1.13.x等）。 */
    NAME_ONLY,
    /** 表示名すら付けられず、ベース素材そのもの（1.13未満のアイテム等）。 */
    BASE_ONLY,
    /** ベースブロックのみ設置（display entity重ねが使えない版）。 */
    BASE_BLOCK_ONLY,
    /** ベースブロック＋display entity重ねで設置（1.19.4以降）。 */
    BLOCK_WITH_OVERLAY
}

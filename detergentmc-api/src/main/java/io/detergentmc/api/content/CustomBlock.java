package io.detergentmc.api.content;

import io.detergentmc.api.NamespacedKey;
import java.util.Locale;

/**
 * カスタムブロックの定義。
 *
 * <p><b>仕組みと限界</b>: 本物の新ブロックIDは追加できない。実体は
 * ベースブロック（当たり判定・硬さ・ドロップはベースのもの）を設置し、
 * 版ごとの手段で見た目・名前を重ねる（同じバブルコードで
 * 1.0.0〜26.2 の全バージョンで成立する。ただし setblock が無い
 * 1.7.2未満では設置自体が不可能で
 * {@link ContentResult#UNSUPPORTED} が返る）:
 * <ul>
 *   <li>1.19.4以降: item_display 重ね（カスタムモデルそのまま）</li>
 *   <li>1.14〜1.19.3: 防具立ての頭アイテム重ね（大きさ・位置は近似）</li>
 *   <li>1.8〜1.13.2: 不可視防具立ての名前プレート（見た目はベース）</li>
 *   <li>1.7.2〜1.7.10: ベースブロックのみ</li>
 * </ul>
 * ベースブロックがその版に存在しない場合は
 * {@code fallbackBaseBlockId}（未指定なら内蔵の代替表）へ差し替わる。
 * 破壊時のドロップもベースブロックのもので、カスタムアイテム化は
 * 現時点ではできない（イベント取得が未実装のため）。
 */
public record CustomBlock(
        NamespacedKey id,
        String displayName,
        String baseBlockId,
        String baseBlockState,
        int customModelData,
        byte[] texturePng,
        String textureResource,
        String fallbackBaseBlockId) {

    public CustomBlock {
        if (id == null) {
            throw new IllegalArgumentException("id is required");
        }
        baseBlockId = normalizeId(baseBlockId, "baseBlockId");
        if (customModelData < 1) {
            throw new IllegalArgumentException("customModelData must be >= 1: " + customModelData);
        }
        texturePng = texturePng == null ? null : texturePng.clone();
        fallbackBaseBlockId = fallbackBaseBlockId == null
                ? null : normalizeId(fallbackBaseBlockId, "fallbackBaseBlockId");
    }

    private static String normalizeId(String id, String field) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        return normalized.contains(":") ? normalized : "minecraft:" + normalized;
    }

    @Override
    public byte[] texturePng() {
        return texturePng == null ? null : texturePng.clone();
    }

    /** リソースパック内のブロックモデルID。 */
    public String modelId() {
        return id.namespace() + ":block/" + id.key();
    }

    /** アイテム形（display entity重ね・give用）のモデルID。 */
    public String itemModelId() {
        return id.namespace() + ":item/" + id.key();
    }

    public static Builder builder(NamespacedKey id) {
        return new Builder(id);
    }

    public static final class Builder {
        private final NamespacedKey id;
        private String displayName;
        private String baseBlockId;
        private String baseBlockState;
        private int customModelData = 1;
        private byte[] texturePng;
        private String textureResource;
        private String fallbackBaseBlockId;

        private Builder(NamespacedKey id) {
            this.id = id;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        /** 例: "minecraft:slime_block"。当たり判定・硬さはこれに従う。 */
        public Builder baseBlockId(String baseBlockId) {
            this.baseBlockId = baseBlockId;
            return this;
        }

        /** ブロックステート指定（例: "[note=1]"）。1.13以降のsetblock構文。null可。 */
        public Builder baseBlockState(String baseBlockState) {
            this.baseBlockState = baseBlockState;
            return this;
        }

        public Builder customModelData(int customModelData) {
            this.customModelData = customModelData;
            return this;
        }

        public Builder texturePng(byte[] texturePng) {
            this.texturePng = texturePng;
            return this;
        }

        public Builder textureResource(String textureResource) {
            this.textureResource = textureResource;
            return this;
        }

        /** ベースブロックがその版に存在しない場合の代替ブロック。 */
        public Builder fallbackBaseBlockId(String fallbackBaseBlockId) {
            this.fallbackBaseBlockId = fallbackBaseBlockId;
            return this;
        }

        public CustomBlock build() {
            return new CustomBlock(id, displayName, baseBlockId, baseBlockState,
                    customModelData, texturePng, textureResource,
                    fallbackBaseBlockId);
        }
    }
}

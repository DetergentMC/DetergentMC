package io.detergentmc.api.content;

import io.detergentmc.api.NamespacedKey;
import java.util.Locale;

/**
 * カスタムブロックの定義。
 *
 * <p><b>仕組みと限界</b>: 本物の新ブロックIDは追加できない。実体は
 * ベースブロック（当たり判定・硬さ・ドロップはベースのもの）を設置し、
 * 1.19.4以降では item_display エンティティを重ねてリソースパックの
 * ブロックモデルを見せる。1.19.4未満ではベースブロックそのものが
 * 見える（結果は {@link ContentResult#BASE_BLOCK_ONLY}）。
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
        String textureResource) {

    public CustomBlock {
        if (id == null) {
            throw new IllegalArgumentException("id is required");
        }
        if (baseBlockId == null || baseBlockId.isBlank()) {
            throw new IllegalArgumentException("baseBlockId is required");
        }
        baseBlockId = baseBlockId.trim().toLowerCase(Locale.ROOT);
        if (!baseBlockId.contains(":")) {
            baseBlockId = "minecraft:" + baseBlockId;
        }
        if (customModelData < 1) {
            throw new IllegalArgumentException("customModelData must be >= 1: " + customModelData);
        }
        texturePng = texturePng == null ? null : texturePng.clone();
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

        public CustomBlock build() {
            return new CustomBlock(id, displayName, baseBlockId, baseBlockState,
                    customModelData, texturePng, textureResource);
        }
    }
}

package io.detergentmc.api.content;

import io.detergentmc.api.Material;
import io.detergentmc.api.NamespacedKey;
import java.util.List;
import java.util.Locale;

/**
 * カスタムアイテムの定義。
 *
 * <p><b>仕組みと限界（正直な説明）</b>: バニラ土台では本物の新アイテムIDは
 * 追加できない。実体はベース素材のアイテムに
 * CustomModelData（1.14〜1.21.3）または item_model コンポーネント
 * （1.21.4以降）を付け、リソースパックのモデル/テクスチャで
 * 見た目を差し替えたものである。1.13では表示名/loreのみ、
 * 1.13未満ではベース素材そのものになる（結果は
 * {@link ContentResult} で返る）。Forge/Magmaの本物のModアイテムとは違う。
 *
 * <p>テクスチャは {@code texturePng}（PNGバイト列）か
 * {@code textureResource}（バブルjar内のリソースパス）で指定する。
 * どちらも無ければ、idから決まる単色＋模様のプレースホルダPNGが
 * パック生成時に自動生成される。
 */
public record CustomItem(
        NamespacedKey id,
        String displayName,
        List<String> lore,
        String baseMaterialId,
        int customModelData,
        String baseModelParent,
        byte[] texturePng,
        String textureResource) {

    public CustomItem {
        if (id == null) {
            throw new IllegalArgumentException("id is required");
        }
        if (baseMaterialId == null || baseMaterialId.isBlank()) {
            throw new IllegalArgumentException("baseMaterialId is required");
        }
        baseMaterialId = baseMaterialId.trim().toLowerCase(Locale.ROOT);
        if (!baseMaterialId.contains(":")) {
            baseMaterialId = "minecraft:" + baseMaterialId;
        }
        if (customModelData < 1) {
            throw new IllegalArgumentException("customModelData must be >= 1: " + customModelData);
        }
        lore = lore == null ? List.of() : List.copyOf(lore);
        if (baseModelParent == null || baseModelParent.isBlank()) {
            baseModelParent = "minecraft:item/generated";
        }
        texturePng = texturePng == null ? null : texturePng.clone();
    }

    @Override
    public byte[] texturePng() {
        return texturePng == null ? null : texturePng.clone();
    }

    /** リソースパック内のモデルID（item_model コンポーネントの値）。 */
    public String modelId() {
        return id.namespace() + ":item/" + id.key();
    }

    public static Builder builder(NamespacedKey id) {
        return new Builder(id);
    }

    public static final class Builder {
        private final NamespacedKey id;
        private String displayName;
        private List<String> lore = List.of();
        private String baseMaterialId;
        private int customModelData = 1;
        private String baseModelParent;
        private byte[] texturePng;
        private String textureResource;

        private Builder(NamespacedKey id) {
            this.id = id;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder lore(List<String> lore) {
            this.lore = lore;
            return this;
        }

        public Builder baseMaterial(Material material) {
            this.baseMaterialId = material.minecraftId();
            return this;
        }

        public Builder baseMaterialId(String baseMaterialId) {
            this.baseMaterialId = baseMaterialId;
            return this;
        }

        /** 1.14〜1.21.3 の見た目切替に使う番号。ベース素材ごとに一意にすること。 */
        public Builder customModelData(int customModelData) {
            this.customModelData = customModelData;
            return this;
        }

        /** 例: 剣なら "minecraft:item/handheld"、通常は "minecraft:item/generated"。 */
        public Builder baseModelParent(String baseModelParent) {
            this.baseModelParent = baseModelParent;
            return this;
        }

        public Builder texturePng(byte[] texturePng) {
            this.texturePng = texturePng;
            return this;
        }

        /** バブルjar内のPNGリソースパス（例: "assets/awa/textures/item/soap.png"）。 */
        public Builder textureResource(String textureResource) {
            this.textureResource = textureResource;
            return this;
        }

        public CustomItem build() {
            return new CustomItem(id, displayName, lore, baseMaterialId,
                    customModelData, baseModelParent, texturePng, textureResource);
        }
    }
}

package io.detergentmc.api.content;

import io.detergentmc.api.Material;
import io.detergentmc.api.NamespacedKey;
import java.util.List;
import java.util.Locale;

/**
 * カスタムアイテムの定義。
 *
 * <p><b>仕組みと限界（正直な説明）</b>: バニラ土台では本物の新アイテムIDは
 * 追加できない。実体はベース素材のアイテムに見た目切替の印を付け、
 * リソースパックのモデル/テクスチャで見た目を差し替えたものである。
 * 印の付け方は版ごとに自動で切り替わる（同じバブルコードで
 * 1.0.0〜26.2 の全バージョンで成立する）:
 * <ul>
 *   <li>1.21.4以降: item_model コンポーネント</li>
 *   <li>1.20.5〜1.21.3: custom_model_data コンポーネント</li>
 *   <li>1.14〜1.20.4: CustomModelData NBT</li>
 *   <li>1.9〜1.13.2: 耐久値モデルoverride（damage predicate＋
 *       Unbreakable。ベース素材に耐久が必要。耐久が無い場合は
 *       {@code fallbackBaseMaterialId} に耐久のある素材を指定すると
 *       その素材を器として使う）</li>
 *   <li>1.7.2〜1.8.9: 表示名/lore（平文NBT）＋染色・光沢</li>
 *   <li>1.7.2未満: 数値IDの give のみ（ベース素材そのもの。
 *       リソースパック自体が1.6.1未満には存在しない）</li>
 * </ul>
 * ベース素材がその版に存在しない場合は
 * {@code fallbackBaseMaterialId}（未指定なら内蔵の代替表）へ
 * 差し替わり、結果は {@link ContentResult#FALLBACK_BASE} で返る。
 * Forge/Magmaの本物のModアイテムとは違う。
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
        String textureResource,
        String fallbackBaseMaterialId,
        boolean glint,
        Integer dyeColor) {

    public CustomItem {
        if (id == null) {
            throw new IllegalArgumentException("id is required");
        }
        baseMaterialId = normalizeId(baseMaterialId, "baseMaterialId");
        if (customModelData < 1) {
            throw new IllegalArgumentException("customModelData must be >= 1: " + customModelData);
        }
        lore = lore == null ? List.of() : List.copyOf(lore);
        if (baseModelParent == null || baseModelParent.isBlank()) {
            baseModelParent = "minecraft:item/generated";
        }
        texturePng = texturePng == null ? null : texturePng.clone();
        fallbackBaseMaterialId = fallbackBaseMaterialId == null
                ? null : normalizeId(fallbackBaseMaterialId, "fallbackBaseMaterialId");
        if (dyeColor != null && (dyeColor < 0 || dyeColor > 0xFFFFFF)) {
            throw new IllegalArgumentException("dyeColor must be 0x000000..0xFFFFFF");
        }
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
        private String fallbackBaseMaterialId;
        private boolean glint;
        private Integer dyeColor;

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

        /**
         * 見た目切替に使う番号。1.14〜1.21.3 は CustomModelData、
         * 1.9〜1.13.2 は耐久値スロットの種になる。
         * ベース素材ごとに一意にすること。
         */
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

        /**
         * ベース素材がその版に存在しない場合の代替素材。
         * 1.9〜1.13.2 でベースに耐久が無い場合は、耐久のある
         * 代替素材が「器」として使われ見た目切替が効く
         * （素材の機能は代替側のものになる）。
         */
        public Builder fallbackBaseMaterialId(String fallbackBaseMaterialId) {
            this.fallbackBaseMaterialId = fallbackBaseMaterialId;
            return this;
        }

        /**
         * エンチャントの光沢を付ける。1.8以降で効く
         * （1.20.5以降は enchantment_glint_override 部品、
         * それ以前は隠しエンチャントNBT）。
         */
        public Builder glint(boolean glint) {
            this.glint = glint;
            return this;
        }

        /**
         * 革装備の染色色（0xRRGGBB）。ベースが革装備のときに
         * 1.7.2以降で効く。見た目モデルが使えない旧版での
         * 差別化手段。
         */
        public Builder dyeColor(int dyeColor) {
            this.dyeColor = dyeColor;
            return this;
        }

        public CustomItem build() {
            return new CustomItem(id, displayName, lore, baseMaterialId,
                    customModelData, baseModelParent, texturePng, textureResource,
                    fallbackBaseMaterialId, glint, dyeColor);
        }
    }
}

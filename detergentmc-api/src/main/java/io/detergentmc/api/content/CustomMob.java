package io.detergentmc.api.content;

import io.detergentmc.api.EntityType;
import io.detergentmc.api.NamespacedKey;
import java.util.List;
import java.util.Locale;

/**
 * カスタムmobの定義。
 *
 * <p><b>仕組みと限界</b>: 本物の新エンティティ型は追加できない。実体は
 * ベースmobに名前・体力・移動速度・装備・エフェクト・発光・サイズ
 * （スライム系）を付けたものである。AIや当たり判定はベースmobのもの。
 * テクスチャ差し替えは、リソースパックでベースmob全体のテクスチャを
 * 上書きする形になるため（その種の全個体に効く）、
 * {@code entityTexturePath} を指定した場合のみ生成し、注意を明記する。
 */
public record CustomMob(
        NamespacedKey id,
        String displayName,
        String baseEntityId,
        Double maxHealth,
        Double movementSpeed,
        boolean glowing,
        Integer size,
        List<Effect> effects,
        Equipment equipment,
        byte[] texturePng,
        String entityTexturePath) {

    /** 付与するエフェクト。effectId は "minecraft:speed" 形式。1.13以降で効く。 */
    public record Effect(String effectId, int durationSeconds, int amplifier) {
        public Effect {
            if (effectId == null || effectId.isBlank()) {
                throw new IllegalArgumentException("effectId is required");
            }
            effectId = effectId.trim().toLowerCase(Locale.ROOT);
            if (!effectId.contains(":")) {
                effectId = "minecraft:" + effectId;
            }
            if (durationSeconds < 1) {
                throw new IllegalArgumentException("durationSeconds must be >= 1");
            }
            if (amplifier < 0 || amplifier > 255) {
                throw new IllegalArgumentException("amplifier must be 0..255");
            }
        }
    }

    /**
     * 装備。値は素材ID（"minecraft:diamond_sword"）か、登録済み
     * カスタムアイテムのID（"awa-content:bubble_sword"）を指定できる。
     * null の部位は装備なし。
     */
    public record Equipment(String mainHand, String offHand,
                            String helmet, String chestplate, String leggings, String boots) {
        public static Equipment none() {
            return new Equipment(null, null, null, null, null, null);
        }

        public boolean isEmpty() {
            return mainHand == null && offHand == null && helmet == null
                    && chestplate == null && leggings == null && boots == null;
        }
    }

    public CustomMob {
        if (id == null) {
            throw new IllegalArgumentException("id is required");
        }
        if (baseEntityId == null || baseEntityId.isBlank()) {
            throw new IllegalArgumentException("baseEntityId is required");
        }
        baseEntityId = baseEntityId.trim().toLowerCase(Locale.ROOT);
        if (!baseEntityId.contains(":")) {
            baseEntityId = "minecraft:" + baseEntityId;
        }
        if (maxHealth != null && (maxHealth <= 0 || maxHealth > 1024)) {
            throw new IllegalArgumentException("maxHealth must be 0..1024");
        }
        if (size != null && (size < 0 || size > 127)) {
            throw new IllegalArgumentException("size must be 0..127");
        }
        effects = effects == null ? List.of() : List.copyOf(effects);
        if (equipment == null) {
            equipment = Equipment.none();
        }
        texturePng = texturePng == null ? null : texturePng.clone();
    }

    @Override
    public byte[] texturePng() {
        return texturePng == null ? null : texturePng.clone();
    }

    /** 個体識別用スコアボードタグ（effect付与等のセレクタに使う）。 */
    public String tag() {
        return "detergent_content_" + id.namespace().replace('-', '_')
                + "_" + id.key().replace('-', '_').replace('/', '_');
    }

    public static Builder builder(NamespacedKey id) {
        return new Builder(id);
    }

    public static final class Builder {
        private final NamespacedKey id;
        private String displayName;
        private String baseEntityId;
        private Double maxHealth;
        private Double movementSpeed;
        private boolean glowing;
        private Integer size;
        private List<Effect> effects = List.of();
        private Equipment equipment = Equipment.none();
        private byte[] texturePng;
        private String entityTexturePath;

        private Builder(NamespacedKey id) {
            this.id = id;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder baseEntity(EntityType type) {
            this.baseEntityId = type.minecraftId();
            return this;
        }

        public Builder baseEntityId(String baseEntityId) {
            this.baseEntityId = baseEntityId;
            return this;
        }

        public Builder maxHealth(double maxHealth) {
            this.maxHealth = maxHealth;
            return this;
        }

        /** 移動速度属性の基礎値（ゾンビ既定は約0.23）。 */
        public Builder movementSpeed(double movementSpeed) {
            this.movementSpeed = movementSpeed;
            return this;
        }

        public Builder glowing(boolean glowing) {
            this.glowing = glowing;
            return this;
        }

        /** スライム/マグマキューブのサイズ。 */
        public Builder size(int size) {
            this.size = size;
            return this;
        }

        public Builder effects(List<Effect> effects) {
            this.effects = effects;
            return this;
        }

        public Builder equipment(Equipment equipment) {
            this.equipment = equipment;
            return this;
        }

        /**
         * ベースmob全体のテクスチャ上書き（注意: その種の全個体に効く）。
         * entityTexturePath は "zombie/zombie" のような
         * assets/minecraft/textures/entity/ 配下の相対パス（拡張子なし）。
         */
        public Builder entityTexture(byte[] texturePng, String entityTexturePath) {
            this.texturePng = texturePng;
            this.entityTexturePath = entityTexturePath;
            return this;
        }

        public CustomMob build() {
            return new CustomMob(id, displayName, baseEntityId, maxHealth,
                    movementSpeed, glowing, size, effects, equipment,
                    texturePng, entityTexturePath);
        }
    }
}

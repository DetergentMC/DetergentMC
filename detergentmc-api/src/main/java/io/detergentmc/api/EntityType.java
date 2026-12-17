package io.detergentmc.api;

/**
 * エンティティ種別（統一ID）。よく使うものだけを型安全に列挙する。
 * since はその種が導入されたMinecraftバージョン。カスタムmobでは
 * 存在しない版で代替mobへ自動で差し替わる（docs/CONTENT.md）。
 * World.summon は名前空間ID形式が使える1.11以降でのみ確実に効く。
 */
public enum EntityType {
    ZOMBIE("zombie", "1.0"),
    SKELETON("skeleton", "1.0"),
    CREEPER("creeper", "1.0"),
    SPIDER("spider", "1.0"),
    ENDERMAN("enderman", "1.0"),
    PIG("pig", "1.0"),
    COW("cow", "1.0"),
    SHEEP("sheep", "1.0"),
    CHICKEN("chicken", "1.0"),
    WOLF("wolf", "1.0"),
    VILLAGER("villager", "1.0"),
    IRON_GOLEM("iron_golem", "1.2.1"),
    BLAZE("blaze", "1.0"),
    GHAST("ghast", "1.0"),
    SLIME("slime", "1.0"),
    ENDER_DRAGON("ender_dragon", "1.0"),
    WITHER("wither", "1.4"),
    BAT("bat", "1.4"),
    WITCH("witch", "1.4"),
    HORSE("horse", "1.6"),
    RABBIT("rabbit", "1.8"),
    GUARDIAN("guardian", "1.8"),
    SHULKER("shulker", "1.9"),
    LLAMA("llama", "1.11"),
    PARROT("parrot", "1.12"),
    DOLPHIN("dolphin", "1.13"),
    TURTLE("turtle", "1.13"),
    PHANTOM("phantom", "1.13"),
    PANDA("panda", "1.14"),
    FOX("fox", "1.14"),
    BEE("bee", "1.15"),
    PIGLIN("piglin", "1.16"),
    AXOLOTL("axolotl", "1.17"),
    GOAT("goat", "1.17"),
    WARDEN("warden", "1.19"),
    FROG("frog", "1.19"),
    CAMEL("camel", "1.20"),
    SNIFFER("sniffer", "1.20"),
    ARMADILLO("armadillo", "1.21"),
    BREEZE("breeze", "1.21");

    private final String id;
    private final String since;

    EntityType(String id, String since) {
        this.id = id;
        this.since = since;
    }

    public String id() {
        return id;
    }

    /** 導入されたMinecraftバージョン。 */
    public String since() {
        return since;
    }

    public String minecraftId() {
        return "minecraft:" + id;
    }

    /** ID（名前空間あり/なし両対応）から引く。未知は null。 */
    public static EntityType fromId(String id) {
        if (id == null) {
            return null;
        }
        String normalized = id.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith("minecraft:")) {
            normalized = normalized.substring("minecraft:".length());
        }
        for (EntityType value : values()) {
            if (value.id.equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}

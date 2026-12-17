package io.detergentmc.api;

/**
 * アイテム/ブロックの素材（統一ID）。全素材の列挙ではなく、よく使う
 * ものだけを型安全に用意する。列挙に無い素材は
 * ItemStack.ofId(String, int) でID文字列から扱える。
 * since はその素材が導入されたMinecraftバージョンで、古い内部
 * サーバーでは存在しない素材を give してもバニラ側で失敗する
 * （APIは版非依存だが、素材の存在自体は版に依存する）。
 */
public enum Material {
    STONE("stone", "1.0"),
    GRASS_BLOCK("grass_block", "1.0"),
    DIRT("dirt", "1.0"),
    COBBLESTONE("cobblestone", "1.0"),
    OAK_LOG("oak_log", "1.0"),
    OAK_PLANKS("oak_planks", "1.0"),
    SAND("sand", "1.0"),
    GRAVEL("gravel", "1.0"),
    GLASS("glass", "1.0"),
    IRON_BLOCK("iron_block", "1.0"),
    GOLD_BLOCK("gold_block", "1.0"),
    DIAMOND_BLOCK("diamond_block", "1.0"),
    OBSIDIAN("obsidian", "1.0"),
    BEDROCK("bedrock", "1.0"),
    TORCH("torch", "1.0"),
    CHEST("chest", "1.0"),
    CRAFTING_TABLE("crafting_table", "1.0"),
    FURNACE("furnace", "1.0"),
    TNT("tnt", "1.0"),
    BOOKSHELF("bookshelf", "1.0"),
    APPLE("apple", "1.0"),
    BREAD("bread", "1.0"),
    COOKED_BEEF("cooked_beef", "1.0"),
    DIAMOND("diamond", "1.0"),
    IRON_INGOT("iron_ingot", "1.0"),
    GOLD_INGOT("gold_ingot", "1.0"),
    STICK("stick", "1.0"),
    STRING("string", "1.0"),
    BOW("bow", "1.0"),
    ARROW("arrow", "1.0"),
    DIAMOND_SWORD("diamond_sword", "1.0"),
    DIAMOND_PICKAXE("diamond_pickaxe", "1.0"),
    IRON_SWORD("iron_sword", "1.0"),
    IRON_PICKAXE("iron_pickaxe", "1.0"),
    BUCKET("bucket", "1.0"),
    WATER_BUCKET("water_bucket", "1.0"),
    LAVA_BUCKET("lava_bucket", "1.0"),
    FLINT_AND_STEEL("flint_and_steel", "1.0"),
    COMPASS("compass", "1.0"),
    CLOCK("clock", "1.0"),
    PAPER("paper", "1.0"),
    BOOK("book", "1.0"),
    ENDER_PEARL("ender_pearl", "1.0"),
    EXPERIENCE_BOTTLE("experience_bottle", "1.0"),
    SLIME_BLOCK("slime_block", "1.8"),
    PRISMARINE("prismarine", "1.8"),
    END_ROD("end_rod", "1.9"),
    ELYTRA("elytra", "1.9"),
    SHULKER_BOX("shulker_box", "1.11"),
    TOTEM_OF_UNDYING("totem_of_undying", "1.11"),
    WHITE_CONCRETE("white_concrete", "1.12"),
    TRIDENT("trident", "1.13"),
    TURTLE_HELMET("turtle_helmet", "1.13"),
    CAMPFIRE("campfire", "1.14"),
    LANTERN("lantern", "1.14"),
    HONEY_BOTTLE("honey_bottle", "1.15"),
    NETHERITE_INGOT("netherite_ingot", "1.16"),
    NETHERITE_SWORD("netherite_sword", "1.16"),
    AMETHYST_SHARD("amethyst_shard", "1.17"),
    COPPER_INGOT("copper_ingot", "1.17"),
    SPYGLASS("spyglass", "1.17"),
    FROGSPAWN("frogspawn", "1.19"),
    CHERRY_LOG("cherry_log", "1.20"),
    CHERRY_PLANKS("cherry_planks", "1.20"),
    BAMBOO_BLOCK("bamboo_block", "1.20"),
    BRUSH("brush", "1.20"),
    MACE("mace", "1.21"),
    WIND_CHARGE("wind_charge", "1.21");

    private final String id;
    private final String since;

    Material(String id, String since) {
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
    public static Material fromId(String id) {
        if (id == null) {
            return null;
        }
        String normalized = id.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith("minecraft:")) {
            normalized = normalized.substring("minecraft:".length());
        }
        for (Material value : values()) {
            if (value.id.equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}

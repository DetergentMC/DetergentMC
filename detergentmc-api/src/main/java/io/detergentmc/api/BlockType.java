package io.detergentmc.api;

/**
 * Version-independent block identifiers.
 *
 * <p>A Bubble talks about {@code BlockType.CHERRY_LOG} and the version
 * adapter decides what that means on the running version - on 1.20.4 it is
 * {@code minecraft:cherry_log}, on an older version without cherry wood
 * the adapter reports it as unsupported and the protocol layer can fall
 * back to another block plus a texture. The {@code since} value records
 * the Minecraft version that introduced the block, so adapters and the
 * protocol layer can reason about availability.
 */
public enum BlockType {
    AIR("air", "1.0"),
    STONE("stone", "1.0"),
    GRANITE("granite", "1.8"),
    ANDESITE("andesite", "1.8"),
    DEEPSLATE("deepslate", "1.17"),
    NETHERRACK("netherrack", "1.0"),
    END_STONE("end_stone", "1.0"),
    BRICKS("bricks", "1.0"),
    STONE_BRICKS("stone_bricks", "1.0"),
    SPRUCE_LOG("spruce_log", "1.0"),
    BIRCH_LOG("birch_log", "1.0"),
    JUNGLE_LOG("jungle_log", "1.0"),
    ACACIA_LOG("acacia_log", "1.7"),
    DARK_OAK_LOG("dark_oak_log", "1.7"),
    MANGROVE_LOG("mangrove_log", "1.19"),
    WHITE_WOOL("white_wool", "1.0"),
    RED_WOOL("red_wool", "1.0"),
    BLUE_WOOL("blue_wool", "1.0"),
    GLOWSTONE("glowstone", "1.0"),
    SEA_LANTERN("sea_lantern", "1.8"),
    REDSTONE_BLOCK("redstone_block", "1.5"),
    LAPIS_BLOCK("lapis_block", "1.0"),
    EMERALD_BLOCK("emerald_block", "1.0"),
    NETHERITE_BLOCK("netherite_block", "1.16"),
    COPPER_BLOCK("copper_block", "1.17"),
    MOSS_BLOCK("moss_block", "1.17"),
    TUFF("tuff", "1.17"),
    CALCITE("calcite", "1.17"),
    SCULK("sculk", "1.19"),
    MUD_BRICKS("mud_bricks", "1.19"),
    GRASS_BLOCK("grass_block", "1.0"),
    DIRT("dirt", "1.0"),
    COBBLESTONE("cobblestone", "1.0"),
    OAK_LOG("oak_log", "1.0"),
    OAK_PLANKS("oak_planks", "1.0"),
    SAND("sand", "1.0"),
    SLIME_BLOCK("slime_block", "1.8"),
    GLASS("glass", "1.0"),
    IRON_BLOCK("iron_block", "1.0"),
    GOLD_BLOCK("gold_block", "1.0"),
    DIAMOND_BLOCK("diamond_block", "1.0"),
    OBSIDIAN("obsidian", "1.0"),
    AMETHYST_BLOCK("amethyst_block", "1.17"),
    CHERRY_LOG("cherry_log", "1.20"),
    CHERRY_PLANKS("cherry_planks", "1.20"),
    BAMBOO_BLOCK("bamboo_block", "1.20"),
    SUSPICIOUS_SAND("suspicious_sand", "1.20"),
    CALIBRATED_SCULK_SENSOR("calibrated_sculk_sensor", "1.20");

    private final String id;
    private final String since;

    BlockType(String id, String since) {
        this.id = id;
        this.since = since;
    }

    /** Unified id, e.g. {@code "cherry_log"}. */
    public String id() {
        return id;
    }

    /** Minecraft version that introduced this block, e.g. {@code "1.20"}. */
    public String since() {
        return since;
    }

    /** Full Minecraft id, e.g. {@code "minecraft:cherry_log"}. */
    public String minecraftId() {
        return "minecraft:" + id;
    }

    /** ID（名前空間あり/なし両対応）から引く。未知は null。 */
    public static BlockType fromId(String id) {
        if (id == null) {
            return null;
        }
        String normalized = id.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith("minecraft:")) {
            normalized = normalized.substring("minecraft:".length());
        }
        for (BlockType type : values()) {
            if (type.id.equals(normalized)) {
                return type;
            }
        }
        return null;
    }
}

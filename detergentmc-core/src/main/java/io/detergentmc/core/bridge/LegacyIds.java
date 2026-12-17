package io.detergentmc.core.bridge;

import io.detergentmc.api.EntityType;
import io.detergentmc.api.Material;
import io.detergentmc.api.content.ContentSupport;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 旧バージョン向けのID対応表。1.13の flattening 以前は素材・ブロック・
 * エンティティの名前や数値IDが現在と違うため、カスタムコンテンツの
 * ベースをその版の形式へ変換し、存在しないベースは代替へ差し替える。
 *
 * <p>表に無い素材は、1.13以降では「存在する」とみなして名前IDをそのまま
 * 使い（作者責任）、1.13未満では紙（paper）へ差し替える
 * （効かないコマンドを送らないため）。
 */
public final class LegacyIds {

    private LegacyIds() {
    }

    /**
     * 素材/ブロックの旧形式。
     * numericId は1.7.2未満の give 用（-1 は数値ID時代に存在しない）、
     * data はデータ値、legacyName は1.7.2〜1.12.2のコマンド名、
     * since は素材自体が導入された版、fallbackId は存在しない版での
     * 代替（fallbackData はそのデータ値）、durability は耐久値（0=無し）。
     */
    public record MaterialEntry(String id, String legacyName, int numericId, int data,
            String since, String fallbackId, int fallbackData, int durability) {
    }

    /** 解決結果。entry が null の場合は名前IDをそのまま使う（1.13以降の未知素材）。 */
    public record ResolvedMaterial(String id, MaterialEntry entry, int data, boolean substituted) {
        public boolean damageable() {
            return entry != null && entry.durability() > 0;
        }
    }

    public record EntityEntry(String id, String legacyName, int spawnEggData,
            String since, String fallbackId) {
    }

    public record ResolvedEntity(String id, EntityEntry entry, boolean substituted) {
    }

    private static final Map<String, MaterialEntry> MATERIALS = new LinkedHashMap<>();
    private static final Map<String, EntityEntry> ENTITIES = new LinkedHashMap<>();
    private static final Map<String, int[]> EFFECTS = new LinkedHashMap<>();
    private static final Map<String, String> EFFECT_SINCE = new LinkedHashMap<>();

    private static void mat(String id, String legacyName, int numericId, int data,
            String since, String fallbackId, int fallbackData, int durability) {
        MATERIALS.put(id, new MaterialEntry(id, legacyName, numericId, data,
                since, fallbackId, fallbackData, durability));
    }

    private static void mat(String id, int numericId) {
        mat(id, id, numericId, 0, "1.0", null, 0, 0);
    }

    private static void ent(String id, String legacyName, int egg, String since,
            String fallbackId) {
        ENTITIES.put(id, new EntityEntry(id, legacyName, egg, since, fallbackId));
    }

    static {
        // ---- Material 列挙分 ----
        mat("stone", 1);
        mat("grass_block", "grass", 2, 0, "1.0", null, 0, 0);
        mat("dirt", 3);
        mat("cobblestone", 4);
        mat("oak_log", "log", 17, 0, "1.0", null, 0, 0);
        mat("oak_planks", "planks", 5, 0, "1.0", null, 0, 0);
        mat("sand", 12);
        mat("gravel", 13);
        mat("glass", 20);
        mat("iron_block", 42);
        mat("gold_block", 41);
        mat("diamond_block", 57);
        mat("obsidian", 49);
        mat("bedrock", 7);
        mat("torch", 50);
        mat("chest", 54);
        mat("crafting_table", 58);
        mat("furnace", 61);
        mat("tnt", 46);
        mat("bookshelf", 47);
        mat("apple", 260);
        mat("bread", 297);
        mat("cooked_beef", 364);
        mat("diamond", 264);
        mat("iron_ingot", 265);
        mat("gold_ingot", 266);
        mat("stick", 280);
        mat("string", 287);
        mat("bow", "bow", 261, 0, "1.0", null, 0, 384);
        mat("arrow", 262);
        mat("diamond_sword", "diamond_sword", 276, 0, "1.0", null, 0, 1561);
        mat("diamond_pickaxe", "diamond_pickaxe", 278, 0, "1.0", null, 0, 1561);
        mat("iron_sword", "iron_sword", 267, 0, "1.0", null, 0, 250);
        mat("iron_pickaxe", "iron_pickaxe", 257, 0, "1.0", null, 0, 250);
        mat("bucket", 325);
        mat("water_bucket", 326);
        mat("lava_bucket", 327);
        mat("flint_and_steel", "flint_and_steel", 259, 0, "1.0", null, 0, 64);
        mat("compass", 345);
        mat("clock", 347);
        mat("paper", 339);
        mat("book", 340);
        mat("ender_pearl", 368);
        mat("experience_bottle", "experience_bottle", 384, 0, "1.3.1",
                "glass_bottle", 0, 0);
        mat("slime_block", "slime_block", 165, 0, "1.8", "wool", 3, 0);
        mat("prismarine", "prismarine", 168, 0, "1.8", "lapis_block", 0, 0);
        mat("end_rod", "end_rod", 198, 0, "1.9", "torch", 0, 0);
        mat("elytra", "elytra", 443, 0, "1.9", "leather_chestplate", 0, 432);
        mat("shulker_box", "shulker_box", 229, 0, "1.11", "chest", 0, 0);
        mat("totem_of_undying", "totem_of_undying", 449, 0, "1.11",
                "golden_apple", 0, 0);
        mat("white_concrete", "white_concrete", 251, 0, "1.12",
                "quartz_block", 0, 0);
        mat("trident", "trident", -1, 0, "1.13", "iron_sword", 0, 250);
        mat("turtle_helmet", "turtle_helmet", -1, 0, "1.13",
                "leather_helmet", 0, 275);
        mat("campfire", "campfire", -1, 0, "1.14", "furnace", 0, 0);
        mat("lantern", "lantern", -1, 0, "1.14", "torch", 0, 0);
        mat("honey_bottle", "honey_bottle", -1, 0, "1.15", "glass_bottle", 0, 0);
        mat("netherite_ingot", "netherite_ingot", -1, 0, "1.16", "diamond", 0, 0);
        mat("netherite_sword", "netherite_sword", -1, 0, "1.16",
                "diamond_sword", 0, 2031);
        mat("amethyst_shard", "amethyst_shard", -1, 0, "1.17", "quartz", 0, 0);
        mat("copper_ingot", "copper_ingot", -1, 0, "1.17", "iron_ingot", 0, 0);
        mat("spyglass", "spyglass", -1, 0, "1.17", "compass", 0, 0);
        mat("frogspawn", "frogspawn", -1, 0, "1.19", "slime_block", 0, 0);
        mat("cherry_log", "cherry_log", -1, 0, "1.20", "oak_log", 0, 0);
        mat("cherry_planks", "cherry_planks", -1, 0, "1.20", "oak_planks", 0, 0);
        mat("bamboo_block", "bamboo_block", -1, 0, "1.20", "oak_log", 0, 0);
        mat("brush", "brush", -1, 0, "1.20", "stick", 0, 0);
        mat("mace", "mace", -1, 0, "1.21", "iron_axe", 0, 500);
        mat("wind_charge", "wind_charge", -1, 0, "1.21", "snowball", 0, 0);

        // ---- よく使う追加素材 ----
        mat("slime_ball", 341);
        mat("snowball", 332);
        mat("golden_apple", 322);
        mat("glass_bottle", 374);
        mat("saddle", 329);
        mat("wool", 35);
        mat("lapis_block", 22);
        mat("quartz", "quartz", 406, 0, "1.5", "diamond", 0, 0);
        mat("quartz_block", "quartz_block", 155, 0, "1.5", "wool", 0, 0);
        mat("spawn_egg", "spawn_egg", 383, 0, "1.1", "paper", 0, 0);
        mat("oak_sign", "sign", 323, 0, "1.0", null, 0, 0);
        mat("player_head", "skull", 397, 3, "1.4.6", "paper", 0, 0);
        mat("name_tag", "name_tag", 421, 0, "1.6.1", "paper", 0, 0);
        mat("lead", "lead", 420, 0, "1.6.1", "string", 0, 0);
        mat("carrot_on_a_stick", "carrot_on_a_stick", 398, 0, "1.4.2",
                "fishing_rod", 0, 25);
        mat("fishing_rod", "fishing_rod", 346, 0, "1.0", null, 0, 64);
        mat("shears", "shears", 359, 0, "1.0", null, 0, 238);
        mat("shield", "shield", 442, 0, "1.9", "oak_planks", 0, 336);
        // 工具・武器（耐久値モデルoverrideの器候補）
        mat("wooden_sword", "wooden_sword", 268, 0, "1.0", null, 0, 59);
        mat("stone_sword", "stone_sword", 272, 0, "1.0", null, 0, 131);
        mat("golden_sword", "golden_sword", 283, 0, "1.0", null, 0, 32);
        mat("wooden_shovel", "wooden_shovel", 269, 0, "1.0", null, 0, 59);
        mat("stone_shovel", "stone_shovel", 273, 0, "1.0", null, 0, 131);
        mat("iron_shovel", "iron_shovel", 256, 0, "1.0", null, 0, 250);
        mat("diamond_shovel", "diamond_shovel", 277, 0, "1.0", null, 0, 1561);
        mat("golden_shovel", "golden_shovel", 284, 0, "1.0", null, 0, 32);
        mat("wooden_pickaxe", "wooden_pickaxe", 270, 0, "1.0", null, 0, 59);
        mat("stone_pickaxe", "stone_pickaxe", 274, 0, "1.0", null, 0, 131);
        mat("golden_pickaxe", "golden_pickaxe", 285, 0, "1.0", null, 0, 32);
        mat("wooden_axe", "wooden_axe", 271, 0, "1.0", null, 0, 59);
        mat("stone_axe", "stone_axe", 275, 0, "1.0", null, 0, 131);
        mat("iron_axe", "iron_axe", 258, 0, "1.0", null, 0, 250);
        mat("diamond_axe", "diamond_axe", 279, 0, "1.0", null, 0, 1561);
        mat("golden_axe", "golden_axe", 286, 0, "1.0", null, 0, 32);
        mat("wooden_hoe", "wooden_hoe", 290, 0, "1.0", null, 0, 59);
        mat("stone_hoe", "stone_hoe", 291, 0, "1.0", null, 0, 131);
        mat("iron_hoe", "iron_hoe", 292, 0, "1.0", null, 0, 250);
        mat("diamond_hoe", "diamond_hoe", 293, 0, "1.0", null, 0, 1561);
        mat("golden_hoe", "golden_hoe", 294, 0, "1.0", null, 0, 32);
        // 防具（革は染色可）
        mat("leather_helmet", "leather_helmet", 298, 0, "1.0", null, 0, 55);
        mat("leather_chestplate", "leather_chestplate", 299, 0, "1.0", null, 0, 80);
        mat("leather_leggings", "leather_leggings", 300, 0, "1.0", null, 0, 75);
        mat("leather_boots", "leather_boots", 301, 0, "1.0", null, 0, 65);
        mat("chainmail_helmet", "chainmail_helmet", 302, 0, "1.0", null, 0, 165);
        mat("chainmail_chestplate", "chainmail_chestplate", 303, 0, "1.0", null, 0, 240);
        mat("chainmail_leggings", "chainmail_leggings", 304, 0, "1.0", null, 0, 225);
        mat("chainmail_boots", "chainmail_boots", 305, 0, "1.0", null, 0, 150);
        mat("iron_helmet", "iron_helmet", 306, 0, "1.0", null, 0, 165);
        mat("iron_chestplate", "iron_chestplate", 307, 0, "1.0", null, 0, 240);
        mat("iron_leggings", "iron_leggings", 308, 0, "1.0", null, 0, 225);
        mat("iron_boots", "iron_boots", 309, 0, "1.0", null, 0, 195);
        mat("diamond_helmet", "diamond_helmet", 310, 0, "1.0", null, 0, 363);
        mat("diamond_chestplate", "diamond_chestplate", 311, 0, "1.0", null, 0, 528);
        mat("diamond_leggings", "diamond_leggings", 312, 0, "1.0", null, 0, 495);
        mat("diamond_boots", "diamond_boots", 313, 0, "1.0", null, 0, 429);
        mat("golden_helmet", "golden_helmet", 314, 0, "1.0", null, 0, 77);
        mat("golden_chestplate", "golden_chestplate", 315, 0, "1.0", null, 0, 112);
        mat("golden_leggings", "golden_leggings", 316, 0, "1.0", null, 0, 105);
        mat("golden_boots", "golden_boots", 317, 0, "1.0", null, 0, 91);
        // ブロック系
        mat("note_block", 25);
        mat("sponge", 19);
        mat("wet_sponge", "sponge", 19, 1, "1.8", "sponge", 0, 0);
        mat("pumpkin", 86);
        mat("melon", "melon_block", 103, 0, "1.0", null, 0, 0);
        mat("hay_block", "hay_block", 170, 0, "1.6.1", "oak_planks", 0, 0);
        mat("packed_ice", "packed_ice", 174, 0, "1.7.2", "ice", 0, 0);
        mat("ice", 79);
        mat("snow_block", 80);
        mat("clay", 82);
        mat("brick_block", "brick_block", 45, 0, "1.0", null, 0, 0);
        mat("stone_bricks", "stonebrick", 98, 0, "1.0", null, 0, 0);
        mat("mossy_cobblestone", 48);
        mat("sandstone", 24);
        mat("red_sandstone", "red_sandstone", 179, 0, "1.8", "sandstone", 0, 0);
        mat("granite", "stone", 1, 1, "1.8", "stone", 0, 0);
        mat("diorite", "stone", 1, 3, "1.8", "stone", 0, 0);
        mat("andesite", "stone", 1, 5, "1.8", "stone", 0, 0);
        mat("coarse_dirt", "dirt", 3, 1, "1.8", "dirt", 0, 0);
        mat("podzol", "dirt", 3, 2, "1.7.2", "dirt", 0, 0);
        mat("mycelium", 110);
        mat("soul_sand", 88);
        mat("glowstone", 89);
        mat("netherrack", 87);
        mat("end_stone", 121);
        mat("emerald_block", "emerald_block", 133, 0, "1.3.1",
                "diamond_block", 0, 0);
        mat("redstone_block", "redstone_block", 152, 0, "1.5",
                "iron_block", 0, 0);
        mat("coal_block", "coal_block", 173, 0, "1.6.1", "stone", 0, 0);
        mat("terracotta", "hardened_clay", 172, 0, "1.6.1", "brick_block", 0, 0);

        // ---- エンティティ ----
        ent("zombie", "Zombie", 54, "1.0", null);
        ent("skeleton", "Skeleton", 51, "1.0", null);
        ent("creeper", "Creeper", 50, "1.0", null);
        ent("spider", "Spider", 52, "1.0", null);
        ent("cave_spider", "CaveSpider", 59, "1.0", "spider");
        ent("enderman", "Enderman", 58, "1.0", null);
        ent("silverfish", "Silverfish", 60, "1.0", "spider");
        ent("pig", "Pig", 90, "1.0", null);
        ent("cow", "Cow", 92, "1.0", null);
        ent("mooshroom", "MushroomCow", 96, "1.0", "cow");
        ent("sheep", "Sheep", 91, "1.0", null);
        ent("chicken", "Chicken", 93, "1.0", null);
        ent("squid", "Squid", 94, "1.0", null);
        ent("wolf", "Wolf", 95, "1.0", null);
        ent("villager", "Villager", 120, "1.0", null);
        ent("iron_golem", "VillagerGolem", 99, "1.2.1", "zombie");
        ent("snow_golem", "SnowMan", 97, "1.0", "chicken");
        ent("ocelot", "Ozelot", 98, "1.2.1", "wolf");
        ent("blaze", "Blaze", 61, "1.0", null);
        ent("ghast", "Ghast", 56, "1.0", null);
        ent("magma_cube", "LavaSlime", 62, "1.0", "slime");
        ent("slime", "Slime", 55, "1.0", null);
        ent("ender_dragon", "EnderDragon", -1, "1.0", "ghast");
        ent("wither", "WitherBoss", -1, "1.4.2", "skeleton");
        ent("bat", "Bat", 65, "1.4.2", "chicken");
        ent("witch", "Witch", 66, "1.4.2", "villager");
        ent("horse", "EntityHorse", 100, "1.6.1", "pig");
        ent("rabbit", "Rabbit", 101, "1.8", "pig");
        ent("guardian", "Guardian", 68, "1.8", "squid");
        ent("endermite", "Endermite", 67, "1.8", "silverfish");
        ent("shulker", "Shulker", 69, "1.9", "slime");
        ent("llama", "llama", -1, "1.11", "horse");
        ent("parrot", "parrot", -1, "1.12", "chicken");
        ent("dolphin", "dolphin", -1, "1.13", "squid");
        ent("turtle", "turtle", -1, "1.13", "cow");
        ent("phantom", "phantom", -1, "1.13", "bat");
        ent("panda", "panda", -1, "1.14", "cow");
        ent("fox", "fox", -1, "1.14", "wolf");
        ent("bee", "bee", -1, "1.15", "bat");
        ent("piglin", "piglin", -1, "1.16", "zombie");
        ent("axolotl", "axolotl", -1, "1.17", "squid");
        ent("goat", "goat", -1, "1.17", "sheep");
        ent("warden", "warden", -1, "1.19", "iron_golem");
        ent("frog", "frog", -1, "1.19", "slime");
        ent("camel", "camel", -1, "1.20", "horse");
        ent("sniffer", "sniffer", -1, "1.20", "cow");
        ent("armadillo", "armadillo", -1, "1.21", "pig");
        ent("breeze", "breeze", -1, "1.21", "blaze");
        ent("armor_stand", "ArmorStand", -1, "1.8", "zombie");

        // ---- エフェクト数値ID（1.13未満の ActiveEffects 用） ----
        // 値: {数値ID, 導入版の比較キー用に別表は持たず since 文字列を添える}
        effect("speed", 1, "1.0");
        effect("slowness", 2, "1.0");
        effect("haste", 3, "1.0");
        effect("mining_fatigue", 4, "1.0");
        effect("strength", 5, "1.0");
        effect("instant_health", 6, "1.0");
        effect("instant_damage", 7, "1.0");
        effect("jump_boost", 8, "1.0");
        effect("nausea", 9, "1.0");
        effect("regeneration", 10, "1.0");
        effect("resistance", 11, "1.0");
        effect("fire_resistance", 12, "1.0");
        effect("water_breathing", 13, "1.0");
        effect("invisibility", 14, "1.0");
        effect("blindness", 15, "1.0");
        effect("night_vision", 16, "1.0");
        effect("hunger", 17, "1.0");
        effect("weakness", 18, "1.0");
        effect("poison", 19, "1.0");
        effect("wither", 20, "1.4.2");
        effect("health_boost", 21, "1.6.1");
        effect("absorption", 22, "1.6.1");
        effect("saturation", 23, "1.6.1");
        effect("glowing", 24, "1.9");
        effect("levitation", 25, "1.9");
        effect("luck", 26, "1.9");
        effect("unluck", 27, "1.9");
        effect("slow_falling", 28, "1.13");
        effect("conduit_power", 29, "1.13");
        effect("dolphins_grace", 30, "1.13");
        effect("bad_omen", 31, "1.14");
        effect("hero_of_the_village", 32, "1.14");
    }

    private static void effect(String id, int numericId, String since) {
        EFFECTS.put(id, new int[] {numericId});
        EFFECT_SINCE.put(id, since);
    }

    private static String stripNamespace(String id) {
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        int colon = normalized.indexOf(':');
        return colon >= 0 ? normalized.substring(colon + 1) : normalized;
    }

    private static final Map<String, Integer> COLOR_DATA = Map.ofEntries(
            Map.entry("white", 0), Map.entry("orange", 1), Map.entry("magenta", 2),
            Map.entry("light_blue", 3), Map.entry("yellow", 4), Map.entry("lime", 5),
            Map.entry("pink", 6), Map.entry("gray", 7), Map.entry("light_gray", 8),
            Map.entry("cyan", 9), Map.entry("purple", 10), Map.entry("blue", 11),
            Map.entry("brown", 12), Map.entry("green", 13), Map.entry("red", 14),
            Map.entry("black", 15));

    /** 素材エントリを引く。色付き系は規則から合成する。未知は null。 */
    public static MaterialEntry material(String modernId) {
        String id = stripNamespace(modernId);
        MaterialEntry entry = MATERIALS.get(id);
        if (entry != null) {
            return entry;
        }
        for (Map.Entry<String, Integer> color : COLOR_DATA.entrySet()) {
            String prefix = color.getKey() + "_";
            if (!id.startsWith(prefix)) {
                continue;
            }
            String rest = id.substring(prefix.length());
            int data = color.getValue();
            switch (rest) {
                case "wool":
                    return new MaterialEntry(id, "wool", 35, data, "1.0", null, 0, 0);
                case "carpet":
                    return new MaterialEntry(id, "carpet", 171, data, "1.6.1",
                            "wool", data, 0);
                case "stained_glass":
                    return new MaterialEntry(id, "stained_glass", 95, data, "1.7.2",
                            "glass", 0, 0);
                case "stained_glass_pane":
                    return new MaterialEntry(id, "stained_glass_pane", 160, data,
                            "1.7.2", "glass", 0, 0);
                case "terracotta":
                    return new MaterialEntry(id, "stained_hardened_clay", 159, data,
                            "1.6.1", "brick_block", 0, 0);
                case "concrete":
                    return new MaterialEntry(id, id, 251, data, "1.12",
                            "wool", data, 0);
                case "concrete_powder":
                    return new MaterialEntry(id, id, 252, data, "1.12",
                            "wool", data, 0);
                default:
                    break;
            }
        }
        return null;
    }

    /**
     * ベース素材をその版で使える形へ解決する。存在しない場合は
     * 作者指定の代替 → 内蔵代替表 → paper の順で差し替える。
     */
    public static ResolvedMaterial resolveMaterial(String modernId, String version,
            String authorFallbackId) {
        String current = stripNamespace(modernId);
        String authorFallback = authorFallbackId == null
                ? null : stripNamespace(authorFallbackId);
        boolean substituted = false;
        Integer dataOverride = null;
        for (int depth = 0; depth < 8; depth++) {
            MaterialEntry entry = material(current);
            String since = entry != null ? entry.since()
                    : sinceOfMaterial(current);
            if (since != null && ContentSupport.atLeast(version, since)) {
                int data = dataOverride != null ? dataOverride
                        : (entry != null ? entry.data() : 0);
                return new ResolvedMaterial(current, entry, data, substituted);
            }
            if (since == null && ContentSupport.atLeast(version, "1.13")) {
                // 表に無い素材は1.13以降では名前IDをそのまま使う（作者責任）
                return new ResolvedMaterial(current, null, 0, substituted);
            }
            String next;
            if (authorFallback != null && !authorFallback.equals(current)) {
                next = authorFallback;
                authorFallback = null;
                dataOverride = null;
            } else if (entry != null && entry.fallbackId() != null) {
                next = entry.fallbackId();
                dataOverride = entry.fallbackData();
            } else {
                next = "paper";
                dataOverride = null;
            }
            if (next.equals(current)) {
                next = "paper";
            }
            current = next;
            substituted = true;
        }
        return new ResolvedMaterial("paper", material("paper"), 0, true);
    }

    /** アイテムの器解決結果。carrier は耐久値モデル用の器差し替え。 */
    public record ItemBase(ResolvedMaterial resolved, boolean carrier) {
    }

    /**
     * カスタムアイテムのベース解決。耐久値モデル時代（1.9〜1.13.2）で
     * ベースに耐久が無い場合は、作者指定の代替素材（耐久あり・その版に
     * 存在するもの）を器として使う。give とパック生成で共通。
     */
    public static ItemBase resolveItemBase(String baseId, String fallbackId,
            String version) {
        ResolvedMaterial resolved = resolveMaterial(baseId, version, fallbackId);
        if (ContentSupport.atLeast(version, "1.9")
                && !ContentSupport.atLeast(version, "1.14")
                && !resolved.damageable() && fallbackId != null) {
            ResolvedMaterial fallback = resolveMaterial(fallbackId, version, null);
            if (fallback.damageable() && !fallback.substituted()) {
                return new ItemBase(fallback, true);
            }
        }
        return new ItemBase(resolved, false);
    }

    private static String sinceOfMaterial(String id) {
        Material material = Material.fromId(id);
        return material == null ? null : material.since();
    }

    public static EntityEntry entity(String modernId) {
        return ENTITIES.get(stripNamespace(modernId));
    }

    /** ベースmobをその版で使える形へ解決する。 */
    public static ResolvedEntity resolveEntity(String modernId, String version,
            String authorFallbackId) {
        String current = stripNamespace(modernId);
        String authorFallback = authorFallbackId == null
                ? null : stripNamespace(authorFallbackId);
        boolean substituted = false;
        for (int depth = 0; depth < 8; depth++) {
            EntityEntry entry = entity(current);
            String since = entry != null ? entry.since() : sinceOfEntity(current);
            if (since != null && ContentSupport.atLeast(version, since)) {
                return new ResolvedEntity(current, entry, substituted);
            }
            if (since == null && ContentSupport.atLeast(version, "1.13")) {
                return new ResolvedEntity(current, null, substituted);
            }
            String next;
            if (authorFallback != null && !authorFallback.equals(current)) {
                next = authorFallback;
                authorFallback = null;
            } else if (entry != null && entry.fallbackId() != null) {
                next = entry.fallbackId();
            } else {
                next = "zombie";
            }
            if (next.equals(current)) {
                next = "zombie";
            }
            current = next;
            substituted = true;
        }
        return new ResolvedEntity("zombie", entity("zombie"), true);
    }

    private static String sinceOfEntity(String id) {
        EntityType type = EntityType.fromId(id);
        return type == null ? null : type.since();
    }

    /**
     * エフェクトの数値ID（1.13未満用）。その版に存在しない、
     * または表に無い場合は null。
     */
    public static Integer effectNumericId(String effectId, String version) {
        String id = stripNamespace(effectId);
        int[] numeric = EFFECTS.get(id);
        if (numeric == null) {
            return null;
        }
        if (!ContentSupport.atLeast(version, EFFECT_SINCE.get(id))) {
            return null;
        }
        return numeric[0];
    }

    /**
     * 耐久値モデルoverride（1.9〜1.13.2）で使う Damage 値。
     * customModelData をスロット番号とみなし、耐久上限から引いた値を
     * 使う。スロットが上限以上なら剰余で折り返す（一意性は作者責任）。
     * パック生成側の predicate 閾値と必ず同じ計算を使うこと。
     */
    public static int damageValueFor(int customModelData, int durability) {
        int slot = customModelData < durability
                ? customModelData
                : 1 + (customModelData % (durability - 1));
        return durability - slot;
    }

    /** damage predicate の閾値文字列（damage / durability）。 */
    public static String damagePredicateFor(int customModelData, int durability) {
        double fraction = (double) damageValueFor(customModelData, durability)
                / durability;
        return String.format(Locale.ROOT, "%.6f", fraction);
    }

    public static boolean isLeatherArmor(String id) {
        String stripped = stripNamespace(id);
        return stripped.startsWith("leather_")
                && (stripped.endsWith("_helmet") || stripped.endsWith("_chestplate")
                        || stripped.endsWith("_leggings") || stripped.endsWith("_boots"));
    }
}

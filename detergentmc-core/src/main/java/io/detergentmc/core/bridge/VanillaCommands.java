package io.detergentmc.core.bridge;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Weather;
import io.detergentmc.api.content.ContentResult;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import java.util.List;
import java.util.Locale;

/**
 * API操作をバニラコンソールコマンドへ翻訳する。コマンド構文の
 * バージョン差はここで吸収し、API表面は版非依存に保つ。
 * 吸収できない版では UnsupportedOperationException を投げ、
 * 効かないコマンドを黙って送らない。
 */
public final class VanillaCommands {

    private final String minecraftVersion;

    public VanillaCommands(String minecraftVersion) {
        this.minecraftVersion = minecraftVersion == null ? "1.20.4" : minecraftVersion;
    }

    public String minecraftVersion() {
        return minecraftVersion;
    }

    /** 内部サーバーのバージョンが指定以上か（26.x は 1.21 より新しい扱い）。 */
    public boolean atLeast(String version) {
        return compare(minecraftVersion, version) >= 0;
    }

    static int compare(String a, String b) {
        int[] ka = key(a);
        int[] kb = key(b);
        for (int i = 0; i < ka.length; i++) {
            if (ka[i] != kb[i]) {
                return Integer.compare(ka[i], kb[i]);
            }
        }
        return 0;
    }

    private static int[] key(String version) {
        String[] parts = version.trim().split("\\.");
        int[] nums = new int[3];
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                nums[i] = Integer.parseInt(parts[i].replaceAll("[^0-9].*$", ""));
            } catch (NumberFormatException e) {
                nums[i] = 0;
            }
        }
        // 26.x 世代は 1.x 世代より新しい
        if (nums[0] >= 26) {
            return new int[] {2, nums[0], nums[1]};
        }
        return new int[] {1, nums[1], nums[2]};
    }

    private void require(String version, String feature) {
        if (!atLeast(version)) {
            throw new UnsupportedOperationException(
                    feature + " requires Minecraft " + version + "+ (server is " + minecraftVersion + ")");
        }
    }

    private String dimensionPrefix(String world) {
        if (world == null || Location.OVERWORLD.equals(world)) {
            return "";
        }
        require("1.16", "dimension-specific operations");
        return "execute in " + world + " run ";
    }

    private static String num(double value) {
        if (value == Math.floor(value) && !Double.isInfinite(value)) {
            return Long.toString((long) value);
        }
        return String.format(Locale.ROOT, "%s", value);
    }

    public String teleport(String player, Location loc) {
        return dimensionPrefix(loc.world()) + "tp " + player + " "
                + num(loc.x()) + " " + num(loc.y()) + " " + num(loc.z())
                + " " + num(loc.yaw()) + " " + num(loc.pitch());
    }

    public String give(String player, ItemStack item) {
        StringBuilder cmd = new StringBuilder("give ").append(player).append(' ')
                .append(item.materialId());
        if (item.hasMeta()) {
            require("1.13", "item display name/lore");
            if (atLeast("1.20.5")) {
                // データコンポーネント形式
                cmd.append('[');
                boolean first = true;
                if (item.displayName() != null) {
                    cmd.append("minecraft:custom_name='{\"text\":\"")
                            .append(VanillaPlayer.escapeJson(item.displayName())).append("\"}'");
                    first = false;
                }
                if (!item.lore().isEmpty()) {
                    if (!first) {
                        cmd.append(',');
                    }
                    cmd.append("minecraft:lore=[");
                    for (int i = 0; i < item.lore().size(); i++) {
                        if (i > 0) {
                            cmd.append(',');
                        }
                        cmd.append("'{\"text\":\"")
                                .append(VanillaPlayer.escapeJson(item.lore().get(i))).append("\"}'");
                    }
                    cmd.append(']');
                }
                cmd.append(']');
            } else {
                // NBT形式（1.13〜1.20.4）
                cmd.append("{display:{");
                boolean first = true;
                if (item.displayName() != null) {
                    cmd.append("Name:'{\"text\":\"")
                            .append(VanillaPlayer.escapeJson(item.displayName())).append("\"}'");
                    first = false;
                }
                if (!item.lore().isEmpty()) {
                    if (!first) {
                        cmd.append(',');
                    }
                    cmd.append("Lore:[");
                    for (int i = 0; i < item.lore().size(); i++) {
                        if (i > 0) {
                            cmd.append(',');
                        }
                        cmd.append("'{\"text\":\"")
                                .append(VanillaPlayer.escapeJson(item.lore().get(i))).append("\"}'");
                    }
                    cmd.append(']');
                }
                cmd.append("}}");
            }
        }
        return cmd.append(' ').append(item.amount()).toString();
    }

    public String title(String player, String title, String subtitle) {
        require("1.8", "title");
        StringBuilder cmd = new StringBuilder();
        if (subtitle != null && !subtitle.isEmpty()) {
            cmd.append("title ").append(player).append(" subtitle {\"text\":\"")
                    .append(VanillaPlayer.escapeJson(subtitle)).append("\"}\n");
        }
        cmd.append("title ").append(player).append(" title {\"text\":\"")
                .append(VanillaPlayer.escapeJson(title == null ? "" : title)).append("\"}");
        return cmd.toString();
    }

    public String actionBar(String player, String message) {
        require("1.11", "action bar");
        return "title " + player + " actionbar {\"text\":\""
                + VanillaPlayer.escapeJson(message == null ? "" : message) + "\"}";
    }

    public String playSound(String player, String soundId, float volume, float pitch) {
        require("1.9", "playsound with category");
        return "playsound " + soundId + " master " + player + " ~ ~ ~ "
                + num(volume) + " " + num(pitch);
    }

    public String gameMode(String player, GameMode mode) {
        return "gamemode " + mode.id() + " " + player;
    }

    public String setHealth(String player, double health) {
        require("1.13", "setHealth");
        return "data modify entity " + player + " Health set value " + num(health) + "f";
    }

    public String setFoodLevel(String player, int foodLevel) {
        require("1.13", "setFoodLevel");
        int clamped = Math.max(0, Math.min(20, foodLevel));
        return "data modify entity " + player + " foodLevel set value " + clamped;
    }

    public String setTime(String world, long ticks) {
        return dimensionPrefix(world) + "time set " + ticks;
    }

    public String setWeather(String world, Weather weather, int durationSeconds) {
        String cmd = dimensionPrefix(world) + "weather " + weather.id();
        return durationSeconds > 0 ? cmd + " " + durationSeconds : cmd;
    }

    public String setBlock(String world, BlockPos pos, BlockType type) {
        return dimensionPrefix(world) + "setblock "
                + pos.x() + " " + pos.y() + " " + pos.z() + " " + type.minecraftId();
    }

    public String summon(EntityType type, Location loc) {
        require("1.11", "summon with namespaced id");
        return dimensionPrefix(loc.world()) + "summon " + type.minecraftId() + " "
                + num(loc.x()) + " " + num(loc.y()) + " " + num(loc.z());
    }

    public String killEntities(String world, EntityType type) {
        require("1.13", "kill by entity type selector");
        return dimensionPrefix(world) + "kill @e[type=" + type.minecraftId() + "]";
    }

    // ---- カスタムコンテンツ（docs/CONTENT.md） ----

    /** コマンド文字列と、版による再現度の結果の組。 */
    public record ContentCommand(List<String> commands, ContentResult result) {
    }

    private String jsonText(String text) {
        return "{\"text\":\"" + VanillaPlayer.escapeJson(text) + "\"}";
    }

    /**
     * カスタムアイテムの give。
     * 1.21.4以降: item_model コンポーネント。1.20.5〜1.21.3:
     * custom_model_data コンポーネント。1.14〜1.20.4: CustomModelData NBT。
     * 1.13: 表示名/loreのみ。1.13未満: ベース素材のみ。
     */
    public ContentCommand giveCustomItem(String player, CustomItem item, int amount) {
        StringBuilder cmd = new StringBuilder("give ").append(player).append(' ')
                .append(item.baseMaterialId());
        ContentResult result;
        if (atLeast("1.21.4")) {
            cmd.append("[minecraft:item_model='").append(item.modelId()).append('\'');
            appendNameLoreComponents(cmd, item.displayName(), item.lore());
            cmd.append(']');
            result = ContentResult.FULL;
        } else if (atLeast("1.20.5")) {
            cmd.append("[minecraft:custom_model_data=").append(item.customModelData());
            appendNameLoreComponents(cmd, item.displayName(), item.lore());
            cmd.append(']');
            result = ContentResult.FULL;
        } else if (atLeast("1.14")) {
            cmd.append("{CustomModelData:").append(item.customModelData());
            appendNameLoreNbt(cmd, item.displayName(), item.lore());
            cmd.append('}');
            result = ContentResult.FULL;
        } else if (atLeast("1.13")) {
            if (item.displayName() != null || !item.lore().isEmpty()) {
                cmd.append("{display:{");
                boolean first = true;
                if (item.displayName() != null) {
                    cmd.append("Name:'").append(jsonText(item.displayName())).append('\'');
                    first = false;
                }
                if (!item.lore().isEmpty()) {
                    if (!first) {
                        cmd.append(',');
                    }
                    cmd.append("Lore:[");
                    for (int i = 0; i < item.lore().size(); i++) {
                        if (i > 0) {
                            cmd.append(',');
                        }
                        cmd.append('\'').append(jsonText(item.lore().get(i))).append('\'');
                    }
                    cmd.append(']');
                }
                cmd.append("}}");
            }
            result = ContentResult.NAME_ONLY;
        } else {
            result = ContentResult.BASE_ONLY;
        }
        cmd.append(' ').append(amount);
        return new ContentCommand(List.of(cmd.toString()), result);
    }

    private void appendNameLoreComponents(StringBuilder cmd, String name, List<String> lore) {
        if (name != null) {
            cmd.append(",minecraft:custom_name='").append(jsonText(name)).append('\'');
        }
        if (!lore.isEmpty()) {
            cmd.append(",minecraft:lore=[");
            for (int i = 0; i < lore.size(); i++) {
                if (i > 0) {
                    cmd.append(',');
                }
                cmd.append('\'').append(jsonText(lore.get(i))).append('\'');
            }
            cmd.append(']');
        }
    }

    private void appendNameLoreNbt(StringBuilder cmd, String name, List<String> lore) {
        if (name == null && lore.isEmpty()) {
            return;
        }
        cmd.append(",display:{");
        boolean first = true;
        if (name != null) {
            cmd.append("Name:'").append(jsonText(name)).append('\'');
            first = false;
        }
        if (!lore.isEmpty()) {
            if (!first) {
                cmd.append(',');
            }
            cmd.append("Lore:[");
            for (int i = 0; i < lore.size(); i++) {
                if (i > 0) {
                    cmd.append(',');
                }
                cmd.append('\'').append(jsonText(lore.get(i))).append('\'');
            }
            cmd.append(']');
        }
        cmd.append('}');
    }

    /**
     * カスタムブロックの設置。ベースブロックを setblock し、
     * 1.19.4以降は item_display を重ねてカスタムモデルを見せる。
     * それ以前はベースブロックのみ（BASE_BLOCK_ONLY）。
     */
    public ContentCommand placeCustomBlock(Location loc, CustomBlock block) {
        BlockPos pos = loc.blockPos();
        String state = block.baseBlockState() == null ? "" : block.baseBlockState();
        if (!state.isEmpty()) {
            require("1.13", "block state in setblock");
        }
        String setblock = dimensionPrefix(loc.world()) + "setblock "
                + pos.x() + " " + pos.y() + " " + pos.z() + " "
                + block.baseBlockId() + state;
        if (!atLeast("1.19.4")) {
            return new ContentCommand(List.of(setblock), ContentResult.BASE_BLOCK_ONLY);
        }
        String itemNbt;
        if (atLeast("1.21.4")) {
            itemNbt = "{id:\"" + block.baseBlockId() + "\",count:1,components:{"
                    + "\"minecraft:item_model\":\"" + block.itemModelId() + "\"}}";
        } else if (atLeast("1.20.5")) {
            itemNbt = "{id:\"" + block.baseBlockId() + "\",count:1,components:{"
                    + "\"minecraft:custom_model_data\":" + block.customModelData() + "}}";
        } else {
            itemNbt = "{id:\"" + block.baseBlockId() + "\",Count:1b,tag:{CustomModelData:"
                    + block.customModelData() + "}}";
        }
        String tag = "detergent_content_block_" + block.id().namespace().replace('-', '_')
                + "_" + block.id().key().replace('-', '_').replace('/', '_');
        String summon = dimensionPrefix(loc.world())
                + "summon minecraft:item_display "
                + num(pos.x() + 0.5) + " " + num(pos.y() + 0.5) + " " + num(pos.z() + 0.5)
                + " {item:" + itemNbt + ",Tags:[\"" + tag + "\"]"
                + ",transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]"
                + ",translation:[0f,0f,0f],scale:[1.001f,1.001f,1.001f]}}";
        return new ContentCommand(List.of(setblock, summon), ContentResult.BLOCK_WITH_OVERLAY);
    }

    /**
     * カスタムmobの召喚。名前・体力・速度・発光・サイズ・装備は
     * summon のNBTで、エフェクトは召喚後の effect give で付ける
     * （1.13以降の構文。エフェクト指定時に1.13未満なら例外）。
     * 装備のカスタムアイテム解決は呼び出し側が済ませ、
     * equipmentItems に素材ID→CustomItem（無ければnull）の対応を渡す。
     */
    public ContentCommand summonCustomMob(Location loc, CustomMob mob,
            java.util.Map<String, CustomItem> equipmentItems) {
        require("1.11", "summon with namespaced id");
        if (!mob.effects().isEmpty()) {
            require("1.13", "mob effects via effect give");
        }
        StringBuilder nbt = new StringBuilder("{");
        boolean first = true;
        if (mob.displayName() != null) {
            if (atLeast("1.13")) {
                nbt.append("CustomName:'").append(jsonText(mob.displayName())).append('\'');
            } else {
                nbt.append("CustomName:\"")
                        .append(VanillaPlayer.escapeJson(mob.displayName())).append("\"");
            }
            nbt.append(",CustomNameVisible:1b");
            first = false;
        }
        if (mob.maxHealth() != null) {
            if (!first) {
                nbt.append(',');
            }
            nbt.append("Health:").append(num(mob.maxHealth())).append('f');
            first = false;
        }
        if (mob.glowing()) {
            if (!first) {
                nbt.append(',');
            }
            nbt.append("Glowing:1b");
            first = false;
        }
        if (mob.size() != null) {
            if (!first) {
                nbt.append(',');
            }
            nbt.append("Size:").append(mob.size());
            first = false;
        }
        // 属性: 1.21.2以降は minecraft:max_health、1.16〜1.21.1は
        // generic.max_health、それ以前は generic.maxHealth 形式。
        StringBuilder attrs = new StringBuilder();
        if (mob.maxHealth() != null) {
            attrs.append(attributeEntry("max_health", mob.maxHealth()));
        }
        if (mob.movementSpeed() != null) {
            if (attrs.length() > 0) {
                attrs.append(',');
            }
            attrs.append(attributeEntry("movement_speed", mob.movementSpeed()));
        }
        if (attrs.length() > 0) {
            if (!first) {
                nbt.append(',');
            }
            nbt.append("Attributes:[").append(attrs).append(']');
            first = false;
        }
        CustomMob.Equipment eq = mob.equipment();
        if (!eq.isEmpty()) {
            if (!first) {
                nbt.append(',');
            }
            nbt.append("HandItems:[").append(itemNbt(eq.mainHand(), equipmentItems))
                    .append(',').append(itemNbt(eq.offHand(), equipmentItems)).append(']');
            nbt.append(",ArmorItems:[").append(itemNbt(eq.boots(), equipmentItems))
                    .append(',').append(itemNbt(eq.leggings(), equipmentItems))
                    .append(',').append(itemNbt(eq.chestplate(), equipmentItems))
                    .append(',').append(itemNbt(eq.helmet(), equipmentItems)).append(']');
            nbt.append(",HandDropChances:[0f,0f],ArmorDropChances:[0f,0f,0f,0f]");
            first = false;
        }
        if (!first) {
            nbt.append(',');
        }
        nbt.append("Tags:[\"").append(mob.tag()).append("\"]}");
        String summon = dimensionPrefix(loc.world()) + "summon " + mob.baseEntityId()
                + " " + num(loc.x()) + " " + num(loc.y()) + " " + num(loc.z())
                + " " + nbt;
        java.util.List<String> commands = new java.util.ArrayList<>();
        commands.add(summon);
        for (CustomMob.Effect effect : mob.effects()) {
            commands.add(dimensionPrefix(loc.world())
                    + "effect give @e[tag=" + mob.tag() + ",limit=1,sort=nearest] "
                    + effect.effectId() + " " + effect.durationSeconds()
                    + " " + effect.amplifier() + " true");
        }
        return new ContentCommand(List.copyOf(commands), ContentResult.FULL);
    }

    private String attributeEntry(String name, double value) {
        String id;
        if (atLeast("1.21.2")) {
            id = "minecraft:" + name;
        } else if (atLeast("1.16")) {
            id = "generic." + name;
        } else {
            // 1.16未満: generic.maxHealth / generic.movementSpeed
            String camel = name.equals("max_health") ? "maxHealth" : "movementSpeed";
            id = "generic." + camel;
        }
        return "{Name:\"" + id + "\",Base:" + num(value) + "}";
    }

    private String itemNbt(String ref, java.util.Map<String, CustomItem> equipmentItems) {
        if (ref == null) {
            return "{}";
        }
        CustomItem custom = equipmentItems == null ? null : equipmentItems.get(ref);
        String materialId = custom != null ? custom.baseMaterialId()
                : (ref.contains(":") ? ref : "minecraft:" + ref);
        if (atLeast("1.20.5")) {
            StringBuilder sb = new StringBuilder("{id:\"").append(materialId)
                    .append("\",count:1");
            if (custom != null) {
                sb.append(",components:{");
                if (atLeast("1.21.4")) {
                    sb.append("\"minecraft:item_model\":\"").append(custom.modelId()).append("\"");
                } else {
                    sb.append("\"minecraft:custom_model_data\":").append(custom.customModelData());
                }
                sb.append('}');
            }
            return sb.append('}').toString();
        }
        StringBuilder sb = new StringBuilder("{id:\"").append(materialId)
                .append("\",Count:1b");
        if (custom != null && atLeast("1.14")) {
            sb.append(",tag:{CustomModelData:").append(custom.customModelData()).append('}');
        }
        return sb.append('}').toString();
    }
}
